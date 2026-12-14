package com.quickdrop.notification.application.port.in;

import java.time.Instant;
import java.util.UUID;

/**
 * What one courier's app receives about an offer.
 *
 * <ul>
 *   <li>{@code OPEN}: show the card (pay, km, countdown until expiresAt).</li>
 *   <li>{@code CLOSED}: remove it. reason: ACCEPTED (by you, maybe on another device), DECLINED,
 *       EXPIRED, OFFLINE or CANCELLED (the order was cancelled).</li>
 * </ul>
 * Pay and distances are only filled for OPEN.
 */
public record OfferUpdate(
        String courierId,
        String state,
        String reason,
        UUID assignmentId,
        UUID orderId,
        String orderType,
        Long payCents,
        Integer toPickupMeters,
        Integer toDropoffMeters,
        Integer tripMeters,
        Instant expiresAt,
        Instant at) {

    public static final String OPEN = "OPEN";
    public static final String CLOSED = "CLOSED";

    public static OfferUpdate open(OfferEvent e) {
        return new OfferUpdate(e.offeredTo(), OPEN, null, e.assignmentId(), e.orderId(), e.orderType(),
                e.payCents(), e.toPickupMeters(), e.toDropoffMeters(), e.tripMeters(), e.expiresAt(), e.occurredAt());
    }

    public static OfferUpdate closed(OfferEvent e, String courierId, String reason) {
        return new OfferUpdate(courierId, CLOSED, reason, e.assignmentId(), e.orderId(), e.orderType(),
                null, null, null, null, null, e.occurredAt());
    }
}
