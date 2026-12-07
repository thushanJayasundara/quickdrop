package com.quickdrop.replenishment.application

import com.quickdrop.replenishment.domain.Forecaster
import com.quickdrop.replenishment.domain.PurchaseOrder
import com.quickdrop.replenishment.domain.PurchaseOrderStatus
import com.quickdrop.replenishment.domain.ReorderPolicy
import com.quickdrop.replenishment.domain.Replenisher
import com.quickdrop.replenishment.domain.ReplenishmentException
import com.quickdrop.replenishment.domain.StockPosition
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

/** Forecast settings: 4 weeks of history, smoothing that reacts within a few days. */
data class ForecastSettings(val historyDays: Int = 28, val alpha: Double = 0.3)

/** A unit of sale coming from inventory's StockCommitted event. */
data class SaleRecorded(
    val eventId: UUID,
    val storeId: UUID,
    val productId: UUID,
    val quantity: Int,
    val occurredAt: Instant,
)

/**
 * The replenishment use cases. Plain Kotlin: no Ktor, no SQL, no Kafka.
 */
class ReplenishmentService(
    private val sales: SalesRepository,
    private val policies: PolicyRepository,
    private val orders: PurchaseOrderRepository,
    private val stock: StockLevels,
    private val clock: Clock,
    private val settings: ForecastSettings = ForecastSettings(),
    private val zone: ZoneId = ZoneId.of("Europe/Helsinki"), // a "day" of sales is a store day
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** Counts a sale. Returns false for a duplicate event (already counted). */
    fun recordSale(sale: SaleRecorded): Boolean {
        if (sale.quantity <= 0) throw ReplenishmentException.InvalidQuantity("sold quantity must be positive")
        val day = sale.occurredAt.atZone(zone).toLocalDate()
        return sales.recordSale(sale.eventId, sale.storeId, sale.productId, day, sale.quantity)
    }

    /**
     * Decides whether a product needs ordering and, if so, saves a SUGGESTED purchase order.
     *
     * The gRPC call to inventory happens here, OUTSIDE any database transaction (never hold a
     * transaction open while waiting on the network). Two parallel checks may both decide to
     * order; the database's partial unique index lets only one suggestion in.
     */
    fun check(storeId: UUID, productId: UUID): PurchaseOrder? {
        val policy = policies.find(storeId, productId)
        if (policy == null) {
            log.debug("no reorder policy for store {} product {}, skipping", storeId, productId)
            return null
        }
        val today = LocalDate.now(clock.withZone(zone))
        val history = sales.history(storeId, productId, today.minusDays(settings.historyDays - 1L), today)
        val series = Forecaster.series(history, today, settings.historyDays)
        val forecast = Forecaster.exponentialSmoothing(series, settings.alpha)

        val level = stock.level(storeId, productId) ?: return null
        val position = StockPosition(level.onHand, level.reserved, orders.openQuantity(storeId, productId))
        val suggestion = Replenisher.suggest(position, policy, forecast) ?: return null

        val now = clock.instant()
        val po = PurchaseOrder.suggest(storeId, productId, suggestion, now)
        val created = orders.createSuggestion(po, PurchaseOrderEvents.of(PurchaseOrderEvents.CREATED, po, now))
        if (!created) return null // another check won the race; its suggestion stands
        log.info("suggested purchase order {} for store {} product {}: {} ({})", po.id, storeId, productId, po.quantity, po.reason)
        return po
    }

    fun approve(id: UUID, buyer: String, quantity: Int? = null): PurchaseOrder =
        change(id, PurchaseOrderEvents.APPROVED) { it.approve(buyer, clock.instant(), quantity ?: it.quantity) }

    fun cancel(id: UUID, buyer: String): PurchaseOrder =
        change(id, PurchaseOrderEvents.CANCELLED) { it.cancel(buyer, clock.instant()) }

    /**
     * The delivery reached the shelf (inventory's StockReceived with this order as reference, R3).
     * Receiving twice is a no-op, because the same Kafka event can arrive twice.
     */
    fun receive(id: UUID, quantity: Int): PurchaseOrder {
        val current = orders.find(id) ?: throw PurchaseOrderNotFoundException(id)
        if (current.status == PurchaseOrderStatus.RECEIVED) return current
        return change(id, PurchaseOrderEvents.RECEIVED) { it.receive(quantity, clock.instant()) }
    }

    fun find(id: UUID): PurchaseOrder = orders.find(id) ?: throw PurchaseOrderNotFoundException(id)

    fun list(storeId: UUID, status: PurchaseOrderStatus?, limit: Int = 50): List<PurchaseOrder> =
        orders.list(storeId, status, limit.coerceIn(1, 200))

    fun setPolicy(storeId: UUID, productId: UUID, policy: ReorderPolicy) = policies.save(storeId, productId, policy)

    fun policy(storeId: UUID, productId: UUID): ReorderPolicy? = policies.find(storeId, productId)

    private fun change(id: UUID, eventType: String, apply: (PurchaseOrder) -> PurchaseOrder): PurchaseOrder {
        val current = orders.find(id) ?: throw PurchaseOrderNotFoundException(id)
        val changed = apply(current)
        orders.update(changed, PurchaseOrderEvents.of(eventType, changed, changed.updatedAt))
        return changed
    }
}
