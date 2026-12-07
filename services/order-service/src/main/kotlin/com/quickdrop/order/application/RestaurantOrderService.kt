package com.quickdrop.order.application

import com.quickdrop.order.domain.Checkout
import com.quickdrop.order.domain.DeliveryAddress
import com.quickdrop.order.domain.OrderStatus
import com.quickdrop.order.domain.PricedBasket
import com.quickdrop.order.domain.RestaurantOrder
import com.quickdrop.order.domain.Wanted
import java.time.Clock
import java.util.UUID

/** A checkout request: a restaurant, dishes and where to bring them. */
data class Basket(val venueId: UUID, val items: List<Wanted>, val delivery: DeliveryAddress)

/**
 * The restaurant order use cases. Who may do what is decided HERE (golden rule 6), unit tested:
 *
 *  - CUSTOMER: price a basket, place an order, see and cancel their OWN orders
 *  - VENUE: see and move the orders of the restaurants they work at (venue-service knows which)
 *  - ADMIN: everything
 *
 * Someone else's order is "not found", never "forbidden": order ids cannot be probed.
 */
class RestaurantOrderService(
    private val orders: OrderRepository,
    private val venues: VenueDirectory,
    private val clock: Clock,
    private val newId: () -> UUID = UUID::randomUUID,
) {
    /** The price preview for the cart: the same rules as placing, nothing saved. */
    fun quote(actor: Actor, basket: Basket): PricedBasket {
        requireCustomer(actor)
        return price(actor, basket)
    }

    /**
     * Places an order. The browser chooses [orderId] (or we do): if the answer to the first try
     * was lost and the customer taps again, the same id comes back and no second order is made.
     */
    fun place(actor: Actor, orderId: UUID?, basket: Basket): RestaurantOrder {
        requireCustomer(actor)
        val id = orderId ?: newId()
        orders.find(id)?.let { existing -> return sameCustomer(actor, existing) }

        val order = RestaurantOrder.place(id, actor.userId, price(actor, basket), clock.instant())
        try {
            orders.create(order, listOf(OrderEvents.placed(order)), actor.userId)
        } catch (e: OrderExistsException) {
            // two taps raced each other: the other one won, answer with what it saved
            return sameCustomer(actor, orders.find(id) ?: throw e)
        }
        return order
    }

    fun order(actor: Actor, id: UUID): RestaurantOrder {
        val order = orders.find(id) ?: throw OrderNotFoundException(id)
        val visible = actor.isAdmin || order.customerId == actor.userId ||
            (actor.isVenueStaff && order.venue.id in venues.myVenues(actor.credentials))
        if (!visible) throw OrderNotFoundException(id)
        return order
    }

    fun myOrders(actor: Actor, limit: Int = 20): List<RestaurantOrder> = orders.byCustomer(actor.userId, limit.coerceIn(1, 100))

    /** The kitchen screen: open orders of one restaurant, oldest first. */
    fun kitchen(actor: Actor, venueId: UUID, statuses: Set<OrderStatus> = KITCHEN_STATUSES): List<RestaurantOrder> {
        requireStaffOf(actor, venueId)
        return orders.byVenue(venueId, statuses.ifEmpty { KITCHEN_STATUSES }, 100)
    }

    // ------------------------------------------------------------------ the kitchen

    fun accept(actor: Actor, id: UUID) = kitchenChange(actor, id) { it.accept(clock.instant()) to OrderEvents::accepted }
    fun markReady(actor: Actor, id: UUID) = kitchenChange(actor, id) { it.markReady(clock.instant()) to OrderEvents::ready }
    fun reject(actor: Actor, id: UUID, reason: String) =
        kitchenChange(actor, id) { it.cancelByRestaurant(reason, clock.instant()) to OrderEvents::cancelled }
    fun handOver(actor: Actor, id: UUID) = kitchenChange(actor, id) { it.handOver(clock.instant()) to OrderEvents::pickedUp }

    // ------------------------------------------------------------------ the customer

    fun cancel(actor: Actor, id: UUID, reason: String): RestaurantOrder {
        val order = orders.find(id) ?: throw OrderNotFoundException(id)
        val now = clock.instant()
        val changed = when {
            order.customerId == actor.userId -> order.cancelByCustomer(reason, now)
            actor.isAdmin -> order.cancelByPlatform(reason, now)
            else -> throw OrderNotFoundException(id)
        }
        return orders.update(changed, listOf(OrderEvents.cancelled(changed)), actor.userId)
    }

    // ------------------------------------------------------------------ courier-service (Kafka)

    /**
     * A courier event for one of our orders. Idempotent twice over: the event id is remembered in
     * the same transaction as the change, and every domain step ignores news that changes nothing
     * (a second "assigned", a courier for a cancelled order).
     */
    fun onCourierUpdate(u: CourierUpdate): CourierOutcome {
        if (orders.isProcessed(u.eventId)) return CourierOutcome.DUPLICATE
        val order = orders.find(u.orderId) ?: run {
            orders.markProcessed(u.eventId) // not ours (or long gone): nothing to do, ever
            return CourierOutcome.UNKNOWN_ORDER
        }
        val now = clock.instant()
        val changed = when (u.type) {
            CourierUpdate.Type.ASSIGNED -> order.courierAssigned(requireNotNull(u.courierId) { "CourierAssigned without courierId" }, u.etaSeconds, now)
            CourierUpdate.Type.ARRIVED -> order.courierArrived(requireNotNull(u.courierId) { "CourierArrived without courierId" }, now)
            // the courier can only finish what the kitchen handed over; anything else is stale news
            CourierUpdate.Type.DELIVERED -> if (order.status == OrderStatus.PICKED_UP) order.delivered(now) else order
            CourierUpdate.Type.DISPATCH_CANCELLED -> order.courierLost(now)
        }
        if (changed == order) {
            orders.markProcessed(u.eventId)
            return CourierOutcome.NO_CHANGE
        }
        val events = if (changed.status == OrderStatus.DELIVERED) listOf(OrderEvents.delivered(changed)) else emptyList()
        orders.update(changed, events, COURIER_SERVICE, processedEventId = u.eventId)
        return CourierOutcome.APPLIED
    }

    // ------------------------------------------------------------------ helpers

    private fun price(actor: Actor, b: Basket): PricedBasket {
        val quote = venues.quote(actor.credentials, b.venueId, b.items.map { it.itemId })
        return Checkout.price(quote.venue, quote.offers, b.items, b.delivery)
    }

    private fun kitchenChange(
        actor: Actor, id: UUID,
        change: (RestaurantOrder) -> Pair<RestaurantOrder, (RestaurantOrder) -> OutboxEvent>,
    ): RestaurantOrder {
        val order = orders.find(id) ?: throw OrderNotFoundException(id)
        if (!actor.isAdmin && !(actor.isVenueStaff && order.venue.id in venues.myVenues(actor.credentials))) {
            throw OrderNotFoundException(id) // not your restaurant's order: as if it did not exist
        }
        val (changed, event) = change(order)
        return orders.update(changed, listOf(event(changed)), actor.userId)
    }

    private fun sameCustomer(actor: Actor, existing: RestaurantOrder): RestaurantOrder {
        if (existing.customerId != actor.userId) throw OrderExistsException(existing.id) // someone reused another customer's id
        return existing
    }

    private fun requireCustomer(actor: Actor) {
        if (!actor.isCustomer) throw NotAllowedException("only customers order food")
    }

    private fun requireStaffOf(actor: Actor, venueId: UUID) {
        if (actor.isAdmin) return
        if (!actor.isVenueStaff || venueId !in venues.myVenues(actor.credentials)) throw NotAllowedException("you do not work at restaurant $venueId")
    }

    companion object {
        const val COURIER_SERVICE = "courier-service" // "who" in the status history
        val KITCHEN_STATUSES = setOf(OrderStatus.PLACED, OrderStatus.ACCEPTED, OrderStatus.READY)
    }
}
