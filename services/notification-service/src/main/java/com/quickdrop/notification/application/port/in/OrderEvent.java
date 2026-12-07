package com.quickdrop.notification.application.port.in;

import com.quickdrop.notification.domain.OrderStatus;

import java.time.Instant;
import java.util.UUID;

/** The part of a fulfillment.orders event we need (decoded by the Kafka adapter). */
public record OrderEvent(String eventType, UUID orderId, UUID customerId, UUID storeId, OrderStatus status,
                         Instant occurredAt) {
}
