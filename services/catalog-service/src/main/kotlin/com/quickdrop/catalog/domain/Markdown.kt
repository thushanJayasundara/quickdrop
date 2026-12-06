package com.quickdrop.catalog.domain

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * "Dairy with 2 days or less left: −30 %". Rules can be tiered: add a second rule
 * "1 day or less: −50 %" and the deeper discount wins as the date gets closer.
 */
data class MarkdownRule(
    val category: String,
    val daysBeforeExpiry: Int,
    val discountPercent: Int,
) {
    init {
        if (category.isBlank()) throw CatalogException.InvalidMarkdownRule("category is required")
        if (daysBeforeExpiry < 0) throw CatalogException.InvalidMarkdownRule("days before expiry cannot be negative")
        if (discountPercent !in 1..Discount.MAX_PERCENT) {
            throw CatalogException.InvalidMarkdownRule("discount must be 1..${Discount.MAX_PERCENT} %")
        }
    }
}

/**
 * A markdown in force for one lot. It lasts until the end of the lot's best-before day, in the
 * store's time zone; after that inventory writes the lot off and the price goes back up.
 *
 * Simplification (see the README): the markdown lowers the price of the product in that store,
 * not of the one lot. A real store prints a markdown label on the item instead.
 */
data class Markdown(
    val lotId: UUID,
    val percent: Int,
    val validUntil: Instant,
) {
    fun isActiveAt(now: Instant): Boolean = now.isBefore(validUntil)
}

/** All markdown rules, answering "how much off for this lot, today?". */
class MarkdownPolicy(private val rules: List<MarkdownRule>) {

    /** The deepest discount among the rules that match, or null if no rule matches yet. */
    fun discountFor(category: String, daysLeft: Long): Int? =
        rules.filter { it.category == category && daysLeft <= it.daysBeforeExpiry }
            .maxOfOrNull { it.discountPercent }

    /**
     * The markdown for a lot that inventory says expires on [expiresOn], or null if none applies.
     * Already expired lots get no markdown: food past its date must not be sold at all.
     */
    fun markdownFor(product: Product, lotId: UUID, expiresOn: LocalDate, today: LocalDate, zone: ZoneId): Markdown? {
        val daysLeft = ChronoUnit.DAYS.between(today, expiresOn)
        if (daysLeft < 0) return null
        val percent = discountFor(product.category, daysLeft) ?: return null
        val endOfBestBeforeDay = expiresOn.plusDays(1).atStartOfDay(zone).toInstant()
        return Markdown(lotId, percent, endOfBestBeforeDay)
    }
}
