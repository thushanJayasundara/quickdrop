package com.quickdrop.notification.adapter.in.websocket;

import com.quickdrop.notification.adapter.in.websocket.SubscriptionRegistryTest.FakeSubscriber;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RiderRegistryTest {

    final RiderRegistry riders = new RiderRegistry();
    final FakeSubscriber phone = new FakeSubscriber("phone");
    final FakeSubscriber tablet = new FakeSubscriber("tablet");
    final FakeSubscriber other = new FakeSubscriber("other");

    @Test
    void aCourierOnTwoDevicesGetsTheOfferOnBoth() {
        riders.watch(phone, "aino");
        riders.watch(tablet, "aino");
        riders.watch(other, "bea");
        riders.watch(phone, "aino"); // twice: harmless

        assertEquals(Set.of(phone, tablet), riders.subscribersOf("aino"));
        assertEquals(Set.of(other), riders.subscribersOf("bea"));
        assertEquals(2, riders.watchingCouriers());
    }

    @Test
    void aClosedConnectionIsForgottenAndLeavesNoEmptySets() {
        riders.watch(phone, "aino");
        riders.remove(phone);
        riders.remove(phone); // twice: harmless
        riders.remove(other); // never watched: harmless

        assertTrue(riders.subscribersOf("aino").isEmpty());
        assertEquals(0, riders.watchingCouriers());
    }
}
