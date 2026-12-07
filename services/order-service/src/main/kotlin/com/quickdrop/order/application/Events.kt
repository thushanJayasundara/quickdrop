package com.quickdrop.order.application

import com.quickdrop.order.domain.RestaurantOrder
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.add
import java.time.Instant
import java.util.UUID

/** One row of the outbox table; the relay (R3) publishes it to restaurant.orders. */
data class OutboxEvent(
    val id: UUID,
    val aggregateType: String,
    val aggregateId: String, // Kafka key: all events of one order stay in order
    val eventType: String,
    val payload: String,     // JSON
    val createdAt: Instant,
)

/**
 * The events on `restaurant.orders`. Each carries what its consumers need, so they never have to
 * call back: OrderAccepted has the pickup point (courier-service dispatches from it), every event
 * has the customer and the restaurant (notification-service decides who may see it).
 */
object OrderEvents {
    const val AGGREGATE = "RestaurantOrder"
    const val PLACED = "OrderPlaced"
    const val ACCEPTED = "OrderAccepted"
    const val READY = "OrderReady"
    const val PICKED_UP = "OrderPickedUp"
    const val DELIVERED = "OrderDelivered"
    const val CANCELLED = "OrderCancelled"

    fun placed(o: RestaurantOrder) = event(PLACED, o) {
        putJsonArray("lines") {
            o.lines.forEach { l ->
                add(buildJsonObject {
                    put("menuItemId", l.menuItemId.toString()); put("name", l.name)
                    put("unitPriceCents", l.unitPrice.value); put("quantity", l.quantity)
                })
            }
        }
        put("subtotalCents", o.subtotal.value)
        put("deliveryFeeCents", o.deliveryFee.value)
        put("totalCents", o.total.value)
    }

    fun accepted(o: RestaurantOrder) = event(ACCEPTED, o) {
        putJsonObject("pickup") {
            put("id", o.venue.id.toString()); put("name", o.venue.name)
            put("lat", o.venue.location.lat); put("lng", o.venue.location.lng)
        }
        putJsonObject("dropoff") {
            put("lat", o.delivery.location.lat); put("lng", o.delivery.location.lng)
        }
        put("readyBy", o.readyBy.toString())
    }

    fun ready(o: RestaurantOrder) = event(READY, o) {}
    fun pickedUp(o: RestaurantOrder) = event(PICKED_UP, o) { put("courierId", o.courier?.courierId) }
    fun delivered(o: RestaurantOrder) = event(DELIVERED, o) { put("courierId", o.courier?.courierId) }
    fun cancelled(o: RestaurantOrder) = event(CANCELLED, o) {
        put("reason", o.cancelReason); put("cancelledBy", o.cancelledBy?.name)
    }

    private fun event(type: String, o: RestaurantOrder, extra: JsonObjectBuilder.() -> Unit): OutboxEvent {
        val payload = buildJsonObject {
            put("orderId", o.id.toString())
            put("orderType", "RESTAURANT")
            put("customerId", o.customerId)
            put("venueId", o.venue.id.toString())
            put("status", o.status.name)
            extra()
        }
        return OutboxEvent(UUID.randomUUID(), AGGREGATE, o.id.toString(), type, payload.toString(), o.updatedAt)
    }
}
