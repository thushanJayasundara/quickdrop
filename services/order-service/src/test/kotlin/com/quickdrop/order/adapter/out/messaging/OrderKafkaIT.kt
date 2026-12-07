package com.quickdrop.order.adapter.out.messaging

import com.quickdrop.order.adapter.`in`.kafka.ConsumerSettings
import com.quickdrop.order.adapter.`in`.kafka.CourierEventHandler
import com.quickdrop.order.adapter.`in`.kafka.KafkaEventConsumer
import com.quickdrop.order.adapter.out.persistence.Database
import com.quickdrop.order.adapter.out.persistence.PostgresOrderRepository
import com.quickdrop.order.application.Actor
import com.quickdrop.order.application.Basket
import com.quickdrop.order.application.FakeVenues
import com.quickdrop.order.application.OrderEvents
import com.quickdrop.order.application.RestaurantOrderService
import com.quickdrop.order.domain.Cents
import com.quickdrop.order.domain.CourierStatus
import com.quickdrop.order.domain.DeliveryAddress
import com.quickdrop.order.domain.GeoPoint
import com.quickdrop.order.domain.MenuOffer
import com.quickdrop.order.domain.VenueSnapshot
import com.quickdrop.order.domain.Wanted
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.kafka.KafkaContainer
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.Properties
import java.util.UUID
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Postgres and Kafka together, both directions:
 *  - out: an order is placed and accepted, the relay moves both events to restaurant.orders
 *  - in: courier-service's CourierAssigned on courier.dispatch reaches the order; poison goes to the DLQ
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OrderKafkaIT {
    private val postgres = PostgreSQLContainer<Nothing>("postgres:16-alpine")
    private val kafka = KafkaContainer("apache/kafka:3.8.0")
    private lateinit var db: Database
    private lateinit var service: RestaurantOrderService
    private lateinit var repo: PostgresOrderRepository

    private val venues = FakeVenues()
    private val kuja = VenueSnapshot(UUID.randomUUID(), "Kuja Burger", GeoPoint(60.2941, 25.0412), open = true, prepMinutes = 15)
    private val burger = MenuOffer(UUID.randomUUID(), "Cheeseburger", Cents(1290), true)
    private val aino = Actor("aino", setOf("CUSTOMER"), "aino-token")
    private val veeti = Actor("veeti", setOf("VENUE"), "veeti-token")

    @BeforeAll
    fun start() {
        postgres.start()
        kafka.start()
        db = Database.connect(postgres.jdbcUrl, postgres.username, postgres.password)
        db.migrate()
        repo = PostgresOrderRepository(db)
        venues.venues[kuja.id] = kuja; venues.menus[kuja.id] = listOf(burger); venues.staff["veeti-token"] = setOf(kuja.id)
        service = RestaurantOrderService(repo, venues, Clock.fixed(Instant.parse("2026-12-07T10:00:00Z"), ZoneOffset.UTC))
    }

    @AfterAll
    fun stop() {
        db.close(); kafka.stop(); postgres.stop()
    }

    private fun acceptedOrder(): UUID {
        val order = service.place(aino, null, Basket(kuja.id, listOf(Wanted(burger.itemId, 2)), DeliveryAddress("Tikkurilantie 1", GeoPoint(60.2950, 25.0420))))
        service.accept(veeti, order.id)
        return order.id
    }

    private fun producer() = KafkaProducer<String, String>(Properties().apply {
        put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.bootstrapServers)
        put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer::class.java.name)
        put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer::class.java.name)
    })

    private fun readAll(topic: String, expected: Int): List<ConsumerRecord<String, String>> {
        val c = KafkaConsumer<String, String>(Properties().apply {
            put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.bootstrapServers)
            put(ConsumerConfig.GROUP_ID_CONFIG, "reader-${UUID.randomUUID()}")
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
    fun `the relay publishes placed and accepted in order, keyed by the order id`() {
        val topic = "restaurant.orders.${UUID.randomUUID()}"
        val id = acceptedOrder()
        val relay = OutboxRelay(db, OutboxRelay.producer(kafka.bootstrapServers), mapOf(OrderEvents.AGGREGATE to topic))
        assertTrue(relay.drain() >= 2)

        val mine = readAll(topic, expected = 2).filter { it.key() == id.toString() }
        assertEquals(listOf("OrderPlaced", "OrderAccepted"), mine.map { Json.parseToJsonElement(it.value()).jsonObject["eventType"]!!.jsonPrimitive.content })
        val pickup = Json.parseToJsonElement(mine[1].value()).jsonObject["payload"]!!.jsonObject["pickup"]!!.jsonObject
        assertEquals("Kuja Burger", pickup["name"]!!.jsonPrimitive.content)
        assertEquals(0, relay.drain(), "published rows are not sent again")
    }

    @Test
    fun `a courier assigned by courier-service reaches the order, poison goes to the DLQ`() {
        val topic = "courier.dispatch.${UUID.randomUUID()}"
        val settings = ConsumerSettings(kafka.bootstrapServers, topic, "order-it", backoff = Duration.ofMillis(10))
        val handler = CourierEventHandler(service)
        val consumer = KafkaEventConsumer(settings, { handler.handle(it) })
        val worker = thread(name = "consumer") { consumer.run() }

        val id = acceptedOrder()
        val assigned = """{"eventId":"${UUID.randomUUID()}","eventType":"CourierAssigned","occurredAt":"2026-12-07T10:01:00Z",
            "aggregateId":"$id","version":1,"payload":{"assignmentId":"${UUID.randomUUID()}","orderId":"$id","orderType":"RESTAURANT",
            "pickupId":"${kuja.id}","status":"ASSIGNED","courierId":"c0ffee00-0000-4000-8000-000000000001","etaSeconds":180}}"""
        producer().use { p ->
            p.send(ProducerRecord(topic, id.toString(), "this is not json")).get()
            p.send(ProducerRecord(topic, id.toString(), assigned)).get()
            p.send(ProducerRecord(topic, id.toString(), assigned)).get() // redelivery
        }

        eventually { repo.find(id)?.courier?.status == CourierStatus.ASSIGNED }
        assertEquals(180, repo.find(id)!!.courier?.etaSeconds)
        val dlq = readAll(settings.dlqTopic, expected = 1)
        assertEquals("this is not json", dlq.single().value())
        eventually { repo.find(id)!!.version == 2 } // placed 0 → accepted 1 → courier 2; the redelivery changed nothing
        Thread.sleep(500)
        assertEquals(2, repo.find(id)!!.version)

        consumer.stop()
        worker.join(10_000)
        assertTrue(!worker.isAlive, "consumer must stop cleanly")
    }
}
