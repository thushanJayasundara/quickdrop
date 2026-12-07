package com.quickdrop.venue.application

import com.quickdrop.venue.domain.MenuItem
import com.quickdrop.venue.domain.StaffEmail
import com.quickdrop.venue.domain.Venue
import java.util.UUID

/** In-memory adapters with the same contract as Postgres (version checks included). */
class InMemoryVenues : VenueRepository, MenuRepository, StaffRepository {
    private val venues = linkedMapOf<UUID, Venue>()
    private val items = linkedMapOf<UUID, MenuItem>()
    private val staff = mutableSetOf<Pair<UUID, String>>()
    val invites = mutableSetOf<Pair<UUID, StaffEmail>>()

    override fun all() = venues.values.toList()
    override fun find(id: UUID) = venues[id]
    override fun insert(venue: Venue) { venues[venue.id] = venue }
    override fun update(venue: Venue): Venue {
        val stored = venues[venue.id] ?: throw VenueNotFoundException(venue.id)
        if (stored.version != venue.version) throw ConcurrentChangeException("venue ${venue.id}")
        return venue.copy(version = venue.version + 1).also { venues[it.id] = it }
    }

    override fun menu(venueId: UUID) = items.values.filter { it.venueId == venueId }
    override fun items(venueId: UUID, ids: Collection<UUID>) = items.values.filter { it.venueId == venueId && it.id in ids }
    override fun find(venueId: UUID, itemId: UUID) = items[itemId]?.takeIf { it.venueId == venueId }
    override fun insert(item: MenuItem) { items[item.id] = item }
    override fun update(item: MenuItem): MenuItem {
        val stored = items[item.id] ?: throw MenuItemNotFoundException(item.id)
        if (stored.version != item.version) throw ConcurrentChangeException("menu item ${item.id}")
        return item.copy(version = item.version + 1).also { items[it.id] = it }
    }

    override fun venuesOf(userId: String) = staff.filter { it.second == userId }.map { it.first }.toSet()
    override fun invite(venueId: UUID, email: StaffEmail) { invites += venueId to email }
    override fun redeemInvites(email: StaffEmail, userId: String): Int {
        val mine = invites.filter { it.second == email }
        mine.forEach { staff += it.first to userId }
        invites.removeAll(mine.toSet())
        return mine.size
    }

    fun addStaff(venueId: UUID, userId: String) { staff += venueId to userId }
}
