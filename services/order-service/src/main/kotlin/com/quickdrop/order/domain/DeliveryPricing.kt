package com.quickdrop.order.domain

/**
 * The delivery fee, by distance from the restaurant to the customer:
 *
 *   up to 1.5 km            1.90 €
 *   every started 500 m more  + 0.50 €
 *   more than 8 km           we do not deliver
 *
 * Whole cents only, and the same answer on every machine (no floating point in the money).
 */
object DeliveryPricing {
    const val MAX_DISTANCE_METERS = 8_000
    const val INCLUDED_METERS = 1_500
    const val STEP_METERS = 500
    val BASE_FEE = Cents(190)
    val STEP_FEE = Cents(50)

    fun fee(distanceMeters: Int): Cents {
        require(distanceMeters >= 0) { "distance cannot be negative" }
        if (distanceMeters > MAX_DISTANCE_METERS) throw OrderException.OutOfRange(distanceMeters)
        val extra = (distanceMeters - INCLUDED_METERS).coerceAtLeast(0)
        val steps = (extra + STEP_METERS - 1) / STEP_METERS // started steps: 1 m over = one step
        return BASE_FEE + STEP_FEE * steps
    }
}
