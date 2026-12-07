package com.quickdrop.notification.application;

/** The caller may not watch this order (not their order). */
public class ForbiddenOperationException extends RuntimeException {
    public ForbiddenOperationException(String message) {
        super(message);
    }
}
