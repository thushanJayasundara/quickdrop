package com.quickdrop.replenishment.adapter.`in`.kafka

import com.quickdrop.replenishment.application.FakeStockLevels
import com.quickdrop.replenishment.application.InMemoryRepository
import com.quickdrop.replenishment.application.ReplenishmentService
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.ProducerConfig
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.serialization.StringDeserializer
import org.apache.kafka.common.serialization.StringSerializer
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.testcontainers.kafka.KafkaContainer
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Properties
import java.util.UUID
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A real Kafka (KRaft, same image as docker-compose) in Docker. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class KafkaStockConsumerIT {
    private val kafka = KafkaContainer("apache/kafka:3.8.0")

    @BeforeAll
    fun start() = kafka.start()

    @AfterAll
    fun stop() = kafka.stop()

    private fun producer() = KafkaProducer<String, String>(Properties().apply {
        put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.bootstrapServers)
        put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer::class.java.name)
        put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer::class.java.name)
    })

    private fun readAll(topic: String, expected: Int): List<org.apache.kafka.clients.consumer.ConsumerRecord<String, String>> {
        val c = KafkaConsumer<String, String>(Properties().apply {
            put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.bootstrapServers)
            put(ConsumerConfig.GROUP_ID_CONFIG, "test-reader-${UUID.randomUUID()}")
            put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest")
            put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer::class.java.name)
            put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer::class.java.name)
        })
        c.use {
            it.subscribe(listOf(topic))
            val out = mutableListOf<org.apache.kafka.clients.consumer.ConsumerRecord<String, String>>()
            val deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos()
            while (out.size < expected && System.nanoTime() < deadline) out += it.poll(Duration.ofMillis(500))
            return out
        }
    }

    private fun eventually(check: () -> Boolean) {
        val deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos()
        while (System.nanoTime() < deadline) {
            if (check()) return
            Thread.sleep(200)
        }
        throw AssertionError("condition not met within 20 s")
    }

    @Test
    fun `duplicates are counted once and poison goes to the DLQ`() {
        val topic = "inventory.stock.${UUID.randomUUID()}" // own topic per test run
        val settings = ConsumerSettings(kafka.bootstrapServers, topic, "replenishment-it", backoff = Duration.ofMillis(10))
        val repo = InMemoryRepository()
        val service = ReplenishmentService(repo, repo, repo, FakeStockLevels(),
            Clock.fixed(Instant.parse("2026-12-06T10:00:00Z"), ZoneOffset.UTC))
        val handler = StockEventHandler(service)
        val consumer = KafkaStockConsumer(settings, { handler.handle(it) })
        val worker = thread(name = "consumer") { consumer.run() }

        val store = UUID.randomUUID()
        val milk = UUID.randomUUID()
        val sale = stockEvent("StockCommitted", store, milk, 2)
        producer().use { p ->
            val key = "$store:$milk"
            p.send(ProducerRecord(topic, key, sale)).get()
            p.send(ProducerRecord(topic, key, sale)).get() // the same event again (redelivery)
            p.send(ProducerRecord(topic, key, "this is not json")).get()
            p.send(ProducerRecord(topic, key, stockEvent("StockCommitted", store, milk, 3))).get()
        }

        val day = LocalDate.of(2026, 12, 6)
        eventually { repo.history(store, milk, day, day).singleOrNull()?.quantity == 5 } // 2 (once) + 3

        val dlq = readAll(settings.dlqTopic, expected = 1)
        assertEquals(1, dlq.size)
        assertEquals("this is not json", dlq.single().value())
        val reason = String(dlq.single().headers().lastHeader("dlq.exception").value())
        assertTrue(reason.endsWith("PoisonMessageException"), reason)

        consumer.stop()
        worker.join(10_000)
        assertTrue(!worker.isAlive, "consumer must stop cleanly")
    }
}
