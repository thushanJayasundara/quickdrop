package com.quickdrop.notification.adapter.in.kafka;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quickdrop.notification.application.port.in.CourierLocation;
import com.quickdrop.notification.application.port.in.DispatchEvent;
import com.quickdrop.notification.application.port.in.OfferEvent;
import com.quickdrop.notification.application.port.in.OrderEvent;
import com.quickdrop.notification.domain.CourierPosition;
import com.quickdrop.notification.domain.DeliveryStatus;
import com.quickdrop.notification.domain.OrderStatus;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Reads the shared event envelope (docs/architecture.md §3) and the few payload fields we need.
 * Unknown fields are ignored, so producers can add fields without breaking us.
 */
public class EventDecoder {

    /** courier-service event type → delivery status (the payload status says the same; this is the fallback). */
    private static final Map<String, DeliveryStatus> DISPATCH_TYPES = Map.of(
            "CourierAssigned", DeliveryStatus.ASSIGNED,
            "CourierArrived", DeliveryStatus.AT_PICKUP,
            "DeliveryCompleted", DeliveryStatus.DELIVERED,
            "DispatchCancelled", DeliveryStatus.CANCELLED);

    /** courier.dispatch event types that open or close an offer on a courier's app. */
    private static final Set<String> OFFER_TYPES = Set.of(
            "CourierOffered", "OfferDeclined", "CourierAssigned", "DispatchCancelled");

    private final ObjectMapper json;

    public EventDecoder(ObjectMapper json) {
        this.json = json;
    }

    public OrderEvent orderEvent(String value) {
        return decode(value, (env, p) -> new OrderEvent(
                text(env, "eventType"),
                uuid(p, "orderId"),
                uuid(p, "customerId"),
                optionalUuid(p, "storeId"),
                OrderStatus.valueOf(text(p, "status")),
                occurredAt(env)));
    }

    /** Empty for event types that do not change the delivery. */
    public Optional<DispatchEvent> dispatchEvent(String value) {
        return decode(value, (env, p) -> {
            String type = text(env, "eventType");
            DeliveryStatus status = DISPATCH_TYPES.get(type);
            if (status == null) {
                return Optional.empty();
            }
            Integer eta = p.hasNonNull("etaSeconds") && p.get("etaSeconds").asInt() > 0 ? p.get("etaSeconds").asInt() : null;
            return Optional.of(new DispatchEvent(type, uuid(p, "orderId"), p.path("courierId").asText(null),
                    status, eta, occurredAt(env)));
        });
    }

    /** Empty for event types that have nothing to do with offers. */
    public Optional<OfferEvent> offerEvent(String value) {
        return decode(value, (env, p) -> {
            String type = text(env, "eventType");
            if (!OFFER_TYPES.contains(type)) {
                return Optional.empty();
            }
            return Optional.of(new OfferEvent(type,
                    optionalUuid(p, "assignmentId"),
                    uuid(p, "orderId"),
                    p.path("orderType").asText(null),
                    p.path("offeredTo").asText(null),
                    p.path("courierId").asText(null),
                    p.path("declineReason").asText(null),
                    p.path("payCents").asLong(0),
                    p.path("toPickupMeters").asInt(0),
                    p.path("toDropoffMeters").asInt(0),
                    p.path("tripMeters").asInt(0),
                    p.hasNonNull("offerExpiresAt") ? Instant.parse(p.get("offerExpiresAt").asText()) : null,
                    occurredAt(env)));
        });
    }

    public CourierLocation location(String value) {
        return decode(value, (env, p) -> new CourierLocation(
                text(p, "courierId"),
                new CourierPosition(number(p, "lat"), number(p, "lng"),
                        p.hasNonNull("at") ? Instant.parse(p.get("at").asText()) : occurredAt(env))));
    }

    // ------------------------------------------------------------------------------ helpers

    private interface Reader<T> {
        T read(JsonNode envelope, JsonNode payload);
    }

    /** Every problem reading a message becomes a PoisonMessageException: waiting cannot fix it. */
    private <T> T decode(String value, Reader<T> reader) {
        try {
            JsonNode env = json.readTree(value);
            if (env == null || !env.isObject()) {
                throw new IllegalArgumentException("not a JSON object");
            }
            return reader.read(env, env.path("payload"));
        } catch (Exception e) {
            throw new PoisonMessageException("cannot read event: " + e.getMessage(), e);
        }
    }

    private static String text(JsonNode node, String field) {
        if (!node.hasNonNull(field) || node.get(field).asText().isBlank()) {
            throw new IllegalArgumentException("missing " + field);
        }
        return node.get(field).asText();
    }

    private static UUID uuid(JsonNode node, String field) {
        return UUID.fromString(text(node, field));
    }

    private static UUID optionalUuid(JsonNode node, String field) {
        return node.hasNonNull(field) ? UUID.fromString(node.get(field).asText()) : null;
    }

    private static double number(JsonNode node, String field) {
        if (!node.hasNonNull(field) || !node.get(field).isNumber()) {
            throw new IllegalArgumentException("missing number " + field);
        }
        return node.get(field).asDouble();
    }

    private static Instant occurredAt(JsonNode env) {
        return env.hasNonNull("occurredAt") ? Instant.parse(env.get("occurredAt").asText()) : Instant.now();
    }
}
