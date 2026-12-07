package com.quickdrop.venue.domain

/**
 * A business rule was broken. The REST adapter maps it to 422; nothing here knows about HTTP.
 * Sealed: a `when` over it must handle every case.
 */
sealed class VenueException(message: String) : RuntimeException(message) {
    class InvalidPrice(message: String) : VenueException(message)
    class InvalidLocation(message: String) : VenueException(message)
    class InvalidVenue(message: String) : VenueException(message)
    class InvalidMenuItem(message: String) : VenueException(message)
    class InvalidEmail(message: String) : VenueException(message)
}
