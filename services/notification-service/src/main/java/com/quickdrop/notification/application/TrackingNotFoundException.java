package com.quickdrop.notification.application;

import java.util.UUID;

/** No picture for this order: unknown, expired, or its first event has not arrived yet. */
public class TrackingNotFoundException extends RuntimeException {
    public TrackingNotFoundException(UUID orderId) {
        super("no tracking for order " + orderId);
    }
}
