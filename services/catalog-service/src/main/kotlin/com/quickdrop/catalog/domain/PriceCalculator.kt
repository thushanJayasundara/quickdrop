package com.quickdrop.catalog.domain

import java.time.Instant

enum class PriceSource { BASE, CAMPAIGN, MARKDOWN }

/** The price a customer pays right now, and why. */
data class Quote(val price: Cents, val source: PriceSource, val label: String)

/**
 * Picks the selling price. The rule, in one line: **the lowest price wins, discounts never stack.**
 *
 *     base 2.49 €  ─┐
 *     campaign −20 % → 1.99 € ─┼──▶ lowest = 1.74 € (markdown)
 *     markdown −30 % → 1.74 € ─┘
 *
 * Stacking (−20 % then −30 % = −44 %) is how margins disappear by accident, so it is not allowed.
 * On a tie the earlier source wins (base, then campaign, then markdown), so the label shown to the
 * customer does not flip between equal prices.
 */
object PriceCalculator {
    /** Nothing is ever sold for free, even 90 % off a 5-cent item. */
    val MIN_PRICE = Cents(1)

    fun quote(base: Cents, campaigns: List<Campaign>, markdowns: List<Markdown>, now: Instant): Quote {
        val candidates = buildList {
            add(Quote(base, PriceSource.BASE, "base price"))
            campaigns.filter { it.isActiveAt(now) }.forEach {
                add(Quote(it.discount.applyTo(base), PriceSource.CAMPAIGN, "campaign: ${it.name}"))
            }
            markdowns.filter { it.isActiveAt(now) }.forEach {
                add(Quote(base.percentOff(it.percent), PriceSource.MARKDOWN, "markdown −${it.percent} % (near expiry)"))
            }
        }
        // minWith keeps the FIRST of equal minimums: that gives the tie-break described above.
        val best = candidates.minWith(compareBy { it.price })
        return if (best.price < MIN_PRICE) best.copy(price = MIN_PRICE) else best
    }
}
