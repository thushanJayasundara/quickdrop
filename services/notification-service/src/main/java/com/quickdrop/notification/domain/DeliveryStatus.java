package com.quickdrop.notification.domain;

/** The delivery's status as courier-service reports it (NONE = no courier yet). */
public enum DeliveryStatus {
    NONE(0), ASSIGNED(1), AT_PICKUP(2), PICKED_UP(3), DELIVERED(4), CANCELLED(9);

    private final int rank;

    DeliveryStatus(int rank) {
        this.rank = rank;
    }

    public boolean isAfter(DeliveryStatus other) {
        return rank > other.rank;
    }

    public boolean isFinal() {
        return this == DELIVERED || this == CANCELLED;
    }
}
