package com.quickdrop.catalog.domain

import java.time.Instant
import java.util.UUID

/** How a campaign lowers the price. */
sealed interface Discount {
    fun applyTo(base: Cents): Cents

    /** "−20 %". Capped at 90 % so a typo cannot give food away. */
    data class PercentOff(val percent: Int) : Discount {
        init {
            if (percent !in 1..MAX_PERCENT) throw CatalogException.InvalidCampaign("percent off must be 1..$MAX_PERCENT")
        }
        override fun applyTo(base: Cents): Cents = base.percentOff(percent)
    }

    /** "Now 1.99 €". Ignored if it is above the base price: a campaign never raises a price. */
    data class FixedPrice(val price: Cents) : Discount {
        init {
            if (price.value < 1) throw CatalogException.InvalidCampaign("campaign price must be positive")
        }
        override fun applyTo(base: Cents): Cents = price
    }

    companion object {
        const val MAX_PERCENT = 90
    }
}

/**
 * A planned price cut for a time window, set by a person (unlike a markdown, which the system
 * applies on its own when a lot is about to expire).
 *
 * The window is half-open: active from [startsAt] (included) to [endsAt] (excluded), so two
 * back-to-back campaigns never overlap by one instant.
 *
 * @param storeId null = every store
 */
data class Campaign(
    val id: UUID,
    val name: String,
    val productId: UUID,
    val storeId: UUID?,
    val discount: Discount,
    val startsAt: Instant,
    val endsAt: Instant,
) {
    init {
        if (name.isBlank()) throw CatalogException.InvalidCampaign("name is required")
        if (!endsAt.isAfter(startsAt)) throw CatalogException.InvalidCampaign("campaign must end after it starts")
    }

    fun appliesTo(storeId: UUID, productId: UUID): Boolean =
        this.productId == productId && (this.storeId == null || this.storeId == storeId)

    fun isActiveAt(now: Instant): Boolean = !now.isBefore(startsAt) && now.isBefore(endsAt)
}
