package com.quickdrop.order.application

import com.quickdrop.order.domain.MenuOffer
import com.quickdrop.order.domain.OrderStatus
import com.quickdrop.order.domain.RestaurantOrder
import com.quickdrop.order.domain.VenueSnapshot
import java.util.UUID

/** venue-service's answer at checkout. */
data class VenueQuote(val venue: VenueSnapshot, val offers: List<MenuOffer>)

/** venue-service as order-service sees it (gRPC in production, a fake in tests). */
interface VenueDirectory {
    /** UnknownVenueException if there is no such restaurant; VenueUnavailableException if venue-service does not answer. */
    fun quote(credentials: String, venueId: UUID, itemIds: Collection<UUID>): VenueQuote
    /** The restaurants the token's owner works at. */
    fun myVenues(credentials: String): Set<UUID>
}

/**
 * Orders, their status history and their outbox events, saved together in ONE transaction
 * (transactional outbox): an order change and the event about it are never separated.
 */
interface OrderRepository {
    /** OrderExistsException if the id is taken. */
    fun create(order: RestaurantOrder, events: List<OutboxEvent>, by: String)
    fun find(id: UUID): RestaurantOrder?
    /**
     * Saves if the stored version is still order.version (ConcurrentChangeException otherwise);
     * returns it with the new version. [processedEventId]: the Kafka event that caused the change,
     * remembered in the SAME transaction, so a redelivery can never apply it twice.
     */
    fun update(order: RestaurantOrder, events: List<OutboxEvent>, by: String, processedEventId: UUID? = null): RestaurantOrder
    fun byCustomer(customerId: String, limit: Int): List<RestaurantOrder>
    /** Oldest first: the kitchen works in order. */
    fun byVenue(venueId: UUID, statuses: Set<OrderStatus>, limit: Int): List<RestaurantOrder>

    /** Kafka events already handled (idempotent consumer). */
    fun isProcessed(eventId: UUID): Boolean
    fun markProcessed(eventId: UUID)
}

class OrderExistsException(id: UUID) : RuntimeException("order $id already exists")
class OrderNotFoundException(id: UUID) : RuntimeException("order $id not found")
class ConcurrentChangeException(id: UUID) : RuntimeException("order $id was changed by another request, reload and try again")
class UnknownVenueException(id: UUID) : RuntimeException("restaurant $id does not exist")
/** venue-service did not answer: safe to try again in a moment (503 + Retry-After). */
class VenueUnavailableException(cause: Throwable? = null) : RuntimeException("the restaurant directory is not available, try again", cause)
/** Logged in, but this is not your restaurant / not allowed for your role. */
class NotAllowedException(message: String) : RuntimeException(message)
