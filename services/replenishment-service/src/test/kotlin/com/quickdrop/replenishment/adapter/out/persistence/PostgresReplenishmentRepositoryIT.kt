package com.quickdrop.replenishment.adapter.out.persistence

import com.quickdrop.replenishment.application.ConcurrentChangeException
import com.quickdrop.replenishment.application.PurchaseOrderEvents
import com.quickdrop.replenishment.application.ReplenishmentService
import com.quickdrop.replenishment.application.SaleRecorded
import com.quickdrop.replenishment.application.StockLevel
import com.quickdrop.replenishment.application.StockLevels
import com.quickdrop.replenishment.domain.DemandForecast
import com.quickdrop.replenishment.domain.PurchaseOrder
import com.quickdrop.replenishment.domain.PurchaseOrderStatus
import com.quickdrop.replenishment.domain.ReorderPolicy
import com.quickdrop.replenishment.domain.Suggestion
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.testcontainers.containers.PostgreSQLContainer
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Against a real Postgres 16 in Docker (Testcontainers), with the real Flyway migrations. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PostgresReplenishmentRepositoryIT {
    private val postgres = PostgreSQLContainer<Nothing>("postgres:16-alpine") // <Nothing>: Kotlin needs the self type spelled out
    private lateinit var db: Database
    private lateinit var repo: PostgresReplenishmentRepository

    private val now = Instant.parse("2026-12-06T10:00:00Z")
    private val today = LocalDate.of(2026, 12, 6)

    @BeforeAll
    fun start() {
        postgres.start()
        db = Database.connect(postgres.jdbcUrl, postgres.username, postgres.password, maxPoolSize = 20)
        db.migrate()
        repo = PostgresReplenishmentRepository(db)
    }

    @AfterAll
    fun stop() {
        db.close()
        postgres.stop()
    }

    private fun suggestion(store: UUID, product: UUID, qty: Int = 24) =
        PurchaseOrder.suggest(store, product, Suggestion(qty, 14, 20.0, 30.0, DemandForecast(10.0, 0.0)), now)

    private fun outboxCount(aggregateId: UUID): Int = db.read { c ->
        c.prepareStatement("SELECT count(*) FROM outbox WHERE aggregate_id = ?").use { st ->
            st.setString(1, aggregateId.toString())
            st.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
        }
    }

    @Test
    fun `sales add up per day and a duplicate event is ignored`() {
        val store = UUID.randomUUID()
        val milk = UUID.randomUUID()
        val event = UUID.randomUUID()
        assertTrue(repo.recordSale(event, store, milk, today, 3))
        assertFalse(repo.recordSale(event, store, milk, today, 3)) // redelivered
        assertTrue(repo.recordSale(UUID.randomUUID(), store, milk, today, 2))
        assertTrue(repo.recordSale(UUID.randomUUID(), store, milk, today.minusDays(1), 7))

        val history = repo.history(store, milk, today.minusDays(6), today)
        assertEquals(listOf(7, 5), history.map { it.quantity })
    }

    @Test
    fun `demo policies are seeded and policies can be changed`() {
        val demoStore = UUID.fromString("11111111-1111-1111-1111-111111111111")
        val demoMilk = UUID.fromString("22222222-2222-2222-2222-222222222222")
        assertEquals(12, repo.find(demoStore, demoMilk)?.packSize)

        val store = UUID.randomUUID()
        val p = UUID.randomUUID()
        repo.save(store, p, ReorderPolicy(leadTimeDays = 3, packSize = 6))
        repo.save(store, p, ReorderPolicy(leadTimeDays = 4, packSize = 6))
        assertEquals(4, repo.find(store, p)?.leadTimeDays)
        assertNull(repo.find(store, UUID.randomUUID()))
    }

    @Test
    fun `only one open suggestion per product, even when ten checks race`() {
        val store = UUID.randomUUID()
        val milk = UUID.randomUUID()
        val pool = Executors.newFixedThreadPool(10)
        val go = CountDownLatch(1)
        val results = (1..10).map {
            pool.submit(Callable {
                go.await()
                val po = suggestion(store, milk)
                repo.createSuggestion(po, PurchaseOrderEvents.of(PurchaseOrderEvents.CREATED, po, now))
            })
        }
        go.countDown()
        val created = results.count { it.get() }
        pool.shutdown()

        assertEquals(1, created)
        assertEquals(1, repo.list(store, PurchaseOrderStatus.SUGGESTED, 50).size)
        assertEquals(24, repo.openQuantity(store, milk))
    }

    @Test
    fun `round trip, optimistic locking and outbox`() {
        val store = UUID.randomUUID()
        val po = suggestion(store, UUID.randomUUID())
        assertTrue(repo.createSuggestion(po, PurchaseOrderEvents.of(PurchaseOrderEvents.CREATED, po, now)))
        assertEquals(po, repo.find(po.id))

        val ordered = po.approve("buyer-1", now.plusSeconds(60), quantity = 36)
        repo.update(ordered, PurchaseOrderEvents.of(PurchaseOrderEvents.APPROVED, ordered, now))
        assertEquals(ordered, repo.find(po.id))
        assertEquals(36, repo.openQuantity(store, po.productId))

        val stale = po.cancel("buyer-2", now) // still version 0 → 1, but stored is 1 already
        assertFailsWith<ConcurrentChangeException> {
            repo.update(stale, PurchaseOrderEvents.of(PurchaseOrderEvents.CANCELLED, stale, now))
        }
        assertEquals(PurchaseOrderStatus.ORDERED, repo.find(po.id)?.status)
        assertEquals(2, outboxCount(po.id)) // created + approved; the refused cancel wrote nothing

        val received = ordered.receive(30, now)
        repo.update(received, PurchaseOrderEvents.of(PurchaseOrderEvents.RECEIVED, received, now))
        assertEquals(0, repo.openQuantity(store, po.productId))
        assertEquals(30, repo.find(po.id)?.receivedQuantity)
    }

    @Test
    fun `use case end to end on the real database`() {
        val store = UUID.randomUUID()
        val milk = UUID.randomUUID()
        val stock = object : StockLevels {
            override fun level(storeId: UUID, productId: UUID) = StockLevel(onHand = 16, reserved = 2)
        }
        val service = ReplenishmentService(repo, repo, repo, stock, Clock.fixed(now, ZoneOffset.UTC))
        service.setPolicy(store, milk, ReorderPolicy(leadTimeDays = 2, packSize = 12))
        for (back in 0L until 28L) {
            service.recordSale(SaleRecorded(UUID.randomUUID(), store, milk, 10, now.minusSeconds(back * 86_400)))
        }

        val po = assertNotNull(service.check(store, milk))
        assertEquals(24, po.quantity)
        assertNull(service.check(store, milk))
    }
}
