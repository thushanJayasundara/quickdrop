package com.quickdrop.order.application

import com.quickdrop.order.domain.MenuOffer
import com.quickdrop.order.domain.OrderStatus
import com.quickdrop.order.domain.RestaurantOrder
import com.quickdrop.order.domain.VenueSnapshot
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/** Same contract as Postgres: create fails on a taken id, update is version-checked. */
class InMemoryOrders : OrderRepository {
    val orders = linkedMapOf<UUID, RestaurantOrder>()
    val events = mutableListOf<OutboxEvent>()
    val history = mutableListOf<Triple<UUID, OrderStatus, String>>()

    override fun create(order: RestaurantOrder, events: List<OutboxEvent>, by: String) {
        if (order.id in orders) throw OrderExistsException(order.id)
        orders[order.id] = order; this.events += events; history += Triple(order.id, order.status, by)
    }
    override fun find(id: UUID) = orders[id]
    val processed = mutableSetOf<UUID>()

    override fun update(order: RestaurantOrder, events: List<OutboxEvent>, by: String, processedEventId: UUID?): RestaurantOrder {
        val stored = orders[order.id] ?: throw OrderNotFoundException(order.id)
        if (stored.version != order.version) throw ConcurrentChangeException(order.id)
        val saved = order.copy(version = order.version + 1)
        orders[order.id] = saved; this.events += events
        if (stored.status != saved.status) history += Triple(order.id, saved.status, by)
        processedEventId?.let { processed += it }
        return saved
    }
    override fun isProcessed(eventId: UUID) = eventId in processed
    override fun markProcessed(eventId: UUID) { processed += eventId }
    override fun byCustomer(customerId: String, limit: Int) = orders.values.filter { it.customerId == customerId }.sortedByDescending { it.createdAt }.take(limit)
    override fun byVenue(venueId: UUID, statuses: Set<OrderStatus>, limit: Int) =
        orders.values.filter { it.venue.id == venueId && it.status in statuses }.sortedBy { it.createdAt }.take(limit)
}

/** venue-service: a menu per restaurant, staff per token. */
class FakeVenues : VenueDirectory {
    val venues = mutableMapOf<UUID, VenueSnapshot>()
    val menus = mutableMapOf<UUID, List<MenuOffer>>()
    val staff = mutableMapOf<String, Set<UUID>>() // token -> restaurants
    var down = false

    override fun quote(credentials: String, venueId: UUID, itemIds: Collection<UUID>): VenueQuote {
        if (down) throw VenueUnavailableException()
        val v = venues[venueId] ?: throw UnknownVenueException(venueId)
        return VenueQuote(v, menus[venueId].orEmpty().filter { it.itemId in itemIds })
    }
    override fun myVenues(credentials: String): Set<UUID> {
        if (down) throw VenueUnavailableException()
        return staff[credentials].orEmpty()
    }
}

class MutableClock(var now: Instant) : Clock() {
    override fun instant() = now
    override fun getZone() = ZoneOffset.UTC
    override fun withZone(zone: java.time.ZoneId?) = this
}
