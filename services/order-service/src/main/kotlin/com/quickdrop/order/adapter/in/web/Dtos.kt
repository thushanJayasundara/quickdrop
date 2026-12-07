package com.quickdrop.order.adapter.`in`.web

import com.quickdrop.order.domain.OrderLine
import com.quickdrop.order.domain.PricedBasket
import com.quickdrop.order.domain.RestaurantOrder
import kotlinx.serialization.Serializable

/* JSON shapes of the REST API, kept apart from the domain. */

@Serializable data class WantedDto(val menuItemId: String, val quantity: Int)
@Serializable data class AddressDto(val address: String, val lat: Double, val lng: Double)
@Serializable data class BasketRequest(val venueId: String, val items: List<WantedDto>, val delivery: AddressDto)
@Serializable data class PlaceOrderRequest(val orderId: String? = null, val venueId: String, val items: List<WantedDto>, val delivery: AddressDto)
@Serializable data class ReasonRequest(val reason: String)

@Serializable
data class LineDto(val menuItemId: String, val name: String, val unitPriceCents: Long, val quantity: Int, val lineTotalCents: Long) {
    companion object {
        fun of(l: OrderLine) = LineDto(l.menuItemId.toString(), l.name, l.unitPrice.value, l.quantity, l.lineTotal.value)
    }
}

@Serializable
data class QuoteDto(
    val venueId: String, val venueName: String, val lines: List<LineDto>, val distanceMeters: Int,
    val subtotalCents: Long, val deliveryFeeCents: Long, val totalCents: Long,
) {
    companion object {
        fun of(b: PricedBasket) = QuoteDto(
            b.venue.id.toString(), b.venue.name, b.lines.map(LineDto::of), b.distanceMeters,
            b.subtotal.value, b.deliveryFee.value, b.total.value,
        )
    }
}

@Serializable data class VenueRefDto(val id: String, val name: String, val lat: Double, val lng: Double)
@Serializable data class CourierDto(val courierId: String, val status: String, val etaSeconds: Int? = null)

@Serializable
data class OrderDto(
    val id: String,
    val status: String,
    val customerId: String,
    val venue: VenueRefDto,
    val delivery: AddressDto,
    val lines: List<LineDto>,
    val distanceMeters: Int,
    val subtotalCents: Long,
    val deliveryFeeCents: Long,
    val totalCents: Long,
    val createdAt: String,
    val updatedAt: String,
    val acceptedAt: String? = null,
    val readyBy: String? = null,
    val cancelReason: String? = null,
    val cancelledBy: String? = null,
    val courier: CourierDto? = null,
    val version: Int,
) {
    companion object {
        fun of(o: RestaurantOrder) = OrderDto(
            id = o.id.toString(), status = o.status.name, customerId = o.customerId,
            venue = VenueRefDto(o.venue.id.toString(), o.venue.name, o.venue.location.lat, o.venue.location.lng),
            delivery = AddressDto(o.delivery.address, o.delivery.location.lat, o.delivery.location.lng),
            lines = o.lines.map(LineDto::of), distanceMeters = o.distanceMeters,
            subtotalCents = o.subtotal.value, deliveryFeeCents = o.deliveryFee.value, totalCents = o.total.value,
            createdAt = o.createdAt.toString(), updatedAt = o.updatedAt.toString(),
            acceptedAt = o.acceptedAt?.toString(), readyBy = o.readyBy?.toString(),
            cancelReason = o.cancelReason, cancelledBy = o.cancelledBy?.name,
            courier = o.courier?.let { CourierDto(it.courierId, it.status.name, it.etaSeconds) },
            version = o.version,
        )
    }
}

@Serializable data class Problem(val title: String, val status: Int, val detail: String)
