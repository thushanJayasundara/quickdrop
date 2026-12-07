package com.quickdrop.notification.adapter.in.websocket;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SubscriptionRegistryTest {

    record FakeSubscriber(String id, List<String> received) implements Subscriber {
        FakeSubscriber(String id) {
            this(id, new ArrayList<>());
        }

        @Override
        public void send(String json) {
            received.add(json);
        }
    }

    final SubscriptionRegistry registry = new SubscriptionRegistry(2);
    final FakeSubscriber phone = new FakeSubscriber("phone");
    final FakeSubscriber laptop = new FakeSubscriber("laptop");
    final UUID order = UUID.randomUUID();

    @Test
    void severalConnectionsCanWatchOneOrder() {
        registry.subscribe(phone, order);
        registry.subscribe(laptop, order);
        registry.subscribe(phone, order); // twice: still one subscription

        assertEquals(Set.of(phone, laptop), registry.subscribersOf(order));
        assertEquals(1, registry.watchedOrders());
    }

    @Test
    void closingAConnectionForgetsAllItsOrders() {
        UUID other = UUID.randomUUID();
        registry.subscribe(phone, order);
        registry.subscribe(phone, other);
        registry.subscribe(laptop, order);

        registry.remove(phone);

        assertEquals(Set.of(laptop), registry.subscribersOf(order));
        assertTrue(registry.subscribersOf(other).isEmpty());
        assertEquals(1, registry.watchedOrders(), "no empty entries are left behind");
    }

    @Test
    void unsubscribeStopsOneOrderOnly() {
        UUID other = UUID.randomUUID();
        registry.subscribe(phone, order);
        registry.subscribe(phone, other);

        registry.unsubscribe(phone, order);

        assertTrue(registry.subscribersOf(order).isEmpty());
        assertEquals(Set.of(phone), registry.subscribersOf(other));
    }

    @Test
    void oneConnectionCannotWatchUnlimitedOrders() {
        assertTrue(registry.subscribe(phone, UUID.randomUUID()));
        assertTrue(registry.subscribe(phone, order));
        assertFalse(registry.subscribe(phone, UUID.randomUUID()), "limit is 2");
        assertTrue(registry.subscribe(phone, order), "an order already watched is fine");

        registry.unsubscribe(phone, order);
        assertTrue(registry.subscribe(phone, UUID.randomUUID()), "room again after unsubscribing");
    }
}
