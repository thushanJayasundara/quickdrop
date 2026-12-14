package com.quickdrop.notification.application.port.out;

import com.quickdrop.notification.application.port.in.OfferUpdate;

/** Sends an offer update to the courier's connections, on every instance (Redis pub/sub). */
public interface OfferPublisher {

    void publish(OfferUpdate update);
}
