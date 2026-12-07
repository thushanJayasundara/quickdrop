package com.quickdrop.catalog.domain

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class MarkdownPolicyTest {
    private val helsinki = ZoneId.of("Europe/Helsinki")
    private val today = LocalDate.parse("2026-12-06")
    private val milk = Product(UUID.randomUUID(), "MILK-1L", "Milk 1 l", "dairy", 10)
    private val soap = Product(UUID.randomUUID(), "SOAP-1", "Soap", "household", null)

    // Tiered: 2 days left → −30 %, last day → −50 %
    private val policy = MarkdownPolicy(listOf(
        MarkdownRule("dairy", daysBeforeExpiry = 2, discountPercent = 30),
        MarkdownRule("dairy", daysBeforeExpiry = 0, discountPercent = 50),
    ))

    @Test
    fun `deeper tier wins as the date gets closer`() {
        assertNull(policy.discountFor("dairy", 3))
        assertEquals(30, policy.discountFor("dairy", 2))
        assertEquals(30, policy.discountFor("dairy", 1))
        assertEquals(50, policy.discountFor("dairy", 0))
    }

    @Test
    fun `other categories are not touched`() {
        assertNull(policy.discountFor("household", 0))
    }

    @Test
    fun `markdown lasts until the end of the best-before day in the store's time zone`() {
        val lot = UUID.randomUUID()
        val m = policy.markdownFor(milk, lot, expiresOn = today.plusDays(1), today = today, zone = helsinki)!!
        assertEquals(lot, m.lotId)
        assertEquals(30, m.percent)
        // midnight 8 Dec in Helsinki (UTC+2) = 22:00 UTC on 7 Dec
        assertEquals(Instant.parse("2026-12-07T22:00:00Z"), m.validUntil)
    }

    @Test
    fun `no markdown when no rule matches, or when the lot is already past its date`() {
        assertNull(policy.markdownFor(milk, UUID.randomUUID(), today.plusDays(5), today, helsinki))
        assertNull(policy.markdownFor(soap, UUID.randomUUID(), today, today, helsinki))
        assertNull(policy.markdownFor(milk, UUID.randomUUID(), today.minusDays(1), today, helsinki))
    }

    @Test
    fun `invalid rules are refused`() {
        assertFailsWith<CatalogException.InvalidMarkdownRule> { MarkdownRule("dairy", -1, 30) }
        assertFailsWith<CatalogException.InvalidMarkdownRule> { MarkdownRule("dairy", 2, 0) }
        assertFailsWith<CatalogException.InvalidMarkdownRule> { MarkdownRule("dairy", 2, 91) }
        assertFailsWith<CatalogException.InvalidMarkdownRule> { MarkdownRule("", 2, 30) }
    }

    @Test
    fun `product rules`() {
        assertFailsWith<CatalogException.InvalidProduct> { Product(UUID.randomUUID(), "", "x", "dairy", 1) }
        assertFailsWith<CatalogException.InvalidProduct> { Product(UUID.randomUUID(), "S", "x", "dairy", 0) }
    }
}
