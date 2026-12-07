package com.quickdrop.notification.adapter.out.redis;

import com.quickdrop.notification.domain.CourierPosition;
import com.quickdrop.notification.domain.DeliveryStatus;
import com.quickdrop.notification.domain.OrderStatus;
import com.quickdrop.notification.domain.OrderTracking;

import java.time.Instant;
import java.util.UUID;

/**
 * How a picture is stored in Redis (JSON). Kept apart from the domain record, so the domain
 * stays free of Jackson and the stored format can change on its own.
 * "version" is read by the Lua script for the version check.
 */
public record TrackingJson(
        UUID orderId, UUID customerId, UUID storeId, String orderStatus, String deliveryStatus,
        String courierId, Instant courierEta, Double courierLat, Double courierLng, Instant courierAt,
        Instant updatedAt, long version) {

    static TrackingJson of(OrderTracking t) {
        CourierPosition p = t.courierPosition();
        return new TrackingJson(t.orderId(), t.customerId(), t.storeId(), t.orderStatus().name(),
                t.deliveryStatus().name(), t.courierId(), t.courierEta(),
                p == null ? null : p.lat(), p == null ? null : p.lng(), p == null ? null : p.at(),
                t.updatedAt(), t.version());
    }

    OrderTracking toDomain() {
        CourierPosition p = courierLat == null ? null : new CourierPosition(courierLat, courierLng, courierAt);
        return new OrderTracking(orderId, customerId, storeId, OrderStatus.valueOf(orderStatus),
                DeliveryStatus.valueOf(deliveryStatus), courierId, courierEta, p, updatedAt, version);
    }
}
