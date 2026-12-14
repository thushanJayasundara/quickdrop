package com.quickdrop.notification.application.port.in;

/** Called by the courier.dispatch consumer for offer events. No state: each event is pushed once. */
public interface HandleOfferEventsUseCase {

    void onOfferEvent(OfferEvent event);
}
