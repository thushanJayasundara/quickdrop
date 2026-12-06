package com.quickdrop.catalog.adapter.out.persistence

import com.quickdrop.catalog.application.CampaignRepository
import com.quickdrop.catalog.application.ConcurrentChangeException
import com.quickdrop.catalog.application.DuplicateSkuException
import com.quickdrop.catalog.application.MarkdownRuleRepository
import com.quickdrop.catalog.application.OutboxEvent
import com.quickdrop.catalog.application.ProcessedEventRepository
import com.quickdrop.catalog.application.ProductRepository
import com.quickdrop.catalog.application.Shelf
import com.quickdrop.catalog.application.StorePriceRepository
import com.quickdrop.catalog.domain.Campaign
import com.quickdrop.catalog.domain.Cents
import com.quickdrop.catalog.domain.Discount
import com.quickdrop.catalog.domain.Markdown
import com.quickdrop.catalog.domain.MarkdownRule
import com.quickdrop.catalog.domain.PriceChange
import com.quickdrop.catalog.domain.PricePoint
import com.quickdrop.catalog.domain.PriceSource
import com.quickdrop.catalog.domain.Product
import com.quickdrop.catalog.domain.Quote
import com.quickdrop.catalog.domain.StorePrice
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Types
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** One Postgres adapter for all four repository ports: they share catalog_db. */
class PostgresCatalogRepository(private val db: Database) :
    ProductRepository, CampaignRepository, MarkdownRuleRepository, StorePriceRepository, ProcessedEventRepository {

    // ---------------------------------------------------------------- products

    override fun create(product: Product) {
        try {
            db.transaction { c ->
                c.prepareStatement(
                    "INSERT INTO products (id, sku, name, category, shelf_life_days) VALUES (?, ?, ?, ?, ?)",
                ).use { st ->
                    st.setObject(1, product.id); st.setString(2, product.sku); st.setString(3, product.name)
                    st.setString(4, product.category); st.setNullableInt(5, product.shelfLifeDays)
                    st.executeUpdate()
                }
            }
        } catch (e: SQLException) {
            if (e.sqlState == UNIQUE_VIOLATION) throw DuplicateSkuException(product.sku)
            throw e
        }
    }

    override fun find(id: UUID): Product? = db.read { c ->
        c.prepareStatement("SELECT * FROM products WHERE id = ?").use { st ->
            st.setObject(1, id)
            st.executeQuery().use { rs -> if (rs.next()) toProduct(rs) else null }
        }
    }

    override fun list(category: String?, limit: Int): List<Product> = db.read { c ->
        c.prepareStatement(
            "SELECT * FROM products WHERE (?::text IS NULL OR category = ?::text) ORDER BY sku LIMIT ?",
        ).use { st ->
            st.setNullableString(1, category); st.setNullableString(2, category); st.setInt(3, limit)
            st.executeQuery().use { rs -> rs.map { toProduct(it) } }
        }
    }

    // ---------------------------------------------------------------- campaigns

    override fun create(campaign: Campaign) {
        db.transaction { c ->
            c.prepareStatement(
                """INSERT INTO campaigns (id, name, product_id, store_id, discount_kind, percent_off, fixed_price_cents, starts_at, ends_at)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)""",
            ).use { st ->
                st.setObject(1, campaign.id); st.setString(2, campaign.name); st.setObject(3, campaign.productId)
                if (campaign.storeId == null) st.setNull(4, Types.OTHER) else st.setObject(4, campaign.storeId) // NULL = every store
                when (val d = campaign.discount) {
                    is Discount.PercentOff -> {
                        st.setString(5, "PERCENT_OFF"); st.setInt(6, d.percent); st.setNull(7, Types.BIGINT)
                    }
                    is Discount.FixedPrice -> {
                        st.setString(5, "FIXED_PRICE"); st.setNull(6, Types.INTEGER); st.setLong(7, d.price.value)
                    }
                }
                st.setObject(8, campaign.startsAt.utc()); st.setObject(9, campaign.endsAt.utc())
                st.executeUpdate()
            }
        }
    }

    override fun findCampaign(id: UUID): Campaign? = db.read { c ->
        c.prepareStatement("SELECT * FROM campaigns WHERE id = ?").use { st ->
            st.setObject(1, id)
            st.executeQuery().use { rs -> if (rs.next()) toCampaign(rs) else null }
        }
    }

    override fun notEndedFor(productId: UUID, at: Instant): List<Campaign> = db.read { c ->
        c.prepareStatement("SELECT * FROM campaigns WHERE product_id = ? AND ends_at > ? ORDER BY starts_at, id").use { st ->
            st.setObject(1, productId); st.setObject(2, at.utc())
            st.executeQuery().use { rs -> rs.map { toCampaign(it) } }
        }
    }

    override fun productsWithBoundaryBetween(from: Instant, to: Instant): List<UUID> = db.read { c ->
        c.prepareStatement(
            """SELECT DISTINCT product_id FROM campaigns
                WHERE (starts_at > ? AND starts_at <= ?) OR (ends_at > ? AND ends_at <= ?)
                ORDER BY product_id""",
        ).use { st ->
            st.setObject(1, from.utc()); st.setObject(2, to.utc()); st.setObject(3, from.utc()); st.setObject(4, to.utc())
            st.executeQuery().use { rs -> rs.map { it.getObject("product_id", UUID::class.java) } }
        }
    }

    // ---------------------------------------------------------------- markdown rules

    override fun all(): List<MarkdownRule> = db.read { c ->
        c.prepareStatement("SELECT * FROM markdown_rules ORDER BY category, days_before_expiry DESC").use { st ->
            st.executeQuery().use { rs ->
                rs.map { MarkdownRule(it.getString("category"), it.getInt("days_before_expiry"), it.getInt("discount_percent")) }
            }
        }
    }

    override fun save(rule: MarkdownRule) {
        db.transaction { c ->
            c.prepareStatement(
                """INSERT INTO markdown_rules (category, days_before_expiry, discount_percent) VALUES (?, ?, ?)
                   ON CONFLICT (category, days_before_expiry) DO UPDATE SET discount_percent = EXCLUDED.discount_percent""",
            ).use { st ->
                st.setString(1, rule.category); st.setInt(2, rule.daysBeforeExpiry); st.setInt(3, rule.discountPercent)
                st.executeUpdate()
            }
        }
    }

    override fun delete(category: String, daysBeforeExpiry: Int): Boolean = db.transaction { c ->
        c.prepareStatement("DELETE FROM markdown_rules WHERE category = ? AND days_before_expiry = ?").use { st ->
            st.setString(1, category); st.setInt(2, daysBeforeExpiry)
            st.executeUpdate() == 1
        }
    }

    // ---------------------------------------------------------------- store prices

    override fun find(storeId: UUID, productId: UUID): StorePrice? = db.read { c -> findIn(c, storeId, productId) }

    override fun storesOf(productId: UUID): List<StorePrice> = db.read { c ->
        val storeIds = c.prepareStatement("SELECT store_id FROM store_prices WHERE product_id = ? ORDER BY store_id").use { st ->
            st.setObject(1, productId)
            st.executeQuery().use { rs -> rs.map { it.getObject("store_id", UUID::class.java) } }
        }
        storeIds.mapNotNull { findIn(c, it, productId) }
    }

    override fun save(price: StorePrice, change: PriceChange?, event: OutboxEvent?) {
        db.transaction { c ->
            val rows = if (price.version == 0) insertPrice(c, price) else updatePrice(c, price)
            if (rows == 0) throw ConcurrentChangeException(price.storeId, price.productId)
            replaceMarkdowns(c, price)
            if (change != null) insertHistory(c, change)
            if (event != null) insertEvent(c, event)
        }
    }

    override fun history(storeId: UUID, productId: UUID, limit: Int): List<PriceChange> = db.read { c ->
        c.prepareStatement(
            """SELECT * FROM price_history WHERE store_id = ? AND product_id = ?
                ORDER BY changed_at DESC, id DESC LIMIT ?""",
        ).use { st ->
            st.setObject(1, storeId); st.setObject(2, productId); st.setInt(3, limit)
            st.executeQuery().use { rs -> rs.map { toPriceChange(it) } }
        }
    }

    override fun pricePoints(storeId: UUID, productId: UUID, from: Instant): List<PricePoint> = db.read { c ->
        // The last price before the window (still in force when it opened) + every price inside it.
        c.prepareStatement(
            """(SELECT new_cents, changed_at, id FROM price_history
                 WHERE store_id = ? AND product_id = ? AND changed_at < ?
                 ORDER BY changed_at DESC, id DESC LIMIT 1)
               UNION ALL
               (SELECT new_cents, changed_at, id FROM price_history
                 WHERE store_id = ? AND product_id = ? AND changed_at >= ?)
               ORDER BY changed_at, id""",
        ).use { st ->
            st.setObject(1, storeId); st.setObject(2, productId); st.setObject(3, from.utc())
            st.setObject(4, storeId); st.setObject(5, productId); st.setObject(6, from.utc())
            st.executeQuery().use { rs ->
                rs.map { PricePoint(Cents(it.getLong("new_cents")), it.getObject("changed_at", OffsetDateTime::class.java).toInstant()) }
            }
        }
    }

    override fun withExpiredMarkdowns(at: Instant): List<Shelf> = db.read { c ->
        c.prepareStatement(
            "SELECT DISTINCT store_id, product_id FROM store_markdowns WHERE valid_until <= ? ORDER BY store_id, product_id",
        ).use { st ->
            st.setObject(1, at.utc())
            st.executeQuery().use { rs ->
                rs.map { Shelf(it.getObject("store_id", UUID::class.java), it.getObject("product_id", UUID::class.java)) }
            }
        }
    }

    // ---------------------------------------------------------------- processed events

    override fun isProcessed(eventId: UUID): Boolean = db.read { c ->
        c.prepareStatement("SELECT 1 FROM processed_events WHERE event_id = ?").use { st ->
            st.setObject(1, eventId)
            st.executeQuery().use { it.next() }
        }
    }

    override fun markProcessed(eventId: UUID, at: Instant) {
        db.transaction { c ->
            c.prepareStatement("INSERT INTO processed_events (event_id, processed_at) VALUES (?, ?) ON CONFLICT DO NOTHING").use { st ->
                st.setObject(1, eventId); st.setObject(2, at.utc()); st.executeUpdate()
            }
        }
    }

    // ---------------------------------------------------------------- helpers

    private fun insertPrice(c: Connection, p: StorePrice): Int =
        // A parallel first price for the same shelf turns into "0 rows", not a duplicate key error.
        c.prepareStatement(
            """INSERT INTO store_prices (store_id, product_id, base_cents, current_cents, current_source, current_label, version, updated_at)
               VALUES (?, ?, ?, ?, ?, ?, ?, ?)
               ON CONFLICT (store_id, product_id) DO NOTHING""",
        ).use { st ->
            st.setObject(1, p.storeId); st.setObject(2, p.productId); st.setLong(3, p.base.value)
            st.setLong(4, p.current.price.value); st.setString(5, p.current.source.name); st.setString(6, p.current.label)
            st.setInt(7, p.version); st.setObject(8, p.updatedAt.utc())
            st.executeUpdate()
        }

    private fun updatePrice(c: Connection, p: StorePrice): Int =
        // Optimistic locking: the row must still have the version we loaded (= new version - 1).
        c.prepareStatement(
            """UPDATE store_prices
                  SET base_cents = ?, current_cents = ?, current_source = ?, current_label = ?, version = ?, updated_at = ?
                WHERE store_id = ? AND product_id = ? AND version = ?""",
        ).use { st ->
            st.setLong(1, p.base.value); st.setLong(2, p.current.price.value); st.setString(3, p.current.source.name)
            st.setString(4, p.current.label); st.setInt(5, p.version); st.setObject(6, p.updatedAt.utc())
            st.setObject(7, p.storeId); st.setObject(8, p.productId); st.setInt(9, p.version - 1)
            st.executeUpdate()
        }

    private fun replaceMarkdowns(c: Connection, p: StorePrice) {
        c.prepareStatement("DELETE FROM store_markdowns WHERE store_id = ? AND product_id = ?").use { st ->
            st.setObject(1, p.storeId); st.setObject(2, p.productId); st.executeUpdate()
        }
        if (p.markdowns.isEmpty()) return
        c.prepareStatement(
            "INSERT INTO store_markdowns (store_id, product_id, lot_id, percent, valid_until) VALUES (?, ?, ?, ?, ?)",
        ).use { st ->
            for (m in p.markdowns) {
                st.setObject(1, p.storeId); st.setObject(2, p.productId); st.setObject(3, m.lotId)
                st.setInt(4, m.percent); st.setObject(5, m.validUntil.utc())
                st.addBatch()
            }
            st.executeBatch()
        }
    }

    private fun insertHistory(c: Connection, h: PriceChange) {
        c.prepareStatement(
            """INSERT INTO price_history (store_id, product_id, old_cents, new_cents, base_cents, source, label, changed_at)
               VALUES (?, ?, ?, ?, ?, ?, ?, ?)""",
        ).use { st ->
            st.setObject(1, h.storeId); st.setObject(2, h.productId)
            if (h.oldPrice == null) st.setNull(3, Types.BIGINT) else st.setLong(3, h.oldPrice.value)
            st.setLong(4, h.newPrice.value); st.setLong(5, h.basePrice.value); st.setString(6, h.source.name)
            st.setString(7, h.label); st.setObject(8, h.at.utc())
            st.executeUpdate()
        }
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

    private fun findIn(c: Connection, storeId: UUID, productId: UUID): StorePrice? {
        val markdowns = c.prepareStatement(
            "SELECT lot_id, percent, valid_until FROM store_markdowns WHERE store_id = ? AND product_id = ? ORDER BY lot_id",
        ).use { st ->
            st.setObject(1, storeId); st.setObject(2, productId)
            st.executeQuery().use { rs ->
                rs.map {
                    Markdown(
                        it.getObject("lot_id", UUID::class.java), it.getInt("percent"),
                        it.getObject("valid_until", OffsetDateTime::class.java).toInstant(),
                    )
                }
            }
        }
        return c.prepareStatement("SELECT * FROM store_prices WHERE store_id = ? AND product_id = ?").use { st ->
            st.setObject(1, storeId); st.setObject(2, productId)
            st.executeQuery().use { rs ->
                if (!rs.next()) null else StorePrice(
                    storeId = storeId,
                    productId = productId,
                    base = Cents(rs.getLong("base_cents")),
                    current = Quote(
                        Cents(rs.getLong("current_cents")),
                        PriceSource.valueOf(rs.getString("current_source")),
                        rs.getString("current_label"),
                    ),
                    markdowns = markdowns,
                    version = rs.getInt("version"),
                    updatedAt = rs.getObject("updated_at", OffsetDateTime::class.java).toInstant(),
                )
            }
        }
    }

    private fun toProduct(rs: ResultSet) = Product(
        id = rs.getObject("id", UUID::class.java),
        sku = rs.getString("sku"),
        name = rs.getString("name"),
        category = rs.getString("category"),
        shelfLifeDays = rs.getObject("shelf_life_days") as Int?,
    )

    private fun toCampaign(rs: ResultSet) = Campaign(
        id = rs.getObject("id", UUID::class.java),
        name = rs.getString("name"),
        productId = rs.getObject("product_id", UUID::class.java),
        storeId = rs.getObject("store_id", UUID::class.java),
        discount = when (val kind = rs.getString("discount_kind")) {
            "PERCENT_OFF" -> Discount.PercentOff(rs.getInt("percent_off"))
            "FIXED_PRICE" -> Discount.FixedPrice(Cents(rs.getLong("fixed_price_cents")))
            else -> error("unknown discount kind $kind")
        },
        startsAt = rs.getObject("starts_at", OffsetDateTime::class.java).toInstant(),
        endsAt = rs.getObject("ends_at", OffsetDateTime::class.java).toInstant(),
    )

    private fun toPriceChange(rs: ResultSet) = PriceChange(
        storeId = rs.getObject("store_id", UUID::class.java),
        productId = rs.getObject("product_id", UUID::class.java),
        oldPrice = (rs.getObject("old_cents") as Long?)?.let(::Cents),
        newPrice = Cents(rs.getLong("new_cents")),
        basePrice = Cents(rs.getLong("base_cents")),
        source = PriceSource.valueOf(rs.getString("source")),
        label = rs.getString("label"),
        at = rs.getObject("changed_at", OffsetDateTime::class.java).toInstant(),
    )

    private companion object {
        const val UNIQUE_VIOLATION = "23505"
    }
}

// Small JDBC helpers, so the SQL above stays readable.

private fun Instant.utc(): OffsetDateTime = atOffset(ZoneOffset.UTC)

private fun PreparedStatement.setNullableString(i: Int, v: String?) =
    if (v == null) setNull(i, Types.VARCHAR) else setString(i, v)

private fun PreparedStatement.setNullableInt(i: Int, v: Int?) =
    if (v == null) setNull(i, Types.INTEGER) else setInt(i, v)

private inline fun <T> ResultSet.map(row: (ResultSet) -> T): List<T> {
    val out = mutableListOf<T>()
    while (next()) out += row(this)
    return out
}
