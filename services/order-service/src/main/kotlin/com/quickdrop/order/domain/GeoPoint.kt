package com.quickdrop.order.domain

import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** A place on the map, WGS 84 degrees like OpenStreetMap. */
data class GeoPoint(val lat: Double, val lng: Double) {
    init {
        require(lat in -90.0..90.0 && lng in -180.0..180.0) { "not a place on Earth: $lat, $lng" }
    }

    /**
     * Distance in whole metres "as the crow flies" (haversine). Riders follow streets, so real
     * routes are longer; the fee rule below is tuned for straight-line distance, like most apps.
     */
    fun metersTo(other: GeoPoint): Int {
        val dLat = Math.toRadians(other.lat - lat)
        val dLng = Math.toRadians(other.lng - lng)
        val a = sin(dLat / 2).let { it * it } +
            cos(Math.toRadians(lat)) * cos(Math.toRadians(other.lat)) * sin(dLng / 2).let { it * it }
        return (2 * EARTH_RADIUS_M * asin(sqrt(a))).roundToInt()
    }

    private companion object {
        const val EARTH_RADIUS_M = 6_371_000.0
    }
}
