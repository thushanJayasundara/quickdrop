package com.quickdrop.venue.domain

import java.util.UUID

/**
 * A restaurant. [open] is the switch the kitchen flips: closed restaurants still show their menu,
 * but order-service refuses new orders for them. [prepMinutes] is the usual time from accepting
 * an order to "ready", shown to customers and used to time the courier.
 */
data class Venue(
    val id: UUID,
    val name: String,
    val cuisine: String,
    val address: String,
    val location: GeoPoint,
    val open: Boolean,
    val prepMinutes: Int,
    val version: Int = 0,
) {
    init {
        if (name.isBlank() || name.length > 80) throw VenueException.InvalidVenue("name must be 1..80 characters")
        if (cuisine.isBlank() || cuisine.length > 40) throw VenueException.InvalidVenue("cuisine must be 1..40 characters")
        if (address.isBlank() || address.length > 200) throw VenueException.InvalidVenue("address must be 1..200 characters")
        if (prepMinutes !in 1..120) throw VenueException.InvalidVenue("prepMinutes must be 1..120, was $prepMinutes")
    }
}
