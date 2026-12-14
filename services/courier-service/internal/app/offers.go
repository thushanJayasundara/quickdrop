package app

import (
	"context"
	"errors"
	"fmt"

	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/domain"
)

// Offer mode: the order goes to ONE courier at a time, with what they would earn and how far
// they would ride. They accept or decline; silence for Config.OfferTTL counts as a no.
//
//	Dispatch / RetryWaiting ──► tryOffer: nearest free courier who has not said no
//	                              └─► OFFERED + CourierOffered event (pushed to the courier's app)
//	AcceptOffer  ──► ASSIGNED + courier BUSY + CourierAssigned (same as auto mode from here on)
//	DeclineOffer ──► WAITING  + OfferDeclined ──► tryOffer the next courier at once
//	ExpireOffers ──► same as a decline, reason EXPIRED (a job every second)
//
// Safety: a courier holds at most one open offer (unique index in Postgres), and only the
// courier the order is offered to can answer, before the deadline (domain rules).

// Why an offer was handed back (the reason in the OfferDeclined event).
const (
	DeclineDeclined = "DECLINED" // the courier tapped "decline"
	DeclineExpired  = "EXPIRED"  // no answer in time
	DeclineOffline  = "OFFLINE"  // the courier ended the shift while holding it
)

// OfferView is what the courier app shows: the order, where to collect it, the trip and the pay.
type OfferView struct {
	Assignment *domain.Assignment
	PickupName string
}

// CurrentOffer is the open offer for this courier, or domain.ErrNotFound.
func (s *Service) CurrentOffer(ctx context.Context, courierID string) (OfferView, error) {
	a, err := s.store.OfferForCourier(ctx, courierID)
	if err != nil {
		return OfferView{}, err
	}
	view := OfferView{Assignment: a}
	if p, err := s.store.Pickup(ctx, a.PickupID); err == nil {
		view.PickupName = p.Name
	}
	return view, nil
}

// AcceptOffer: the courier says yes. In one transaction the courier becomes BUSY and the
// order ASSIGNED, and CourierAssigned goes to the outbox, exactly as in auto mode.
func (s *Service) AcceptOffer(ctx context.Context, courierID, assignmentID string) (*domain.Assignment, error) {
	var out *domain.Assignment
	err := s.store.Transact(ctx, func(ctx context.Context, tx Tx) error {
		now := s.now()
		a, err := tx.Assignment(ctx, assignmentID)
		if err != nil {
			return err
		}
		c, err := tx.Courier(ctx, courierID)
		if err != nil {
			return err
		}
		eta := domain.TravelTime(float64(a.DistanceMeters), c.Vehicle)
		if err := a.AcceptOffer(courierID, eta, now); err != nil {
			return err
		}
		if err := c.Claim(a.ID, now); err != nil {
			return err
		}
		if err := tx.UpdateCourier(ctx, c); err != nil {
			return err
		}
		if err := tx.UpdateAssignment(ctx, a); err != nil {
			return err
		}
		out = a
		return tx.AddEvents(ctx, dispatchEvent(s.newID(), EventCourierAssigned, a, now))
	})
	if err != nil {
		return nil, err
	}
	s.setFree(ctx, courierID, false)
	s.observer.OfferAnswered("accepted")
	s.observer.Dispatched("assigned", float64(out.DistanceMeters))
	s.log.InfoContext(ctx, "offer accepted", "order", out.OrderID, "courier", courierID,
		"pay_cents", out.PayCents, "trip_m", out.Trip.TotalMeters())
	return out, nil
}

// DeclineOffer: the courier says no. The next courier gets the offer at once.
func (s *Service) DeclineOffer(ctx context.Context, courierID, assignmentID string) error {
	return s.answerNo(ctx, assignmentID, courierID, DeclineDeclined)
}

// ExpireOffers hands back offers nobody answered in time and offers the orders to the next
// courier. Called by a job every second; safe on several instances (version check).
func (s *Service) ExpireOffers(ctx context.Context, limit int) (int, error) {
	expired, err := s.store.ExpiredOffers(ctx, s.now(), limit)
	if err != nil {
		return 0, err
	}
	n := 0
	for _, a := range expired {
		err := s.answerNo(ctx, a.ID, "", DeclineExpired)
		switch {
		case err == nil:
			n++
		case errors.Is(err, domain.ErrNoOpenOffer), errors.Is(err, domain.ErrInvalidTransition),
			errors.Is(err, domain.ErrOfferStillOpen), errors.Is(err, domain.ErrConflict):
			// answered, cancelled or expired by another instance meanwhile: nothing to do
		default:
			s.log.ErrorContext(ctx, "offer expiry failed", "order", a.OrderID, "err", err)
		}
	}
	return n, nil
}

// answerNo puts the order back to WAITING (OfferDeclined event) and offers it to the next
// courier. courierID is "" for an expiry (whoever held it).
func (s *Service) answerNo(ctx context.Context, assignmentID, courierID, reason string) error {
	var declined *domain.Assignment
	err := s.store.Transact(ctx, func(ctx context.Context, tx Tx) error {
		now := s.now()
		a, err := tx.Assignment(ctx, assignmentID)
		if err != nil {
			return err
		}
		holder := courierID
		if reason == DeclineExpired {
			if holder, err = a.ExpireOffer(now); err != nil {
				return err
			}
		} else if err := a.DeclineOffer(courierID, now); err != nil {
			return err
		}
		if err := tx.UpdateAssignment(ctx, a); err != nil {
			return err
		}
		declined = a
		return tx.AddEvents(ctx, offerDeclinedEvent(s.newID(), a, holder, reason, now))
	})
	if err != nil {
		return err
	}
	s.observer.OfferAnswered(map[string]string{DeclineDeclined: "declined", DeclineExpired: "expired",
		DeclineOffline: "offline"}[reason])
	if _, err := s.tryOffer(ctx, declined.ID, false); err != nil {
		// the "no" is saved; the retry job offers the order again in a few seconds
		s.log.WarnContext(ctx, "next offer failed, the retry job will try again", "order", declined.OrderID, "err", err)
	}
	return nil
}

// tryOffer offers a waiting order to the nearest free courier who has not said no.
//
// newRound: when every courier nearby has said no, start again from the nearest (only the
// retry job does this, so a courier who just declined is not asked again the same second).
func (s *Service) tryOffer(ctx context.Context, assignmentID string, newRound bool) (*domain.Assignment, error) {
	a, err := s.store.Assignment(ctx, assignmentID)
	if err != nil {
		return nil, err
	}
	if a.Status != domain.AssignmentWaiting {
		return a, nil
	}
	found, err := s.positions.NearbyFree(ctx, a.Pickup, s.cfg.SearchRadiusMeters, s.cfg.MaxCandidates)
	if err != nil {
		return nil, fmt.Errorf("search couriers: %w", err)
	}
	now := s.now()
	var fresh, notAsked []Candidate
	for _, c := range found {
		if now.Sub(c.SeenAt) > s.cfg.MaxPositionAge {
			continue // we do not know where they are any more
		}
		fresh = append(fresh, c)
		if !a.HasDeclined(c.CourierID) {
			notAsked = append(notAsked, c)
		}
	}
	candidates, restart := notAsked, false
	if len(notAsked) == 0 && len(fresh) > 0 && newRound {
		candidates, restart = fresh, true // everyone nearby said no: ask again from the nearest
	}
	for _, cand := range candidates {
		offered, err := s.offer(ctx, a.ID, cand, restart)
		switch {
		case err == nil:
			s.observer.Dispatched("offered", cand.DistanceMeters)
			s.log.InfoContext(ctx, "order offered", "order", offered.OrderID, "courier", cand.CourierID,
				"pay_cents", offered.PayCents, "trip_m", offered.Trip.TotalMeters(), "offer_no", offered.Offers)
			return offered, nil
		case errors.Is(err, domain.ErrConflict):
			s.observer.ClaimLost("conflict") // the courier holds another offer, or the order changed: next
		case errors.Is(err, domain.ErrCourierNotAvailable), errors.Is(err, domain.ErrCourierOffline),
			errors.Is(err, domain.ErrNotFound):
			s.observer.ClaimLost("stale_hint")
			s.setFree(ctx, cand.CourierID, false)
		case errors.Is(err, domain.ErrAlreadyDeclined):
			// said no a moment ago (another instance): next
		case errors.Is(err, domain.ErrInvalidTransition):
			return s.store.Assignment(ctx, a.ID) // offered or cancelled meanwhile
		default:
			return nil, err
		}
	}
	return s.noteNobody(ctx, a.ID)
}

// offer makes one offer in one transaction: the courier must be free right now (the Store is
// the truth, the map only a hint), the order WAITING, and CourierOffered goes to the outbox.
func (s *Service) offer(ctx context.Context, assignmentID string, cand Candidate, restart bool) (*domain.Assignment, error) {
	var out *domain.Assignment
	err := s.store.Transact(ctx, func(ctx context.Context, tx Tx) error {
		now := s.now()
		a, err := tx.Assignment(ctx, assignmentID)
		if err != nil {
			return err
		}
		c, err := tx.Courier(ctx, cand.CourierID)
		if err != nil {
			return err
		}
		if !c.IsFree() {
			if c.Status == domain.CourierOffline {
				return domain.ErrCourierOffline
			}
			return domain.ErrCourierNotAvailable
		}
		if restart {
			a.StartNewRound(now)
		}
		trip := domain.NewTrip(cand.Point, a.Pickup, a.Dropoff)
		if err := a.OfferTo(c.ID, cand.DistanceMeters, trip, s.cfg.Pay.Pay(trip), s.cfg.OfferTTL, now); err != nil {
			return err
		}
		if err := tx.UpdateAssignment(ctx, a); err != nil {
			return err // ErrConflict when this courier already holds another offer (unique index)
		}
		out = a
		return tx.AddEvents(ctx, offerEvent(s.newID(), a, now))
	})
	return out, err
}
