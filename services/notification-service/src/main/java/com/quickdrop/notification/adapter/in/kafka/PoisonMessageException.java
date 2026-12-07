package com.quickdrop.notification.adapter.in.kafka;

/** A message that can never be handled (not JSON, missing fields): straight to the DLQ, no retries. */
public class PoisonMessageException extends RuntimeException {
    public PoisonMessageException(String message, Throwable cause) {
        super(message, cause);
    }
}
