package com.quickdrop.replenishment.adapter.out.messaging

import com.quickdrop.replenishment.adapter.out.persistence.Database
import com.quickdrop.replenishment.adapter.out.persistence.PostgresReplenishmentRepository
import com.quickdrop.replenishment.application.PurchaseOrderEvents
import com.quickdrop.replenishment.domain.DemandForecast
import com.quickdrop.replenishment.domain.PurchaseOrder
import com.quickdrop.replenishment.domain.Suggestion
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
import java.time.Duration
import java.time.Instant
import java.util.Properties
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Postgres and Kafka together: the order is saved, the relay moves its event to Kafka exactly as stored. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OutboxRelayIT {
    private val postgres = PostgreSQLContainer<Nothing>("postgres:16-alpine")
    private val kafka = KafkaContainer("apache/kafka:3.8.0")
    private lateinit var db: Database
    private lateinit var repo: PostgresReplenishmentRepository
    private val topic = "replenishment.purchase-orders"

    @BeforeAll
    fun start() {
        postgres.start()
        kafka.start()
        db = Database.connect(postgres.jdbcUrl, postgres.username, postgres.password)
        db.migrate()
        repo = PostgresReplenishmentRepository(db)
    }

    @AfterAll
    fun stop() {
        db.close()
        kafka.stop()
        postgres.stop()
    }

    private fun relay(bootstrap: String = kafka.bootstrapServers, published: MutableList<String> = mutableListOf()) =
        OutboxRelay(db, OutboxRelay.producer(bootstrap), mapOf(PurchaseOrderEvents.AGGREGATE to topic),
            onPublished = { published += it })

    /**
     * Reads the topic until [expected] messages with [key] arrived. Both tests publish to the same
     * topic and JUnit picks the order, so messages of the other test may be there too.
     */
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
    fun `saved events reach Kafka once, in the shared envelope`() {
        val now = Instant.parse("2026-12-06T10:00:00Z")
        val po = PurchaseOrder.suggest(UUID.randomUUID(), UUID.randomUUID(),
            Suggestion(24, 14, 20.0, 30.0, DemandForecast(10.0, 0.0)), now)
        repo.createSuggestion(po, PurchaseOrderEvents.of(PurchaseOrderEvents.CREATED, po, now))
        val ordered = po.approve("buyer-1", now)
        repo.update(ordered, PurchaseOrderEvents.of(PurchaseOrderEvents.APPROVED, ordered, now))

        val published = mutableListOf<String>()
        assertEquals(2, relay(published = published).drain())
        assertEquals(0, relay().drain()) // already published: nothing sent twice
        assertEquals(listOf(PurchaseOrderEvents.CREATED, PurchaseOrderEvents.APPROVED), published)
        assertEquals(0, unpublished())

        val records = read(key = po.id.toString(), expected = 2)
        assertEquals(2, records.size, "both events, keyed by the purchase order id")
        assertEquals(1, records.map { it.partition() }.distinct().size, "same key = same partition = kept in order")
        val first = Json.parseToJsonElement(records[0].value()).jsonObject
        assertEquals(PurchaseOrderEvents.CREATED, first["eventType"]!!.jsonPrimitive.content)
        assertEquals(po.id.toString(), first["aggregateId"]!!.jsonPrimitive.content)
        assertEquals("24", first["payload"]!!.jsonObject["quantity"]!!.jsonPrimitive.content)
    }

    @Test
    fun `while Kafka is unreachable the events stay in the outbox`() {
        val now = Instant.parse("2026-12-06T11:00:00Z")
        relay().drain() // start from an empty outbox
        val po = PurchaseOrder.suggest(UUID.randomUUID(), UUID.randomUUID(),
            Suggestion(12, 3, 7.0, 10.0, DemandForecast(3.0, 0.0)), now)
        repo.createSuggestion(po, PurchaseOrderEvents.of(PurchaseOrderEvents.CREATED, po, now))

        // Nothing listens on port 1; give up after 2 s instead of the default 60 s.
        val deadProducer = KafkaProducer<String, String>(Properties().apply {
            put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, "localhost:1")
            put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer::class.java.name)
            put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer::class.java.name)
            put(ProducerConfig.MAX_BLOCK_MS_CONFIG, "2000")
        })
        val broken = OutboxRelay(db, deadProducer, mapOf(PurchaseOrderEvents.AGGREGATE to topic))
        val failed = runCatching { broken.drain() }
        assertTrue(failed.isFailure, "publishing to a dead broker must fail")
        assertEquals(1, unpublished(), "the event must still be waiting")

        assertEquals(1, relay().drain()) // Kafka is back
        assertEquals(0, unpublished())
    }
}
