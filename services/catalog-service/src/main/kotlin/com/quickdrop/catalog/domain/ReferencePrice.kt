package com.quickdrop.catalog.domain

import java.time.Duration
import java.time.Instant

/** One step in a price history: [price] was the selling price from [from] until the next point. */
data class PricePoint(val price: Cents, val from: Instant)

/**
 * The "was" price for a sale label. The EU Price Indication Directive (as changed by the Omnibus
 * Directive 2019/2161) says that when a shop announces a price reduction, the earlier price it
 * shows must be the LOWEST price it charged in the 30 days before the reduction. This stops the
 * trick of raising a price for a week just to "cut" it again.
 *
 * Countries may treat fast-perishing food differently, so the app only shows this for campaigns;
 * markdowns are labelled "near expiry" instead.
 */
object ReferencePrice {
    val WINDOW: Duration = Duration.ofDays(30)

    /**
     * Lowest price in force at any moment in [reductionAt − window, reductionAt), or null when the
     * product had no price yet. Includes the price that was already in force when the window began.
     */
    fun lowestBefore(history: List<PricePoint>, reductionAt: Instant, window: Duration = WINDOW): Cents? {
        val windowStart = reductionAt.minus(window)
        val before = history.filter { it.from.isBefore(reductionAt) }.sortedBy { it.from }
        val inForceAtStart = before.lastOrNull { !it.from.isAfter(windowStart) }
        val startedInWindow = before.filter { it.from.isAfter(windowStart) }
        return (listOfNotNull(inForceAtStart) + startedInWindow).minOfOrNull { it.price }
    }
}
