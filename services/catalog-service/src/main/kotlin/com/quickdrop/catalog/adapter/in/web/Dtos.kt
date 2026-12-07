package com.quickdrop.catalog.adapter.`in`.web

import com.quickdrop.catalog.application.PriceView
import com.quickdrop.catalog.domain.Campaign
import com.quickdrop.catalog.domain.Cents
import com.quickdrop.catalog.domain.Discount
import com.quickdrop.catalog.domain.MarkdownRule
import com.quickdrop.catalog.domain.PriceChange
import com.quickdrop.catalog.domain.Product
import kotlinx.serialization.Serializable

/* JSON shapes of the REST API. Kept apart from the domain, so the API can stay stable while the
   domain changes (and the domain never gets serialization annotations). Money is always cents. */

@Serializable
data class CreateProductRequest(val sku: String, val name: String, val category: String, val shelfLifeDays: Int? = null)

@Serializable
data class ProductDto(val id: String, val sku: String, val name: String, val category: String, val shelfLifeDays: Int? = null) {
    companion object {
        fun of(p: Product) = ProductDto(p.id.toString(), p.sku, p.name, p.category, p.shelfLifeDays)
    }
}

@Serializable
data class SetPriceRequest(val basePriceCents: Long)

@Serializable
data class PriceDto(
    val storeId: String,
    val productId: String,
    val sku: String,
    val name: String,
    val priceCents: Long,
    val basePriceCents: Long,
    val source: String,
    val label: String,
    val wasPriceCents: Long? = null,
) {
    companion object {
        fun of(v: PriceView) = PriceDto(
            v.storeId.toString(), v.productId.toString(), v.sku, v.name, v.price.value, v.base.value,
            v.source.name, v.label, v.wasPrice?.value,
        )
    }
}

@Serializable
data class PriceChangeDto(
    val oldPriceCents: Long? = null,
    val newPriceCents: Long,
    val basePriceCents: Long,
    val source: String,
    val label: String,
    val changedAt: String,
) {
    companion object {
        fun of(c: PriceChange) = PriceChangeDto(
            c.oldPrice?.value, c.newPrice.value, c.basePrice.value, c.source.name, c.label, c.at.toString(),
        )
    }
}

/** Exactly one of [percentOff] and [fixedPriceCents]. [storeId] null = every store. */
@Serializable
data class CreateCampaignRequest(
    val name: String,
    val productId: String,
    val storeId: String? = null,
    val percentOff: Int? = null,
    val fixedPriceCents: Long? = null,
    val startsAt: String, // ISO-8601, e.g. 2026-12-12T00:00:00+02:00
    val endsAt: String,
) {
    fun discount(): Discount = when {
        percentOff != null && fixedPriceCents == null -> Discount.PercentOff(percentOff)
        fixedPriceCents != null && percentOff == null -> Discount.FixedPrice(Cents(fixedPriceCents))
        else -> throw IllegalArgumentException("give exactly one of percentOff and fixedPriceCents")
    }
}

@Serializable
data class CampaignDto(
    val id: String,
    val name: String,
    val productId: String,
    val storeId: String? = null,
    val percentOff: Int? = null,
    val fixedPriceCents: Long? = null,
    val startsAt: String,
    val endsAt: String,
) {
    companion object {
        fun of(c: Campaign) = CampaignDto(
            c.id.toString(), c.name, c.productId.toString(), c.storeId?.toString(),
            (c.discount as? Discount.PercentOff)?.percent,
            (c.discount as? Discount.FixedPrice)?.price?.value,
            c.startsAt.toString(), c.endsAt.toString(),
        )
    }
}

@Serializable
data class MarkdownRuleDto(val category: String, val daysBeforeExpiry: Int, val discountPercent: Int) {
    companion object {
        fun of(r: MarkdownRule) = MarkdownRuleDto(r.category, r.daysBeforeExpiry, r.discountPercent)
    }
}

@Serializable
data class SetMarkdownRuleRequest(val discountPercent: Int)

@Serializable
data class Problem(val title: String, val status: Int, val detail: String)
