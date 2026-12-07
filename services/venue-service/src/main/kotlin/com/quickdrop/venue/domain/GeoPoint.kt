package com.quickdrop.venue.domain

/** Where a restaurant is: couriers ride to this point. WGS 84 degrees, like OpenStreetMap. */
data class GeoPoint(val lat: Double, val lng: Double) {
    init {
        if (lat !in -90.0..90.0 || lng !in -180.0..180.0 || lat.isNaN() || lng.isNaN()) {
            throw VenueException.InvalidLocation("not a place on Earth: $lat, $lng")
        }
    }
}
