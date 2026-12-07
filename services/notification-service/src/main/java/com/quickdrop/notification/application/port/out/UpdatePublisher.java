package com.quickdrop.notification.application.port.out;

import com.quickdrop.notification.application.port.in.TrackingUpdate;

/**
 * Sends an update to every watcher of the order, on every instance of the service
 * (Redis pub/sub in production: the instance that handled the event is rarely the one
 * holding the customer's WebSocket).
 */
public interface UpdatePublisher {

    void publish(TrackingUpdate update);
}
