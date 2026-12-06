package com.quickdrop.replenishment.domain

import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ForecasterTest {
    private val today = LocalDate.of(2026, 12, 6)

    @Test
    fun `days without sales count as zero`() {
        val history = listOf(
            DailySales(today, 4),
            DailySales(today.minusDays(2), 2),
            DailySales(today.minusDays(30), 99), // outside the window
        )
        assertEquals(listOf(0, 2, 0, 4), Forecaster.series(history, today, 4))
    }

    @Test
    fun `sales of the same day are added up`() {
        val history = listOf(DailySales(today, 1), DailySales(today, 2))
        assertEquals(listOf(3), Forecaster.series(history, today, 1))
    }

    @Test
    fun `moving average and spread`() {
        val f = Forecaster.movingAverage(listOf(2, 4, 4, 4, 5, 5, 7, 9))
        assertEquals(5.0, f.dailyMean, 1e-9)
        assertEquals(2.138, f.dailyStdDev, 1e-3) // sample standard deviation
    }

    @Test
    fun `exponential smoothing reacts to a recent jump faster than the moving average`() {
        val series = listOf(2, 2, 2, 2, 2, 2, 10, 10)
        val ma = Forecaster.movingAverage(series).dailyMean
        val es = Forecaster.exponentialSmoothing(series, alpha = 0.5).dailyMean
        assertEquals(4.0, ma, 1e-9)
        assertEquals(8.0, es, 1e-9) // 2 → 6 → 8
    }

    @Test
    fun `no history means no demand`() {
        assertEquals(DemandForecast.NONE, Forecaster.movingAverage(emptyList()))
        assertEquals(DemandForecast.NONE, Forecaster.exponentialSmoothing(emptyList(), 0.3))
    }

    @Test
    fun `alpha must be between 0 and 1`() {
        assertFailsWith<IllegalArgumentException> { Forecaster.exponentialSmoothing(listOf(1), 1.5) }
    }
}
