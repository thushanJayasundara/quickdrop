package com.quickdrop.catalog.domain

import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CampaignTest {
    private val product = UUID.randomUUID()
    private val store = UUID.randomUUID()
    private val start = Instant.parse("2026-12-01T00:00:00Z")
    private val end = Instant.parse("2026-12-08T00:00:00Z")

    private fun campaign(storeId: UUID? = null, discount: Discount = Discount.PercentOff(20)) =
        Campaign(UUID.randomUUID(), "Christmas week", product, storeId, discount, start, end)

    @Test
    fun `window includes the start and excludes the end`() {
        val c = campaign()
        assertFalse(c.isActiveAt(start.minusSeconds(1)))
        assertTrue(c.isActiveAt(start))
        assertTrue(c.isActiveAt(end.minusSeconds(1)))
        assertFalse(c.isActiveAt(end))
    }

    @Test
    fun `a campaign without a store covers every store`() {
        assertTrue(campaign(storeId = null).appliesTo(UUID.randomUUID(), product))
        assertTrue(campaign(storeId = store).appliesTo(store, product))
        assertFalse(campaign(storeId = store).appliesTo(UUID.randomUUID(), product))
        assertFalse(campaign().appliesTo(store, UUID.randomUUID()))
    }

    @Test
    fun `discounts`() {
        assertEquals(Cents(199), Discount.PercentOff(20).applyTo(Cents(249)))
        assertEquals(Cents(150), Discount.FixedPrice(Cents(150)).applyTo(Cents(249)))
    }

    @Test
    fun `invalid campaigns are refused`() {
        assertFailsWith<CatalogException.InvalidCampaign> { Discount.PercentOff(0) }
        assertFailsWith<CatalogException.InvalidCampaign> { Discount.PercentOff(95) }
        assertFailsWith<CatalogException.InvalidCampaign> { Discount.FixedPrice(Cents(0)) }
        assertFailsWith<CatalogException.InvalidCampaign> {
            Campaign(UUID.randomUUID(), "backwards", product, null, Discount.PercentOff(10), end, start)
        }
        assertFailsWith<CatalogException.InvalidCampaign> {
            Campaign(UUID.randomUUID(), " ", product, null, Discount.PercentOff(10), start, end)
        }
    }
}
