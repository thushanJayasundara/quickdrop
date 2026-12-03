package com.quickdrop.user.application;

/** The caller is authenticated but not allowed to do this (ownership or role check failed). */
public class ForbiddenOperationException extends RuntimeException {

    public ForbiddenOperationException(String message) {
        super(message);
    }
}
