package com.quickdrop.replenishment.application

import com.quickdrop.replenishment.domain.DailySales
import com.quickdrop.replenishment.domain.PurchaseOrder
import com.quickdrop.replenishment.domain.PurchaseOrderStatus
import com.quickdrop.replenishment.domain.ReorderPolicy
import java.time.LocalDate
import java.util.UUID

/**
 * In-memory version of the three repository ports, with the same promises as Postgres:
 * duplicate events ignored, one open suggestion per product, optimistic locking.
 */
class InMemoryRepository : SalesRepository, PolicyRepository, PurchaseOrderRepository {
    private val processed = mutableSetOf<UUID>()
    private val sales = mutableMapOf<Triple<UUID, UUID, LocalDate>, Int>()
    private val policies = mutableMapOf<Pair<UUID, UUID>, ReorderPolicy>()
    private val orders = linkedMapOf<UUID, PurchaseOrder>()
    val events = mutableListOf<OutboxEvent>()

    @Synchronized
    override fun recordSale(eventId: UUID, storeId: UUID, productId: UUID, day: LocalDate, quantity: Int): Boolean {
        if (!processed.add(eventId)) return false
        sales.merge(Triple(storeId, productId, day), quantity, Int::plus)
        return true
    }

    @Synchronized
    override fun history(storeId: UUID, productId: UUID, from: LocalDate, to: LocalDate) =
        sales.filter { (k, _) -> k.first == storeId && k.second == productId && !k.third.isBefore(from) && !k.third.isAfter(to) }
            .map { (k, v) -> DailySales(k.third, v) }
            .sortedBy { it.date }

    @Synchronized
    override fun find(storeId: UUID, productId: UUID) = policies[storeId to productId]

    @Synchronized
    override fun save(storeId: UUID, productId: UUID, policy: ReorderPolicy) {
        policies[storeId to productId] = policy
    }

    @Synchronized
    override fun createSuggestion(po: PurchaseOrder, event: OutboxEvent): Boolean {
        val exists = orders.values.any {
            it.storeId == po.storeId && it.productId == po.productId && it.status == PurchaseOrderStatus.SUGGESTED
        }
        if (exists) return false
        orders[po.id] = po
        events += event
        return true
    }

    @Synchronized
    override fun update(po: PurchaseOrder, event: OutboxEvent) {
        val stored = orders[po.id] ?: throw PurchaseOrderNotFoundException(po.id)
        if (stored.version != po.version - 1) throw ConcurrentChangeException(po.id)
        orders[po.id] = po
        events += event
    }

    @Synchronized
    override fun find(id: UUID) = orders[id]

    @Synchronized
    override fun openQuantity(storeId: UUID, productId: UUID) =
        orders.values.filter { it.storeId == storeId && it.productId == productId }.sumOf { it.openQuantity }

    @Synchronized
    override fun list(storeId: UUID, status: PurchaseOrderStatus?, limit: Int) =
        orders.values.filter { it.storeId == storeId && (status == null || it.status == status) }
            .sortedByDescending { it.createdAt }
            .take(limit)
}

/** Plays inventory-service. */
class FakeStockLevels : StockLevels {
    val levels = mutableMapOf<Pair<UUID, UUID>, StockLevel>()
    override fun level(storeId: UUID, productId: UUID) = levels[storeId to productId]
}
