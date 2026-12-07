package com.quickdrop.order.adapter.`in`.kafka

import com.quickdrop.order.application.CourierOutcome
import com.quickdrop.order.application.CourierUpdate
import com.quickdrop.order.application.RestaurantOrderService
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import java.util.UUID

/** A message that can never be processed, however often we retry: it goes to the DLQ. */
class PoisonMessageException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * Translates one courier.dispatch message into a use case call. No Kafka types here, so every
 * rule is a fast unit test with a JSON string. Fields are read one by one: fields courier-service
 * adds later are ignored, so this keeps working.
 */
class CourierEventHandler(private val service: RestaurantOrderService) {

    /** IGNORED: a grocery delivery or an event type we do not need. */
    enum class Outcome { APPLIED, NO_CHANGE, DUPLICATE, UNKNOWN_ORDER, IGNORED }

    fun handle(value: String): Outcome {
        val envelope = parse(value)
        val type = when (envelope.text("eventType")) {
            "CourierAssigned" -> CourierUpdate.Type.ASSIGNED
            "CourierArrived" -> CourierUpdate.Type.ARRIVED
            "DeliveryCompleted" -> CourierUpdate.Type.DELIVERED
            "DispatchCancelled" -> CourierUpdate.Type.DISPATCH_CANCELLED
            else -> return Outcome.IGNORED
        }
        val p = envelope["payload"] as? JsonObject ?: throw PoisonMessageException("${envelope.text("eventType")} without a payload")
        // courier-service delivers groceries too: those belong to fulfillment-service
        if (p.text("orderType") != "RESTAURANT") return Outcome.IGNORED

        val update = CourierUpdate(
            eventId = uuid(envelope, "eventId"),
            type = type,
            orderId = uuid(p, "orderId"),
            courierId = p.text("courierId"),
            etaSeconds = (p["etaSeconds"] as? JsonPrimitive)?.intOrNull,
        )
        return when (service.onCourierUpdate(update)) {
            CourierOutcome.APPLIED -> Outcome.APPLIED
            CourierOutcome.NO_CHANGE -> Outcome.NO_CHANGE
            CourierOutcome.DUPLICATE -> Outcome.DUPLICATE
            CourierOutcome.UNKNOWN_ORDER -> Outcome.UNKNOWN_ORDER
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
}
