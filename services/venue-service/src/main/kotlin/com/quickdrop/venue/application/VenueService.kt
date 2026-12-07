package com.quickdrop.venue.application

import com.quickdrop.venue.domain.Cents
import com.quickdrop.venue.domain.GeoPoint
import com.quickdrop.venue.domain.MenuItem
import com.quickdrop.venue.domain.StaffEmail
import com.quickdrop.venue.domain.Venue
import java.util.UUID

/** A restaurant with its whole menu (available dishes and sold-out ones). */
data class VenueMenu(val venue: Venue, val items: List<MenuItem>)

/** What order-service needs at checkout: the restaurant as it is now, and the dishes asked for. */
data class MenuQuote(val venue: Venue, val items: List<MenuItem>)

data class NewVenue(val name: String, val cuisine: String, val address: String, val location: GeoPoint, val prepMinutes: Int)
data class NewMenuItem(val name: String, val description: String, val category: String, val price: Cents)

/**
 * The venue use cases. Ownership lives HERE, not in the web layer (golden rule 6): a VENUE user
 * may change only the restaurants they work at; ADMIN may change any.
 */
class VenueService(
    private val venues: VenueRepository,
    private val menus: MenuRepository,
    private val staff: StaffRepository,
    private val newId: () -> UUID = UUID::randomUUID,
) {
    /** Every restaurant, open ones first. Customers see closed ones greyed out. */
    fun venues(): List<Venue> = venues.all().sortedWith(compareBy<Venue>({ !it.open }, { it.name }))

    fun venueWithMenu(id: UUID): VenueMenu {
        val venue = venue(id)
        return VenueMenu(venue, menus.menu(id).sortedWith(compareBy({ it.category }, { it.name })))
    }

    /**
     * The restaurants the caller may manage. First claims any invite sent to the caller's email:
     * only for a VENUE user whose email Keycloak has verified, so nobody can claim a restaurant by
     * typing someone else's address into their profile. ADMIN manages every restaurant.
     */
    fun myVenues(actor: Actor): List<Venue> {
        if (actor.isAdmin) return venues()
        if (!actor.isVenueStaff) return emptyList()
        if (actor.emailVerified && actor.email != null) {
            staff.redeemInvites(StaffEmail.of(actor.email), actor.userId)
        }
        val mine = staff.venuesOf(actor.userId)
        return venues().filter { it.id in mine }
    }

    fun createVenue(actor: Actor, v: NewVenue): Venue {
        if (!actor.isAdmin) throw AdminOnlyException("add a restaurant")
        val venue = Venue(newId(), v.name.trim(), v.cuisine.trim(), v.address.trim(), v.location, open = false, prepMinutes = v.prepMinutes)
        venues.insert(venue)
        return venue
    }

    /** The kitchen opens or closes for orders. */
    fun setOpen(actor: Actor, venueId: UUID, open: Boolean): Venue {
        val venue = manageable(actor, venueId)
        if (venue.open == open) return venue
        return venues.update(venue.copy(open = open))
    }

    fun invite(actor: Actor, venueId: UUID, email: String) {
        manageable(actor, venueId)
        staff.invite(venueId, StaffEmail.of(email))
    }

    fun addMenuItem(actor: Actor, venueId: UUID, item: NewMenuItem): MenuItem {
        manageable(actor, venueId)
        val created = MenuItem(newId(), venueId, item.name.trim(), item.description.trim(), item.category.trim(), item.price, available = true)
        menus.insert(created)
        return created
    }

    /** New price and/or sold out / back in stock. Null means "leave as it is". */
    fun updateMenuItem(actor: Actor, venueId: UUID, itemId: UUID, price: Cents?, available: Boolean?): MenuItem {
        manageable(actor, venueId)
        val item = menus.find(venueId, itemId) ?: throw MenuItemNotFoundException(itemId)
        val changed = item.copy(price = price ?: item.price, available = available ?: item.available)
        return if (changed == item) item else menus.update(changed)
    }

    /**
     * Checkout support for order-service: the restaurant (open or not, where it is) and the asked
     * dishes with their current price and availability. Dishes that are not on this restaurant's
     * menu are left out; order-service decides what that means for the order.
     */
    fun quote(venueId: UUID, itemIds: Collection<UUID>): MenuQuote {
        require(itemIds.size <= MAX_QUOTE_ITEMS) { "at most $MAX_QUOTE_ITEMS items per quote" }
        val venue = venue(venueId)
        return MenuQuote(venue, if (itemIds.isEmpty()) emptyList() else menus.items(venueId, itemIds.toSet()))
    }

    private fun venue(id: UUID): Venue = venues.find(id) ?: throw VenueNotFoundException(id)

    private fun manageable(actor: Actor, venueId: UUID): Venue {
        val venue = venue(venueId)
        val allowed = actor.isAdmin || (actor.isVenueStaff && venueId in staff.venuesOf(actor.userId))
        if (!allowed) throw NotStaffException(venueId)
        return venue
    }

    companion object {
        const val MAX_QUOTE_ITEMS = 100
    }
}
