package com.quickdrop.replenishment.adapter.`in`.kafka

import com.quickdrop.replenishment.application.PurchaseOrderNotFoundException
import com.quickdrop.replenishment.application.ReplenishmentService
import com.quickdrop.replenishment.application.SaleRecorded
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.slf4j.LoggerFactory
import java.time.Instant
import java.time.format.DateTimeParseException
import java.util.UUID

/** The envelope every quickdrop service puts on Kafka (docs/architecture.md, section 3). */
@Serializable
data class Envelope(
    val eventId: String,
    val eventType: String,
    val occurredAt: String,
    val aggregateId: String,
    val version: Int = 1,
    val payload: JsonObject,
)

/** Payload of inventory's stock events. refId = order id (commit) or purchase order id (receive). */
@Serializable
data class StockPayload(
    val storeId: String,
    val productId: String,
    val quantity: Int,
    val refId: String? = null,
)

/** A message that can never be processed, however often we retry: it goes to the DLQ. */
class PoisonMessageException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * Translates one inventory.stock message into a use case call. No Kafka types here, so every
 * rule is a fast unit test with a JSON string.
 */
class StockEventHandler(private val service: ReplenishmentService) {
    private val log = LoggerFactory.getLogger(javaClass)

    enum class Outcome { SALE_RECORDED, DUPLICATE, DELIVERY_RECEIVED, IGNORED }

    // Producers may add fields later: unknown keys are ignored, so old consumers keep working.
    private val json = Json { ignoreUnknownKeys = true }

    fun handle(value: String): Outcome {
        val envelope = parse(value)
        return when (envelope.eventType) {
            "StockCommitted" -> sale(envelope)
            "StockReceived" -> delivery(envelope)
            else -> Outcome.IGNORED // StockReserved, StockReleased, ... are not sales
        }
    }

    private fun sale(e: Envelope): Outcome {
        val p = payload(e)
        val sale = SaleRecorded(
            eventId = uuid(e.eventId, "eventId"),
            storeId = uuid(p.storeId, "storeId"),
            productId = uuid(p.productId, "productId"),
            quantity = p.quantity,
            occurredAt = instant(e.occurredAt),
        )
        if (sale.quantity <= 0) throw PoisonMessageException("StockCommitted with quantity ${sale.quantity}")
        if (!service.recordSale(sale)) return Outcome.DUPLICATE

        // The sale is safely counted. If the check fails (inventory down), log and move on:
        // the next sale of this product checks again, so nothing is lost by not retrying here.
        try {
            service.check(sale.storeId, sale.productId)
        } catch (ex: Exception) {
            log.warn("replenishment check failed for store {} product {}, will retry on next sale", sale.storeId, sale.productId, ex)
        }
        return Outcome.SALE_RECORDED
    }

    private fun delivery(e: Envelope): Outcome {
        val p = payload(e)
        val ref = p.refId?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        if (ref == null || ref == NIL) return Outcome.IGNORED // a delivery not linked to a purchase order
        return try {
            service.receive(ref, p.quantity)
            Outcome.DELIVERY_RECEIVED
        } catch (e: PurchaseOrderNotFoundException) {
            Outcome.IGNORED // refId belongs to something else (e.g. a manual adjustment)
        }
    }

    private fun parse(value: String): Envelope = try {
        json.decodeFromString(Envelope.serializer(), value)
    } catch (ex: SerializationException) {
        throw PoisonMessageException("not a quickdrop event envelope: ${ex.message}", ex)
    } catch (ex: IllegalArgumentException) {
        throw PoisonMessageException("not a quickdrop event envelope: ${ex.message}", ex)
    }

    private fun payload(e: Envelope): StockPayload = try {
        json.decodeFromJsonElement(StockPayload.serializer(), e.payload)
    } catch (ex: SerializationException) {
        throw PoisonMessageException("bad ${e.eventType} payload: ${ex.message}", ex)
    } catch (ex: IllegalArgumentException) {
        throw PoisonMessageException("bad ${e.eventType} payload: ${ex.message}", ex)
    }

    private fun uuid(v: String, field: String): UUID = try {
        UUID.fromString(v)
    } catch (ex: IllegalArgumentException) {
        throw PoisonMessageException("$field is not a UUID: $v", ex)
    }

    private fun instant(v: String): Instant = try {
        Instant.parse(v)
    } catch (ex: DateTimeParseException) {
        throw PoisonMessageException("occurredAt is not a timestamp: $v", ex)
    }

    private companion object {
        val NIL: UUID = UUID(0, 0)
    }
}
