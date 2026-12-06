package com.quickdrop.catalog.domain

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ReferencePriceTest {
    private val sale = Instant.parse("2026-12-20T00:00:00Z")
    private fun daysBefore(d: Long) = sale.minusSeconds(d * 86_400)

    @Test
    fun `the trick of raising the price just before a sale does not work`() {
        val history = listOf(
            PricePoint(Cents(199), daysBefore(60)), // normal price for weeks
            PricePoint(Cents(299), daysBefore(7)),  // raised a week before the "sale"
        )
        // "was 2.99, now 2.49" is not allowed: the lowest price in the 30 days was 1.99
        assertEquals(Cents(199), ReferencePrice.lowestBefore(history, sale))
    }

    @Test
    fun `prices older than 30 days do not count, except the one still in force at the start`() {
        val history = listOf(
            PricePoint(Cents(99), daysBefore(90)),  // ended long ago
            PricePoint(Cents(249), daysBefore(45)), // in force when the window starts
            PricePoint(Cents(279), daysBefore(10)),
        )
        assertEquals(Cents(249), ReferencePrice.lowestBefore(history, sale))
    }

    @Test
    fun `the sale price itself and later prices do not count`() {
        val history = listOf(PricePoint(Cents(249), daysBefore(40)), PricePoint(Cents(149), sale))
        assertEquals(Cents(249), ReferencePrice.lowestBefore(history, sale))
    }

    @Test
    fun `no history, no reference price`() {
        assertNull(ReferencePrice.lowestBefore(emptyList(), sale))
    }
}
