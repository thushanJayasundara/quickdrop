package com.quickdrop.venue.domain

/**
 * Money as whole euro cents (golden rule 3: never Double for money). A value class: a plain
 * `long` at runtime, but a quantity can never be passed where a price is expected.
 */
@JvmInline
value class Cents(val value: Long) : Comparable<Cents> {
    init {
        if (value < 0) throw VenueException.InvalidPrice("price cannot be negative: $value")
    }

    override fun compareTo(other: Cents): Int = value.compareTo(other.value)

    /** "12.90 €" in logs and test failures. */
    override fun toString(): String = "%d.%02d €".format(value / 100, value % 100)
}
