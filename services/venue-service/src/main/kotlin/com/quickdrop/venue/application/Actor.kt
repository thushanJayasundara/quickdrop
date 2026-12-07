package com.quickdrop.venue.application

/**
 * Who is calling, as the core needs it: built by the adapters from a verified Keycloak token.
 * Kept free of any JWT type so the rules below are plain, testable code.
 */
data class Actor(
    val userId: String,
    val email: String?,
    val emailVerified: Boolean,
    val roles: Set<String>,
) {
    val isAdmin: Boolean get() = ADMIN in roles
    val isVenueStaff: Boolean get() = VENUE in roles

    companion object {
        const val ADMIN = "ADMIN"
        const val VENUE = "VENUE"
    }
}
