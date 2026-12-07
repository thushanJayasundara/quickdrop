package com.quickdrop.venue.domain

import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class DomainTest {
    private val here = GeoPoint(60.2925, 25.044)
    private fun venue(name: String = "Kuja Burger", prep: Int = 15) =
        Venue(UUID.randomUUID(), name, "burgers", "Tikkurilantie 1, Vantaa", here, open = true, prepMinutes = prep)
    private fun dish(cents: Long, name: String = "Cheeseburger") =
        MenuItem(UUID.randomUUID(), UUID.randomUUID(), name, "", "burgers", Cents(cents), available = true)

    @Test
    fun `money is never negative and prints as euros`() {
        assertFailsWith<VenueException.InvalidPrice> { Cents(-1) }
        assertEquals("12.90 €", Cents(1290).toString())
    }

    @Test
    fun `a location must be on Earth`() {
        assertFailsWith<VenueException.InvalidLocation> { GeoPoint(91.0, 25.0) }
        assertFailsWith<VenueException.InvalidLocation> { GeoPoint(60.0, 181.0) }
        assertFailsWith<VenueException.InvalidLocation> { GeoPoint(Double.NaN, 25.0) }
    }

    @Test
    fun `a restaurant needs a name and a sensible preparation time`() {
        assertFailsWith<VenueException.InvalidVenue> { venue(name = " ") }
        assertFailsWith<VenueException.InvalidVenue> { venue(prep = 0) }
        assertFailsWith<VenueException.InvalidVenue> { venue(prep = 121) }
        assertEquals(15, venue().prepMinutes)
    }

    @Test
    fun `a dish costs between one cent and a thousand euros`() {
        assertFailsWith<VenueException.InvalidPrice> { dish(0) }
        assertFailsWith<VenueException.InvalidPrice> { dish(100_001) }
        assertFailsWith<VenueException.InvalidMenuItem> { dish(990, name = "") }
        assertEquals(Cents(100_000), dish(100_000).price)
    }

    @Test
    fun `staff emails are compared case-insensitively`() {
        assertEquals(StaffEmail.of("veeti@example.com"), StaffEmail.of("  Veeti@Example.COM "))
        assertFailsWith<VenueException.InvalidEmail> { StaffEmail.of("not an email") }
        assertFailsWith<VenueException.InvalidEmail> { StaffEmail.of("a@b") }
    }
}
