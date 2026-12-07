package com.quickdrop.notification.adapter.out.redis;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quickdrop.notification.application.port.in.TrackingUpdate;
import com.quickdrop.notification.application.port.out.UpdatePublisher;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * Fans an update out to every instance with Redis pub/sub. The Kafka event may be handled by
 * instance A while the customer's WebSocket is open on instance B: B hears it here.
 *
 * <p>Pub/sub is fire-and-forget: an instance that is down misses the message. That is fine,
 * because every message is the full picture and a reconnecting client gets a fresh snapshot.
 */
public class RedisUpdatePublisher implements UpdatePublisher {

    public static final String CHANNEL = "notify:updates";

    private final StringRedisTemplate redis;
    private final ObjectMapper json;

    public RedisUpdatePublisher(StringRedisTemplate redis, ObjectMapper json) {
        this.redis = redis;
        this.json = json;
    }

    @Override
    public void publish(TrackingUpdate update) {
        try {
            redis.convertAndSend(CHANNEL, json.writeValueAsString(update));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
