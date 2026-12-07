package com.quickdrop.notification.domain;

/** What the customer sees: one stage combining the order and the delivery. */
public enum Stage {
    PLACED("We got your order"),
    PICKING("Your order is being picked"),
    PACKED("Packed, finding a courier"),
    COURIER_ASSIGNED("A courier is on the way to the store"),
    COURIER_AT_STORE("Your courier is at the store"),
    ON_THE_WAY("Your order is on the way"),
    DELIVERED("Delivered, enjoy"),
    CANCELLED("Your order was cancelled");

    private final String message;

    Stage(String message) {
        this.message = message;
    }

    public String message() {
        return message;
    }

    /** Stages where a courier is moving for this order, so their position may be shown. */
    public boolean showsCourier() {
        return this == COURIER_ASSIGNED || this == COURIER_AT_STORE || this == ON_THE_WAY;
    }
}
