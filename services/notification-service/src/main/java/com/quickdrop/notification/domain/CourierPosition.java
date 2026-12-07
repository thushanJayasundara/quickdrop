package com.quickdrop.notification.domain;

import java.time.Instant;
import java.util.Objects;

/** Where the courier was at a moment in time. */
public record CourierPosition(double lat, double lng, Instant at) {
    public CourierPosition {
        if (lat < -90 || lat > 90 || lng < -180 || lng > 180) {
            throw new IllegalArgumentException("invalid coordinates: " + lat + ", " + lng);
        }
        Objects.requireNonNull(at, "at");
    }
}
