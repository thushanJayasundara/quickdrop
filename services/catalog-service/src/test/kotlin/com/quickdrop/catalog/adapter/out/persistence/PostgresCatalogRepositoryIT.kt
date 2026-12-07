package com.quickdrop.catalog.adapter.out.persistence

import com.quickdrop.catalog.application.CatalogService
import com.quickdrop.catalog.application.ConcurrentChangeException
import com.quickdrop.catalog.application.DuplicateSkuException
import com.quickdrop.catalog.application.LotNearExpiry
import com.quickdrop.catalog.application.PriceEvents
import com.quickdrop.catalog.application.Shelf
import com.quickdrop.catalog.domain.Campaign
import com.quickdrop.catalog.domain.Cents
import com.quickdrop.catalog.domain.Discount
import com.quickdrop.catalog.domain.Markdown
import com.quickdrop.catalog.domain.MarkdownRule
import com.quickdrop.catalog.domain.PriceSource
import com.quickdrop.catalog.domain.Product
import com.quickdrop.catalog.domain.StorePrice
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.testcontainers.containers.PostgreSQLContainer
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Against a real Postgres 16 in Docker (Testcontainers), with the real Flyway migrations. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PostgresCatalogRepositoryIT {
    private val postgres = PostgreSQLContainer<Nothing>("postgres:16-alpine")
    private lateinit var db: Database
    private lateinit var repo: PostgresCatalogRepository

    private val now = Instant.parse("2026-12-06T10:00:00Z")

    @BeforeAll
    fun start() {
        postgres.start()
        db = Database.connect(postgres.jdbcUrl, postgres.username, postgres.password, maxPoolSize = 20)
        db.migrate()
        repo = PostgresCatalogRepository(db)
    }

    @AfterAll
    fun stop() {
        db.close()
        postgres.stop()
    }

    private fun product(category: String = "dairy"): Product {
        val p = Product(UUID.randomUUID(), "SKU-${UUID.randomUUID()}", "Milk 1 l", category, 10)
        repo.create(p)
        return p
    }

    private fun count(sql: String, key: String): Int = db.read { c ->
        c.prepareStatement(sql).use { st ->
            st.setString(1, key)
            st.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
        }
    }

    private fun outboxCount(store: UUID, product: UUID) =
        count("SELECT count(*) FROM outbox WHERE aggregate_id = ?", PriceEvents.key(store, product))

    // ---------------------------------------------------------------- products, campaigns, rules

    @Test
    fun `products round trip and the sku is unique`() {
        val p = product()
        assertEquals(p, repo.find(p.id))
        assertFailsWith<DuplicateSkuException> { repo.create(p.copy(id = UUID.randomUUID())) }
        val soap = Product(UUID.randomUUID(), "SOAP-${UUID.randomUUID()}", "Soap", "household-${UUID.randomUUID()}", null)
        repo.create(soap)
        assertEquals(listOf(soap), repo.list(soap.category, 10))
    }

    @Test
    fun `campaigns of both kinds round trip, ended ones are left out`() {
        val p = product()
        val running = Campaign(UUID.randomUUID(), "Weekend", p.id, null, Discount.PercentOff(20), now.minusSeconds(60), now.plusSeconds(3600))
        val planned = Campaign(UUID.randomUUID(), "Next week", p.id, UUID.randomUUID(), Discount.FixedPrice(Cents(179)), now.plusSeconds(86_400), now.plusSeconds(172_800))
        val ended = Campaign(UUID.randomUUID(), "Last week", p.id, null, Discount.PercentOff(10), now.minusSeconds(172_800), now)
        listOf(running, planned, ended).forEach(repo::create)

        assertEquals(planned, repo.findCampaign(planned.id))
        assertEquals(listOf(running, planned), repo.notEndedFor(p.id, now)) // ends_at = now has ended (half-open)
    }

    @Test
    fun `markdown rules are upserted and deleted`() {
        val category = "bakery-${UUID.randomUUID()}"
        repo.save(MarkdownRule(category, 1, 30))
        repo.save(MarkdownRule(category, 1, 40)) // same tier: replaced
        repo.save(MarkdownRule(category, 0, 50))
        assertEquals(listOf(MarkdownRule(category, 1, 40), MarkdownRule(category, 0, 50)), repo.all().filter { it.category == category })
        assertTrue(repo.delete(category, 1))
        assertEquals(false, repo.delete(category, 1))
    }

    // ---------------------------------------------------------------- store prices

    @Test
    fun `price, markdowns, history row and outbox event are saved together`() {
        val p = product()
        val store = UUID.randomUUID()
        val created = StorePrice.create(store, p.id, Cents(249), emptyList(), now)
        repo.save(created.price, created.change, PriceEvents.changed(created.change!!))

        val marked = created.price.addMarkdown(Markdown(UUID.randomUUID(), 30, now.plusSeconds(86_400)), emptyList(), now)
        repo.save(marked.price, marked.change, PriceEvents.changed(marked.change!!))

        val loaded = assertNotNull(repo.find(store, p.id))
        assertEquals(marked.price, loaded) // markdowns, quote and version all survive the round trip
        assertEquals(listOf(Cents(174), Cents(249)), repo.history(store, p.id, 10).map { it.newPrice })
        assertEquals(2, outboxCount(store, p.id))
        assertEquals(listOf(loaded), repo.storesOf(p.id))
    }

    @Test
    fun `a stale version is refused and nothing of it is written`() {
        val p = product()
        val store = UUID.randomUUID()
        val v0 = StorePrice.create(store, p.id, Cents(249), emptyList(), now)
        repo.save(v0.price, v0.change, PriceEvents.changed(v0.change!!))

        val first = v0.price.changeBase(Cents(269), emptyList(), now)
        val second = v0.price.changeBase(Cents(279), emptyList(), now) // loaded the same version 0
        repo.save(first.price, first.change, PriceEvents.changed(first.change!!))
        assertFailsWith<ConcurrentChangeException> { repo.save(second.price, second.change, PriceEvents.changed(second.change!!)) }

        assertEquals(Cents(269), repo.find(store, p.id)?.base)
        assertEquals(2, repo.history(store, p.id, 10).size) // the loser's history row was rolled back
        assertEquals(2, outboxCount(store, p.id))
    }

    @Test
    fun `two parallel first prices for the same shelf - exactly one wins`() {
        val p = product()
        val store = UUID.randomUUID()
        val pool = Executors.newFixedThreadPool(8)
        val go = CountDownLatch(1)
        val tasks = (1..8).map { i ->
            Callable {
                go.await()
                val u = StorePrice.create(store, p.id, Cents(200L + i), emptyList(), now)
                runCatching { repo.save(u.price, u.change, PriceEvents.changed(u.change!!)) }.isSuccess
            }
        }
        val futures = tasks.map(pool::submit)
        go.countDown()
        val wins = futures.count { it.get() }
        pool.shutdown()
        assertEquals(1, wins)
        assertEquals(1, outboxCount(store, p.id))
    }

    @Test
    fun `price points include the price still in force when the window opens`() {
        val p = product()
        val store = UUID.randomUUID()
        var price = StorePrice.create(store, p.id, Cents(229), emptyList(), now.minusSeconds(40 * 86_400L)).also {
            repo.save(it.price, it.change, null)
        }.price
        for ((daysAgo, cents) in listOf(35L to 249L, 7L to 299L)) {
            val u = price.changeBase(Cents(cents), emptyList(), now.minusSeconds(daysAgo * 86_400))
            repo.save(u.price, u.change, null)
            price = u.price
        }
        val points = repo.pricePoints(store, p.id, now.minusSeconds(30 * 86_400L))
        assertEquals(listOf(Cents(249), Cents(299)), points.map { it.price })
    }

    // ---------------------------------------------------------------- scheduler and consumer queries

    @Test
    fun `campaign boundaries are found in a half-open window`() {
        val p = product()
        val from = now
        val to = now.plusSeconds(3600)
        val starts = Campaign(UUID.randomUUID(), "Starts", p.id, null, Discount.PercentOff(10), to, to.plusSeconds(60))
        repo.create(starts)
        val other = product()
        repo.create(Campaign(UUID.randomUUID(), "Ends", other.id, null, Discount.PercentOff(10), from.minusSeconds(60), from)) // ends AT from: not inside

        val found = repo.productsWithBoundaryBetween(from, to)
        assertTrue(p.id in found)
        assertTrue(other.id !in found)
        assertTrue(other.id in repo.productsWithBoundaryBetween(from.minusSeconds(1), to))
    }

    @Test
    fun `shelves with run-out markdowns are found, live ones are not`() {
        val p = product()
        val store = UUID.randomUUID()
        val created = StorePrice.create(store, p.id, Cents(249), emptyList(), now)
        repo.save(created.price, created.change, null)
        val marked = created.price.addMarkdown(Markdown(UUID.randomUUID(), 30, now.plusSeconds(600)), emptyList(), now)
        repo.save(marked.price, marked.change, null)

        assertTrue(Shelf(store, p.id) !in repo.withExpiredMarkdowns(now.plusSeconds(599)))
        assertTrue(Shelf(store, p.id) in repo.withExpiredMarkdowns(now.plusSeconds(600)))
    }

    @Test
    fun `processed events are remembered, marking twice is fine`() {
        val id = UUID.randomUUID()
        assertEquals(false, repo.isProcessed(id))
        repo.markProcessed(id, now)
        repo.markProcessed(id, now)
        assertTrue(repo.isProcessed(id))
    }

    // ---------------------------------------------------------------- use cases on real Postgres

    @Test
    fun `end to end - campaign with a was price, then a markdown beats it`() {
        val clock = Clock.fixed(now, ZoneOffset.UTC)
        val service = CatalogService(repo, repo, repo, repo, repo, clock)
        val p = service.createProduct("YOG-${UUID.randomUUID()}", "Yogurt", "dairy-e2e-${UUID.randomUUID()}", 14)
        val store = UUID.randomUUID()
        val earlier = CatalogService(repo, repo, repo, repo, repo, Clock.fixed(now.minusSeconds(10 * 86_400L), ZoneOffset.UTC))
        earlier.setBasePrice(store, p.id, Cents(199))

        service.createCampaign("Week deal", p.id, null, Discount.PercentOff(20), now, now.plusSeconds(7 * 86_400L))
        val onSale = service.price(store, p.id)
        assertEquals(Cents(159), onSale.price)
        assertEquals(Cents(199), onSale.wasPrice)

        service.setMarkdownRule(MarkdownRule(p.category, 1, 40))
        val marked = assertNotNull(service.applyMarkdown(LotNearExpiry(store, p.id, UUID.randomUUID(), LocalDate.of(2026, 12, 7))))
        assertEquals(Cents(119), marked.current.price)
        assertEquals(PriceSource.MARKDOWN, marked.current.source)
        assertNull(service.price(store, p.id).wasPrice) // a markdown is not announced as a sale
        assertEquals(3, outboxCount(store, p.id))
    }
}
