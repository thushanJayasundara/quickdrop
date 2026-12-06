package com.quickdrop.replenishment.domain

import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class ReplenisherTest {
    // Milk: 10 sold per day, steady (no spread), delivered 2 days after ordering, trays of 12.
    private val steady = DemandForecast(dailyMean = 10.0, dailyStdDev = 0.0)
    private val milk = ReorderPolicy(leadTimeDays = 2, reviewPeriodDays = 1, packSize = 12)

    @Test
    fun `reorder point and order-up-to level`() {
        assertEquals(20.0, milk.reorderPoint(steady), 1e-9) // 2 days × 10
        assertEquals(30.0, milk.orderUpTo(steady), 1e-9)    // 3 days × 10
    }

    @Test
    fun `safety stock grows with the square root of time`() {
        val noisy = DemandForecast(10.0, 4.0)
        val p = ReorderPolicy(leadTimeDays = 3, reviewPeriodDays = 1, serviceLevelZ = 2.0)
        assertEquals(16.0, p.safetyStock(noisy), 1e-9) // 2 × 4 × √4
        assertEquals(46.0, p.reorderPoint(noisy), 1e-9) // 3 × 10 + 16
    }

    @Test
    fun `no order while the position is above the reorder point`() {
        assertNull(Replenisher.suggest(StockPosition(onHand = 25, reserved = 0, onOrder = 0), milk, steady))
    }

    @Test
    fun `order up to the target, rounded up to full trays`() {
        // position 14 ≤ 20 → need 30 − 14 = 16 → 2 trays of 12 = 24
        val s = assertNotNull(Replenisher.suggest(StockPosition(onHand = 16, reserved = 2, onOrder = 0), milk, steady))
        assertEquals(24, s.quantity)
        assertEquals(14, s.position)
    }

    @Test
    fun `stock already on order is counted, so we never order twice`() {
        // 8 on the shelf would trigger an order, but 24 are already coming: 8 + 24 = 32 > 20
        assertNull(Replenisher.suggest(StockPosition(onHand = 8, reserved = 0, onOrder = 24), milk, steady))
    }

    @Test
    fun `reserved items do not count as available`() {
        // 30 on the shelf but 15 promised to customers: position 15 ≤ 20
        assertNotNull(Replenisher.suggest(StockPosition(onHand = 30, reserved = 15, onOrder = 0), milk, steady))
    }

    @Test
    fun `nothing sells, nothing is ordered`() {
        assertNull(Replenisher.suggest(StockPosition(0, 0, 0), milk, DemandForecast.NONE))
    }

    @ParameterizedTest(name = "gap {0} with packs of {1} and minimum {2} packs → order {3}")
    @CsvSource(
        "1, 12, 1, 12",
        "12, 12, 1, 12",
        "13, 12, 1, 24",
        "5, 1, 1, 5",
        "5, 6, 3, 18",
    )
    fun `pack rounding and supplier minimum`(gap: Int, pack: Int, minPacks: Int, expected: Int) {
        // demand 1/day, lead 0, review 1 → order-up-to = 1; position = 1 − gap
        val p = ReorderPolicy(leadTimeDays = 0, reviewPeriodDays = 1, packSize = pack, minOrderPacks = minPacks)
        val s = assertNotNull(Replenisher.suggest(StockPosition(onHand = 1 - gap, reserved = 0, onOrder = 0), p, DemandForecast(1.0, 0.0)))
        assertEquals(expected, s.quantity)
    }

    @Test
    fun `invalid policies are refused`() {
        assertFailsWith<ReplenishmentException.InvalidPolicy> { ReorderPolicy(leadTimeDays = -1) }
        assertFailsWith<ReplenishmentException.InvalidPolicy> { ReorderPolicy(leadTimeDays = 1, packSize = 0) }
        assertFailsWith<ReplenishmentException.InvalidPolicy> { ReorderPolicy(leadTimeDays = 1, reviewPeriodDays = 0) }
    }
}
