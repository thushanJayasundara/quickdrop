package com.quickdrop.venue.application

import com.quickdrop.venue.domain.MenuItem
import com.quickdrop.venue.domain.StaffEmail
import com.quickdrop.venue.domain.Venue
import java.util.UUID

/*
 * What the use cases need from the outside (driven ports). Postgres implements them in
 * production, in-memory fakes in the unit tests. Every update is version-checked: if somebody
 * saved the row since it was read, the update throws [ConcurrentChangeException] and nothing changes.
 */

interface VenueRepository {
    fun all(): List<Venue>
    fun find(id: UUID): Venue?
    fun insert(venue: Venue)
    /** Saves [venue] if the stored version is still venue.version; returns it with the new version. */
    fun update(venue: Venue): Venue
}

interface MenuRepository {
    fun menu(venueId: UUID): List<MenuItem>
    /** The given items of one restaurant; ids of other restaurants' dishes are left out. */
    fun items(venueId: UUID, ids: Collection<UUID>): List<MenuItem>
    fun find(venueId: UUID, itemId: UUID): MenuItem?
    fun insert(item: MenuItem)
    fun update(item: MenuItem): MenuItem
}

/**
 * Who works where. Staff are Keycloak user ids; invites are emails waiting to be claimed.
 * [redeemInvites] turns every invite for [email] into a staff link for [userId], in one transaction.
 */
interface StaffRepository {
    fun venuesOf(userId: String): Set<UUID>
    fun invite(venueId: UUID, email: StaffEmail)
    fun redeemInvites(email: StaffEmail, userId: String): Int
}

class VenueNotFoundException(id: UUID) : RuntimeException("venue $id not found")
class MenuItemNotFoundException(id: UUID) : RuntimeException("menu item $id not found")
class ConcurrentChangeException(what: String) : RuntimeException("$what was changed by another request, reload and try again")
/** Logged in, but not allowed to manage this restaurant. */
class NotStaffException(venueId: UUID) : RuntimeException("you do not work at venue $venueId")
/** Only ADMIN may do this (for example add a new restaurant to the platform). */
class AdminOnlyException(action: String) : RuntimeException("only ADMIN can $action")
