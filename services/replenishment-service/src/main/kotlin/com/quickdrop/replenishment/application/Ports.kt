package com.quickdrop.replenishment.application

import com.quickdrop.replenishment.domain.DailySales
import com.quickdrop.replenishment.domain.PurchaseOrder
import com.quickdrop.replenishment.domain.PurchaseOrderStatus
import com.quickdrop.replenishment.domain.ReorderPolicy
import java.time.LocalDate
import java.util.UUID

/*
 * Ports: what the use cases need from the outside world. Adapters (Postgres, gRPC, fakes in tests)
 * implement them; this package never imports an adapter.
 */

/** Sales history, fed by StockCommitted events. */
interface SalesRepository {
    /**
     * In ONE transaction: remember [eventId] and add [quantity] to that day's sales.
     * Returns false (and changes nothing) if the event was already processed: Kafka delivers
     * at least once, so duplicates are normal, not errors.
     */
    fun recordSale(eventId: UUID, storeId: UUID, productId: UUID, day: LocalDate, quantity: Int): Boolean

    /** Days with sales between [from] and [to], both included. Days without sales are absent. */
    fun history(storeId: UUID, productId: UUID, from: LocalDate, to: LocalDate): List<DailySales>
}

interface PolicyRepository {
    fun find(storeId: UUID, productId: UUID): ReorderPolicy?
    fun save(storeId: UUID, productId: UUID, policy: ReorderPolicy)
}

interface PurchaseOrderRepository {
    /**
     * Saves a new suggestion and its event in one transaction. Returns false if this product
     * already has an open suggestion in this store (guaranteed by the database, so two parallel
     * checks can never create two).
     */
    fun createSuggestion(po: PurchaseOrder, event: OutboxEvent): Boolean

    /**
     * Saves a changed order and its event. The order carries its new version; the stored row
     * must still have the previous one, otherwise [ConcurrentChangeException] (optimistic locking).
     */
    fun update(po: PurchaseOrder, event: OutboxEvent)

    fun find(id: UUID): PurchaseOrder?

    /** Sum of SUGGESTED + ORDERED quantities: stock that is already coming. */
    fun openQuantity(storeId: UUID, productId: UUID): Int

    fun list(storeId: UUID, status: PurchaseOrderStatus?, limit: Int): List<PurchaseOrder>
}

/** What inventory says is on the shelf right now (gRPC GetStockLevels in R4). */
data class StockLevel(val onHand: Int, val reserved: Int)

interface StockLevels {
    /** Null if inventory does not know the product in this store. */
    fun level(storeId: UUID, productId: UUID): StockLevel?
}

class PurchaseOrderNotFoundException(id: UUID) : RuntimeException("purchase order $id not found")

class ConcurrentChangeException(id: UUID) :
    RuntimeException("purchase order $id was changed by someone else, reload and try again")
