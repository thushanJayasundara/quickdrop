package com.quickdrop.notification.adapter.in.websocket;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Which connections on THIS instance receive which courier's offers. A courier may be logged in
 * on two devices: both get the offer, and both close it when one accepts.
 *
 * <p>Thread-safe: Redis listener threads deliver while WebSocket threads join and leave.
 */
public class RiderRegistry {

    private final Map<String, Set<Subscriber>> byCourier = new ConcurrentHashMap<>();
    private final Map<String, String> courierOfConnection = new ConcurrentHashMap<>();

    /** One courier per connection (their own); watching again is harmless. */
    public void watch(Subscriber s, String courierId) {
        courierOfConnection.put(s.id(), courierId);
        byCourier.computeIfAbsent(courierId, k -> ConcurrentHashMap.newKeySet()).add(s);
    }

    /** The connection closed. */
    public void remove(Subscriber s) {
        String courierId = courierOfConnection.remove(s.id());
        if (courierId != null) {
            byCourier.computeIfPresent(courierId, (k, subs) -> {
                subs.remove(s);
                return subs.isEmpty() ? null : subs;
            });
        }
    }

    public Set<Subscriber> subscribersOf(String courierId) {
        return Set.copyOf(byCourier.getOrDefault(courierId, Set.of()));
    }

    /** Couriers with an open connection on this instance (a metric). */
    public int watchingCouriers() {
        return byCourier.size();
    }
}
