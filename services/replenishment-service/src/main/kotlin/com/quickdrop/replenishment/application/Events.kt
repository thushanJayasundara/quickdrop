package com.quickdrop.replenishment.application

import com.quickdrop.replenishment.domain.PurchaseOrder
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.time.Instant
import java.util.UUID

/** One row of the outbox table; the relay (R5) publishes it to replenishment.purchase-orders. */
data class OutboxEvent(
    val id: UUID,
    val aggregateType: String,
    val aggregateId: String, // Kafka key: purchase order id
    val eventType: String,
    val payload: String,     // JSON
    val createdAt: Instant,
)

object PurchaseOrderEvents {
    const val AGGREGATE = "PurchaseOrder"
    const val CREATED = "PurchaseOrderCreated"
    const val APPROVED = "PurchaseOrderApproved"
    const val CANCELLED = "PurchaseOrderCancelled"
    const val RECEIVED = "PurchaseOrderReceived"

    @Serializable
    private data class Payload(
        val purchaseOrderId: String,
        val storeId: String,
        val productId: String,
        val quantity: Int,
        val status: String,
        val reason: String,
        val decidedBy: String? = null,
        val receivedQuantity: Int? = null,
    )

    private val json = Json { encodeDefaults = false }

    fun of(type: String, po: PurchaseOrder, at: Instant): OutboxEvent {
        val body = Payload(
            po.id.toString(), po.storeId.toString(), po.productId.toString(), po.quantity,
            po.status.name, po.reason, po.decidedBy, po.receivedQuantity,
        )
        return OutboxEvent(UUID.randomUUID(), AGGREGATE, po.id.toString(), type, json.encodeToString(Payload.serializer(), body), at)
    }
}
