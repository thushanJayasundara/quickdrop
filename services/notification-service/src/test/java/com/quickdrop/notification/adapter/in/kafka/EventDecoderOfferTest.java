package com.quickdrop.notification.adapter.in.kafka;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.quickdrop.notification.application.port.in.OfferEvent;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EventDecoderOfferTest {

    final EventDecoder decoder = new EventDecoder(new ObjectMapper());
    final UUID order = UUID.randomUUID();
    final UUID assignment = UUID.randomUUID();

    String envelope(String type, String payload) {
        return """
                {"eventId":"%s","eventType":"%s","aggregateId":"%s","occurredAt":"2026-12-14T10:00:00Z","version":1,
                 "payload":%s}""".formatted(UUID.randomUUID(), type, order, payload);
    }

    @Test
    void readsAnOfferFromCourierService() {
        String offered = envelope("CourierOffered", """
                {"assignmentId":"%s","orderId":"%s","orderType":"GROCERY","status":"OFFERED","distanceMeters":497,
                 "offeredTo":"c0ffee00-0000-4000-8000-000000000001","offerExpiresAt":"2026-12-14T10:00:30Z",
                 "payCents":352,"toPickupMeters":646,"tripMeters":646}""".formatted(assignment, order));

        OfferEvent e = decoder.offerEvent(offered).orElseThrow();
        assertEquals("CourierOffered", e.eventType());
        assertEquals(assignment, e.assignmentId());
        assertEquals("c0ffee00-0000-4000-8000-000000000001", e.offeredTo());
        assertEquals(352, e.payCents());
        assertEquals(0, e.toDropoffMeters(), "no customer address on a grocery order");
        assertEquals(Instant.parse("2026-12-14T10:00:30Z"), e.expiresAt());
        assertTrue(decoder.dispatchEvent(offered).isEmpty(), "an offer does not change the customer's picture");
    }

    @Test
    void deliveryStepsThatAreNotAboutOffersAreSkipped() {
        String arrived = envelope("CourierArrived", """
                {"orderId":"%s","courierId":"c1","status":"AT_PICKUP"}""".formatted(order));
        assertTrue(decoder.offerEvent(arrived).isEmpty());
    }

    @Test
    void aBrokenOfferIsPoison() {
        assertThrows(PoisonMessageException.class,
                () -> decoder.offerEvent(envelope("CourierOffered", "{\"orderId\":\"not-a-uuid\"}")));
    }
}
