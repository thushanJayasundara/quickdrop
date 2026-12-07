package com.quickdrop.order.adapter.out.persistence

import com.quickdrop.order.application.ConcurrentChangeException
import com.quickdrop.order.application.OrderEvents
import com.quickdrop.order.application.OrderExistsException
import com.quickdrop.order.domain.Cents
import com.quickdrop.order.domain.Checkout
import com.quickdrop.order.domain.CourierStatus
import com.quickdrop.order.domain.DeliveryAddress
import com.quickdrop.order.domain.GeoPoint
import com.quickdrop.order.domain.MenuOffer
import com.quickdrop.order.domain.OrderStatus
import com.quickdrop.order.domain.RestaurantOrder
import com.quickdrop.order.domain.VenueSnapshot
import com.quickdrop.order.domain.Wanted
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.testcontainers.containers.PostgreSQLContainer
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** Against a real Postgres 16 in Docker (Testcontainers), with the real Flyway migrations. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PostgresOrderRepositoryIT {
    private val postgres = PostgreSQLContainer<Nothing>("postgres:16-alpine")
    private lateinit var db: Database
    private lateinit var repo: PostgresOrderRepository

    private val t0 = Instant.parse("2026-12-07T10:00:00Z")
    private val burger = MenuOffer(UUID.randomUUID(), "Cheeseburger", Cents(1290), true)
    private val fries = MenuOffer(UUID.randomUUID(), "Fries", Cents(450), true)

    @BeforeAll
    fun start() {
        postgres.start()
        db = Database.connect(postgres.jdbcUrl, postgres.username, postgres.password)
        db.migrate()
        repo = PostgresOrderRepository(db)
    }

    @AfterAll
    fun stop() {
        db.close()
        postgres.stop()
    }

    private fun order(venueId: UUID = UUID.randomUUID(), customer: String = "aino", at: Instant = t0): RestaurantOrder {
        val venue = VenueSnapshot(venueId, "Kuja Burger", GeoPoint(60.2941, 25.0412), open = true, prepMinutes = 15)
        val basket = Checkout.price(venue, listOf(burger, fries), listOf(Wanted(burger.itemId, 2), Wanted(fries.itemId, 1)),
            DeliveryAddress("Tikkurilantie 1", GeoPoint(60.2990, 25.0420)))
        return RestaurantOrder.place(UUID.randomUUID(), customer, basket, at).also { repo.create(it, listOf(OrderEvents.placed(it)), customer) }
    }

    private fun count(sql: String, id: UUID): Int = db.read { c ->
        c.prepareStatement(sql).use { st -> st.setObject(1, id); st.executeQuery().use { rs -> rs.next(); rs.getInt(1) } }
    }

    @Test
    fun `an order round-trips with its lines, snapshot prices and fee`() {
        val placed = order()
        val loaded = repo.find(placed.id)!!

        assertEquals(placed.copy(createdAt = loaded.createdAt, updatedAt = loaded.updatedAt), loaded)
        assertEquals(placed.createdAt.truncatedTo(ChronoUnit.MILLIS), loaded.createdAt.truncatedTo(ChronoUnit.MILLIS))
        assertEquals(listOf("Cheeseburger", "Fries"), loaded.lines.map { it.name }, "line order is kept")
        assertEquals(Cents(2 * 1290 + 450) + loaded.deliveryFee, loaded.total)
        assertEquals(1, count("SELECT count(*) FROM outbox WHERE aggregate_id = ?::text", placed.id))
        assertNull(repo.find(UUID.randomUUID()))
    }

    @Test
    fun `the same order id twice is refused by the primary key`() {
        val placed = order()
        assertFailsWith<OrderExistsException> { repo.create(placed, emptyList(), "aino") }
    }

    @Test
    fun `changes are version-checked and write history and outbox in the same transaction`() {
        val placed = order()
        val accepted = repo.update(placed.accept(t0.plusSeconds(30)), listOf(OrderEvents.accepted(placed.accept(t0.plusSeconds(30)))), "veeti")
        assertEquals(1, accepted.version)

        // a second tablet still holding version 0
        assertFailsWith<ConcurrentChangeException> { repo.update(placed.cancelByRestaurant("x", t0), emptyList(), "other") }
        assertEquals(OrderStatus.ACCEPTED, repo.find(placed.id)!!.status)

        val withCourier = repo.update(accepted.courierAssigned("courier-1", 240, t0.plusSeconds(40)), emptyList(), "courier-service")
        assertEquals(CourierStatus.ASSIGNED, repo.find(placed.id)!!.courier?.status)
        assertEquals(240, repo.find(placed.id)!!.courier?.etaSeconds)

        assertEquals(2, count("SELECT count(*) FROM order_status_history WHERE order_id = ?", placed.id), "PLACED, ACCEPTED (a courier is not a status change)")
        assertEquals(2, count("SELECT count(*) FROM outbox WHERE aggregate_id = ?::text", placed.id))
        assertEquals(2, withCourier.version)
    }

    @Test
    fun `the kitchen list is one restaurant's open orders, oldest first, and a customer sees their own`() {
        val venue = UUID.randomUUID()
        val older = order(venue, at = t0)
        val newer = order(venue, at = t0.plusSeconds(60))
        val cancelled = order(venue, at = t0.plusSeconds(120))
        repo.update(cancelled.cancelByCustomer("no", t0.plusSeconds(130)), emptyList(), "aino")
        order(UUID.randomUUID()) // another restaurant

        val open = setOf(OrderStatus.PLACED, OrderStatus.ACCEPTED, OrderStatus.READY)
        assertEquals(listOf(older.id, newer.id), repo.byVenue(venue, open, 50).map { it.id })
        assertEquals(2, repo.byVenue(venue, open, 50).first().lines.size, "lines are loaded too")

        val mine = order(customer = "bob-${UUID.randomUUID()}")
        assertEquals(listOf(mine.id), repo.byCustomer(mine.customerId, 10).map { it.id })
    }

    @Test
    fun `a courier event is remembered in the same transaction as the change`() {
        val placed = order()
        val accepted = repo.update(placed.accept(t0), emptyList(), "veeti")
        val eventId = UUID.randomUUID()
        repo.update(accepted.courierAssigned("c1", 60, t0), emptyList(), "courier-service", processedEventId = eventId)
        kotlin.test.assertTrue(repo.isProcessed(eventId))

        val other = UUID.randomUUID()
        kotlin.test.assertFalse(repo.isProcessed(other))
        repo.markProcessed(other); repo.markProcessed(other) // twice is harmless
        kotlin.test.assertTrue(repo.isProcessed(other))
    }
}
