package com.quickdrop.catalog.application

import com.quickdrop.catalog.domain.PriceChange
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.util.UUID

/** One row of the outbox table; the relay (C3) publishes it to catalog.prices. */
data class OutboxEvent(
    val id: UUID,
    val aggregateType: String,
    val aggregateId: String, // Kafka key
    val eventType: String,
    val payload: String,     // JSON
    val createdAt: Instant,
)

object PriceEvents {
    const val AGGREGATE = "StorePrice"
    const val CHANGED = "PriceChanged"

    /** Kafka key storeId:productId (architecture §3): all changes of one shelf price stay in order. */
    fun key(storeId: UUID, productId: UUID) = "$storeId:$productId"

    fun changed(c: PriceChange): OutboxEvent {
        val payload = buildJsonObject {
            put("storeId", c.storeId.toString())
            put("productId", c.productId.toString())
            put("oldPriceCents", c.oldPrice?.value) // null for a brand new price
            put("newPriceCents", c.newPrice.value)
            put("basePriceCents", c.basePrice.value)
            put("source", c.source.name)
            put("label", c.label)
            put("changedAt", c.at.toString())
        }
        return OutboxEvent(UUID.randomUUID(), AGGREGATE, key(c.storeId, c.productId), CHANGED, payload.toString(), c.at)
    }
}
