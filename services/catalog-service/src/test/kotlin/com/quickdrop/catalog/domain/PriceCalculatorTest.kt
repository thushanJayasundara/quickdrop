package com.quickdrop.catalog.domain

import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals

class PriceCalculatorTest {
    private val now = Instant.parse("2026-12-06T12:00:00Z")
    private val product = UUID.randomUUID()
    private val base = Cents(249)

    private fun campaign(discount: Discount, starts: Instant = now.minusSeconds(3600), ends: Instant = now.plusSeconds(3600)) =
        Campaign(UUID.randomUUID(), "Weekend", product, null, discount, starts, ends)

    private fun markdown(percent: Int, until: Instant = now.plusSeconds(3600)) = Markdown(UUID.randomUUID(), percent, until)

    @Test
    fun `no discounts - base price`() {
        val q = PriceCalculator.quote(base, emptyList(), emptyList(), now)
        assertEquals(Quote(base, PriceSource.BASE, "base price"), q)
    }

    @Test
    fun `lowest price wins and discounts never stack`() {
        // campaign −20 % = 1.99, markdown −30 % = 1.74; stacked would be 1.39
        val q = PriceCalculator.quote(base, listOf(campaign(Discount.PercentOff(20))), listOf(markdown(30)), now)
        assertEquals(Cents(174), q.price)
        assertEquals(PriceSource.MARKDOWN, q.source)
    }

    @Test
    fun `campaign beats a smaller markdown`() {
        val q = PriceCalculator.quote(base, listOf(campaign(Discount.PercentOff(40))), listOf(markdown(30)), now)
        assertEquals(Cents(149), q.price)
        assertEquals("campaign: Weekend", q.label)
    }

    @Test
    fun `a fixed campaign price above base is ignored`() {
        val q = PriceCalculator.quote(base, listOf(campaign(Discount.FixedPrice(Cents(299)))), emptyList(), now)
        assertEquals(PriceSource.BASE, q.source)
    }

    @Test
    fun `on a tie the earlier source wins, so the label is stable`() {
        val q = PriceCalculator.quote(base, listOf(campaign(Discount.FixedPrice(base))), emptyList(), now)
        assertEquals(PriceSource.BASE, q.source)
    }

    @Test
    fun `inactive campaigns and expired markdowns are ignored`() {
        val future = campaign(Discount.PercentOff(50), starts = now.plusSeconds(60), ends = now.plusSeconds(3600))
        val ended = markdown(50, until = now)
        assertEquals(base, PriceCalculator.quote(base, listOf(future), listOf(ended), now).price)
    }

    @Test
    fun `never below one cent`() {
        val q = PriceCalculator.quote(Cents(5), emptyList(), listOf(markdown(90)), now)
        assertEquals(PriceCalculator.MIN_PRICE, q.price)
    }
}
