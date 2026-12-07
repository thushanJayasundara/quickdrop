package com.quickdrop.notification.application.service;

import com.quickdrop.notification.application.ConcurrentUpdateException;
import com.quickdrop.notification.application.ForbiddenOperationException;
import com.quickdrop.notification.application.TrackingNotFoundException;
import com.quickdrop.notification.application.port.in.CourierLocation;
import com.quickdrop.notification.application.port.in.DispatchEvent;
import com.quickdrop.notification.application.port.in.OrderEvent;
import com.quickdrop.notification.application.port.in.TrackingUpdate;
import com.quickdrop.notification.application.port.out.TrackingStore;
import com.quickdrop.notification.application.port.out.UpdatePublisher;
import com.quickdrop.notification.domain.CourierPosition;
import com.quickdrop.notification.domain.DeliveryStatus;
import com.quickdrop.notification.domain.OrderStatus;
import com.quickdrop.notification.domain.OrderTracking;
import com.quickdrop.notification.domain.Stage;
import com.quickdrop.notification.domain.Viewer;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NotificationServiceTest {

    static final Instant T0 = Instant.parse("2026-12-07T10:00:00Z");
    static final UUID STORE = UUID.fromString("11111111-1111-1111-1111-111111111111");
    static final String COURIER = "c0ffee00-0000-4000-8000-000000000001";

    /** In-memory store with the same version rule as Redis. conflicts = saves to refuse first. */
    static class FakeStore implements TrackingStore {
        final Map<UUID, OrderTracking> data = new HashMap<>();
        final Map<String, UUID> couriers = new HashMap<>();
        int conflicts;

        @Override
        public Optional<OrderTracking> find(UUID orderId) {
            return Optional.ofNullable(data.get(orderId));
        }

        @Override
        public boolean save(OrderTracking t, long expectedVersion) {
            long stored = data.containsKey(t.orderId()) ? data.get(t.orderId()).version() : 0;
            if (conflicts > 0) {
                conflicts--;
                // someone else saved in between: bump the stored version
                data.computeIfPresent(t.orderId(), (k, v) -> v.withVersion(v.version() + 1));
                return false;
            }
            if (stored != expectedVersion) {
                return false;
            }
            data.put(t.orderId(), t);
            return true;
        }

        @Override
        public Optional<UUID> orderForCourier(String courierId) {
            return Optional.ofNullable(couriers.get(courierId));
        }

        @Override
        public void linkCourier(String courierId, UUID orderId) {
            couriers.put(courierId, orderId);
        }

        @Override
        public void unlinkCourier(String courierId, UUID orderId) {
            couriers.remove(courierId, orderId);
        }
    }

    final FakeStore store = new FakeStore();
    final List<TrackingUpdate> sent = new ArrayList<>();
    final UpdatePublisher publisher = sent::add;
    final NotificationService service = new NotificationService(store, publisher);

    final UUID order = UUID.randomUUID();
    final UUID customer = UUID.randomUUID();

    OrderEvent orderEvent(String type, OrderStatus status, int second) {
        return new OrderEvent(type, order, customer, STORE, status, T0.plusSeconds(second));
    }

    DispatchEvent dispatch(String type, DeliveryStatus status, Integer eta, int second) {
        return new DispatchEvent(type, order, COURIER, status, eta, T0.plusSeconds(second));
    }

    Viewer customerViewer() {
        return new Viewer(customer.toString(), Set.of("CUSTOMER"));
    }

    @Test
    void everyRealChangeIsSentOnce() {
        service.onOrderEvent(orderEvent("OrderPlaced", OrderStatus.PLACED, 0));
        service.onOrderEvent(orderEvent("OrderPlaced", OrderStatus.PLACED, 0)); // Kafka redelivery
        service.onOrderEvent(orderEvent("OrderPacked", OrderStatus.PACKED, 30));
        service.onDispatchEvent(dispatch("CourierAssigned", DeliveryStatus.ASSIGNED, 290, 31));

        assertEquals(List.of(Stage.PLACED, Stage.PACKED, Stage.COURIER_ASSIGNED),
                sent.stream().map(TrackingUpdate::stage).toList());
        TrackingUpdate last = sent.getLast();
        assertEquals(COURIER, last.courierId());
        assertEquals(T0.plusSeconds(31 + 290), last.courierEta(), "ETA = assigned time + etaSeconds");
        assertEquals(3, store.data.get(order).version());
    }

    @Test
    void theFirstEventSeenStartsThePicture() {
        // the service started after OrderPlaced: OrderPacked alone is enough
        service.onOrderEvent(orderEvent("OrderPacked", OrderStatus.PACKED, 30));

        assertEquals(Stage.PACKED, service.track(customerViewer(), order).stage());
    }

    @Test
    void aCourierEventReadBeforeTheOrderEventIsNotLost() {
        // two topics, two consumers: courier-service's "assigned" can be read before "packed"
        service.onDispatchEvent(dispatch("CourierAssigned", DeliveryStatus.ASSIGNED, 290, 31));
        assertThrows(ForbiddenOperationException.class, () -> service.track(customerViewer(), order),
                "nobody can watch it as a customer before we know whose order it is");

        service.onOrderEvent(orderEvent("OrderPacked", OrderStatus.PACKED, 30));

        TrackingUpdate now = service.track(customerViewer(), order);
        assertEquals(Stage.COURIER_ASSIGNED, now.stage());
        assertEquals(COURIER, now.courierId());
        assertEquals(customer, store.data.get(order).customerId());
    }

    @Test
    void theCourierIsFollowedOnlyDuringTheJob() {
        service.onOrderEvent(orderEvent("OrderPacked", OrderStatus.PACKED, 30));
        service.onDispatchEvent(dispatch("CourierAssigned", DeliveryStatus.ASSIGNED, 290, 31));

        service.onCourierLocation(new CourierLocation(COURIER, new CourierPosition(60.29, 25.05, T0.plusSeconds(40))));
        service.onCourierLocation(new CourierLocation("other-courier", new CourierPosition(60.1, 24.9, T0.plusSeconds(40))));

        assertNotNull(sent.getLast().courierPosition());
        assertEquals(60.29, sent.getLast().courierPosition().lat());
        int before = sent.size();

        service.onDispatchEvent(dispatch("DeliveryCompleted", DeliveryStatus.DELIVERED, null, 900));
        assertNull(sent.getLast().courierPosition(), "no position after the delivery");
        assertTrue(store.orderForCourier(COURIER).isEmpty(), "the courier is no longer linked to the order");

        service.onCourierLocation(new CourierLocation(COURIER, new CourierPosition(60.3, 25.1, T0.plusSeconds(901))));
        assertEquals(before + 1, sent.size(), "the courier's later positions are not sent to this customer");
    }

    @Test
    void cancellingTheOrderStopsFollowingTheCourier() {
        service.onOrderEvent(orderEvent("OrderPacked", OrderStatus.PACKED, 30));
        service.onDispatchEvent(dispatch("CourierAssigned", DeliveryStatus.ASSIGNED, 290, 31));

        service.onOrderEvent(orderEvent("OrderCancelled", OrderStatus.CANCELLED, 40));

        assertEquals(Stage.CANCELLED, sent.getLast().stage());
        assertTrue(store.orderForCourier(COURIER).isEmpty());
    }

    @Test
    void aLostRaceIsRetriedOnTheFreshPicture() {
        service.onOrderEvent(orderEvent("OrderPacked", OrderStatus.PACKED, 30));
        store.conflicts = 2; // the next two saves lose against a parallel consumer

        service.onDispatchEvent(dispatch("CourierAssigned", DeliveryStatus.ASSIGNED, 290, 31));

        assertEquals(Stage.COURIER_ASSIGNED, store.data.get(order).stage());
        assertEquals(2, sent.size(), "published once, after the save that won");
    }

    @Test
    void endlessRacesGiveUpSoKafkaCanRetryLater() {
        service.onOrderEvent(orderEvent("OrderPacked", OrderStatus.PACKED, 30));
        store.conflicts = NotificationService.MAX_ATTEMPTS;

        assertThrows(ConcurrentUpdateException.class,
                () -> service.onDispatchEvent(dispatch("CourierAssigned", DeliveryStatus.ASSIGNED, 290, 31)));
    }

    @Test
    void onlyAllowedPeopleMayWatch() {
        service.onOrderEvent(orderEvent("OrderPlaced", OrderStatus.PLACED, 0));

        assertEquals(Stage.PLACED, service.track(customerViewer(), order).stage());
        assertThrows(ForbiddenOperationException.class,
                () -> service.track(new Viewer(UUID.randomUUID().toString(), Set.of("CUSTOMER")), order));
        assertThrows(TrackingNotFoundException.class, () -> service.track(customerViewer(), UUID.randomUUID()));
    }

    @Test
    void theCourierPositionIsHiddenFromTheSnapshotAfterDelivery() {
        service.onOrderEvent(orderEvent("OrderPacked", OrderStatus.PACKED, 30));
        service.onDispatchEvent(dispatch("CourierAssigned", DeliveryStatus.ASSIGNED, 290, 31));
        service.onCourierLocation(new CourierLocation(COURIER, new CourierPosition(60.29, 25.05, T0.plusSeconds(40))));
        assertNotNull(service.track(customerViewer(), order).courierPosition());

        service.onDispatchEvent(dispatch("DeliveryCompleted", DeliveryStatus.DELIVERED, null, 900));
        TrackingUpdate done = service.track(customerViewer(), order);
        assertNull(done.courierPosition());
        assertNull(done.courierEta());
    }
}
