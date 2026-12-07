package com.quickdrop.catalog.domain

import java.math.BigDecimal

/**
 * Money as a whole number of euro cents (golden rule 3: never Double for money).
 *
 * A value class: at runtime it is a plain `long`, but the compiler will not let you pass a
 * quantity or a percent where a price is expected.
 */
@JvmInline
value class Cents(val value: Long) : Comparable<Cents> {
    init {
        if (value < 0) throw CatalogException.InvalidPrice("price cannot be negative: $value")
    }

    /**
     * [percent] % off, rounded DOWN to the cent: 1.99 € − 30 % = 1.393 € → 1.39 €.
     * The customer never pays a fraction of a cent, and the rule is the same on every machine.
     */
    fun percentOff(percent: Int): Cents {
        if (percent !in 0..100) throw CatalogException.InvalidPrice("percent must be 0..100, was $percent")
        return Cents(value * (100 - percent) / 100)
    }

    override fun compareTo(other: Cents): Int = value.compareTo(other.value)

    /** "2.49 €" in logs and test failures. */
    override fun toString(): String = "%d.%02d €".format(value / 100, value % 100)

    companion object {
        /** Cents.of("2.49") == Cents(249). Handy in tests and seed data; rejects "2.499". */
        fun of(euros: String): Cents = try {
            Cents(BigDecimal(euros).movePointRight(2).longValueExact())
        } catch (e: ArithmeticException) {
            throw CatalogException.InvalidPrice("not a whole number of cents: $euros")
        } catch (e: NumberFormatException) {
            throw CatalogException.InvalidPrice("not a price: $euros")
        }
    }
}
