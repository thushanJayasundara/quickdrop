package com.quickdrop.catalog.application

import com.quickdrop.catalog.domain.Campaign
import com.quickdrop.catalog.domain.MarkdownRule
import com.quickdrop.catalog.domain.PriceChange
import com.quickdrop.catalog.domain.PricePoint
import com.quickdrop.catalog.domain.Product
import com.quickdrop.catalog.domain.StorePrice
import java.time.Instant
import java.util.UUID

/*
 * Ports: what the use cases need from the outside world. Adapters (Postgres, fakes in tests)
 * implement them; this package never imports an adapter.
 */

interface ProductRepository {
    /** Throws [DuplicateSkuException] if the SKU is taken (guaranteed by a unique index). */
    fun create(product: Product)
    fun find(id: UUID): Product?
    fun list(category: String?, limit: Int): List<Product>
}

interface CampaignRepository {
    fun create(campaign: Campaign)
    fun findCampaign(id: UUID): Campaign?

    /** Campaigns for the product that are running or planned at [at] (not yet ended). */
    fun notEndedFor(productId: UUID, at: Instant): List<Campaign>

    /** Products with a campaign that started or ended in (from, to]: their prices must be recomputed. */
    fun productsWithBoundaryBetween(from: Instant, to: Instant): List<UUID>
}

interface MarkdownRuleRepository {
    fun all(): List<MarkdownRule>

    /** Insert or replace the rule for (category, daysBeforeExpiry). */
    fun save(rule: MarkdownRule)

    /** Returns false if there was no such rule. */
    fun delete(category: String, daysBeforeExpiry: Int): Boolean
}

interface StorePriceRepository {
    fun find(storeId: UUID, productId: UUID): StorePrice?

    /** The price of the product in every store that sells it. */
    fun storesOf(productId: UUID): List<StorePrice>

    /**
     * Saves the new state in ONE transaction, together with a price history row and the outbox
     * event when the selling price moved ([change] and [event] not null).
     *
     * Version 0 inserts; any other version updates only if the stored row still has version − 1
     * (optimistic locking). Either way, losing a race throws [ConcurrentChangeException].
     */
    fun save(price: StorePrice, change: PriceChange?, event: OutboxEvent?)

    /** Newest first. */
    fun history(storeId: UUID, productId: UUID, limit: Int): List<PriceChange>

    /**
     * Selling prices from [from] onward, PLUS the last one before [from] (it was still in force
     * when the window began). Oldest first. Input for the EU reference price.
     */
    fun pricePoints(storeId: UUID, productId: UUID, from: Instant): List<PricePoint>

    /** Shelf prices holding a markdown whose time ran out at [at]. */
    fun withExpiredMarkdowns(at: Instant): List<Shelf>
}

/** One product in one store: the key of a StorePrice. */
data class Shelf(val storeId: UUID, val productId: UUID)

/** Kafka events already handled (idempotent consumer). */
interface ProcessedEventRepository {
    fun isProcessed(eventId: UUID): Boolean

    /** Ignores an id that is already there. */
    fun markProcessed(eventId: UUID, at: Instant)
}

class ProductNotFoundException(id: UUID) : RuntimeException("product $id not found")

class StorePriceNotFoundException(storeId: UUID, productId: UUID) :
    RuntimeException("product $productId has no price in store $storeId")

class CampaignNotFoundException(id: UUID) : RuntimeException("campaign $id not found")

class DuplicateSkuException(sku: String) : RuntimeException("a product with sku $sku already exists")

class ConcurrentChangeException(storeId: UUID, productId: UUID) :
    RuntimeException("price of product $productId in store $storeId was changed by someone else, reload and try again")
