package com.quickdrop.catalog.application

import com.quickdrop.catalog.domain.Campaign
import com.quickdrop.catalog.domain.Cents
import com.quickdrop.catalog.domain.Discount
import com.quickdrop.catalog.domain.MarkdownPolicy
import com.quickdrop.catalog.domain.MarkdownRule
import com.quickdrop.catalog.domain.PriceChange
import com.quickdrop.catalog.domain.PriceSource
import com.quickdrop.catalog.domain.PriceUpdate
import com.quickdrop.catalog.domain.Product
import com.quickdrop.catalog.domain.ReferencePrice
import com.quickdrop.catalog.domain.StorePrice
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

/**
 * What a customer (or fulfillment) sees for one product in one store.
 * @param wasPrice the EU reference price for a campaign label ("was 2.49"), or null
 */
data class PriceView(
    val storeId: UUID,
    val productId: UUID,
    val sku: String,
    val name: String, // fulfillment copies it into the order line (snapshot)
    val price: Cents,
    val base: Cents,
    val source: PriceSource,
    val label: String,
    val wasPrice: Cents?,
)

/** A lot that inventory says will expire soon (inventory.stock LotNearExpiry). */
data class LotNearExpiry(val storeId: UUID, val productId: UUID, val lotId: UUID, val expiresOn: LocalDate)

/** What happened to one LotNearExpiry event. */
enum class LotOutcome { MARKDOWN_APPLIED, NOT_APPLICABLE, DUPLICATE }

/**
 * The catalog use cases. Plain Kotlin: no Ktor, no SQL, no Kafka.
 *
 * Each store price is its own aggregate and is saved in its own transaction. A campaign touches
 * many stores, so creating one is NOT one big transaction: the campaign is saved first, then each
 * store is repriced. If the process dies in between, the repricing scheduler (C3) catches up.
 */
class CatalogService(
    private val products: ProductRepository,
    private val campaigns: CampaignRepository,
    private val rules: MarkdownRuleRepository,
    private val prices: StorePriceRepository,
    private val processed: ProcessedEventRepository,
    private val clock: Clock,
    private val zone: ZoneId = ZoneId.of("Europe/Helsinki"), // best-before dates are store days
) {
    private val log = LoggerFactory.getLogger(javaClass)

    // ---------------------------------------------------------------- products

    fun createProduct(sku: String, name: String, category: String, shelfLifeDays: Int?): Product {
        val product = Product(UUID.randomUUID(), sku.trim(), name.trim(), category.trim().lowercase(), shelfLifeDays)
        products.create(product)
        return product
    }

    fun product(id: UUID): Product = products.find(id) ?: throw ProductNotFoundException(id)

    fun products(category: String?, limit: Int = 50): List<Product> =
        products.list(category?.trim()?.lowercase(), limit.coerceIn(1, 200))

    // ---------------------------------------------------------------- prices

    /**
     * A buyer sets the regular price. No retry on a lost race: the buyer gets "changed by someone
     * else" (409) and decides again with the fresh price in front of them.
     */
    fun setBasePrice(storeId: UUID, productId: UUID, base: Cents): StorePrice {
        product(productId) // 404 for an unknown product, before anything is saved
        val now = clock.instant()
        val running = campaigns.notEndedFor(productId, now)
        val current = prices.find(storeId, productId)
        val update = current?.changeBase(base, running, now)
            ?: StorePrice.create(storeId, productId, base, running, now)
        return persist(update, current)
    }

    fun price(storeId: UUID, productId: UUID): PriceView {
        val price = prices.find(storeId, productId) ?: throw StorePriceNotFoundException(storeId, productId)
        return view(price)
    }

    /** For gRPC GetPrices: products without a price in this store are simply left out. */
    fun prices(storeId: UUID, productIds: Collection<UUID>): List<PriceView> {
        if (productIds.size > MAX_BATCH) throw IllegalArgumentException("at most $MAX_BATCH products per call")
        return productIds.distinct().mapNotNull { prices.find(storeId, it) }.map { view(it) }
    }

    companion object {
        /** One order or one shelf screen; bigger batches are a sign of a bug in the caller. */
        const val MAX_BATCH = 200
    }

    fun history(storeId: UUID, productId: UUID, limit: Int = 50): List<PriceChange> =
        prices.history(storeId, productId, limit.coerceIn(1, 200))

    // ---------------------------------------------------------------- campaigns

    fun createCampaign(
        name: String, productId: UUID, storeId: UUID?, discount: Discount, startsAt: Instant, endsAt: Instant,
    ): Campaign {
        product(productId)
        val campaign = Campaign(UUID.randomUUID(), name.trim(), productId, storeId, discount, startsAt, endsAt)
        campaigns.create(campaign)
        val changed = repriceProduct(productId) // a campaign that starts now applies right away
        log.info("campaign {} '{}' created for product {}, {} store price(s) changed now", campaign.id, campaign.name, productId, changed)
        return campaign
    }

    fun campaign(id: UUID): Campaign = campaigns.findCampaign(id) ?: throw CampaignNotFoundException(id)

    // ---------------------------------------------------------------- markdowns

    fun markdownRules(): List<MarkdownRule> = rules.all()

    fun setMarkdownRule(rule: MarkdownRule) = rules.save(rule.copy(category = rule.category.trim().lowercase()))

    fun deleteMarkdownRule(category: String, daysBeforeExpiry: Int): Boolean =
        rules.delete(category.trim().lowercase(), daysBeforeExpiry)

    /**
     * Inventory says a lot will expire soon. Returns the new price, or null when nothing applies
     * (no rule for the category yet, lot already expired, or the store does not sell the product).
     * Safe to call twice with the same lot: the domain keeps one markdown per lot.
     */
    fun applyMarkdown(lot: LotNearExpiry): StorePrice? = retrying {
        val product = products.find(lot.productId)
        if (product == null) {
            log.warn("lot {} near expiry for product {} that the catalog does not know, ignoring", lot.lotId, lot.productId)
            return@retrying null
        }
        val now = clock.instant()
        val markdown = MarkdownPolicy(rules.all())
            .markdownFor(product, lot.lotId, lot.expiresOn, LocalDate.now(clock.withZone(zone)), zone)
            ?: return@retrying null
        val current = prices.find(lot.storeId, lot.productId)
        if (current == null) {
            log.warn("lot {} near expiry but product {} has no price in store {}, ignoring", lot.lotId, lot.productId, lot.storeId)
            return@retrying null
        }
        persist(current.addMarkdown(markdown, campaigns.notEndedFor(lot.productId, now), now), current)
    }

    /**
     * The Kafka entry point. Kafka delivers at least once, so the same event can come twice.
     *
     * The event id is recorded AFTER the markdown is saved, not in the same transaction. A crash in
     * between means the event is handled again, which is safe: the domain keeps one markdown per
     * lot, so a repeat changes nothing. processed_events just skips that work early.
     */
    fun onLotNearExpiry(eventId: UUID, lot: LotNearExpiry): LotOutcome {
        if (processed.isProcessed(eventId)) return LotOutcome.DUPLICATE
        val price = applyMarkdown(lot)
        processed.markProcessed(eventId, clock.instant())
        return if (price != null) LotOutcome.MARKDOWN_APPLIED else LotOutcome.NOT_APPLICABLE
    }

    // ---------------------------------------------------------------- repricing

    /** Campaigns start and end, markdowns run out: recompute one price (the C3 scheduler calls this). */
    fun reprice(storeId: UUID, productId: UUID): StorePrice = retrying {
        val current = prices.find(storeId, productId) ?: throw StorePriceNotFoundException(storeId, productId)
        val now = clock.instant()
        persist(current.reprice(campaigns.notEndedFor(productId, now), now), current)
    }

    /**
     * The scheduler's work for the window (from, to]: products whose campaign started or ended,
     * and shelves whose markdown ran out. Returns how many selling prices moved. Safe to run twice
     * for the same window (and from several instances): repricing an up-to-date price changes nothing.
     */
    fun repriceDue(from: Instant, to: Instant): Int {
        val byCampaign = campaigns.productsWithBoundaryBetween(from, to).sumOf { repriceProduct(it) }
        val byMarkdown = prices.withExpiredMarkdowns(to).count { shelf ->
            val before = prices.find(shelf.storeId, shelf.productId)?.current?.price
            reprice(shelf.storeId, shelf.productId).current.price != before
        }
        return byCampaign + byMarkdown
    }

    /** Reprices the product in every store. Returns how many selling prices moved. */
    fun repriceProduct(productId: UUID): Int =
        prices.storesOf(productId).count { stored ->
            val before = stored.current.price
            reprice(stored.storeId, productId).current.price != before
        }

    // ---------------------------------------------------------------- helpers

    /** Saves only when the domain produced a new version; the event only when the price moved. */
    private fun persist(update: PriceUpdate, old: StorePrice?): StorePrice {
        if (old != null && update.price.version == old.version) return old // nothing changed
        prices.save(update.price, update.change, update.change?.let(PriceEvents::changed))
        update.change?.let { log.info("price of {} in store {}: {} → {} ({})", it.productId, it.storeId, it.oldPrice, it.newPrice, it.label) }
        return update.price
    }

    private fun view(p: StorePrice): PriceView {
        val product = product(p.productId) // a store price always has its product (foreign key)
        return PriceView(
            p.storeId, p.productId, product.sku, product.name,
            p.current.price, p.base, p.current.source, p.current.label, wasPrice(p),
        )
    }

    /**
     * Only a campaign is announced as a reduction, so only a campaign gets a "was" price. The
     * reduction started at the newest history row; the reference is the lowest price in the
     * 30 days before it. Shown only if it is really higher than today's price.
     */
    private fun wasPrice(p: StorePrice): Cents? {
        if (p.current.source != PriceSource.CAMPAIGN) return null
        val reductionAt = prices.history(p.storeId, p.productId, 1).firstOrNull()?.at ?: return null
        val points = prices.pricePoints(p.storeId, p.productId, reductionAt.minus(ReferencePrice.WINDOW))
        val reference = ReferencePrice.lowestBefore(points, reductionAt) ?: return null
        return reference.takeIf { it > p.current.price }
    }

    /**
     * Kafka events and the scheduler race with buyers. A lost race is not an error for them:
     * reload and apply again (the domain makes repeats harmless). Buyers do not retry; see setBasePrice.
     */
    private inline fun <T> retrying(attempts: Int = 3, block: () -> T): T {
        repeat(attempts - 1) {
            try {
                return block()
            } catch (e: ConcurrentChangeException) {
                log.debug("lost a race, retrying: {}", e.message)
            }
        }
        return block()
    }
}
