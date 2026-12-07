package com.quickdrop.notification.application.port.in;

/** Called by the Kafka consumers. Each call is idempotent: a repeated event changes nothing. */
public interface HandleEventsUseCase {

    void onOrderEvent(OrderEvent event);

    void onDispatchEvent(DispatchEvent event);

    void onCourierLocation(CourierLocation location);
}
