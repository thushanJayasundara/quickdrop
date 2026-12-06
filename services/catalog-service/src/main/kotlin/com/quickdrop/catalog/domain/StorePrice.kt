package com.quickdrop.catalog.domain

import java.time.Instant
import java.util.UUID

/**
 * The price of one product in one store: the aggregate catalog protects.
 *
 * It keeps the base price, the markdowns in force and the current [Quote]. Campaigns live
 * outside (one campaign can cover many stores), so every method takes the campaigns that might
 * apply and filters them itself.
 *
 * Immutable like replenishment's PurchaseOrder: each change returns a new copy with version + 1
 * (optimistic locking in the repository), plus a [PriceChange] when the selling price moved.
 */
data class StorePrice(
    val storeId: UUID,
    val productId: UUID,
    val base: Cents,
    val current: Quote,
    val markdowns: List<Markdown>,
    val version: Int,
    val updatedAt: Instant,
) {
    companion object {
        fun create(storeId: UUID, productId: UUID, base: Cents, campaigns: List<Campaign>, now: Instant): PriceUpdate {
            requirePositive(base)
            val relevant = campaigns.filter { it.appliesTo(storeId, productId) }
            val quote = PriceCalculator.quote(base, relevant, emptyList(), now)
            val price = StorePrice(storeId, productId, base, quote, emptyList(), 0, now)
            return PriceUpdate(price, PriceChange.of(price, oldPrice = null, now))
        }

        private fun requirePositive(base: Cents) {
            if (base.value < 1) throw CatalogException.InvalidPrice("base price must be positive")
        }
    }

    /** A buyer sets a new regular price. */
    fun changeBase(newBase: Cents, campaigns: List<Campaign>, now: Instant): PriceUpdate {
        requirePositive(newBase)
        return recompute(newBase, markdowns, campaigns, now)
    }

    /**
     * A lot is close to its date. One markdown per lot: a later, deeper tier replaces the earlier
     * one, and a repeated or shallower event (Kafka delivers at least once) changes nothing.
     */
    fun addMarkdown(markdown: Markdown, campaigns: List<Campaign>, now: Instant): PriceUpdate {
        val existing = markdowns.firstOrNull { it.lotId == markdown.lotId }
        if (existing != null && existing.percent >= markdown.percent) return recompute(base, markdowns, campaigns, now)
        val next = markdowns.filter { it.lotId != markdown.lotId } + markdown
        return recompute(base, next, campaigns, now)
    }

    /** Called by a scheduler: campaigns start and end, markdowns run out. */
    fun reprice(campaigns: List<Campaign>, now: Instant): PriceUpdate = recompute(base, markdowns, campaigns, now)

    private fun recompute(newBase: Cents, newMarkdowns: List<Markdown>, campaigns: List<Campaign>, now: Instant): PriceUpdate {
        val live = newMarkdowns.filter { it.isActiveAt(now) } // expired markdowns are dropped for good
        val relevant = campaigns.filter { it.appliesTo(storeId, productId) }
        val quote = PriceCalculator.quote(newBase, relevant, live, now)

        if (newBase == base && live == markdowns && quote == current) return PriceUpdate(this, null) // no-op: no new version

        val next = copy(base = newBase, current = quote, markdowns = live, version = version + 1, updatedAt = now)
        val change = if (quote.price != current.price) PriceChange.of(next, current.price, now) else null
        return PriceUpdate(next, change)
    }
}

/** Result of every StorePrice operation. [change] is null when the selling price did not move. */
data class PriceUpdate(val price: StorePrice, val change: PriceChange?)

/**
 * The selling price moved. Becomes a row in price history and a `PriceChanged` event.
 * @param oldPrice null for a brand new store price
 */
data class PriceChange(
    val storeId: UUID,
    val productId: UUID,
    val oldPrice: Cents?,
    val newPrice: Cents,
    val basePrice: Cents,
    val source: PriceSource,
    val label: String,
    val at: Instant,
) {
    companion object {
        fun of(price: StorePrice, oldPrice: Cents?, at: Instant) = PriceChange(
            price.storeId, price.productId, oldPrice, price.current.price, price.base,
            price.current.source, price.current.label, at,
        )
    }
}
