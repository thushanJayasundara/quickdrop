package com.quickdrop.order.domain

import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Where a restaurant order is.
 *
 *   PLACED ─accept─▶ ACCEPTED ─ready─▶ READY ─hand over─▶ PICKED_UP ─▶ DELIVERED
 *      └─────────────────┴───────────────┴──▶ CANCELLED (customer while PLACED; kitchen until pickup)
 */
enum class OrderStatus {
    PLACED, ACCEPTED, READY, PICKED_UP, DELIVERED, CANCELLED;

    fun canMoveTo(to: OrderStatus): Boolean = to in when (this) {
        PLACED -> setOf(ACCEPTED, CANCELLED)
        ACCEPTED -> setOf(READY, CANCELLED)
        READY -> setOf(PICKED_UP, CANCELLED)
        PICKED_UP -> setOf(DELIVERED)
        DELIVERED, CANCELLED -> emptySet()
    }

    val isOpen: Boolean get() = this != DELIVERED && this != CANCELLED
}

/** The courier side as courier-service reports it (Kafka, R3). */
enum class CourierStatus { ASSIGNED, AT_PICKUP }

data class CourierInfo(val courierId: String, val status: CourierStatus, val etaSeconds: Int?)

/** One dish in the order: name and price COPIED at checkout, so later menu changes never touch it. */
data class OrderLine(val menuItemId: UUID, val name: String, val unitPrice: Cents, val quantity: Int) {
    init {
        require(quantity >= 1) { "quantity must be at least 1" }
    }
    val lineTotal: Cents get() = unitPrice * quantity
}

/** Who cancelled: the reason is shown to the other side. */
enum class CancelledBy { CUSTOMER, RESTAURANT, PLATFORM }

/**
 * A restaurant order. Immutable: every change returns a new copy, and the repository saves it only
 * if nobody else saved the same version first (optimistic locking).
 */
data class RestaurantOrder(
    val id: UUID,
    val customerId: String,
    val venue: VenueSnapshot,
    val delivery: DeliveryAddress,
    val lines: List<OrderLine>,
    val distanceMeters: Int,
    val deliveryFee: Cents,
    val status: OrderStatus,
    val createdAt: Instant,
    val updatedAt: Instant,
    val acceptedAt: Instant? = null,
    val cancelReason: String? = null,
    val cancelledBy: CancelledBy? = null,
    val courier: CourierInfo? = null,
    val version: Int = 0,
) {
    val subtotal: Cents get() = lines.fold(Cents.ZERO) { sum, l -> sum + l.lineTotal }
    val total: Cents get() = subtotal + deliveryFee

    /** When the kitchen expects to be done: accepted + the restaurant's usual preparation time. */
    val readyBy: Instant? get() = acceptedAt?.plus(Duration.ofMinutes(venue.prepMinutes.toLong()))

    fun accept(now: Instant) = move(OrderStatus.ACCEPTED, "accept", now).copy(acceptedAt = now)

    fun markReady(now: Instant) = move(OrderStatus.READY, "mark ready", now)

    /** The bag changes hands at the door: only to the courier courier-service says is there. */
    fun handOver(now: Instant): RestaurantOrder {
        if (status != OrderStatus.READY) throw OrderException.InvalidTransition(status, "hand over")
        if (courier?.status != CourierStatus.AT_PICKUP) throw OrderException.CourierNotAtDoor()
        return move(OrderStatus.PICKED_UP, "hand over", now)
    }

    fun delivered(now: Instant) = move(OrderStatus.DELIVERED, "deliver", now)

    /** The customer changes their mind: only before the kitchen has started. */
    fun cancelByCustomer(reason: String, now: Instant): RestaurantOrder {
        if (status != OrderStatus.PLACED) throw OrderException.InvalidTransition(status, "cancel (the kitchen has started)")
        return cancel(reason, CancelledBy.CUSTOMER, now)
    }

    /** The kitchen rejects or cannot finish: possible until the bag has left. */
    fun cancelByRestaurant(reason: String, now: Instant) = cancel(reason, CancelledBy.RESTAURANT, now)

    fun cancelByPlatform(reason: String, now: Instant) = cancel(reason, CancelledBy.PLATFORM, now)

    /** courier-service found a courier (or a new one after a reassignment). Ignored once picked up. */
    fun courierAssigned(courierId: String, etaSeconds: Int?, now: Instant): RestaurantOrder =
        if (status != OrderStatus.ACCEPTED && status != OrderStatus.READY) this
        else copy(courier = CourierInfo(courierId, CourierStatus.ASSIGNED, etaSeconds), updatedAt = now)

    fun courierArrived(courierId: String, now: Instant): RestaurantOrder =
        if (status != OrderStatus.ACCEPTED && status != OrderStatus.READY) this
        else copy(courier = CourierInfo(courierId, CourierStatus.AT_PICKUP, null), updatedAt = now)

    /** courier-service gave up on this delivery (no courier, or reassigning): the kitchen waits for a new one. */
    fun courierLost(now: Instant): RestaurantOrder =
        if (courier == null || (status != OrderStatus.ACCEPTED && status != OrderStatus.READY)) this
        else copy(courier = null, updatedAt = now)

    private fun cancel(reason: String, by: CancelledBy, now: Instant): RestaurantOrder {
        if (reason.isBlank()) throw OrderException.MissingReason()
        return move(OrderStatus.CANCELLED, "cancel", now).copy(cancelReason = reason.trim().take(200), cancelledBy = by)
    }

    private fun move(to: OrderStatus, action: String, now: Instant): RestaurantOrder {
        if (!status.canMoveTo(to)) throw OrderException.InvalidTransition(status, action)
        return copy(status = to, updatedAt = now)
    }

    companion object {
        fun place(id: UUID, customerId: String, basket: PricedBasket, now: Instant) = RestaurantOrder(
            id = id, customerId = customerId, venue = basket.venue, delivery = basket.delivery, lines = basket.lines,
            distanceMeters = basket.distanceMeters, deliveryFee = basket.deliveryFee,
            status = OrderStatus.PLACED, createdAt = now, updatedAt = now,
        )
    }
}
