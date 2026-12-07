package com.quickdrop.catalog.application

import com.quickdrop.catalog.domain.Cents
import com.quickdrop.catalog.domain.Discount
import com.quickdrop.catalog.domain.MarkdownRule
import com.quickdrop.catalog.domain.PriceSource
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CatalogServiceTest {
    // 10:00 UTC = 12:00 in Helsinki, 6 Dec 2026
    private val clock = MutableClock(Instant.parse("2026-12-06T10:00:00Z"))
    private val today = LocalDate.of(2026, 12, 6)
    private val store = UUID.randomUUID()
    private val otherStore = UUID.randomUUID()

    private lateinit var repo: InMemoryCatalog
    private lateinit var service: CatalogService
    private lateinit var milk: UUID

    @BeforeTest
    fun setUp() {
        repo = InMemoryCatalog()
        service = CatalogService(repo, repo, repo, repo, repo, clock)
        milk = service.createProduct("MILK-1L", "Milk 1 l", "Dairy", 10).id
    }

    private fun day(n: Long) = Duration.ofDays(n)

    // ---------------------------------------------------------------- products

    @Test
    fun `products are created with a tidy category and a unique sku`() {
        assertEquals("dairy", service.product(milk).category)
        assertFailsWith<DuplicateSkuException> { service.createProduct("MILK-1L", "Other milk", "dairy", 10) }
        assertFailsWith<ProductNotFoundException> { service.product(UUID.randomUUID()) }
        assertEquals(listOf("MILK-1L"), service.products("DAIRY").map { it.sku })
    }

    // ---------------------------------------------------------------- base price

    @Test
    fun `first base price creates the store price, writes history and one PriceChanged event`() {
        val price = service.setBasePrice(store, milk, Cents(249))
        assertEquals(0, price.version)
        assertEquals(1, repo.history.size)
        val event = repo.events.single()
        assertEquals("PriceChanged", event.eventType)
        assertEquals("$store:$milk", event.aggregateId) // Kafka key: one shelf price stays in order
        assertContains(event.payload, "\"oldPriceCents\":null")
        assertContains(event.payload, "\"newPriceCents\":249")
    }

    @Test
    fun `same base price again - nothing saved, no event`() {
        service.setBasePrice(store, milk, Cents(249))
        val again = service.setBasePrice(store, milk, Cents(249))
        assertEquals(0, again.version)
        assertEquals(1, repo.events.size)
    }

    @Test
    fun `a buyer who loses a race gets an error instead of a silent overwrite`() {
        service.setBasePrice(store, milk, Cents(249))
        repo.failNextSaves = 1
        assertFailsWith<ConcurrentChangeException> { service.setBasePrice(store, milk, Cents(279)) }
    }

    @Test
    fun `unknown product - nothing is saved`() {
        assertFailsWith<ProductNotFoundException> { service.setBasePrice(store, UUID.randomUUID(), Cents(100)) }
        assertTrue(repo.events.isEmpty())
    }

    // ---------------------------------------------------------------- campaigns

    @Test
    fun `a campaign that starts now reprices every store it covers, and only those`() {
        service.setBasePrice(store, milk, Cents(249))
        service.setBasePrice(otherStore, milk, Cents(259))
        repo.events.clear()

        service.createCampaign("Weekend", milk, storeId = store, Discount.PercentOff(20), clock.now, clock.now.plus(day(2)))

        assertEquals(Cents(199), service.price(store, milk).price)
        assertEquals(Cents(259), service.price(otherStore, milk).price)
        assertEquals(1, repo.events.size)
    }

    @Test
    fun `a planned campaign changes nothing until the scheduler reprices at its start`() {
        service.setBasePrice(store, milk, Cents(249))
        val start = clock.now.plus(day(1))
        service.createCampaign("Tomorrow", milk, null, Discount.FixedPrice(Cents(179)), start, start.plus(day(1)))
        assertEquals(Cents(249), service.price(store, milk).price)

        clock.now = start
        assertEquals(1, service.repriceProduct(milk))
        assertEquals(Cents(179), service.price(store, milk).price)

        clock.now = start.plus(day(1))
        service.reprice(store, milk)
        assertEquals(Cents(249), service.price(store, milk).price)
    }

    @Test
    fun `a new base price keeps a running campaign`() {
        service.createCampaign("Weekend", milk, null, Discount.PercentOff(20), clock.now, clock.now.plus(day(2)))
        val price = service.setBasePrice(store, milk, Cents(300))
        assertEquals(Cents(240), price.current.price)
        assertEquals(PriceSource.CAMPAIGN, price.current.source)
    }

    // ---------------------------------------------------------------- was price (EU reference price)

    @Test
    fun `a campaign shows the lowest price of the 30 days before it as the was price`() {
        service.setBasePrice(store, milk, Cents(229))        // 40 days before the sale
        clock.advance(day(5))
        service.setBasePrice(store, milk, Cents(249))        // 35 days before: still in force when the window opens
        clock.advance(day(28))
        service.setBasePrice(store, milk, Cents(299))        // 7 days before: the "raise it first" trick
        clock.advance(day(7))
        service.createCampaign("Sale", milk, null, Discount.FixedPrice(Cents(239)), clock.now, clock.now.plus(day(3)))

        val view = service.price(store, milk)
        assertEquals(Cents(239), view.price)
        // 2.29 ended 35 days before the sale (outside the 30 days); the lowest inside was 2.49, not 2.99
        assertEquals(Cents(249), view.wasPrice)
    }

    @Test
    fun `no was price when the reference is not higher, or when there is no earlier price`() {
        service.setBasePrice(store, milk, Cents(199))
        clock.advance(day(1))
        service.setBasePrice(store, milk, Cents(249))
        clock.advance(day(1))
        service.createCampaign("Sale", milk, null, Discount.FixedPrice(Cents(219)), clock.now, clock.now.plus(day(3)))
        assertNull(service.price(store, milk).wasPrice) // 1.99 was charged 2 days ago: 2.19 is no reduction

        // a store priced for the first time during the campaign has nothing to compare with
        val other = UUID.randomUUID()
        service.setBasePrice(other, milk, Cents(249))
        assertEquals(PriceSource.CAMPAIGN, service.price(other, milk).source)
        assertNull(service.price(other, milk).wasPrice)
    }

    // ---------------------------------------------------------------- markdowns

    @Test
    fun `near-expiry lot gets the rule's markdown, a repeat changes nothing, a deeper tier follows`() {
        service.setMarkdownRule(MarkdownRule("Dairy", 2, 30))
        service.setMarkdownRule(MarkdownRule("dairy", 0, 50))
        service.setBasePrice(store, milk, Cents(249))
        val lot = UUID.randomUUID()

        val marked = assertNotNull(service.applyMarkdown(LotNearExpiry(store, milk, lot, today.plusDays(1))))
        assertEquals(Cents(174), marked.current.price)
        assertEquals(PriceSource.MARKDOWN, marked.current.source)

        val eventsBefore = repo.events.size
        service.applyMarkdown(LotNearExpiry(store, milk, lot, today.plusDays(1))) // Kafka redelivery
        assertEquals(eventsBefore, repo.events.size)

        clock.advance(day(1)) // now the last day
        assertEquals(Cents(124), service.applyMarkdown(LotNearExpiry(store, milk, lot, today.plusDays(1)))?.current?.price)
    }

    @Test
    fun `markdown ends with the best-before day and the price goes back up`() {
        service.setMarkdownRule(MarkdownRule("dairy", 2, 30))
        service.setBasePrice(store, milk, Cents(249))
        service.applyMarkdown(LotNearExpiry(store, milk, UUID.randomUUID(), today))
        assertEquals(Cents(174), service.price(store, milk).price)

        clock.now = Instant.parse("2026-12-06T22:00:00Z") // midnight in Helsinki
        service.reprice(store, milk)
        assertEquals(Cents(249), service.price(store, milk).price)
    }

    @Test
    fun `no markdown without a rule, or when the store does not sell the product`() {
        service.setBasePrice(store, milk, Cents(249))
        assertNull(service.applyMarkdown(LotNearExpiry(store, milk, UUID.randomUUID(), today)))
        service.setMarkdownRule(MarkdownRule("dairy", 2, 30))
        assertNull(service.applyMarkdown(LotNearExpiry(otherStore, milk, UUID.randomUUID(), today)))
    }

    @Test
    fun `a markdown that loses a race is retried, the buyer's change is kept`() {
        service.setMarkdownRule(MarkdownRule("dairy", 2, 30))
        service.setBasePrice(store, milk, Cents(249))
        repo.failNextSaves = 2 // two lost races, the third attempt wins
        val price = assertNotNull(service.applyMarkdown(LotNearExpiry(store, milk, UUID.randomUUID(), today)))
        assertEquals(Cents(174), price.current.price)

        repo.failNextSaves = 3 // gives up after three attempts
        assertFailsWith<ConcurrentChangeException> {
            service.applyMarkdown(LotNearExpiry(store, milk, UUID.randomUUID(), today.plusDays(1)))
        }
    }

    @Test
    fun `markdown rules can be listed and deleted`() {
        service.setMarkdownRule(MarkdownRule("Dairy ", 2, 30))
        assertEquals(listOf(MarkdownRule("dairy", 2, 30)), service.markdownRules())
        assertTrue(service.deleteMarkdownRule("DAIRY", 2))
        assertEquals(false, service.deleteMarkdownRule("dairy", 2))
    }

    // ---------------------------------------------------------------- LotNearExpiry events

    @Test
    fun `a LotNearExpiry event is handled once, a redelivery is skipped early`() {
        service.setMarkdownRule(MarkdownRule("dairy", 2, 30))
        service.setBasePrice(store, milk, Cents(249))
        val eventId = UUID.randomUUID()
        val lot = LotNearExpiry(store, milk, UUID.randomUUID(), today)

        assertEquals(LotOutcome.MARKDOWN_APPLIED, service.onLotNearExpiry(eventId, lot))
        assertEquals(LotOutcome.DUPLICATE, service.onLotNearExpiry(eventId, lot))
        assertEquals(Cents(174), service.price(store, milk).price)
    }

    @Test
    fun `a lot of a product the catalog does not know is not an error`() {
        val unknown = LotNearExpiry(store, UUID.randomUUID(), UUID.randomUUID(), today)
        assertEquals(LotOutcome.NOT_APPLICABLE, service.onLotNearExpiry(UUID.randomUUID(), unknown))
        assertNull(service.applyMarkdown(unknown))
    }

    // ---------------------------------------------------------------- scheduled repricing

    @Test
    fun `repriceDue picks up campaigns that started or ended and markdowns that ran out`() {
        service.setMarkdownRule(MarkdownRule("dairy", 2, 30))
        val bread = service.createProduct("BREAD-1", "Rye bread", "bakery", 4).id
        service.setBasePrice(store, milk, Cents(249))
        service.setBasePrice(store, bread, Cents(300))
        val start = clock.now.plus(day(1))
        service.createCampaign("Bread week", bread, null, Discount.PercentOff(50), start, start.plus(day(7)))
        service.applyMarkdown(LotNearExpiry(store, milk, UUID.randomUUID(), today)) // until midnight Helsinki

        val t0 = clock.now
        clock.now = start // the next morning: campaign starts, yesterday's markdown is over
        assertEquals(2, service.repriceDue(t0, clock.now))
        assertEquals(Cents(150), service.price(store, bread).price)
        assertEquals(Cents(249), service.price(store, milk).price)

        assertEquals(0, service.repriceDue(t0, clock.now)) // same window again: nothing left to do
    }

    // ---------------------------------------------------------------- reads

    @Test
    fun `batch prices leave out products the store does not sell`() {
        service.setBasePrice(store, milk, Cents(249))
        val views = service.prices(store, listOf(milk, UUID.randomUUID(), milk))
        assertEquals(listOf(milk), views.map { it.productId })
        assertFailsWith<StorePriceNotFoundException> { service.price(otherStore, milk) }
    }

    @Test
    fun `history is newest first`() {
        service.setBasePrice(store, milk, Cents(249))
        clock.advance(day(1))
        service.setBasePrice(store, milk, Cents(269))
        assertEquals(listOf(Cents(269), Cents(249)), service.history(store, milk).map { it.newPrice })
    }
}
