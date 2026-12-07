package com.quickdrop.notification.application;

import java.util.UUID;

/** Too many saves raced for one order; the Kafka consumer retries the event later. */
public class ConcurrentUpdateException extends RuntimeException {
    public ConcurrentUpdateException(UUID orderId) {
        super("order " + orderId + " kept changing while we tried to save it");
    }
}
