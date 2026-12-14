package com.quickdrop.notification.adapter.in.websocket;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;

import java.nio.charset.StandardCharsets;

/**
 * Hears every offer on the Redis channel and sends it to the connections on THIS instance of the
 * courier it is meant for: {@code {"type":"offer","offer":{…}}}.
 */
public class OfferFanOut implements MessageListener {

    private static final Logger log = LoggerFactory.getLogger(OfferFanOut.class);

    private final RiderRegistry riders;
    private final ObjectMapper json;
    private final Counter delivered;

    public OfferFanOut(RiderRegistry riders, ObjectMapper json, MeterRegistry meters) {
        this.riders = riders;
        this.json = json;
        this.delivered = meters.counter("notification_ws_offers_delivered_total");
    }

    @Override
    public void onMessage(Message message, byte[] pattern) {
        String offer = new String(message.getBody(), StandardCharsets.UTF_8);
        String courierId;
        try {
            courierId = json.readTree(offer).path("courierId").asText("");
        } catch (Exception e) {
            log.warn("ignoring a broken offer on the channel: {}", e.getMessage());
            return;
        }
        if (courierId.isEmpty()) {
            return;
        }
        String out = "{\"type\":\"offer\",\"offer\":" + offer + "}";
        for (Subscriber s : riders.subscribersOf(courierId)) {
            try {
                s.send(out);
                delivered.increment();
            } catch (Exception e) { // a slow or closed client must not stop the others
                log.debug("could not deliver an offer to {}: {}", s.id(), e.getMessage());
            }
        }
    }
}
