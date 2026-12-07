package com.quickdrop.replenishment.adapter.`in`.kafka

import com.quickdrop.replenishment.adapter.`in`.kafka.StockEventHandler.Outcome
import com.quickdrop.replenishment.application.FakeStockLevels
import com.quickdrop.replenishment.application.InMemoryRepository
import com.quickdrop.replenishment.application.ReplenishmentService
import com.quickdrop.replenishment.application.StockLevel
import com.quickdrop.replenishment.domain.PurchaseOrderStatus
import com.quickdrop.replenishment.domain.ReorderPolicy
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Builds inventory-shaped events, exactly as inventory-service's outbox writes them. */
fun stockEvent(
    type: String, store: UUID, product: UUID, quantity: Int,
    refId: UUID = UUID.randomUUID(), eventId: UUID = UUID.randomUUID(), at: String = "2026-12-06T09:00:00.123456Z",
) = """{"eventId":"$eventId","eventType":"$type","occurredAt":"$at","aggregateId":"$store:$product","version":1,
       "payload":{"storeId":"$store","productId":"$product","quantity":$quantity,"refId":"$refId"}}"""

class StockEventHandlerTest {
    private val now = Instant.parse("2026-12-06T10:00:00Z")
    private val store = UUID.randomUUID()
    private val milk = UUID.randomUUID()
    private val repo = InMemoryRepository()
    private val stock = FakeStockLevels()
    private val service = ReplenishmentService(repo, repo, repo, stock, Clock.fixed(now, ZoneOffset.UTC))
    private val handler = StockEventHandler(service)

    init {
        service.setPolicy(store, milk, ReorderPolicy(leadTimeDays = 2, packSize = 12))
    }

    @Test
    fun `a packed order is counted as a sale once`() {
        val event = stockEvent("StockCommitted", store, milk, 2)
        assertEquals(Outcome.SALE_RECORDED, handler.handle(event))
        assertEquals(Outcome.DUPLICATE, handler.handle(event)) // Kafka redelivered it
        assertEquals(2, repo.history(store, milk, java.time.LocalDate.of(2026, 12, 6), java.time.LocalDate.of(2026, 12, 6)).single().quantity)
    }

    @Test
    fun `a sale triggers the replenishment check`() {
        stock.levels[store to milk] = StockLevel(onHand = 0, reserved = 0)
        handler.handle(stockEvent("StockCommitted", store, milk, 30))
        assertEquals(1, service.list(store, PurchaseOrderStatus.SUGGESTED).size)
    }

    @Test
    fun `a failing check does not lose the sale`() {
        val broken = ReplenishmentService(repo, repo, repo, object : com.quickdrop.replenishment.application.StockLevels {
            override fun level(storeId: UUID, productId: UUID): StockLevel = throw IllegalStateException("inventory down")
        }, Clock.fixed(now, ZoneOffset.UTC))
        assertEquals(Outcome.SALE_RECORDED, StockEventHandler(broken).handle(stockEvent("StockCommitted", store, milk, 1)))
    }

    @Test
    fun `a delivery for a purchase order receives it`() {
        stock.levels[store to milk] = StockLevel(onHand = 0, reserved = 0)
        handler.handle(stockEvent("StockCommitted", store, milk, 30))
        val po = service.list(store, null).single()
        service.approve(po.id, "buyer-1")

        assertEquals(Outcome.DELIVERY_RECEIVED, handler.handle(stockEvent("StockReceived", store, milk, po.quantity, refId = po.id)))
        assertEquals(PurchaseOrderStatus.RECEIVED, service.find(po.id).status)
    }

    @Test
    fun `other events and unrelated deliveries are ignored`() {
        assertEquals(Outcome.IGNORED, handler.handle(stockEvent("StockReserved", store, milk, 1)))
        assertEquals(Outcome.IGNORED, handler.handle(stockEvent("StockReceived", store, milk, 10))) // random refId
        assertEquals(Outcome.IGNORED, handler.handle(stockEvent("StockReceived", store, milk, 10, refId = UUID(0, 0))))
    }

    @Test
    fun `broken messages are poison`() {
        val bad = listOf(
            "not json",
            """{"eventType":"StockCommitted"}""",
            stockEvent("StockCommitted", store, milk, 0),
            stockEvent("StockCommitted", store, milk, 1, at = "yesterday"),
            stockEvent("StockCommitted", store, milk, 1).replace("\"storeId\":\"$store\"", "\"storeId\":\"nope\""),
        )
        for (value in bad) {
            assertFailsWith<PoisonMessageException>(value) { handler.handle(value) }
        }
    }

    @Test
    fun `unknown fields from a newer producer are fine`() {
        val newer = stockEvent("StockCommitted", store, milk, 1).replace("\"version\":1", "\"version\":1,\"traceId\":\"abc\"")
        assertEquals(Outcome.SALE_RECORDED, handler.handle(newer))
    }
}
