package com.quickdrop.venue.domain

/**
 * The address a staff invite is sent to. Compared case-insensitively ("Veeti@Example.com" is the
 * same person as "veeti@example.com"), so it is stored in one normal form.
 */
@JvmInline
value class StaffEmail private constructor(val value: String) {
    companion object {
        private val SHAPE = Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")

        fun of(raw: String): StaffEmail {
            val normal = raw.trim().lowercase()
            if (normal.length > 254 || !SHAPE.matches(normal)) throw VenueException.InvalidEmail("not an email address: '$raw'")
            return StaffEmail(normal)
        }
    }
}
