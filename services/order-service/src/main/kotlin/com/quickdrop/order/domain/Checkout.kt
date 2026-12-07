package com.quickdrop.order.domain

import java.util.UUID

/** The restaurant as venue-service describes it right now (a snapshot, copied into the order). */
data class VenueSnapshot(val id: UUID, val name: String, val location: GeoPoint, val open: Boolean, val prepMinutes: Int)

/** A dish as venue-service prices it right now. */
data class MenuOffer(val itemId: UUID, val name: String, val price: Cents, val available: Boolean)

/** What the customer asks for. */
data class Wanted(val itemId: UUID, val quantity: Int)

data class DeliveryAddress(val address: String, val location: GeoPoint) {
    init {
        require(address.isNotBlank() && address.length <= 200) { "address must be 1..200 characters" }
    }
}

/** Everything the customer will pay, before the order exists. */
data class PricedBasket(
    val venue: VenueSnapshot,
    val delivery: DeliveryAddress,
    val lines: List<OrderLine>,
    val distanceMeters: Int,
    val deliveryFee: Cents,
) {
    val subtotal: Cents get() = lines.fold(Cents.ZERO) { sum, l -> sum + l.lineTotal }
    val total: Cents get() = subtotal + deliveryFee
}

/**
 * Turns a basket into priced order lines, with the restaurant's CURRENT prices: never the prices
 * the browser saw or sent. Every rule that can refuse a checkout is here, so the price preview and
 * the real order can never disagree.
 */
object Checkout {
    const val MAX_LINES = 20
    const val MAX_QUANTITY = 20
    const val MAX_ITEMS = 50

    fun price(venue: VenueSnapshot, offers: List<MenuOffer>, wanted: List<Wanted>, delivery: DeliveryAddress): PricedBasket {
        if (wanted.isEmpty()) throw OrderException.InvalidOrder("the basket is empty")
        if (wanted.size > MAX_LINES) throw OrderException.InvalidOrder("at most $MAX_LINES different dishes per order")
        if (wanted.map { it.itemId }.toSet().size != wanted.size) throw OrderException.InvalidOrder("the same dish appears twice")
        wanted.forEach { if (it.quantity !in 1..MAX_QUANTITY) throw OrderException.InvalidOrder("quantity must be 1..$MAX_QUANTITY, was ${it.quantity}") }
        if (wanted.sumOf { it.quantity } > MAX_ITEMS) throw OrderException.InvalidOrder("at most $MAX_ITEMS items per order")

        if (!venue.open) throw OrderException.RestaurantClosed(venue.name)
        val byId = offers.associateBy { it.itemId }
        val unknown = wanted.map { it.itemId }.filter { it !in byId }
        if (unknown.isNotEmpty()) throw OrderException.NotOnMenu(unknown)
        val soldOut = wanted.mapNotNull { byId.getValue(it.itemId).takeIf { o -> !o.available }?.name }
        if (soldOut.isNotEmpty()) throw OrderException.SoldOut(soldOut)

        val distance = venue.location.metersTo(delivery.location)
        val fee = DeliveryPricing.fee(distance)
        val lines = wanted.map { w ->
            val offer = byId.getValue(w.itemId)
            OrderLine(offer.itemId, offer.name, offer.price, w.quantity)
        }
        return PricedBasket(venue, delivery, lines, distance, fee)
    }
}
