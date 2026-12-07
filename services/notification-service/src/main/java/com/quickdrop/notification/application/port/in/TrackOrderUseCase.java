package com.quickdrop.notification.application.port.in;

import com.quickdrop.notification.domain.Viewer;

import java.util.UUID;

/** Called by the WebSocket adapter when someone wants to watch an order. */
public interface TrackOrderUseCase {

    /**
     * The current picture, if the viewer may watch this order.
     *
     * @throws com.quickdrop.notification.application.TrackingNotFoundException no such order (yet)
     * @throws com.quickdrop.notification.application.ForbiddenOperationException not their order
     */
    TrackingUpdate track(Viewer viewer, UUID orderId);
}
