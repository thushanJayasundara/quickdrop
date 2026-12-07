package com.quickdrop.notification.domain;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OrderTrackingTest {

    static final Instant T0 = Instant.parse("2026-12-07T10:00:00Z");
    static final UUID ORDER = UUID.randomUUID();
    static final UUID CUSTOMER = UUID.randomUUID();
    static final UUID STORE = UUID.fromString("11111111-1111-1111-1111-111111111111");
    static final String COURIER = "c0ffee00-0000-4000-8000-000000000001";

    static OrderTracking placed() {
        return OrderTracking.start(ORDER, CUSTOMER, STORE, OrderStatus.PLACED, T0);
    }

    static Instant t(int seconds) {
        return T0.plusSeconds(seconds);
    }

    @Test
    void theStagesOfANormalDelivery() {
        OrderTracking t = placed();
        assertEquals(Stage.PLACED, t.stage());

        t = t.withOrderStatus(OrderStatus.PICKING, t(10));
        assertEquals(Stage.PICKING, t.stage());
        t = t.withOrderStatus(OrderStatus.PICKED, t(20));
        assertEquals(Stage.PICKING, t.stage());
        t = t.withOrderStatus(OrderStatus.PACKED, t(30));
        assertEquals(Stage.PACKED, t.stage());

        t = t.withDelivery(DeliveryStatus.ASSIGNED, COURIER, t(330), t(31));
        assertEquals(Stage.COURIER_ASSIGNED, t.stage());
        assertEquals(COURIER, t.courierId());
        assertEquals(t(330), t.courierEta());

        t = t.withDelivery(DeliveryStatus.AT_PICKUP, COURIER, null, t(300));
        assertEquals(Stage.COURIER_AT_STORE, t.stage());
        assertEquals(t(330), t.courierEta(), "an event without an ETA keeps the old one");

        t = t.withOrderStatus(OrderStatus.HANDED_OVER, t(320));
        assertEquals(Stage.ON_THE_WAY, t.stage());

        t = t.withDelivery(DeliveryStatus.DELIVERED, COURIER, null, t(900));
        assertEquals(Stage.DELIVERED, t.stage());
        assertEquals("Delivered, enjoy", t.stage().message());
    }

    @Test
    void lateAndRepeatedEventsChangeNothing() {
        OrderTracking packed = placed().withOrderStatus(OrderStatus.PACKED, t(30));

        assertSame(packed, packed.withOrderStatus(OrderStatus.PICKING, t(40)), "late event");
        assertSame(packed, packed.withOrderStatus(OrderStatus.PACKED, t(40)), "repeated event");

        OrderTracking atStore = packed
                .withDelivery(DeliveryStatus.ASSIGNED, COURIER, t(300), t(31))
                .withDelivery(DeliveryStatus.AT_PICKUP, COURIER, null, t(200));
        assertSame(atStore, atStore.withDelivery(DeliveryStatus.ASSIGNED, COURIER, t(999), t(201)));
    }

    @Test
    void eventsFromTheTwoServicesMayArriveInAnyOrder() {
        // courier-service said "delivered" before fulfillment's "handed over" arrived
        OrderTracking t = placed()
                .withDelivery(DeliveryStatus.ASSIGNED, COURIER, t(300), t(31))
                .withDelivery(DeliveryStatus.DELIVERED, COURIER, null, t(900))
                .withOrderStatus(OrderStatus.HANDED_OVER, t(320));

        assertEquals(Stage.DELIVERED, t.stage(), "the most advanced fact wins");
    }

    @Test
    void aCancelledOrderStaysCancelled() {
        OrderTracking t = placed()
                .withOrderStatus(OrderStatus.PACKED, t(30))
                .withDelivery(DeliveryStatus.ASSIGNED, COURIER, t(300), t(31))
                .withOrderStatus(OrderStatus.CANCELLED, t(40));

        assertEquals(Stage.CANCELLED, t.stage());
        assertSame(t, t.withOrderStatus(OrderStatus.HANDED_OVER, t(50)));
        assertSame(t, t.withDelivery(DeliveryStatus.AT_PICKUP, COURIER, null, t(50)));
        assertFalse(t.followsCourier());
    }

    @Test
    void theCourierPositionIsKeptOnlyDuringTheJob() {
        CourierPosition p1 = new CourierPosition(60.29, 25.05, t(40));
        CourierPosition p2 = new CourierPosition(60.291, 25.049, t(42));

        OrderTracking packed = placed().withOrderStatus(OrderStatus.PACKED, t(30));
        assertSame(packed, packed.withCourierPosition(COURIER, p1), "no courier yet");

        OrderTracking riding = packed.withDelivery(DeliveryStatus.ASSIGNED, COURIER, t(300), t(31))
                .withCourierPosition(COURIER, p2);
        assertEquals(p2, riding.courierPosition());
        assertSame(riding, riding.withCourierPosition(COURIER, p1), "an older position is ignored");
        assertSame(riding, riding.withCourierPosition("someone-else", new CourierPosition(60, 25, t(50))),
                "another courier's position is not ours");

        OrderTracking delivered = riding.withDelivery(DeliveryStatus.DELIVERED, COURIER, null, t(900));
        assertNull(delivered.courierPosition(), "after delivery the courier is private again");
        assertSame(delivered, delivered.withCourierPosition(COURIER, new CourierPosition(60.3, 25.1, t(901))));
    }

    @Test
    void whoMayWatchTheOrder() {
        OrderTracking t = placed().withDelivery(DeliveryStatus.ASSIGNED, COURIER, t(300), t(31));

        assertTrue(t.canBeWatchedBy(new Viewer(CUSTOMER.toString(), Set.of("CUSTOMER"))), "the customer");
        assertFalse(t.canBeWatchedBy(new Viewer(UUID.randomUUID().toString(), Set.of("CUSTOMER"))), "another customer");
        assertTrue(t.canBeWatchedBy(new Viewer(COURIER, Set.of("COURIER"))), "the courier on the job");
        assertFalse(t.canBeWatchedBy(new Viewer(UUID.randomUUID().toString(), Set.of("COURIER"))), "another courier");
        assertTrue(t.canBeWatchedBy(new Viewer("p1", Set.of("PICKER"))), "store staff");
        assertTrue(t.canBeWatchedBy(new Viewer("a1", Set.of("ADMIN"))), "admin");
        assertFalse(t.canBeWatchedBy(new Viewer(CUSTOMER.toString(), Set.of("VENUE"))),
                "the right id without the CUSTOMER role is not enough");
    }

    @Test
    void aPictureStartedByTheCourierSideGetsItsCustomerLater() {
        OrderTracking t = OrderTracking.startFromDelivery(ORDER, T0)
                .withDelivery(DeliveryStatus.ASSIGNED, COURIER, t(300), T0);
        assertFalse(t.canBeWatchedBy(new Viewer(CUSTOMER.toString(), Set.of("CUSTOMER"))), "customer unknown yet");

        t = t.withCustomer(CUSTOMER, STORE).withOrderStatus(OrderStatus.PACKED, t(1));
        assertTrue(t.canBeWatchedBy(new Viewer(CUSTOMER.toString(), Set.of("CUSTOMER"))));
        assertEquals(Stage.COURIER_ASSIGNED, t.stage(), "the courier fact is kept");
        assertSame(t, t.withCustomer(UUID.randomUUID(), STORE), "a known customer is never replaced");
    }

    @Test
    void positionsMustBeOnEarth() {
        assertThrows(IllegalArgumentException.class, () -> new CourierPosition(91, 25, T0));
        assertThrows(IllegalArgumentException.class, () -> new CourierPosition(60, 181, T0));
    }
}
