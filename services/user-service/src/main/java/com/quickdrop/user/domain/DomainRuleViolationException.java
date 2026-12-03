package com.quickdrop.user.domain;

/** A business rule was broken, e.g. too many addresses or an invalid phone number. */
public class DomainRuleViolationException extends RuntimeException {

    public DomainRuleViolationException(String message) {
        super(message);
    }
}
