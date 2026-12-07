package com.quickdrop.notification.application.port.in;

import com.quickdrop.notification.domain.CourierPosition;
import com.quickdrop.notification.domain.DeliveryStatus;
import com.quickdrop.notification.domain.OrderStatus;
import com.quickdrop.notification.domain.OrderTracking;
import com.quickdrop.notification.domain.Stage;

import java.time.Instant;
import java.util.UUID;

/**
 * What a watcher receives: the full current picture (not a diff), so a client that missed a
 * message is correct again with the next one.
 */
public record TrackingUpdate(
        UUID orderId,
        Stage stage,
        String message,
        OrderStatus orderStatus,
        DeliveryStatus deliveryStatus,
        String courierId,
        Instant courierEta,
        CourierPosition courierPosition,
        Instant updatedAt) {

    public static TrackingUpdate of(OrderTracking t) {
        Stage stage = t.stage();
        boolean courierVisible = stage.showsCourier();
        return new TrackingUpdate(t.orderId(), stage, stage.message(), t.orderStatus(), t.deliveryStatus(),
                t.courierId(), courierVisible ? t.courierEta() : null,
                courierVisible ? t.courierPosition() : null, t.updatedAt());
    }
}
