package com.quickdrop.catalog.application

import com.quickdrop.catalog.domain.Campaign
import com.quickdrop.catalog.domain.MarkdownRule
import com.quickdrop.catalog.domain.PriceChange
import com.quickdrop.catalog.domain.PricePoint
import com.quickdrop.catalog.domain.Product
import com.quickdrop.catalog.domain.StorePrice
import java.time.Instant
import java.util.UUID

/**
 * In-memory version of the four repository ports, with the same promises as Postgres:
 * unique SKU, optimistic locking, history + event written together with the price.
 */
class InMemoryCatalog : ProductRepository, CampaignRepository, MarkdownRuleRepository, StorePriceRepository,
    ProcessedEventRepository {
    private val products = linkedMapOf<UUID, Product>()
    private val campaigns = linkedMapOf<UUID, Campaign>()
    private val rules = linkedMapOf<Pair<String, Int>, MarkdownRule>()
    private val prices = linkedMapOf<Pair<UUID, UUID>, StorePrice>()
    val history = mutableListOf<PriceChange>()
    val events = mutableListOf<OutboxEvent>()

    /** Set to make the next save lose a race, like a parallel writer would. */
    var failNextSaves = 0

    @Synchronized
    override fun create(product: Product) {
        if (products.values.any { it.sku == product.sku }) throw DuplicateSkuException(product.sku)
        products[product.id] = product
    }

    @Synchronized
    override fun find(id: UUID): Product? = products[id]

    @Synchronized
    override fun list(category: String?, limit: Int) =
        products.values.filter { category == null || it.category == category }.sortedBy { it.sku }.take(limit)

    @Synchronized
    override fun create(campaign: Campaign) {
        campaigns[campaign.id] = campaign
    }

    @Synchronized
    override fun findCampaign(id: UUID) = campaigns[id]

    @Synchronized
    override fun notEndedFor(productId: UUID, at: Instant) =
        campaigns.values.filter { it.productId == productId && it.endsAt.isAfter(at) }

    @Synchronized
    override fun productsWithBoundaryBetween(from: Instant, to: Instant) = campaigns.values
        .filter { (it.startsAt > from && it.startsAt <= to) || (it.endsAt > from && it.endsAt <= to) }
        .map { it.productId }.distinct()

    @Synchronized
    override fun all() = rules.values.toList()

    @Synchronized
    override fun save(rule: MarkdownRule) {
        rules[rule.category to rule.daysBeforeExpiry] = rule
    }

    @Synchronized
    override fun delete(category: String, daysBeforeExpiry: Int) = rules.remove(category to daysBeforeExpiry) != null

    @Synchronized
    override fun find(storeId: UUID, productId: UUID) = prices[storeId to productId]

    @Synchronized
    override fun storesOf(productId: UUID) = prices.values.filter { it.productId == productId }

    @Synchronized
    override fun save(price: StorePrice, change: PriceChange?, event: OutboxEvent?) {
        val key = price.storeId to price.productId
        val stored = prices[key]
        val lost = failNextSaves > 0 ||
            (price.version == 0 && stored != null) ||
            (price.version > 0 && stored?.version != price.version - 1)
        if (lost) {
            if (failNextSaves > 0) failNextSaves--
            throw ConcurrentChangeException(price.storeId, price.productId)
        }
        prices[key] = price
        change?.let { history += it }
        event?.let { events += it }
    }

    @Synchronized
    override fun history(storeId: UUID, productId: UUID, limit: Int) =
        history.filter { it.storeId == storeId && it.productId == productId }.reversed().take(limit)

    @Synchronized
    override fun pricePoints(storeId: UUID, productId: UUID, from: Instant): List<PricePoint> {
        val all = history.filter { it.storeId == storeId && it.productId == productId }.map { PricePoint(it.newPrice, it.at) }
        val before = all.lastOrNull { it.from.isBefore(from) }
        return listOfNotNull(before) + all.filter { !it.from.isBefore(from) }
    }

    @Synchronized
    override fun withExpiredMarkdowns(at: Instant) = prices.values
        .filter { p -> p.markdowns.any { !it.validUntil.isAfter(at) } }
        .map { Shelf(it.storeId, it.productId) }

    val processed = mutableSetOf<UUID>()

    @Synchronized
    override fun isProcessed(eventId: UUID) = eventId in processed

    @Synchronized
    override fun markProcessed(eventId: UUID, at: Instant) {
        processed += eventId
    }
}

/** A clock the test can move forward. */
class MutableClock(var now: Instant) : java.time.Clock() {
    override fun getZone(): java.time.ZoneId = java.time.ZoneOffset.UTC
    override fun withZone(zone: java.time.ZoneId): java.time.Clock = java.time.Clock.fixed(now, zone)
    override fun instant(): Instant = now
    fun advance(d: java.time.Duration) {
        now = now.plus(d)
    }
}
