package com.quickdrop.notification.domain;

/**
 * The order's status as fulfillment-service reports it. The rank gives the normal order of
 * the steps, so an event that arrives late (an older status) can never move the order back.
 */
public enum OrderStatus {
    PLACED(0), PICKING(1), PICKED(2), PACKED(3), HANDED_OVER(4), CANCELLED(9);

    private final int rank;

    OrderStatus(int rank) {
        this.rank = rank;
    }

    public boolean isAfter(OrderStatus other) {
        return rank > other.rank;
    }

    public boolean isFinal() {
        return this == CANCELLED;
    }
}
