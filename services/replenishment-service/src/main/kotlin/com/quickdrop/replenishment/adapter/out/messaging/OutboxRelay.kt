package com.quickdrop.replenishment.adapter.out.messaging

import com.quickdrop.replenishment.adapter.out.persistence.Database
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.ProducerConfig
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.serialization.StringSerializer
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.Properties
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Publishes outbox rows to Kafka. Same design as the Go services' relay:
 *
 *  - Claims rows with FOR UPDATE SKIP LOCKED, so several instances share the work and never
 *    publish the same row at the same moment.
 *  - Marks rows published only after Kafka confirmed every message (acks=all). If Kafka is down,
 *    the transaction rolls back and the rows are retried on the next tick: nothing is lost.
 *  - A crash between "Kafka confirmed" and "commit" republishes the rows: at-least-once, and
 *    consumers drop duplicates by eventId.
 */
class OutboxRelay(
    private val db: Database,
    private val producer: KafkaProducer<String, String>,
    private val topics: Map<String, String>,            // aggregate type → topic
    private val interval: Duration = Duration.ofSeconds(1),
    private val batchSize: Int = 100,
    private val onPublished: (eventType: String) -> Unit = {},
    private val onFailure: () -> Unit = {},
) : AutoCloseable {
    private val log = LoggerFactory.getLogger(javaClass)
    private val running = AtomicBoolean(true)
    private val json = Json

    companion object {
        fun producer(bootstrapServers: String) = KafkaProducer<String, String>(Properties().apply {
            put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers)
            put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer::class.java.name)
            put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer::class.java.name)
            put(ProducerConfig.ACKS_CONFIG, "all")                // all in-sync replicas have it
            put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, "true") // no duplicates from producer retries
            put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, "30000")
        })
    }

    /** Blocks until [stop]; run it on its own thread. */
    fun run() {
        log.info("outbox relay started, every {} ms", interval.toMillis())
        while (running.get()) {
            try {
                drain()
            } catch (e: Exception) {
                onFailure()
                log.warn("outbox publish failed, will retry", e)
            }
            sleep()
        }
        producer.close(Duration.ofSeconds(5))
        log.info("outbox relay stopped")
    }

    /** Publishes batches until the outbox is empty. Returns how many events were published. */
    fun drain(): Int {
        var total = 0
        while (true) {
            val n = publishBatch()
            total += n
            if (n < batchSize) return total
        }
    }

    private fun publishBatch(): Int = db.transaction { c ->
        data class Row(val id: UUID, val type: String, val key: String, val eventType: String, val payload: String, val at: OffsetDateTime)

        val rows = c.prepareStatement(
            """SELECT id, aggregate_type, aggregate_id, event_type, payload::text, created_at
                 FROM outbox WHERE published_at IS NULL
                ORDER BY seq  -- insert order (V3 migration)
                LIMIT ? FOR UPDATE SKIP LOCKED""",
        ).use { st ->
            st.setInt(1, batchSize)
            st.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) add(Row(rs.getObject(1, UUID::class.java), rs.getString(2), rs.getString(3),
                        rs.getString(4), rs.getString(5), rs.getObject(6, OffsetDateTime::class.java)))
                }
            }
        }
        if (rows.isEmpty()) return@transaction 0

        // Send all, then wait for all: one round trip per batch instead of per message.
        val sent = rows.map { r ->
            val topic = topics[r.type] ?: error("no topic for aggregate type ${r.type}")
            val record = ProducerRecord(topic, r.key, envelope(r.id, r.eventType, r.at, r.key, r.payload))
            record.headers().add("eventType", r.eventType.toByteArray()).add("eventId", r.id.toString().toByteArray())
            producer.send(record)
        }
        sent.forEach { it.get() } // throws if Kafka did not take a message → rollback, retry later

        c.prepareStatement("UPDATE outbox SET published_at = now() WHERE id = ANY(?)").use { st ->
            st.setArray(1, c.createArrayOf("uuid", rows.map { it.id }.toTypedArray()))
            st.executeUpdate()
        }
        rows.forEach { onPublished(it.eventType) }
        rows.size
    }

    /** The envelope every quickdrop service uses (docs/architecture.md, section 3). */
    private fun envelope(id: UUID, type: String, at: OffsetDateTime, key: String, payload: String): String =
        buildJsonObject {
            put("eventId", JsonPrimitive(id.toString()))
            put("eventType", JsonPrimitive(type))
            put("occurredAt", JsonPrimitive(at.withOffsetSameInstant(ZoneOffset.UTC).toInstant().toString()))
            put("aggregateId", JsonPrimitive(key))
            put("version", JsonPrimitive(1))
            put("payload", json.parseToJsonElement(payload))
        }.toString()

    private fun sleep() {
        try {
            Thread.sleep(interval.toMillis())
        } catch (e: InterruptedException) {
            running.set(false)
        }
    }

    fun stop() = running.set(false)

    override fun close() = stop()
}
