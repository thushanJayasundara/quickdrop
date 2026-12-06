package com.quickdrop.replenishment.adapter.out.persistence

import com.quickdrop.replenishment.application.ConcurrentChangeException
import com.quickdrop.replenishment.application.OutboxEvent
import com.quickdrop.replenishment.application.PolicyRepository
import com.quickdrop.replenishment.application.PurchaseOrderNotFoundException
import com.quickdrop.replenishment.application.PurchaseOrderRepository
import com.quickdrop.replenishment.application.SalesRepository
import com.quickdrop.replenishment.domain.DailySales
import com.quickdrop.replenishment.domain.PurchaseOrder
import com.quickdrop.replenishment.domain.PurchaseOrderStatus
import com.quickdrop.replenishment.domain.ReorderPolicy
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Types
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** One Postgres adapter for all three repository ports: they share one database (ADR 0008). */
class PostgresReplenishmentRepository(private val db: Database) :
    SalesRepository, PolicyRepository, PurchaseOrderRepository {

    // ---------------------------------------------------------------- sales

    override fun recordSale(eventId: UUID, storeId: UUID, productId: UUID, day: LocalDate, quantity: Int): Boolean =
        db.transaction { c ->
            // The primary key on event_id makes a duplicate insert do nothing: 0 rows = seen before.
            val fresh = c.prepareStatement(
                "INSERT INTO processed_events (event_id, processed_at) VALUES (?, now()) ON CONFLICT DO NOTHING",
            ).use { it.setObject(1, eventId); it.executeUpdate() } == 1
            if (fresh) {
                c.prepareStatement(
                    """INSERT INTO daily_sales (store_id, product_id, day, quantity) VALUES (?, ?, ?, ?)
                       ON CONFLICT (store_id, product_id, day) DO UPDATE SET quantity = daily_sales.quantity + EXCLUDED.quantity""",
                ).use {
                    it.setObject(1, storeId); it.setObject(2, productId); it.setObject(3, day); it.setInt(4, quantity)
                    it.executeUpdate()
                }
            }
            fresh
        }

    override fun history(storeId: UUID, productId: UUID, from: LocalDate, to: LocalDate): List<DailySales> =
        db.read { c ->
            c.prepareStatement(
                "SELECT day, quantity FROM daily_sales WHERE store_id = ? AND product_id = ? AND day BETWEEN ? AND ? ORDER BY day",
            ).use { st ->
                st.setObject(1, storeId); st.setObject(2, productId); st.setObject(3, from); st.setObject(4, to)
                st.executeQuery().use { rs ->
                    rs.map { DailySales(it.getObject("day", LocalDate::class.java), it.getInt("quantity")) }
                }
            }
        }

    // ---------------------------------------------------------------- policies

    override fun find(storeId: UUID, productId: UUID): ReorderPolicy? =
        db.read { c ->
            c.prepareStatement(
                """SELECT lead_time_days, review_period_days, service_level_z, pack_size, min_order_packs
                     FROM reorder_policies WHERE store_id = ? AND product_id = ?""",
            ).use { st ->
                st.setObject(1, storeId); st.setObject(2, productId)
                st.executeQuery().use { rs ->
                    if (!rs.next()) null else ReorderPolicy(
                        leadTimeDays = rs.getInt("lead_time_days"),
                        reviewPeriodDays = rs.getInt("review_period_days"),
                        serviceLevelZ = rs.getDouble("service_level_z"),
                        packSize = rs.getInt("pack_size"),
                        minOrderPacks = rs.getInt("min_order_packs"),
                    )
                }
            }
        }

    override fun save(storeId: UUID, productId: UUID, policy: ReorderPolicy) {
        db.transaction { c ->
            c.prepareStatement(
                """INSERT INTO reorder_policies (store_id, product_id, lead_time_days, review_period_days, service_level_z, pack_size, min_order_packs)
                   VALUES (?, ?, ?, ?, ?, ?, ?)
                   ON CONFLICT (store_id, product_id) DO UPDATE SET
                     lead_time_days = EXCLUDED.lead_time_days, review_period_days = EXCLUDED.review_period_days,
                     service_level_z = EXCLUDED.service_level_z, pack_size = EXCLUDED.pack_size,
                     min_order_packs = EXCLUDED.min_order_packs""",
            ).use {
                it.setObject(1, storeId); it.setObject(2, productId); it.setInt(3, policy.leadTimeDays)
                it.setInt(4, policy.reviewPeriodDays); it.setDouble(5, policy.serviceLevelZ)
                it.setInt(6, policy.packSize); it.setInt(7, policy.minOrderPacks)
                it.executeUpdate()
            }
        }
    }

    // ---------------------------------------------------------------- purchase orders

    override fun createSuggestion(po: PurchaseOrder, event: OutboxEvent): Boolean =
        db.transaction { c ->
            // The partial unique index (one SUGGESTED order per store and product) turns a second,
            // parallel suggestion into "0 rows inserted" instead of a duplicate order.
            val inserted = c.prepareStatement(
                """INSERT INTO purchase_orders (id, store_id, product_id, quantity, status, reason, decided_by,
                                                received_quantity, version, created_at, updated_at)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                   ON CONFLICT (store_id, product_id) WHERE status = 'SUGGESTED' DO NOTHING""",
            ).use { st ->
                st.setObject(1, po.id); st.setObject(2, po.storeId); st.setObject(3, po.productId)
                st.setInt(4, po.quantity); st.setString(5, po.status.name); st.setString(6, po.reason)
                st.setNullableString(7, po.decidedBy); st.setNullableInt(8, po.receivedQuantity)
                st.setInt(9, po.version); st.setObject(10, po.createdAt.utc()); st.setObject(11, po.updatedAt.utc())
                st.executeUpdate()
            } == 1
            if (inserted) insertEvent(c, event)
            inserted
        }

    override fun update(po: PurchaseOrder, event: OutboxEvent) {
        db.transaction { c ->
            // Optimistic locking: the row must still have the version we loaded (= new version - 1).
            val rows = c.prepareStatement(
                """UPDATE purchase_orders
                      SET quantity = ?, status = ?, decided_by = ?, received_quantity = ?, version = ?, updated_at = ?
                    WHERE id = ? AND version = ?""",
            ).use { st ->
                st.setInt(1, po.quantity); st.setString(2, po.status.name); st.setNullableString(3, po.decidedBy)
                st.setNullableInt(4, po.receivedQuantity); st.setInt(5, po.version); st.setObject(6, po.updatedAt.utc())
                st.setObject(7, po.id); st.setInt(8, po.version - 1)
                st.executeUpdate()
            }
            if (rows == 0) {
                if (findIn(c, po.id) == null) throw PurchaseOrderNotFoundException(po.id)
                throw ConcurrentChangeException(po.id)
            }
            insertEvent(c, event)
        }
    }

    override fun find(id: UUID): PurchaseOrder? = db.read { c -> findIn(c, id) }

    override fun openQuantity(storeId: UUID, productId: UUID): Int =
        db.read { c ->
            c.prepareStatement(
                """SELECT COALESCE(SUM(quantity), 0) FROM purchase_orders
                    WHERE store_id = ? AND product_id = ? AND status IN ('SUGGESTED', 'ORDERED')""",
            ).use { st ->
                st.setObject(1, storeId); st.setObject(2, productId)
                st.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
            }
        }

    override fun list(storeId: UUID, status: PurchaseOrderStatus?, limit: Int): List<PurchaseOrder> =
        db.read { c ->
            c.prepareStatement(
                """SELECT * FROM purchase_orders
                    WHERE store_id = ? AND (?::text IS NULL OR status = ?::text)
                    ORDER BY created_at DESC LIMIT ?""",
            ).use { st ->
                st.setObject(1, storeId); st.setNullableString(2, status?.name); st.setNullableString(3, status?.name)
                st.setInt(4, limit)
                st.executeQuery().use { rs -> rs.map { toPurchaseOrder(it) } }
            }
        }

    // ---------------------------------------------------------------- helpers

    private fun findIn(c: Connection, id: UUID): PurchaseOrder? =
        c.prepareStatement("SELECT * FROM purchase_orders WHERE id = ?").use { st ->
            st.setObject(1, id)
            st.executeQuery().use { rs -> if (rs.next()) toPurchaseOrder(rs) else null }
        }

    private fun insertEvent(c: Connection, e: OutboxEvent) {
        c.prepareStatement(
            """INSERT INTO outbox (id, aggregate_type, aggregate_id, event_type, payload, created_at)
               VALUES (?, ?, ?, ?, ?::jsonb, ?)""",
        ).use { st ->
            st.setObject(1, e.id); st.setString(2, e.aggregateType); st.setString(3, e.aggregateId)
            st.setString(4, e.eventType); st.setString(5, e.payload); st.setObject(6, e.createdAt.utc())
            st.executeUpdate()
        }
    }

    private fun toPurchaseOrder(rs: ResultSet) = PurchaseOrder(
        id = rs.getObject("id", UUID::class.java),
        storeId = rs.getObject("store_id", UUID::class.java),
        productId = rs.getObject("product_id", UUID::class.java),
        quantity = rs.getInt("quantity"),
        status = PurchaseOrderStatus.valueOf(rs.getString("status")),
        reason = rs.getString("reason"),
        decidedBy = rs.getString("decided_by"),
        receivedQuantity = rs.getObject("received_quantity") as Int?,
        version = rs.getInt("version"),
        createdAt = rs.getObject("created_at", OffsetDateTime::class.java).toInstant(),
        updatedAt = rs.getObject("updated_at", OffsetDateTime::class.java).toInstant(),
    )
}

// Small JDBC helpers, so the SQL above stays readable.

private fun Instant.utc(): OffsetDateTime = atOffset(ZoneOffset.UTC)

private fun java.sql.PreparedStatement.setNullableString(i: Int, v: String?) =
    if (v == null) setNull(i, Types.VARCHAR) else setString(i, v)

private fun java.sql.PreparedStatement.setNullableInt(i: Int, v: Int?) =
    if (v == null) setNull(i, Types.INTEGER) else setInt(i, v)

private inline fun <T> ResultSet.map(row: (ResultSet) -> T): List<T> {
    val out = mutableListOf<T>()
    while (next()) out += row(this)
    return out
}
