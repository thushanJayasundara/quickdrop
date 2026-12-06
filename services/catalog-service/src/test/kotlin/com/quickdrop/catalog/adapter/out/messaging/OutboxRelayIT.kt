package com.quickdrop.catalog.adapter.out.messaging

import com.quickdrop.catalog.adapter.out.persistence.Database
import com.quickdrop.catalog.adapter.out.persistence.PostgresCatalogRepository
import com.quickdrop.catalog.application.CatalogService
import com.quickdrop.catalog.application.PriceEvents
import com.quickdrop.catalog.domain.Cents
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.ProducerConfig
import org.apache.kafka.common.serialization.StringDeserializer
import org.apache.kafka.common.serialization.StringSerializer
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.kafka.KafkaContainer
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.Properties
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Postgres and Kafka together: a price change is saved, the relay moves its event to catalog.prices. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OutboxRelayIT {
    private val postgres = PostgreSQLContainer<Nothing>("postgres:16-alpine")
    private val kafka = KafkaContainer("apache/kafka:3.8.0")
    private lateinit var db: Database
    private lateinit var service: CatalogService
    private val topic = "catalog.prices"

    @BeforeAll
    fun start() {
        postgres.start()
        kafka.start()
        db = Database.connect(postgres.jdbcUrl, postgres.username, postgres.password)
        db.migrate()
        val repo = PostgresCatalogRepository(db)
        service = CatalogService(repo, repo, repo, repo, repo, Clock.fixed(Instant.parse("2026-12-06T10:00:00Z"), ZoneOffset.UTC))
    }

    @AfterAll
    fun stop() {
        db.close()
        kafka.stop()
        postgres.stop()
    }

    private fun relay(bootstrap: String = kafka.bootstrapServers) =
        OutboxRelay(db, OutboxRelay.producer(bootstrap), mapOf(PriceEvents.AGGREGATE to topic))

    /** Reads the topic until [expected] messages with [key] arrived (the other test writes there too). */
    private fun read(key: String, expected: Int): List<ConsumerRecord<String, String>> {
        val c = KafkaConsumer<String, String>(Properties().apply {
            put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.bootstrapServers)
            put(ConsumerConfig.GROUP_ID_CONFIG, "it-${UUID.randomUUID()}")
            put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest")
            put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer::class.java.name)
            put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer::class.java.name)
        })
        c.use {
            it.subscribe(listOf(topic))
            val out = mutableListOf<ConsumerRecord<String, String>>()
            val deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos()
            while (out.size < expected && System.nanoTime() < deadline) {
                out += it.poll(Duration.ofMillis(500)).filter { r -> r.key() == key }
            }
            return out
        }
    }

    private fun unpublished(): Int = db.read { c ->
        c.createStatement().use { st -> st.executeQuery("SELECT count(*) FROM outbox WHERE published_at IS NULL").use { rs -> rs.next(); rs.getInt(1) } }
    }

    @Test
    fun `price changes reach catalog prices in order, in the shared envelope`() {
        relay().drain() // start from an empty outbox
        val milk = service.createProduct("MILK-${UUID.randomUUID()}", "Milk 1 l", "dairy", 10).id
        val store = UUID.randomUUID()
        service.setBasePrice(store, milk, Cents(249))
        service.setBasePrice(store, milk, Cents(279))

        assertEquals(2, relay().drain())
        assertEquals(0, relay().drain()) // already published: nothing sent twice
        assertEquals(0, unpublished())

        val records = read(key = PriceEvents.key(store, milk), expected = 2)
        assertEquals(2, records.size)
        assertEquals(1, records.map { it.partition() }.distinct().size, "same key = same partition = kept in order")
        val prices = records.map { Json.parseToJsonElement(it.value()).jsonObject["payload"]!!.jsonObject["newPriceCents"]!!.jsonPrimitive.content }
        assertEquals(listOf("249", "279"), prices)
        val envelope = Json.parseToJsonElement(records[0].value()).jsonObject
        assertEquals(PriceEvents.CHANGED, envelope["eventType"]!!.jsonPrimitive.content)
        assertEquals("$store:$milk", envelope["aggregateId"]!!.jsonPrimitive.content)
    }

    @Test
    fun `while Kafka is unreachable the events stay in the outbox`() {
        relay().drain()
        service.setBasePrice(UUID.randomUUID(), service.createProduct("BREAD-${UUID.randomUUID()}", "Bread", "bakery", 4).id, Cents(300))

        val deadProducer = KafkaProducer<String, String>(Properties().apply {
            put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, "localhost:1") // nothing listens here
            put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer::class.java.name)
            put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer::class.java.name)
            put(ProducerConfig.MAX_BLOCK_MS_CONFIG, "2000")
        })
        val broken = OutboxRelay(db, deadProducer, mapOf(PriceEvents.AGGREGATE to topic))
        assertTrue(runCatching { broken.drain() }.isFailure, "publishing to a dead broker must fail")
        assertEquals(1, unpublished(), "the event must still be waiting")

        assertEquals(1, relay().drain()) // Kafka is back
        assertEquals(0, unpublished())
    }
}
