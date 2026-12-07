package com.quickdrop.replenishment.domain

import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.sqrt

/**
 * How one product is replenished in one store.
 *
 * @param leadTimeDays     days between ordering and the delivery being on the shelf
 * @param reviewPeriodDays how often we may order (1 = every day); we must cover this gap too
 * @param serviceLevelZ    safety factor: 1.65 ≈ 95 % of days without running out, 2.33 ≈ 99 %
 * @param packSize         the supplier sells only full packs (e.g. a tray of 12 milk)
 * @param minOrderPacks    smallest order the supplier accepts, in packs
 */
data class ReorderPolicy(
    val leadTimeDays: Int,
    val reviewPeriodDays: Int = 1,
    val serviceLevelZ: Double = 1.65,
    val packSize: Int = 1,
    val minOrderPacks: Int = 1,
) {
    init {
        if (leadTimeDays < 0) throw ReplenishmentException.InvalidPolicy("lead time cannot be negative")
        if (reviewPeriodDays < 1) throw ReplenishmentException.InvalidPolicy("review period must be at least 1 day")
        if (serviceLevelZ < 0) throw ReplenishmentException.InvalidPolicy("service level factor cannot be negative")
        if (packSize < 1) throw ReplenishmentException.InvalidPolicy("pack size must be at least 1")
        if (minOrderPacks < 1) throw ReplenishmentException.InvalidPolicy("minimum order must be at least 1 pack")
    }

    /**
     * Extra stock against bad luck while we wait for a delivery:
     * z × σ(daily demand) × √(days at risk). Uncertainty grows with the square root of time,
     * not linearly, because good and bad days partly cancel out.
     */
    fun safetyStock(f: DemandForecast): Double =
        serviceLevelZ * f.dailyStdDev * sqrt((leadTimeDays + reviewPeriodDays).toDouble())

    /** Order when the stock position falls to this: demand until the delivery arrives + safety stock. */
    fun reorderPoint(f: DemandForecast): Double =
        f.dailyMean * leadTimeDays + safetyStock(f)

    /** After ordering we want this much: enough to also last until the next chance to order. */
    fun orderUpTo(f: DemandForecast): Double =
        f.dailyMean * (leadTimeDays + reviewPeriodDays) + safetyStock(f)
}

/**
 * What the store has for this product, as replenishment must count it.
 *
 * On order is the key part: stock in open purchase orders is already coming. Forgetting it is the
 * classic replenishment bug: every sale while a delivery is on its way would order the same
 * gap again.
 */
data class StockPosition(val onHand: Int, val reserved: Int, val onOrder: Int) {
    val available: Int get() = onHand - reserved
    val position: Int get() = onHand - reserved + onOrder
}

/** Why a quantity was suggested, so a buyer can trust (or question) the number. */
data class Suggestion(
    val quantity: Int,
    val position: Int,
    val reorderPoint: Double,
    val orderUpTo: Double,
    val forecast: DemandForecast,
)

object Replenisher {

    /**
     * The decision: null if the position is above the reorder point, otherwise how much to order,
     * rounded UP to full packs (rounding down would leave us short), at least the supplier minimum.
     */
    fun suggest(stock: StockPosition, policy: ReorderPolicy, forecast: DemandForecast): Suggestion? {
        if (forecast.dailyMean <= 0.0) return null // nothing sells: never order
        val rop = policy.reorderPoint(forecast)
        if (stock.position > rop) return null
        val upTo = policy.orderUpTo(forecast)
        val gap = max(upTo - stock.position, 1.0)
        val packs = max(ceil(gap / policy.packSize).toInt(), policy.minOrderPacks)
        return Suggestion(packs * policy.packSize, stock.position, rop, upTo, forecast)
    }
}
