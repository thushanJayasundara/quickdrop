package com.quickdrop.notification.application.port.in;

import java.time.Instant;
import java.util.UUID;

/**
 * The offer part of a courier.dispatch event (courier-service's offer mode). offeredTo is the
 * courier the order is (or was) offered to; courierId the one who took it (CourierAssigned).
 * Distances are road estimates in meters; money is integer cents.
 */
public record OfferEvent(String eventType, UUID assignmentId, UUID orderId, String orderType,
                         String offeredTo, String courierId, String declineReason,
                         long payCents, int toPickupMeters, int toDropoffMeters, int tripMeters,
                         Instant expiresAt, Instant occurredAt) {
}
