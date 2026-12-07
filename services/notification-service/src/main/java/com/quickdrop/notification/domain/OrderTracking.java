package com.quickdrop.notification.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * The live picture of one order, built from events of two services (a read model).
 *
 * <p>Events of different topics can arrive in any order, and Kafka may deliver one twice.
 * So every change only moves FORWARD: an older or repeated status changes nothing.
 * That makes applying an event idempotent by itself, without remembering event ids.
 *
 * <p>The two services' events race each other: courier-service's "assigned" can be read before
 * fulfillment's "packed" (two topics, two consumers). So a picture can start from either side;
 * the customer is filled in when the first fulfillment event arrives.
 *
 * <p>Immutable: every change returns a new value; "no change" returns {@code this}.
 */
public record OrderTracking(
        UUID orderId,
        UUID customerId,
        UUID storeId,
        OrderStatus orderStatus,
        DeliveryStatus deliveryStatus,
        String courierId,
        Instant courierEta,
        CourierPosition courierPosition,
        Instant updatedAt,
        long version) {

    public OrderTracking {
        Objects.requireNonNull(orderId, "orderId"); // customerId may be null until fulfillment's first event
        Objects.requireNonNull(orderStatus, "orderStatus");
        Objects.requireNonNull(deliveryStatus, "deliveryStatus");
        Objects.requireNonNull(updatedAt, "updatedAt");
    }

    /** The first time we hear of an order (any fulfillment event carries what we need). */
    public static OrderTracking start(UUID orderId, UUID customerId, UUID storeId, OrderStatus status, Instant at) {
        return new OrderTracking(orderId, customerId, storeId, status, DeliveryStatus.NONE, null, null, null, at, 0);
    }

    /** A courier event arrived first: start a picture that does not know its customer yet. */
    public static OrderTracking startFromDelivery(UUID orderId, Instant at) {
        return new OrderTracking(orderId, null, null, OrderStatus.PLACED, DeliveryStatus.NONE, null, null, null, at, 0);
    }

    /** Fills in whose order this is (once; a known customer is never replaced). */
    public OrderTracking withCustomer(UUID customer, UUID store) {
        if (customerId != null || customer == null) {
            return this;
        }
        return new OrderTracking(orderId, customer, store, orderStatus, deliveryStatus, courierId, courierEta,
                courierPosition, updatedAt, version);
    }

    /** fulfillment moved the order on. Older statuses and anything after a cancel are ignored. */
    public OrderTracking withOrderStatus(OrderStatus status, Instant at) {
        if (orderStatus.isFinal() || !status.isAfter(orderStatus)) {
            return this;
        }
        CourierPosition position = status == OrderStatus.CANCELLED ? null : courierPosition;
        return new OrderTracking(orderId, customerId, storeId, status, deliveryStatus, courierId, courierEta,
                position, latest(at), version);
    }

    /** courier-service moved the delivery on. A new courier id and ETA come with ASSIGNED. */
    public OrderTracking withDelivery(DeliveryStatus status, String courier, Instant eta, Instant at) {
        if (deliveryStatus.isFinal() || orderStatus.isFinal() || !status.isAfter(deliveryStatus)) {
            return this;
        }
        String newCourier = courier != null && !courier.isBlank() ? courier : courierId;
        Instant newEta = eta != null ? eta : courierEta;
        CourierPosition position = status.isFinal() ? null : courierPosition; // stop sharing at the end
        return new OrderTracking(orderId, customerId, storeId, orderStatus, status, newCourier, newEta,
                position, latest(at), version);
    }

    /**
     * The courier moved. Kept only for THIS order's courier, only while they are on the job
     * (the customer must not follow a courier around after the delivery), and only if newer.
     */
    public OrderTracking withCourierPosition(String courier, CourierPosition position) {
        if (courierId == null || !courierId.equals(courier) || !stage().showsCourier()) {
            return this;
        }
        if (courierPosition != null && !position.at().isAfter(courierPosition.at())) {
            return this;
        }
        return new OrderTracking(orderId, customerId, storeId, orderStatus, deliveryStatus, courierId, courierEta,
                position, latest(position.at()), version);
    }

    public OrderTracking withVersion(long newVersion) {
        return new OrderTracking(orderId, customerId, storeId, orderStatus, deliveryStatus, courierId, courierEta,
                courierPosition, updatedAt, newVersion);
    }

    /** "Last changed" never goes back, even when an older event changes something. */
    private Instant latest(Instant at) {
        return at.isAfter(updatedAt) ? at : updatedAt;
    }

    /** One stage for the customer, from both statuses. The most advanced fact wins. */
    public Stage stage() {
        if (orderStatus == OrderStatus.CANCELLED || deliveryStatus == DeliveryStatus.CANCELLED) {
            return Stage.CANCELLED;
        }
        if (deliveryStatus == DeliveryStatus.DELIVERED) {
            return Stage.DELIVERED;
        }
        if (orderStatus == OrderStatus.HANDED_OVER || deliveryStatus == DeliveryStatus.PICKED_UP) {
            return Stage.ON_THE_WAY;
        }
        if (deliveryStatus == DeliveryStatus.AT_PICKUP) {
            return Stage.COURIER_AT_STORE;
        }
        if (deliveryStatus == DeliveryStatus.ASSIGNED) {
            return Stage.COURIER_ASSIGNED;
        }
        return switch (orderStatus) {
            case PACKED -> Stage.PACKED;
            case PICKING, PICKED -> Stage.PICKING;
            default -> Stage.PLACED;
        };
    }

    /** True while a courier is (or will be) moving for this order: their location matters. */
    public boolean followsCourier() {
        return courierId != null && stage().showsCourier();
    }

    /**
     * Who may watch this order live:
     * the customer who placed it, the courier delivering it, and store staff (PICKER, ADMIN).
     */
    public boolean canBeWatchedBy(Viewer viewer) {
        if (viewer.hasRole("ADMIN") || viewer.hasRole("PICKER")) {
            return true;
        }
        if (viewer.hasRole("CUSTOMER") && customerId != null && customerId.toString().equals(viewer.subject())) {
            return true;
        }
        return viewer.hasRole("COURIER") && courierId != null && courierId.equals(viewer.subject());
    }
}
