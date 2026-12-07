package com.quickdrop.replenishment.application

import com.quickdrop.replenishment.domain.PurchaseOrderStatus
import com.quickdrop.replenishment.domain.ReorderPolicy
import com.quickdrop.replenishment.domain.ReplenishmentException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReplenishmentServiceTest {
    private val now = Instant.parse("2026-12-06T10:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val store = UUID.randomUUID()
    private val milk = UUID.randomUUID()
    private val milkPolicy = ReorderPolicy(leadTimeDays = 2, reviewPeriodDays = 1, packSize = 12)

    private lateinit var repo: InMemoryRepository
    private lateinit var stock: FakeStockLevels
    private lateinit var service: ReplenishmentService

    @BeforeTest
    fun setUp() {
        repo = InMemoryRepository()
        stock = FakeStockLevels()
        service = ReplenishmentService(repo, repo, repo, stock, clock)
        service.setPolicy(store, milk, milkPolicy)
    }

    /** 10 milk sold every day for the last 28 days: a steady forecast of 10/day. */
    private fun steadySales(perDay: Int = 10) {
        for (back in 0L until 28L) {
            service.recordSale(SaleRecorded(UUID.randomUUID(), store, milk, perDay, now.minusSeconds(back * 86_400)))
        }
    }

    @Test
    fun `a redelivered event is counted once`() {
        val sale = SaleRecorded(UUID.randomUUID(), store, milk, 3, now)
        assertTrue(service.recordSale(sale))
        assertFalse(service.recordSale(sale))
        assertEquals(3, repo.history(store, milk, now.atZone(ZoneOffset.UTC).toLocalDate(), now.atZone(ZoneOffset.UTC).toLocalDate()).single().quantity)
    }

    @Test
    fun `sold quantity must be positive`() {
        assertFailsWith<ReplenishmentException.InvalidQuantity> {
            service.recordSale(SaleRecorded(UUID.randomUUID(), store, milk, 0, now))
        }
    }

    @Test
    fun `low stock creates one suggestion with its event`() {
        steadySales()
        stock.levels[store to milk] = StockLevel(onHand = 16, reserved = 2) // position 14 ≤ reorder point 20

        val po = assertNotNull(service.check(store, milk))
        assertEquals(PurchaseOrderStatus.SUGGESTED, po.status)
        assertEquals(24, po.quantity) // order up to 30 → gap 16 → 2 trays of 12
        assertEquals(PurchaseOrderEvents.CREATED, repo.events.single().eventType)
        assertContains(repo.events.single().payload, "\"purchaseOrderId\":\"${po.id}\"")
    }

    @Test
    fun `a second check does not order again, the first order is already on its way`() {
        steadySales()
        stock.levels[store to milk] = StockLevel(onHand = 16, reserved = 2)
        assertNotNull(service.check(store, milk))
        assertNull(service.check(store, milk)) // position now 14 + 24 = 38
        assertEquals(1, service.list(store, null).size)
    }

    @Test
    fun `enough stock, no order`() {
        steadySales()
        stock.levels[store to milk] = StockLevel(onHand = 40, reserved = 0)
        assertNull(service.check(store, milk))
    }

    @Test
    fun `no policy or unknown in inventory, no order`() {
        steadySales()
        assertNull(service.check(store, milk)) // inventory does not know the product
        stock.levels[store to UUID.randomUUID()] = StockLevel(0, 0)
        assertNull(service.check(store, UUID.randomUUID())) // no policy
    }

    @Test
    fun `buyer approves, delivery arrives, a duplicate delivery event changes nothing`() {
        steadySales()
        stock.levels[store to milk] = StockLevel(onHand = 16, reserved = 2)
        val po = assertNotNull(service.check(store, milk))

        val ordered = service.approve(po.id, "buyer-1", quantity = 36)
        assertEquals(PurchaseOrderStatus.ORDERED, ordered.status)
        assertEquals(36, ordered.quantity)

        val received = service.receive(po.id, 36)
        assertEquals(PurchaseOrderStatus.RECEIVED, received.status)
        assertEquals(received, service.receive(po.id, 36)) // second StockReceived: no-op

        val types = repo.events.map { it.eventType }
        assertEquals(listOf(PurchaseOrderEvents.CREATED, PurchaseOrderEvents.APPROVED, PurchaseOrderEvents.RECEIVED), types)
    }

    @Test
    fun `cancelling frees the product for a new suggestion`() {
        steadySales()
        stock.levels[store to milk] = StockLevel(onHand = 16, reserved = 2)
        val first = assertNotNull(service.check(store, milk))
        service.cancel(first.id, "buyer-1")
        assertNotNull(service.check(store, milk))
    }

    @Test
    fun `stale update is refused`() {
        steadySales()
        stock.levels[store to milk] = StockLevel(onHand = 16, reserved = 2)
        val po = assertNotNull(service.check(store, milk))
        service.approve(po.id, "buyer-1")
        // another buyer still holds the old version and cancels it
        val stale = po.cancel("buyer-2", now)
        assertFailsWith<ConcurrentChangeException> { repo.update(stale, PurchaseOrderEvents.of("x", stale, now)) }
    }

    @Test
    fun `unknown order`() {
        assertFailsWith<PurchaseOrderNotFoundException> { service.approve(UUID.randomUUID(), "buyer-1") }
    }
}
