package com.quickdrop.catalog.adapter.`in`.kafka

import com.quickdrop.catalog.domain.CatalogException
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.ProducerConfig
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.errors.WakeupException
import org.apache.kafka.common.serialization.StringDeserializer
import org.apache.kafka.common.serialization.StringSerializer
import org.slf4j.LoggerFactory
import java.time.Duration
import java.util.Properties
import java.util.concurrent.atomic.AtomicBoolean

/** Consumer settings. Defaults match the local docker-compose Kafka. */
data class ConsumerSettings(
    val bootstrapServers: String = "localhost:29092",
    val topic: String = "inventory.stock",
    val groupId: String = "catalog-service",       // own group: catalog sees every event, like replenishment does
    val attempts: Int = 3,                         // tries per message before the DLQ
    val backoff: Duration = Duration.ofMillis(200), // doubled after each failed try
) {
    /** Per consumer group: replenishment's poison messages and ours must not mix. */
    val dlqTopic: String get() = "$topic.$groupId.dlq"
}

/**
 * The Kafka side of the consumer: poll, hand each message to the handler, retry, DLQ, commit.
 * Copied from replenishment-service (no shared libraries between services, golden rule 8).
 *
 * Delivery guarantee: AT LEAST ONCE. Offsets are committed only after the whole batch was
 * handled, so a crash replays the batch; the handler is idempotent, so a replay changes nothing.
 */
class KafkaEventConsumer(
    private val settings: ConsumerSettings,
    private val handle: (String) -> Unit,
    /** Test hook; production creates real clients from [settings]. */
    private val consumer: KafkaConsumer<String, String> = defaultConsumer(settings),
    private val dlq: KafkaProducer<String, String> = defaultProducer(settings),
    /** Called for every message parked in the DLQ (metrics). */
    private val onDeadLetter: () -> Unit = {},
) : AutoCloseable {
    private val log = LoggerFactory.getLogger(javaClass)
    private val running = AtomicBoolean(true)

    /** Blocks until [stop] is called. Run it on its own thread. */
    fun run() {
        try {
            consumer.subscribe(listOf(settings.topic))
            log.info("consuming {} as group {}", settings.topic, settings.groupId)
            while (running.get()) {
                val records = consumer.poll(Duration.ofSeconds(1))
                for (record in records) process(record)
                if (!records.isEmpty) consumer.commitSync() // after handling: at least once
            }
        } catch (e: WakeupException) {
            // stop() was called while poll() was waiting: normal shutdown
        } finally {
            runCatching { consumer.commitSync() }
            consumer.close() // leaves the group now, so Kafka gives the partitions to others at once
            dlq.close()
            log.info("consumer stopped")
        }
    }

    /** Safe to call from any thread (e.g. a JVM shutdown hook). */
    fun stop() {
        running.set(false)
        consumer.wakeup()
    }

    override fun close() = stop()

    private fun process(record: ConsumerRecord<String, String>) {
        var delay = settings.backoff
        for (attempt in 1..settings.attempts) {
            try {
                handle(record.value() ?: "")
                return
            } catch (ex: Exception) {
                if (!isRetryable(ex) || attempt == settings.attempts) {
                    sendToDlq(record, ex, attempt)
                    return
                }
                log.warn("handling {}-{}@{} failed (attempt {}), retrying in {} ms",
                    record.topic(), record.partition(), record.offset(), attempt, delay.toMillis(), ex)
                Thread.sleep(delay.toMillis())
                delay = delay.multipliedBy(2)
            }
        }
    }

    /** Retrying cannot fix a broken message or a broken business rule; it can fix a DB hiccup. */
    private fun isRetryable(ex: Exception) =
        ex !is PoisonMessageException && ex !is CatalogException && ex !is IllegalArgumentException

    /** Parks the message with the reason in headers, so one bad message never blocks the ones behind it. */
    private fun sendToDlq(record: ConsumerRecord<String, String>, ex: Exception, attempts: Int) {
        log.error("sending {}-{}@{} to {} after {} attempt(s): {}",
            record.topic(), record.partition(), record.offset(), settings.dlqTopic, attempts, ex.message)
        val out = ProducerRecord(settings.dlqTopic, record.key(), record.value())
        out.headers()
            .add("dlq.error", (ex.message ?: ex.javaClass.simpleName).toByteArray())
            .add("dlq.exception", ex.javaClass.name.toByteArray())
            .add("dlq.original", "${record.topic()}-${record.partition()}@${record.offset()}".toByteArray())
            .add("dlq.attempts", attempts.toString().toByteArray())
        dlq.send(out).get() // wait: the offset is committed only once the message is safe in the DLQ
        onDeadLetter()
    }

    companion object {
        fun defaultConsumer(s: ConsumerSettings) = KafkaConsumer<String, String>(Properties().apply {
            put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, s.bootstrapServers)
            put(ConsumerConfig.GROUP_ID_CONFIG, s.groupId)
            put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer::class.java.name)
            put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer::class.java.name)
            put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false")  // we commit after handling
            put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest") // a new group reads from the start
            put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, "100")
        })

        fun defaultProducer(s: ConsumerSettings) = KafkaProducer<String, String>(Properties().apply {
            put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, s.bootstrapServers)
            put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer::class.java.name)
            put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer::class.java.name)
            put(ProducerConfig.ACKS_CONFIG, "all")
            put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, "true")
        })
    }
}
