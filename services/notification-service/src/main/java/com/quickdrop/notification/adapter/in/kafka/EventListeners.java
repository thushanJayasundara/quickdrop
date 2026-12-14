package com.quickdrop.notification.adapter.in.kafka;

import com.quickdrop.notification.application.port.in.HandleEventsUseCase;
import com.quickdrop.notification.application.port.in.HandleOfferEventsUseCase;
import org.springframework.kafka.annotation.KafkaListener;

/**
 * The three Kafka listeners. One consumer group for all instances: each event is handled once,
 * and Redis pub/sub brings the result to every instance.
 *
 * <p>Failures: the error handler (config/KafkaConfig) retries, then parks the message in
 * {@code <topic>.notification-service.dlq}. Offsets are committed after handling: at least once,
 * and the use cases are idempotent.
 */
public class EventListeners {

    private final HandleEventsUseCase events;
    private final HandleOfferEventsUseCase offers;
    private final EventDecoder decoder;

    public EventListeners(HandleEventsUseCase events, HandleOfferEventsUseCase offers, EventDecoder decoder) {
        this.events = events;
        this.offers = offers;
        this.decoder = decoder;
    }

    @KafkaListener(topics = "fulfillment.orders")
    public void onOrderEvent(String value) {
        events.onOrderEvent(decoder.orderEvent(value));
    }

    /** One event can feed both: the customer's picture (delivery steps) and a courier's offer card. */
    @KafkaListener(topics = "courier.dispatch")
    public void onDispatchEvent(String value) {
        decoder.dispatchEvent(value).ifPresent(events::onDispatchEvent);
        decoder.offerEvent(value).ifPresent(offers::onOfferEvent);
    }

    /**
     * Positions: a new group member starts at the END of the topic. An old position is worthless
     * (the next one comes seconds later), so replaying hours of them after a deploy would only cost time.
     */
    @KafkaListener(topics = "courier.locations", properties = "auto.offset.reset=latest")
    public void onCourierLocation(String value) {
        events.onCourierLocation(decoder.location(value));
    }
}
