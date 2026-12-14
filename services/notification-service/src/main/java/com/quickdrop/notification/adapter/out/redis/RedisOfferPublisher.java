package com.quickdrop.notification.adapter.out.redis;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quickdrop.notification.application.port.in.OfferUpdate;
import com.quickdrop.notification.application.port.out.OfferPublisher;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * Fans an offer out to every instance with Redis pub/sub: the courier's WebSocket may be open on
 * another instance than the one that read the Kafka event. Fire-and-forget like the order updates:
 * an app that missed one asks courier-service for its current offer when it reconnects.
 */
public class RedisOfferPublisher implements OfferPublisher {

    public static final String CHANNEL = "notify:offers";

    private final StringRedisTemplate redis;
    private final ObjectMapper json;

    public RedisOfferPublisher(StringRedisTemplate redis, ObjectMapper json) {
        this.redis = redis;
        this.json = json;
    }

    @Override
    public void publish(OfferUpdate update) {
        try {
            redis.convertAndSend(CHANNEL, json.writeValueAsString(update));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
