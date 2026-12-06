package com.quickdrop.catalog.domain

import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame

class StorePriceTest {
    private val t0 = Instant.parse("2026-12-06T08:00:00Z")
    private val store = UUID.randomUUID()
    private val product = UUID.randomUUID()

    private fun created(base: Cents = Cents(249), campaigns: List<Campaign> = emptyList()) =
        StorePrice.create(store, product, base, campaigns, t0).price

    private fun campaign(percent: Int, starts: Instant, ends: Instant, storeId: UUID? = null, productId: UUID = product) =
        Campaign(UUID.randomUUID(), "Promo", productId, storeId, Discount.PercentOff(percent), starts, ends)

    @Test
    fun `a new price is a change from nothing`() {
        val update = StorePrice.create(store, product, Cents(249), emptyList(), t0)
        assertEquals(0, update.price.version)
        val change = assertNotNull(update.change)
        assertNull(change.oldPrice)
        assertEquals(Cents(249), change.newPrice)
    }

    @Test
    fun `changing the base moves the selling price and the version`() {
        val update = created().changeBase(Cents(279), emptyList(), t0)
        assertEquals(1, update.price.version)
        assertEquals(Cents(249), update.change?.oldPrice)
        assertEquals(Cents(279), update.change?.newPrice)
        assertFailsWith<CatalogException.InvalidPrice> { created().changeBase(Cents(0), emptyList(), t0) }
    }

    @Test
    fun `nothing changed - same object, no new version, no event`() {
        val price = created()
        val update = price.reprice(emptyList(), t0.plusSeconds(60))
        assertSame(price, update.price)
        assertNull(update.change)
    }

    @Test
    fun `campaigns for other stores or products are ignored`() {
        val others = listOf(
            campaign(50, t0, t0.plusSeconds(3600), storeId = UUID.randomUUID()),
            campaign(50, t0, t0.plusSeconds(3600), productId = UUID.randomUUID()),
        )
        assertEquals(Cents(249), created(campaigns = others).current.price)
    }

    @Test
    fun `a campaign starts and ends - the scheduler's reprice produces two events`() {
        val start = t0.plusSeconds(3600)
        val end = start.plusSeconds(3600)
        val campaigns = listOf(campaign(20, start, end))
        val before = created(campaigns = campaigns)
        assertEquals(Cents(249), before.current.price)

        val during = before.reprice(campaigns, start)
        assertEquals(Cents(199), during.change?.newPrice)
        assertEquals(PriceSource.CAMPAIGN, during.change?.source)

        val after = during.price.reprice(campaigns, end)
        assertEquals(Cents(199), after.change?.oldPrice)
        assertEquals(Cents(249), after.change?.newPrice)
    }

    @Test
    fun `a deeper markdown tier replaces the first, a repeat changes nothing`() {
        val lot = UUID.randomUUID()
        val until = t0.plusSeconds(86_400)
        val first = created().addMarkdown(Markdown(lot, 30, until), emptyList(), t0)
        assertEquals(Cents(174), first.change?.newPrice)

        val repeat = first.price.addMarkdown(Markdown(lot, 30, until), emptyList(), t0) // Kafka redelivery
        assertSame(first.price, repeat.price)
        assertNull(repeat.change)

        val deeper = first.price.addMarkdown(Markdown(lot, 50, until), emptyList(), t0)
        assertEquals(Cents(124), deeper.change?.newPrice)
        assertEquals(1, deeper.price.markdowns.size) // one markdown per lot
    }

    @Test
    fun `when the markdown runs out it is dropped and the price goes back up`() {
        val until = t0.plusSeconds(86_400)
        val marked = created().addMarkdown(Markdown(UUID.randomUUID(), 30, until), emptyList(), t0).price
        val update = marked.reprice(emptyList(), until)
        assertEquals(Cents(249), update.change?.newPrice)
        assertEquals(emptyList(), update.price.markdowns)
    }

    @Test
    fun `label changes without a price change - new version, but no event`() {
        // campaign gives exactly the markdown price: when the campaign ends, the markdown still holds 1.74
        val lot = UUID.randomUUID()
        val end = t0.plusSeconds(3600)
        val campaigns = listOf(Campaign(UUID.randomUUID(), "Fixed", product, null, Discount.FixedPrice(Cents(174)), t0, end))
        val p = created(campaigns = campaigns).addMarkdown(Markdown(lot, 30, t0.plusSeconds(86_400)), campaigns, t0).price
        assertEquals(PriceSource.CAMPAIGN, p.current.source) // tie: campaign comes first

        val update = p.reprice(campaigns, end)
        assertEquals(PriceSource.MARKDOWN, update.price.current.source)
        assertEquals(p.version + 1, update.price.version)
        assertNull(update.change)
    }
}
