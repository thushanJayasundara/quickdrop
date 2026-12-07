package com.quickdrop.catalog.adapter.`in`.kafka

import com.quickdrop.catalog.application.CatalogService
import com.quickdrop.catalog.application.LotNearExpiry
import com.quickdrop.catalog.application.LotOutcome
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.LocalDate
import java.time.format.DateTimeParseException
import java.util.UUID

/** A message that can never be processed, however often we retry: it goes to the DLQ. */
class PoisonMessageException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * Translates one inventory.stock message into a use case call. No Kafka types here, so every
 * rule is a fast unit test with a JSON string.
 *
 * The JSON is read field by field (no generated serializers): we only need five fields, and
 * fields inventory adds later are simply ignored, so old consumers keep working.
 */
class InventoryEventHandler(private val service: CatalogService) {

    enum class Outcome { MARKDOWN_APPLIED, NOT_APPLICABLE, DUPLICATE, IGNORED }

    fun handle(value: String): Outcome {
        val envelope = parse(value)
        // StockReserved, StockCommitted, ... are inventory's business, not pricing's.
        if (envelope.text("eventType") != "LotNearExpiry") return Outcome.IGNORED

        val eventId = uuid(envelope, "eventId")
        val p = envelope["payload"] as? JsonObject ?: throw PoisonMessageException("LotNearExpiry without a payload")
        val lot = LotNearExpiry(
            storeId = uuid(p, "storeId"),
            productId = uuid(p, "productId"),
            lotId = uuid(p, "lotId"),
            expiresOn = date(p, "expiresOn"),
        )
        return when (service.onLotNearExpiry(eventId, lot)) {
            LotOutcome.MARKDOWN_APPLIED -> Outcome.MARKDOWN_APPLIED
            LotOutcome.NOT_APPLICABLE -> Outcome.NOT_APPLICABLE
            LotOutcome.DUPLICATE -> Outcome.DUPLICATE
        }
    }

    private fun parse(value: String): JsonObject = try {
        Json.parseToJsonElement(value) as? JsonObject ?: throw PoisonMessageException("not a JSON object")
    } catch (ex: SerializationException) {
        throw PoisonMessageException("not a quickdrop event envelope: ${ex.message}", ex)
    }

    private fun JsonObject.text(field: String): String? = (this[field] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun uuid(o: JsonObject, field: String): UUID {
        val v = o.text(field) ?: throw PoisonMessageException("$field is missing")
        return try {
            UUID.fromString(v)
        } catch (ex: IllegalArgumentException) {
            throw PoisonMessageException("$field is not a UUID: $v", ex)
        }
    }

    private fun date(o: JsonObject, field: String): LocalDate {
        val v = o.text(field) ?: throw PoisonMessageException("$field is missing")
        return try {
            LocalDate.parse(v)
        } catch (ex: DateTimeParseException) {
            throw PoisonMessageException("$field is not a date: $v", ex)
        }
    }
}
