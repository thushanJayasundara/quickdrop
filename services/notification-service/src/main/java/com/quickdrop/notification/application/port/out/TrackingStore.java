package com.quickdrop.notification.application.port.out;

import com.quickdrop.notification.domain.OrderTracking;

import java.util.Optional;
import java.util.UUID;

/** Where the live pictures are kept (Redis, with an expiry: this is a cache-like read model). */
public interface TrackingStore {

    Optional<OrderTracking> find(UUID orderId);

    /**
     * Saves only if the stored version is still {@code expectedVersion} (0 = must not exist yet).
     * Returns false if someone else saved first; the caller reloads and tries again.
     */
    boolean save(OrderTracking tracking, long expectedVersion);

    /** Which order a courier is delivering, so a location event finds its order. */
    Optional<UUID> orderForCourier(String courierId);

    void linkCourier(String courierId, UUID orderId);

    void unlinkCourier(String courierId, UUID orderId);
}
