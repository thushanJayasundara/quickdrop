package com.quickdrop.notification.adapter.in.websocket;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * Hears every update on the Redis channel (from whichever instance handled the Kafka event)
 * and sends it to the connections on THIS instance that watch the order.
 */
public class UpdateFanOut implements MessageListener {

    private static final Logger log = LoggerFactory.getLogger(UpdateFanOut.class);

    private final SubscriptionRegistry registry;
    private final ObjectMapper json;
    private final Counter delivered;

    public UpdateFanOut(SubscriptionRegistry registry, ObjectMapper json, MeterRegistry meters) {
        this.registry = registry;
        this.json = json;
        this.delivered = meters.counter("notification_ws_updates_delivered_total");
    }

    @Override
    public void onMessage(Message message, byte[] pattern) {
        String update = new String(message.getBody(), StandardCharsets.UTF_8);
        UUID orderId;
        try {
            orderId = UUID.fromString(json.readTree(update).path("orderId").asText());
        } catch (Exception e) {
            log.warn("ignoring a broken update on the channel: {}", e.getMessage());
            return;
        }
        // Wrap the update as it is: no need to parse and re-write it for every watcher.
        String out = "{\"type\":\"update\",\"order\":" + update + "}";
        for (Subscriber s : registry.subscribersOf(orderId)) {
            try {
                s.send(out);
                delivered.increment();
            } catch (Exception e) { // a slow or closed client must not stop the others
                log.debug("could not deliver to {}: {}", s.id(), e.getMessage());
            }
        }
    }
}
