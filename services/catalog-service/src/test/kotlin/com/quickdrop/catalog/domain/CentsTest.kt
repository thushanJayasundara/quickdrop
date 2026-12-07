package com.quickdrop.catalog.domain

import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class CentsTest {
    @ParameterizedTest(name = "{0} cents − {1} % = {2} cents")
    @CsvSource(
        "199, 30, 139",   // 139.3 → rounded down
        "249, 20, 199",   // 199.2 → rounded down
        "100, 50, 50",
        "5, 90, 0",       // the calculator lifts this to its 1-cent minimum
        "249, 0, 249",
        "249, 100, 0",
    )
    fun `percent off rounds down to the cent`(price: Long, percent: Int, expected: Long) {
        assertEquals(Cents(expected), Cents(price).percentOff(percent))
    }

    @Test
    fun `parses euros exactly and refuses fractions of a cent`() {
        assertEquals(Cents(249), Cents.of("2.49"))
        assertEquals(Cents(300), Cents.of("3"))
        assertFailsWith<CatalogException.InvalidPrice> { Cents.of("2.499") }
        assertFailsWith<CatalogException.InvalidPrice> { Cents.of("two euros") }
    }

    @Test
    fun `no negative money`() {
        assertFailsWith<CatalogException.InvalidPrice> { Cents(-1) }
        assertFailsWith<CatalogException.InvalidPrice> { Cents(100).percentOff(101) }
    }

    @Test
    fun `prints as euros`() {
        assertEquals("2.09 €", Cents(209).toString())
    }
}
