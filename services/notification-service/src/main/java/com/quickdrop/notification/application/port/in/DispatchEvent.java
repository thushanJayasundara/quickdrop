package com.quickdrop.notification.application.port.in;

import com.quickdrop.notification.domain.DeliveryStatus;

import java.time.Instant;
import java.util.UUID;

/** The part of a courier.dispatch event we need. etaSeconds counts from occurredAt. */
public record DispatchEvent(String eventType, UUID orderId, String courierId, DeliveryStatus status,
                            Integer etaSeconds, Instant occurredAt) {
}
