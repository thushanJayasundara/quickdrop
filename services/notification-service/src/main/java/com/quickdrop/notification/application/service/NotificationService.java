package com.quickdrop.notification.application.service;

import com.quickdrop.notification.application.ConcurrentUpdateException;
import com.quickdrop.notification.application.ForbiddenOperationException;
import com.quickdrop.notification.application.TrackingNotFoundException;
import com.quickdrop.notification.application.port.in.CourierLocation;
import com.quickdrop.notification.application.port.in.DispatchEvent;
import com.quickdrop.notification.application.port.in.HandleEventsUseCase;
import com.quickdrop.notification.application.port.in.OrderEvent;
import com.quickdrop.notification.application.port.in.TrackOrderUseCase;
import com.quickdrop.notification.application.port.in.TrackingUpdate;
import com.quickdrop.notification.application.port.out.TrackingStore;
import com.quickdrop.notification.application.port.out.UpdatePublisher;
import com.quickdrop.notification.domain.OrderTracking;
import com.quickdrop.notification.domain.Viewer;

import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

/**
 * The use cases. No framework annotations: wired in config (golden rule 1).
 *
 * <p>Every change is load → apply → save with a version check → publish. Two consumers
 * (fulfillment and courier topics) may change the same order at once; the version check makes
 * the slower one reload and apply its event again on the fresh picture.
 */
public class NotificationService implements HandleEventsUseCase, TrackOrderUseCase {

    static final int MAX_ATTEMPTS = 5;

    private final TrackingStore store;
    private final UpdatePublisher publisher;

    public NotificationService(TrackingStore store, UpdatePublisher publisher) {
        this.store = store;
        this.publisher = publisher;
    }

    @Override
    public void onOrderEvent(OrderEvent e) {
        // Every fulfillment event carries the customer and the status, so the first one we see
        // (whatever its type) can start the picture, or fill in the customer of a picture that a
        // courier event started.
        Optional<OrderTracking> after = change(e.orderId(), current -> Optional.of(
                current.map(t -> t.withCustomer(e.customerId(), e.storeId()))
                        .orElseGet(() -> OrderTracking.start(e.orderId(), e.customerId(), e.storeId(), e.status(), e.occurredAt()))
                        .withOrderStatus(e.status(), e.occurredAt())));
        after.filter(t -> !t.followsCourier() && t.courierId() != null)
                .ifPresent(t -> store.unlinkCourier(t.courierId(), t.orderId()));
    }

    @Override
    public void onDispatchEvent(DispatchEvent e) {
        // Two topics, two consumers: "assigned" may be read before fulfillment's "packed".
        // Never drop it: start the picture now, the customer is filled in when fulfillment's event
        // arrives. (A restaurant order's picture without a customer simply expires.)
        Optional<OrderTracking> after = change(e.orderId(), current -> Optional.of(current
                .orElseGet(() -> OrderTracking.startFromDelivery(e.orderId(), e.occurredAt()))
                .withDelivery(
                e.status(), e.courierId(),
                e.etaSeconds() == null ? null : e.occurredAt().plusSeconds(e.etaSeconds()),
                e.occurredAt())));
        after.ifPresent(t -> {
            if (t.followsCourier()) {
                store.linkCourier(t.courierId(), t.orderId());
            } else if (t.courierId() != null) {
                store.unlinkCourier(t.courierId(), t.orderId());
            }
        });
    }

    @Override
    public void onCourierLocation(CourierLocation l) {
        // Most positions belong to couriers without an order we track: one cheap lookup, done.
        store.orderForCourier(l.courierId()).ifPresent(orderId ->
                change(orderId, current -> current.map(t -> t.withCourierPosition(l.courierId(), l.position()))));
    }

    @Override
    public TrackingUpdate track(Viewer viewer, UUID orderId) {
        OrderTracking t = store.find(orderId).orElseThrow(() -> new TrackingNotFoundException(orderId));
        if (!t.canBeWatchedBy(viewer)) {
            throw new ForbiddenOperationException("you may not watch order " + orderId);
        }
        return TrackingUpdate.of(t);
    }

    /**
     * Load, apply, save with the version check, publish. Returns the stored picture
     * (changed or not), or empty if there is none.
     */
    private Optional<OrderTracking> change(UUID orderId, Function<Optional<OrderTracking>, Optional<OrderTracking>> apply) {
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            Optional<OrderTracking> current = store.find(orderId);
            Optional<OrderTracking> next = apply.apply(current);
            if (next.isEmpty() || next.equals(current)) {
                return current; // nothing new (repeated or late event): nothing to save or send
            }
            long expected = current.map(OrderTracking::version).orElse(0L);
            OrderTracking saved = next.get().withVersion(expected + 1);
            if (store.save(saved, expected)) {
                publisher.publish(TrackingUpdate.of(saved));
                return Optional.of(saved);
            }
            // someone else saved this order a moment ago: reload and apply again
        }
        throw new ConcurrentUpdateException(orderId);
    }
}
