package com.quickdrop.notification.adapter.out.redis;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quickdrop.notification.application.port.out.TrackingStore;
import com.quickdrop.notification.domain.OrderTracking;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * The pictures in Redis, one JSON string per order, expiring after a day (a live view, not a
 * record: fulfillment and courier-service keep the real history).
 *
 * <p>The version check runs inside Redis as one Lua script, so "read the version, compare,
 * write" is atomic: no other client can write in between.
 */
public class RedisTrackingStore implements TrackingStore {

    static final String ORDER_KEY = "notify:order:";
    static final String COURIER_KEY = "notify:courier:";

    /** KEYS[1] = order key; ARGV = expected version, new JSON, ttl seconds. Returns 1 = saved. */
    private static final RedisScript<Long> SAVE_IF_VERSION = RedisScript.of("""
            local current = redis.call('GET', KEYS[1])
            local expected = tonumber(ARGV[1])
            if current then
              if tonumber(cjson.decode(current)['version']) ~= expected then return 0 end
            elseif expected ~= 0 then
              return 0
            end
            redis.call('SET', KEYS[1], ARGV[2], 'EX', ARGV[3])
            return 1
            """, Long.class);

    /** Deletes the courier link only if it still points at this order (a newer job keeps its link). */
    private static final RedisScript<Long> DELETE_IF_EQUAL = RedisScript.of("""
            if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) end
            return 0
            """, Long.class);

    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final Duration ttl;

    public RedisTrackingStore(StringRedisTemplate redis, ObjectMapper json, Duration ttl) {
        this.redis = redis;
        this.json = json;
        this.ttl = ttl;
    }

    @Override
    public Optional<OrderTracking> find(UUID orderId) {
        String raw = redis.opsForValue().get(ORDER_KEY + orderId);
        if (raw == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(json.readValue(raw, TrackingJson.class).toDomain());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("broken tracking JSON for order " + orderId, e);
        }
    }

    @Override
    public boolean save(OrderTracking tracking, long expectedVersion) {
        String body;
        try {
            body = json.writeValueAsString(TrackingJson.of(tracking));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        Long saved = redis.execute(SAVE_IF_VERSION, List.of(ORDER_KEY + tracking.orderId()),
                Long.toString(expectedVersion), body, Long.toString(ttl.toSeconds()));
        return saved != null && saved == 1L;
    }

    @Override
    public Optional<UUID> orderForCourier(String courierId) {
        return Optional.ofNullable(redis.opsForValue().get(COURIER_KEY + courierId)).map(UUID::fromString);
    }

    @Override
    public void linkCourier(String courierId, UUID orderId) {
        redis.opsForValue().set(COURIER_KEY + courierId, orderId.toString(), ttl);
    }

    @Override
    public void unlinkCourier(String courierId, UUID orderId) {
        redis.execute(DELETE_IF_EQUAL, List.of(COURIER_KEY + courierId), orderId.toString());
    }
}
