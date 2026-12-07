package com.quickdrop.replenishment.domain

import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PurchaseOrderTest {
    private val now = Instant.parse("2026-12-06T12:00:00Z")
    private val suggestion = Suggestion(24, 14, 20.0, 30.0, DemandForecast(10.0, 0.0))

    private fun suggested() = PurchaseOrder.suggest(UUID.randomUUID(), UUID.randomUUID(), suggestion, now)

    @Test
    fun `a suggestion explains itself and counts as on order`() {
        val po = suggested()
        assertEquals(PurchaseOrderStatus.SUGGESTED, po.status)
        assertEquals(24, po.openQuantity)
        assertContains(po.reason, "reorder point 20.0")
    }

    @Test
    fun `buyer approves with a changed quantity, then the delivery arrives short`() {
        val ordered = suggested().approve("buyer-1", now, quantity = 36)
        assertEquals(PurchaseOrderStatus.ORDERED, ordered.status)
        assertEquals(36, ordered.quantity)
        assertEquals("buyer-1", ordered.decidedBy)
        assertEquals(1, ordered.version)

        val received = ordered.receive(30, now)
        assertEquals(PurchaseOrderStatus.RECEIVED, received.status)
        assertEquals(30, received.receivedQuantity)
        assertEquals(0, received.openQuantity) // on the shelf now, no longer "on order"
        assertEquals(2, received.version)
    }

    @Test
    fun `every change returns a new copy, the old one stays as it was`() {
        val po = suggested()
        po.cancel("buyer-1", now)
        assertEquals(PurchaseOrderStatus.SUGGESTED, po.status)
    }

    @Test
    fun `illegal moves are refused`() {
        assertFailsWith<ReplenishmentException.InvalidTransition> { suggested().receive(10, now) } // not ordered yet
        val received = suggested().approve("b", now).receive(24, now)
        assertFailsWith<ReplenishmentException.InvalidTransition> { received.cancel("b", now) }
        assertFailsWith<ReplenishmentException.InvalidQuantity> { suggested().approve("b", now, quantity = 0) }
    }

    @Test
    fun `status rules`() {
        assertTrue(PurchaseOrderStatus.SUGGESTED.isOpen)
        assertTrue(PurchaseOrderStatus.ORDERED.isOpen)
        assertFalse(PurchaseOrderStatus.RECEIVED.isOpen)
        assertFalse(PurchaseOrderStatus.CANCELLED.canMoveTo(PurchaseOrderStatus.ORDERED))
    }
}
