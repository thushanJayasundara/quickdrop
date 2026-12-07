package com.quickdrop.venue.domain

import java.util.UUID

/**
 * One dish. [available] = false when the kitchen runs out ("86'd"): it stays on the menu, greyed
 * out, and cannot be ordered. Prices are the restaurant's; order-service copies the price into
 * the order when it is placed, so a later change never touches an order already placed.
 */
data class MenuItem(
    val id: UUID,
    val venueId: UUID,
    val name: String,
    val description: String,
    val category: String,
    val price: Cents,
    val available: Boolean,
    val version: Int = 0,
) {
    init {
        if (name.isBlank() || name.length > 80) throw VenueException.InvalidMenuItem("name must be 1..80 characters")
        if (description.length > 300) throw VenueException.InvalidMenuItem("description must be at most 300 characters")
        if (category.isBlank() || category.length > 40) throw VenueException.InvalidMenuItem("category must be 1..40 characters")
        if (price.value !in 1..MAX_PRICE_CENTS) throw VenueException.InvalidPrice("a dish costs 0.01..1000.00 €, was $price")
    }

    companion object {
        const val MAX_PRICE_CENTS = 100_000L // 1000 €: anything above is a typo, not a dish
    }
}
