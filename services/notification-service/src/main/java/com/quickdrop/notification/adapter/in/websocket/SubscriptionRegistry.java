package com.quickdrop.notification.adapter.in.websocket;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Who on THIS instance watches which order. Every instance has its own registry; Redis pub/sub
 * brings every update to every instance, and each one delivers to its own connections.
 *
 * <p>Thread-safe: Redis listener threads deliver while WebSocket threads subscribe and leave.
 */
public class SubscriptionRegistry {

    private final int maxOrdersPerConnection;
    private final Map<UUID, Set<Subscriber>> byOrder = new ConcurrentHashMap<>();
    private final Map<String, Set<UUID>> byConnection = new ConcurrentHashMap<>();

    public SubscriptionRegistry(int maxOrdersPerConnection) {
        this.maxOrdersPerConnection = maxOrdersPerConnection;
    }

    /** False when the connection already watches the maximum number of orders. */
    public boolean subscribe(Subscriber s, UUID orderId) {
        Set<UUID> orders = byConnection.computeIfAbsent(s.id(), k -> ConcurrentHashMap.newKeySet());
        synchronized (orders) {
            if (!orders.contains(orderId) && orders.size() >= maxOrdersPerConnection) {
                return false;
            }
            orders.add(orderId);
        }
        byOrder.computeIfAbsent(orderId, k -> ConcurrentHashMap.newKeySet()).add(s);
        return true;
    }

    public void unsubscribe(Subscriber s, UUID orderId) {
        Set<UUID> orders = byConnection.get(s.id());
        if (orders != null) {
            orders.remove(orderId);
        }
        dropFromOrder(s, orderId);
    }

    /** The connection closed: forget all its subscriptions. */
    public void remove(Subscriber s) {
        Set<UUID> orders = byConnection.remove(s.id());
        if (orders != null) {
            orders.forEach(orderId -> dropFromOrder(s, orderId));
        }
    }

    public Set<Subscriber> subscribersOf(UUID orderId) {
        return Set.copyOf(byOrder.getOrDefault(orderId, Set.of()));
    }

    /** How many orders are watched on this instance (a metric). */
    public int watchedOrders() {
        return byOrder.size();
    }

    private void dropFromOrder(Subscriber s, UUID orderId) {
        byOrder.computeIfPresent(orderId, (k, subs) -> {
            subs.remove(s);
            return subs.isEmpty() ? null : subs; // no empty sets left behind
        });
    }
}
