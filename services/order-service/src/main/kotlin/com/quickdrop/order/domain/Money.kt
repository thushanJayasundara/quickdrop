package com.quickdrop.order.domain

/** Money as whole euro cents (golden rule 3: never Double for money). */
@JvmInline
value class Cents(val value: Long) : Comparable<Cents> {
    init {
        require(value >= 0) { "money cannot be negative: $value" }
    }

    operator fun plus(other: Cents) = Cents(value + other.value)
    operator fun times(quantity: Int) = Cents(value * quantity)
    override fun compareTo(other: Cents): Int = value.compareTo(other.value)
    override fun toString(): String = "%d.%02d €".format(value / 100, value % 100)

    companion object {
        val ZERO = Cents(0)
    }
}
