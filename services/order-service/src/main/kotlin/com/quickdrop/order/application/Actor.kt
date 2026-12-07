package com.quickdrop.order.application

/**
 * Who is calling, built by the web adapter from a verified Keycloak token.
 *
 * [credentials] is the caller's own token, opaque to the core: it is only passed on to
 * venue-service, so venue-service checks the real person ("does Veeti work at Kuja Burger?"),
 * not order-service. toString never prints it.
 */
class Actor(val userId: String, val roles: Set<String>, val credentials: String) {
    val isAdmin: Boolean get() = ADMIN in roles
    val isCustomer: Boolean get() = CUSTOMER in roles
    val isVenueStaff: Boolean get() = VENUE in roles

    override fun toString() = "Actor($userId, $roles)"

    companion object {
        const val ADMIN = "ADMIN"
        const val CUSTOMER = "CUSTOMER"
        const val VENUE = "VENUE"
    }
}
