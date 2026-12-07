package com.quickdrop.notification.application.port.in;

import com.quickdrop.notification.domain.CourierPosition;

/** One courier.locations event. */
public record CourierLocation(String courierId, CourierPosition position) {
}
