package com.quickdrop.notification.application.service;

import com.quickdrop.notification.application.ForbiddenOperationException;
import com.quickdrop.notification.application.port.in.OfferEvent;
import com.quickdrop.notification.application.port.in.OfferUpdate;
import com.quickdrop.notification.domain.Viewer;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OfferServiceTest {

    static final Instant T0 = Instant.parse("2026-12-14T10:00:00Z");
    static final String AINO = "c0ffee00-0000-4000-8000-000000000001";
    static final String BEA = "c0ffee00-0000-4000-8000-000000000002";

    final List<OfferUpdate> sent = new ArrayList<>();
    final OfferService service = new OfferService(sent::add);
    final UUID assignment = UUID.randomUUID();
    final UUID order = UUID.randomUUID();

    OfferEvent event(String type, String offeredTo, String courierId, String reason) {
        return new OfferEvent(type, assignment, order, "RESTAURANT", offeredTo, courierId, reason,
                612, 1300, 2600, 3900, T0.plusSeconds(30), T0);
    }

    @Test
    void anOfferOpensACardForThatCourierWithPayAndDistance() {
        service.onOfferEvent(event("CourierOffered", AINO, null, null));

        assertEquals(1, sent.size());
        OfferUpdate u = sent.getFirst();
        assertEquals(AINO, u.courierId());
        assertEquals(OfferUpdate.OPEN, u.state());
        assertEquals(612L, u.payCents());
        assertEquals(3900, u.tripMeters());
        assertEquals(T0.plusSeconds(30), u.expiresAt());
        assertEquals(order, u.orderId());
    }

    @Test
    void everyWayAnOfferEndsClosesTheCard() {
        service.onOfferEvent(event("OfferDeclined", AINO, null, "EXPIRED"));
        service.onOfferEvent(event("OfferDeclined", AINO, null, null));
        service.onOfferEvent(event("CourierAssigned", null, BEA, null));
        service.onOfferEvent(event("DispatchCancelled", BEA, null, null));

        assertEquals(List.of("EXPIRED", "DECLINED", "ACCEPTED", "CANCELLED"), sent.stream().map(OfferUpdate::reason).toList());
        assertEquals(List.of(AINO, AINO, BEA, BEA), sent.stream().map(OfferUpdate::courierId).toList());
        assertTrue(sent.stream().allMatch(u -> u.state().equals(OfferUpdate.CLOSED)));
        assertNull(sent.getFirst().payCents(), "a closed card carries no pay");
    }

    @Test
    void eventsWithoutACourierOrNotAboutOffersSendNothing() {
        service.onOfferEvent(event("DispatchCancelled", null, null, null)); // cancelled while nobody held an offer
        service.onOfferEvent(event("CourierOffered", " ", null, null));
        service.onOfferEvent(event("CourierArrived", null, AINO, null));
        assertTrue(sent.isEmpty());
    }

    @Test
    void onlyCouriersReceiveOffersAndOnlyTheirOwn() {
        assertEquals(AINO, service.offersFor(new Viewer(AINO, Set.of("COURIER"))));
        assertThrows(ForbiddenOperationException.class, () -> service.offersFor(new Viewer("someone", Set.of("CUSTOMER"))));
        assertThrows(ForbiddenOperationException.class, () -> service.offersFor(new Viewer("", Set.of("COURIER"))));
        assertThrows(ForbiddenOperationException.class, () -> service.offersFor(new Viewer("boss", Set.of("ADMIN"))));
    }
}
