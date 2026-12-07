package com.quickdrop.catalog.adapter.`in`.kafka

import com.quickdrop.catalog.application.CatalogService
import com.quickdrop.catalog.application.InMemoryCatalog
import com.quickdrop.catalog.application.MutableClock
import com.quickdrop.catalog.domain.Cents
import com.quickdrop.catalog.domain.MarkdownRule
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.consumer.ConsumerRecord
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
import java.time.Duration
import java.time.Instant
import java.util.Properties
import java.util.UUID
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A real Kafka (KRaft, same image as docker-compose) in Docker. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class KafkaEventConsumerIT {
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

    private fun readAll(topic: String, expected: Int): List<ConsumerRecord<String, String>> {
        val c = KafkaConsumer<String, String>(Properties().apply {
            put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.bootstrapServers)
            put(ConsumerConfig.GROUP_ID_CONFIG, "test-reader-${UUID.randomUUID()}")
            put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest")
            put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer::class.java.name)
            put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer::class.java.name)
        })
        c.use {
            it.subscribe(listOf(topic))
            val out = mutableListOf<ConsumerRecord<String, String>>()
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
    fun `a near-expiry lot marks the price down once, poison goes to the DLQ, other events pass by`() {
        val topic = "inventory.stock.${UUID.randomUUID()}" // own topic per test run
        val settings = ConsumerSettings(kafka.bootstrapServers, topic, "catalog-it", backoff = Duration.ofMillis(10))
        val repo = InMemoryCatalog()
        val service = CatalogService(repo, repo, repo, repo, repo, MutableClock(Instant.parse("2026-12-06T10:00:00Z")))
        val milk = service.createProduct("MILK-1L", "Milk 1 l", "dairy", 10).id
        val store = UUID.randomUUID()
        service.setBasePrice(store, milk, Cents(249))
        service.setMarkdownRule(MarkdownRule("dairy", 2, 30))
        val handler = InventoryEventHandler(service)
        val consumer = KafkaEventConsumer(settings, { handler.handle(it) })
        val worker = thread(name = "consumer") { consumer.run() }

        val key = "$store:$milk"
        val lot = """{"eventId":"${UUID.randomUUID()}","eventType":"LotNearExpiry","occurredAt":"2026-12-06T10:00:00Z",
            "aggregateId":"$key","version":1,"payload":{"storeId":"$store","productId":"$milk",
            "lotId":"${UUID.randomUUID()}","quantity":6,"expiresOn":"2026-12-07","daysLeft":1}}"""
        val sale = """{"eventId":"${UUID.randomUUID()}","eventType":"StockCommitted","occurredAt":"2026-12-06T10:00:00Z",
            "aggregateId":"$key","version":1,"payload":{"storeId":"$store","productId":"$milk","quantity":2}}"""
        producer().use { p ->
            p.send(ProducerRecord(topic, key, sale)).get()
            p.send(ProducerRecord(topic, key, lot)).get()
            p.send(ProducerRecord(topic, key, lot)).get() // redelivery
            p.send(ProducerRecord(topic, key, "this is not json")).get()
        }

        eventually { service.price(store, milk).price == Cents(174) }
        val dlq = readAll(settings.dlqTopic, expected = 1)
        assertEquals(1, dlq.size)
        assertEquals("this is not json", dlq.single().value())
        val reason = String(dlq.single().headers().lastHeader("dlq.exception").value())
        assertTrue(reason.endsWith("PoisonMessageException"), reason)
        assertEquals(2, repo.events.size, "first price + one markdown: the redelivered lot changed nothing")

        consumer.stop()
        worker.join(10_000)
        assertTrue(!worker.isAlive, "consumer must stop cleanly")
    }
}
