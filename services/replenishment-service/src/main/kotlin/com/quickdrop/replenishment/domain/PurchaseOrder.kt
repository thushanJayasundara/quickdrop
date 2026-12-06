package com.quickdrop.replenishment.domain

import java.time.Instant
import java.util.Locale
import java.util.UUID

/**
 * Life of a purchase order to a supplier.
 *
 *     SUGGESTED ──approve──▶ ORDERED ──receive──▶ RECEIVED
 *         │                     │
 *         └──────cancel─────────┴──▶ CANCELLED
 *
 * The system only SUGGESTS: a buyer approves, so a bad forecast cannot spend money on its own.
 * SUGGESTED and ORDERED count as "on order" in the stock position, so we never suggest twice.
 */
enum class PurchaseOrderStatus {
    SUGGESTED, ORDERED, RECEIVED, CANCELLED;

    val isOpen: Boolean get() = this == SUGGESTED || this == ORDERED

    fun canMoveTo(to: PurchaseOrderStatus): Boolean = when (this) {
        SUGGESTED -> to == ORDERED || to == CANCELLED
        ORDERED -> to == RECEIVED || to == CANCELLED
        RECEIVED, CANCELLED -> false
    }
}

/**
 * Immutable: every change returns a new copy with version + 1, so the old value can never be
 * changed by accident and the repository can do optimistic locking on [version].
 */
data class PurchaseOrder(
    val id: UUID,
    val storeId: UUID,
    val productId: UUID,
    val quantity: Int,
    val status: PurchaseOrderStatus,
    val reason: String,          // e.g. "position 3 ≤ reorder point 7.4"
    val decidedBy: String?,      // buyer who approved or cancelled (JWT sub)
    val receivedQuantity: Int?,  // may differ from quantity: the supplier delivered less
    val version: Int,
    val createdAt: Instant,
    val updatedAt: Instant,
) {
    companion object {
        fun suggest(storeId: UUID, productId: UUID, s: Suggestion, now: Instant, id: UUID = UUID.randomUUID()): PurchaseOrder {
            if (s.quantity <= 0) throw ReplenishmentException.InvalidQuantity("quantity must be positive")
            // Locale.ROOT: "20.0" on every machine, not "20,0" on a Finnish one
            val reason = "position %d ≤ reorder point %.1f, order up to %.1f (demand %.2f/day)"
                .format(Locale.ROOT, s.position, s.reorderPoint, s.orderUpTo, s.forecast.dailyMean)
            return PurchaseOrder(id, storeId, productId, s.quantity, PurchaseOrderStatus.SUGGESTED, reason,
                null, null, 0, now, now)
        }
    }

    /** Still coming to the shelf, so it counts in the stock position. */
    val openQuantity: Int get() = if (status.isOpen) quantity else 0

    fun approve(buyer: String, now: Instant, quantity: Int = this.quantity): PurchaseOrder {
        if (quantity <= 0) throw ReplenishmentException.InvalidQuantity("quantity must be positive")
        return moveTo(PurchaseOrderStatus.ORDERED, now).copy(quantity = quantity, decidedBy = buyer)
    }

    fun cancel(buyer: String, now: Instant): PurchaseOrder =
        moveTo(PurchaseOrderStatus.CANCELLED, now).copy(decidedBy = buyer)

    fun receive(received: Int, now: Instant): PurchaseOrder {
        if (received <= 0) throw ReplenishmentException.InvalidQuantity("received quantity must be positive")
        return moveTo(PurchaseOrderStatus.RECEIVED, now).copy(receivedQuantity = received)
    }

    private fun moveTo(to: PurchaseOrderStatus, now: Instant): PurchaseOrder {
        if (!status.canMoveTo(to)) throw ReplenishmentException.InvalidTransition(status, to)
        return copy(status = to, version = version + 1, updatedAt = now)
    }
}
