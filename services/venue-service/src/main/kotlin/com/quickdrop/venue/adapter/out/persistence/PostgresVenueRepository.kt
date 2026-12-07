package com.quickdrop.venue.adapter.out.persistence

import com.quickdrop.venue.application.ConcurrentChangeException
import com.quickdrop.venue.application.MenuItemNotFoundException
import com.quickdrop.venue.application.MenuRepository
import com.quickdrop.venue.application.StaffRepository
import com.quickdrop.venue.application.VenueNotFoundException
import com.quickdrop.venue.application.VenueRepository
import com.quickdrop.venue.domain.Cents
import com.quickdrop.venue.domain.GeoPoint
import com.quickdrop.venue.domain.MenuItem
import com.quickdrop.venue.domain.StaffEmail
import com.quickdrop.venue.domain.Venue
import java.sql.Connection
import java.sql.ResultSet
import java.util.UUID

/**
 * All three driven ports on Postgres with plain JDBC. Updates use the version column:
 * `WHERE id = ? AND version = ?` matches nothing if someone saved in between, and then we know.
 */
class PostgresVenueRepository(private val db: Database) : VenueRepository, MenuRepository, StaffRepository {

    // ------------------------------------------------------------------ venues

    override fun all(): List<Venue> = db.read { c -> c.query("SELECT $VENUE_COLS FROM venues ORDER BY name") { it.venue() } }

    override fun find(id: UUID): Venue? =
        db.read { c -> c.query("SELECT $VENUE_COLS FROM venues WHERE id = ?", id) { it.venue() }.firstOrNull() }

    override fun insert(venue: Venue) {
        db.transaction { c ->
            c.prepareStatement(
                "INSERT INTO venues (id, name, cuisine, address, lat, lng, is_open, prep_minutes, version) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
            ).use { st ->
                st.setObject(1, venue.id); st.setString(2, venue.name); st.setString(3, venue.cuisine); st.setString(4, venue.address)
                st.setDouble(5, venue.location.lat); st.setDouble(6, venue.location.lng)
                st.setBoolean(7, venue.open); st.setInt(8, venue.prepMinutes); st.setInt(9, venue.version)
                st.executeUpdate()
            }
        }
    }

    override fun update(venue: Venue): Venue = db.transaction { c ->
        val rows = c.prepareStatement(
            """UPDATE venues SET name = ?, cuisine = ?, address = ?, lat = ?, lng = ?, is_open = ?, prep_minutes = ?,
                      version = version + 1, updated_at = now()
                WHERE id = ? AND version = ?""",
        ).use { st ->
            st.setString(1, venue.name); st.setString(2, venue.cuisine); st.setString(3, venue.address)
            st.setDouble(4, venue.location.lat); st.setDouble(5, venue.location.lng)
            st.setBoolean(6, venue.open); st.setInt(7, venue.prepMinutes)
            st.setObject(8, venue.id); st.setInt(9, venue.version)
            st.executeUpdate()
        }
        if (rows == 0) {
            if (c.query("SELECT 1 FROM venues WHERE id = ?", venue.id) { true }.isEmpty()) throw VenueNotFoundException(venue.id)
            throw ConcurrentChangeException("venue ${venue.id}")
        }
        venue.copy(version = venue.version + 1)
    }

    // ------------------------------------------------------------------ menu

    override fun menu(venueId: UUID): List<MenuItem> =
        db.read { c -> c.query("SELECT $ITEM_COLS FROM menu_items WHERE venue_id = ? ORDER BY category, name", venueId) { it.item() } }

    override fun items(venueId: UUID, ids: Collection<UUID>): List<MenuItem> = db.read { c ->
        c.prepareStatement("SELECT $ITEM_COLS FROM menu_items WHERE venue_id = ? AND id = ANY (?)").use { st ->
            st.setObject(1, venueId)
            st.setArray(2, c.createArrayOf("uuid", ids.toTypedArray()))
            st.executeQuery().use { rs -> generateSequence { if (rs.next()) rs.item() else null }.toList() }
        }
    }

    override fun find(venueId: UUID, itemId: UUID): MenuItem? = db.read { c ->
        c.query("SELECT $ITEM_COLS FROM menu_items WHERE venue_id = ? AND id = ?", venueId, itemId) { it.item() }.firstOrNull()
    }

    override fun insert(item: MenuItem) {
        db.transaction { c ->
            c.prepareStatement(
                "INSERT INTO menu_items (id, venue_id, name, description, category, price_cents, available, version) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
            ).use { st ->
                st.setObject(1, item.id); st.setObject(2, item.venueId); st.setString(3, item.name); st.setString(4, item.description)
                st.setString(5, item.category); st.setLong(6, item.price.value); st.setBoolean(7, item.available); st.setInt(8, item.version)
                st.executeUpdate()
            }
        }
    }

    override fun update(item: MenuItem): MenuItem = db.transaction { c ->
        val rows = c.prepareStatement(
            """UPDATE menu_items SET name = ?, description = ?, category = ?, price_cents = ?, available = ?,
                      version = version + 1, updated_at = now()
                WHERE id = ? AND venue_id = ? AND version = ?""",
        ).use { st ->
            st.setString(1, item.name); st.setString(2, item.description); st.setString(3, item.category)
            st.setLong(4, item.price.value); st.setBoolean(5, item.available)
            st.setObject(6, item.id); st.setObject(7, item.venueId); st.setInt(8, item.version)
            st.executeUpdate()
        }
        if (rows == 0) {
            if (c.query("SELECT 1 FROM menu_items WHERE id = ? AND venue_id = ?", item.id, item.venueId) { true }.isEmpty()) {
                throw MenuItemNotFoundException(item.id)
            }
            throw ConcurrentChangeException("menu item ${item.id}")
        }
        item.copy(version = item.version + 1)
    }

    // ------------------------------------------------------------------ staff

    override fun venuesOf(userId: String): Set<UUID> =
        db.read { c -> c.query("SELECT venue_id FROM venue_staff WHERE user_id = ?", userId) { it.getObject(1, UUID::class.java) }.toSet() }

    override fun invite(venueId: UUID, email: StaffEmail) {
        db.transaction { c ->
            c.prepareStatement("INSERT INTO venue_invites (venue_id, email) VALUES (?, ?) ON CONFLICT DO NOTHING").use { st ->
                st.setObject(1, venueId); st.setString(2, email.value); st.executeUpdate()
            }
        }
    }

    /** Invites → staff links in ONE transaction: never a moment with both, or neither. */
    override fun redeemInvites(email: StaffEmail, userId: String): Int = db.transaction { c ->
        c.prepareStatement(
            """INSERT INTO venue_staff (venue_id, user_id)
               SELECT venue_id, ? FROM venue_invites WHERE email = ?
               ON CONFLICT DO NOTHING""",
        ).use { st -> st.setString(1, userId); st.setString(2, email.value); st.executeUpdate() }
        c.prepareStatement("DELETE FROM venue_invites WHERE email = ?").use { st -> st.setString(1, email.value); st.executeUpdate() }
    }

    // ------------------------------------------------------------------ mapping

    private fun ResultSet.venue() = Venue(
        id = getObject("id", UUID::class.java), name = getString("name"), cuisine = getString("cuisine"),
        address = getString("address"), location = GeoPoint(getDouble("lat"), getDouble("lng")),
        open = getBoolean("is_open"), prepMinutes = getInt("prep_minutes"), version = getInt("version"),
    )

    private fun ResultSet.item() = MenuItem(
        id = getObject("id", UUID::class.java), venueId = getObject("venue_id", UUID::class.java), name = getString("name"),
        description = getString("description"), category = getString("category"), price = Cents(getLong("price_cents")),
        available = getBoolean("available"), version = getInt("version"),
    )

    private fun <T> Connection.query(sql: String, vararg args: Any, map: (ResultSet) -> T): List<T> =
        prepareStatement(sql).use { st ->
            args.forEachIndexed { i, a -> st.setObject(i + 1, a) }
            st.executeQuery().use { rs -> generateSequence { if (rs.next()) map(rs) else null }.toList() }
        }

    private companion object {
        const val VENUE_COLS = "id, name, cuisine, address, lat, lng, is_open, prep_minutes, version"
        const val ITEM_COLS = "id, venue_id, name, description, category, price_cents, available, version"
    }
}
