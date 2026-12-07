package com.quickdrop.order.adapter.out.persistence

import com.quickdrop.order.application.ConcurrentChangeException
import com.quickdrop.order.application.OrderExistsException
import com.quickdrop.order.application.OrderNotFoundException
import com.quickdrop.order.application.OrderRepository
import com.quickdrop.order.application.OutboxEvent
import com.quickdrop.order.domain.CancelledBy
import com.quickdrop.order.domain.Cents
import com.quickdrop.order.domain.CourierInfo
import com.quickdrop.order.domain.CourierStatus
import com.quickdrop.order.domain.DeliveryAddress
import com.quickdrop.order.domain.GeoPoint
import com.quickdrop.order.domain.OrderLine
import com.quickdrop.order.domain.OrderStatus
import com.quickdrop.order.domain.RestaurantOrder
import com.quickdrop.order.domain.VenueSnapshot
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Timestamp
import java.sql.Types
import java.util.UUID

/**
 * Orders on Postgres with plain JDBC. Every write saves the order, its status history row and its
 * outbox events in ONE transaction: an order never changes without its event, or the other way round.
 */
class PostgresOrderRepository(private val db: Database) : OrderRepository {

    override fun create(order: RestaurantOrder, events: List<OutboxEvent>, by: String) {
        try {
            db.transaction { c ->
                c.prepareStatement(
                    """INSERT INTO orders (id, customer_id, venue_id, venue_name, pickup_lat, pickup_lng, prep_minutes,
                           delivery_address, delivery_lat, delivery_lng, distance_m, status, subtotal_cents, delivery_fee_cents,
                           total_cents, created_at, updated_at, version)
                       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                ).use { st ->
                    val o = order
                    st.setObject(1, o.id); st.setString(2, o.customerId); st.setObject(3, o.venue.id); st.setString(4, o.venue.name)
                    st.setDouble(5, o.venue.location.lat); st.setDouble(6, o.venue.location.lng); st.setInt(7, o.venue.prepMinutes)
                    st.setString(8, o.delivery.address); st.setDouble(9, o.delivery.location.lat); st.setDouble(10, o.delivery.location.lng)
                    st.setInt(11, o.distanceMeters); st.setString(12, o.status.name)
                    st.setLong(13, o.subtotal.value); st.setLong(14, o.deliveryFee.value); st.setLong(15, o.total.value)
                    st.setTimestamp(16, Timestamp.from(o.createdAt)); st.setTimestamp(17, Timestamp.from(o.updatedAt)); st.setInt(18, o.version)
                    st.executeUpdate()
                }
                c.prepareStatement(
                    "INSERT INTO order_lines (order_id, line_no, menu_item_id, name_snapshot, unit_price_cents, quantity) VALUES (?, ?, ?, ?, ?, ?)",
                ).use { st ->
                    order.lines.forEachIndexed { i, l ->
                        st.setObject(1, order.id); st.setInt(2, i + 1); st.setObject(3, l.menuItemId); st.setString(4, l.name)
                        st.setLong(5, l.unitPrice.value); st.setInt(6, l.quantity); st.addBatch()
                    }
                    st.executeBatch()
                }
                history(c, order, by)
                events.forEach { insertEvent(c, it) }
            }
        } catch (e: SQLException) {
            if (e.sqlState == "23505") throw OrderExistsException(order.id) // primary key taken: a retried checkout
            throw e
        }
    }

    override fun find(id: UUID): RestaurantOrder? = db.read { c -> load(c, "WHERE id = ?", listOf(id)).firstOrNull() }

    override fun update(order: RestaurantOrder, events: List<OutboxEvent>, by: String, processedEventId: UUID?): RestaurantOrder = db.transaction { c ->
        // lock the row and read the status we are moving away from (for the history)
        val before = c.prepareStatement("SELECT status FROM orders WHERE id = ? FOR UPDATE").use { st ->
            st.setObject(1, order.id)
            st.executeQuery().use { rs -> if (rs.next()) OrderStatus.valueOf(rs.getString(1)) else null }
        } ?: throw OrderNotFoundException(order.id)

        val rows = c.prepareStatement(
            """UPDATE orders SET status = ?, cancel_reason = ?, cancelled_by = ?, courier_id = ?, courier_status = ?,
                      courier_eta_seconds = ?, accepted_at = ?, updated_at = ?, version = version + 1
                WHERE id = ? AND version = ?""",
        ).use { st ->
            st.setString(1, order.status.name)
            st.setString(2, order.cancelReason)
            st.setString(3, order.cancelledBy?.name)
            st.setString(4, order.courier?.courierId)
            st.setString(5, order.courier?.status?.name)
            if (order.courier?.etaSeconds != null) st.setInt(6, order.courier.etaSeconds) else st.setNull(6, Types.INTEGER)
            st.setTimestamp(7, order.acceptedAt?.let(Timestamp::from))
            st.setTimestamp(8, Timestamp.from(order.updatedAt))
            st.setObject(9, order.id); st.setInt(10, order.version)
            st.executeUpdate()
        }
        if (rows == 0) throw ConcurrentChangeException(order.id)
        if (before != order.status) history(c, order, by)
        events.forEach { insertEvent(c, it) }
        if (processedEventId != null) markProcessed(c, processedEventId)
        order.copy(version = order.version + 1)
    }

    override fun isProcessed(eventId: UUID): Boolean = db.read { c ->
        c.prepareStatement("SELECT 1 FROM processed_events WHERE event_id = ?").use { st ->
            st.setObject(1, eventId); st.executeQuery().use { it.next() }
        }
    }

    override fun markProcessed(eventId: UUID) {
        db.transaction { c -> markProcessed(c, eventId) }
    }

    private fun markProcessed(c: Connection, eventId: UUID) {
        c.prepareStatement("INSERT INTO processed_events (event_id, processed_at) VALUES (?, now()) ON CONFLICT DO NOTHING").use { st ->
            st.setObject(1, eventId); st.executeUpdate()
        }
    }

    override fun byCustomer(customerId: String, limit: Int): List<RestaurantOrder> =
        db.read { c -> load(c, "WHERE customer_id = ? ORDER BY created_at DESC LIMIT ?", listOf(customerId, limit)) }

    override fun byVenue(venueId: UUID, statuses: Set<OrderStatus>, limit: Int): List<RestaurantOrder> = db.read { c ->
        load(c, "WHERE venue_id = ? AND status = ANY (?) ORDER BY created_at, id LIMIT ?", listOf(venueId, statuses.map { it.name }, limit))
    }

    // ------------------------------------------------------------------ helpers

    /** Orders matching [where], then all their lines in ONE more query (no N+1). */
    private fun load(c: Connection, where: String, args: List<Any>): List<RestaurantOrder> {
        val heads = c.prepareStatement("SELECT * FROM orders $where").use { st ->
            args.forEachIndexed { i, a ->
                if (a is List<*>) st.setArray(i + 1, c.createArrayOf("text", a.toTypedArray())) else st.setObject(i + 1, a)
            }
            st.executeQuery().use { rs -> generateSequence { if (rs.next()) head(rs) else null }.toList() }
        }
        if (heads.isEmpty()) return emptyList()
        val lines = c.prepareStatement("SELECT * FROM order_lines WHERE order_id = ANY (?) ORDER BY order_id, line_no").use { st ->
            st.setArray(1, c.createArrayOf("uuid", heads.map { it.id }.toTypedArray()))
            st.executeQuery().use { rs ->
                generateSequence {
                    if (!rs.next()) null
                    else rs.getObject("order_id", UUID::class.java) to OrderLine(
                        rs.getObject("menu_item_id", UUID::class.java), rs.getString("name_snapshot"),
                        Cents(rs.getLong("unit_price_cents")), rs.getInt("quantity"),
                    )
                }.groupBy({ it.first }, { it.second })
            }
        }
        return heads.map { it.copy(lines = lines[it.id].orEmpty()) }
    }

    private fun head(rs: ResultSet): RestaurantOrder {
        val courierId = rs.getString("courier_id")
        return RestaurantOrder(
            id = rs.getObject("id", UUID::class.java),
            customerId = rs.getString("customer_id"),
            venue = VenueSnapshot(
                rs.getObject("venue_id", UUID::class.java), rs.getString("venue_name"),
                GeoPoint(rs.getDouble("pickup_lat"), rs.getDouble("pickup_lng")),
                open = true, // the snapshot was taken while it was open; not tracked afterwards
                prepMinutes = rs.getInt("prep_minutes"),
            ),
            delivery = DeliveryAddress(rs.getString("delivery_address"), GeoPoint(rs.getDouble("delivery_lat"), rs.getDouble("delivery_lng"))),
            lines = emptyList(),
            distanceMeters = rs.getInt("distance_m"),
            deliveryFee = Cents(rs.getLong("delivery_fee_cents")),
            status = OrderStatus.valueOf(rs.getString("status")),
            createdAt = rs.getTimestamp("created_at").toInstant(),
            updatedAt = rs.getTimestamp("updated_at").toInstant(),
            acceptedAt = rs.getTimestamp("accepted_at")?.toInstant(),
            cancelReason = rs.getString("cancel_reason"),
            cancelledBy = rs.getString("cancelled_by")?.let(CancelledBy::valueOf),
            courier = courierId?.let {
                CourierInfo(it, CourierStatus.valueOf(rs.getString("courier_status")), rs.getInt("courier_eta_seconds").takeIf { !rs.wasNull() })
            },
            version = rs.getInt("version"),
        )
    }

    private fun history(c: Connection, order: RestaurantOrder, by: String) {
        c.prepareStatement("INSERT INTO order_status_history (order_id, status, changed_by, changed_at) VALUES (?, ?, ?, ?)").use { st ->
            st.setObject(1, order.id); st.setString(2, order.status.name); st.setString(3, by); st.setTimestamp(4, Timestamp.from(order.updatedAt))
            st.executeUpdate()
        }
    }

    private fun insertEvent(c: Connection, e: OutboxEvent) {
        c.prepareStatement(
            "INSERT INTO outbox (id, aggregate_type, aggregate_id, event_type, payload, created_at) VALUES (?, ?, ?, ?, ?::jsonb, ?)",
        ).use { st ->
            st.setObject(1, e.id); st.setString(2, e.aggregateType); st.setString(3, e.aggregateId); st.setString(4, e.eventType)
            st.setString(5, e.payload); st.setTimestamp(6, Timestamp.from(e.createdAt))
            st.executeUpdate()
        }
    }

}
