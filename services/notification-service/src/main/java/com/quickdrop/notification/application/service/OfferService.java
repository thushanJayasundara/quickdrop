package com.quickdrop.notification.application.service;

import com.quickdrop.notification.application.ForbiddenOperationException;
import com.quickdrop.notification.application.port.in.HandleOfferEventsUseCase;
import com.quickdrop.notification.application.port.in.OfferEvent;
import com.quickdrop.notification.application.port.in.OfferUpdate;
import com.quickdrop.notification.application.port.in.WatchOffersUseCase;
import com.quickdrop.notification.application.port.out.OfferPublisher;
import com.quickdrop.notification.domain.Viewer;

/**
 * Pushes order offers to the courier they are meant for (courier-service's offer mode).
 *
 * <pre>
 * CourierOffered     → OPEN   to offeredTo  (the card: pay, km, countdown)
 * OfferDeclined      → CLOSED to offeredTo  (DECLINED, EXPIRED or OFFLINE)
 * CourierAssigned    → CLOSED to courierId  (ACCEPTED: other devices of the same courier close it too)
 * DispatchCancelled  → CLOSED to offeredTo  (CANCELLED: the order was cancelled while on offer)
 * </pre>
 *
 * Nothing is stored: an app that (re)connects asks courier-service for the current offer, and
 * a lost push is covered by that and by the deadline. A repeated event repeats a push, which an
 * app handles by assignmentId (OPEN twice shows one card, CLOSED for a card it does not show is ignored).
 *
 * <p>No framework annotations: wired in config (golden rule 1).
 */
public class OfferService implements HandleOfferEventsUseCase, WatchOffersUseCase {

    static final String COURIER_ROLE = "COURIER";

    private final OfferPublisher publisher;

    public OfferService(OfferPublisher publisher) {
        this.publisher = publisher;
    }

    @Override
    public void onOfferEvent(OfferEvent e) {
        switch (e.eventType()) {
            case "CourierOffered" -> {
                if (present(e.offeredTo())) {
                    publisher.publish(OfferUpdate.open(e));
                }
            }
            case "OfferDeclined" -> {
                if (present(e.offeredTo())) {
                    String reason = present(e.declineReason()) ? e.declineReason() : "DECLINED";
                    publisher.publish(OfferUpdate.closed(e, e.offeredTo(), reason));
                }
            }
            case "CourierAssigned" -> {
                if (present(e.courierId())) {
                    publisher.publish(OfferUpdate.closed(e, e.courierId(), "ACCEPTED"));
                }
            }
            case "DispatchCancelled" -> {
                if (present(e.offeredTo())) {
                    publisher.publish(OfferUpdate.closed(e, e.offeredTo(), "CANCELLED"));
                }
            }
            default -> {
                // other delivery steps are not about offers
            }
        }
    }

    /** Only couriers receive offers, and only their own: the id comes from the token, never the client. */
    @Override
    public String offersFor(Viewer viewer) {
        if (!viewer.hasRole(COURIER_ROLE) || !present(viewer.subject())) {
            throw new ForbiddenOperationException("only couriers receive offers");
        }
        return viewer.subject();
    }

    private static boolean present(String s) {
        return s != null && !s.isBlank();
    }
}
