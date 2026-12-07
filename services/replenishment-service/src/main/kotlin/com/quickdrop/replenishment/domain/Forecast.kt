package com.quickdrop.replenishment.domain

import java.time.LocalDate
import kotlin.math.sqrt

/** Units sold of one product in one store on one day. */
data class DailySales(val date: LocalDate, val quantity: Int)

/**
 * Expected demand per day, and how much it jumps around (standard deviation).
 * Both feed the reorder point: the mean says how much we need, the spread how much extra to keep.
 */
data class DemandForecast(val dailyMean: Double, val dailyStdDev: Double) {
    companion object {
        val NONE = DemandForecast(0.0, 0.0)
    }
}

/**
 * Turns sales history into a forecast. Pure functions: same input, same output, easy to test.
 *
 * Days without sales are counted as 0. If they were left out, a product sold once a week
 * would look like it sells every day, and we would order far too much.
 */
object Forecaster {

    /** The last [days] days up to and including [today], missing days filled with 0, oldest first. */
    fun series(history: List<DailySales>, today: LocalDate, days: Int): List<Int> {
        require(days > 0) { "days must be positive" }
        val byDate = history.groupBy { it.date }.mapValues { (_, v) -> v.sumOf { it.quantity } }
        return (days - 1 downTo 0).map { back -> byDate[today.minusDays(back.toLong())] ?: 0 }
    }

    /** Simple moving average: every day in the window counts the same. Stable, slow to react. */
    fun movingAverage(series: List<Int>): DemandForecast {
        if (series.isEmpty()) return DemandForecast.NONE
        val mean = series.average()
        return DemandForecast(mean, stdDev(series, mean))
    }

    /**
     * Simple exponential smoothing: level = alpha * today + (1 - alpha) * level so far.
     * Recent days count more, so a product that suddenly sells better is noticed sooner.
     * alpha near 1 = react fast (and to noise); near 0 = smooth (and slow).
     */
    fun exponentialSmoothing(series: List<Int>, alpha: Double): DemandForecast {
        require(alpha in 0.0..1.0) { "alpha must be between 0 and 1" }
        if (series.isEmpty()) return DemandForecast.NONE
        var level = series.first().toDouble()
        for (x in series.drop(1)) {
            level = alpha * x + (1 - alpha) * level
        }
        return DemandForecast(level, stdDev(series, series.average()))
    }

    private fun stdDev(series: List<Int>, mean: Double): Double {
        if (series.size < 2) return 0.0
        val variance = series.sumOf { (it - mean) * (it - mean) } / (series.size - 1)
        return sqrt(variance)
    }
}
