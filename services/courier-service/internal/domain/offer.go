package domain

import (
	"math"
	"slices"
	"time"
)

// An order is OFFERED to one courier at a time. The courier sees what they would earn and how far
// they would ride, and accepts or declines. Declined or ignored (timeout): the next courier gets it.
//
//	WAITING ──offer──► OFFERED ──accept──► ASSIGNED ──► ...
//	   ▲                  │
//	   └──decline/expire──┘  (that courier is not asked again in this round)

// PayRules decide what a courier earns for one delivery. Money is integer cents (golden rule 3).
type PayRules struct {
	BaseCents  int64 // for every delivery, however short
	PerKmCents int64 // for every km of the whole trip (courier → pickup → customer)
}

// DefaultPayRules: €3.00 per delivery + €0.80 per km.
func DefaultPayRules() PayRules { return PayRules{BaseCents: 300, PerKmCents: 80} }

// Trip is the ride a courier is offered, in road meters (straight line × roadFactor).
type Trip struct {
	ToPickupMeters  int // courier → store or restaurant
	ToDropoffMeters int // store or restaurant → customer; 0 when the customer's address is not known
}

// NewTrip estimates the ride. dropoff is nil when the order does not say where the customer is
// (grocery orders do not carry an address yet); then only the ride to the pickup counts.
func NewTrip(courier, pickup Point, dropoff *Point) Trip {
	t := Trip{ToPickupMeters: roadMeters(courier.DistanceMeters(pickup))}
	if dropoff != nil {
		t.ToDropoffMeters = roadMeters(pickup.DistanceMeters(*dropoff))
	}
	return t
}

// TotalMeters is the whole ride.
func (t Trip) TotalMeters() int { return t.ToPickupMeters + t.ToDropoffMeters }

// Pay is what the courier earns for this trip, rounded to the nearest cent.
func (r PayRules) Pay(t Trip) int64 {
	perKm := (r.PerKmCents*int64(t.TotalMeters()) + 500) / 1000
	return r.BaseCents + perKm
}

func roadMeters(straight float64) int { return int(math.Round(straight * roadFactor)) }

// Offer is the open question "do you want this order?" to one courier.
type Offer struct {
	CourierID string
	OfferedAt time.Time
	ExpiresAt time.Time
}

// Open is true while a courier holds the offer.
func (o Offer) Open() bool { return o.CourierID != "" }

// SecondsLeft until the offer expires (0 when expired).
func (o Offer) SecondsLeft(now time.Time) int {
	return max(0, int(math.Ceil(o.ExpiresAt.Sub(now).Seconds())))
}

// OfferTo asks one courier. distanceMeters is the straight line courier → pickup (for the ETA).
// A courier who already said no in this round is not asked again.
func (a *Assignment) OfferTo(courierID string, distanceMeters float64, trip Trip, payCents int64,
	ttl time.Duration, now time.Time) error {
	if a.Status != AssignmentWaiting {
		return ErrInvalidTransition
	}
	if a.HasDeclined(courierID) {
		return ErrAlreadyDeclined
	}
	a.Status = AssignmentOffered
	a.Offer = Offer{CourierID: courierID, OfferedAt: now, ExpiresAt: now.Add(ttl)}
	a.DistanceMeters = int(math.Round(distanceMeters))
	a.Trip = trip
	a.PayCents = payCents
	a.Offers++
	a.UpdatedAt = now
	return nil
}

// AcceptOffer: the courier said yes in time. The trip and pay they saw stay on the assignment.
func (a *Assignment) AcceptOffer(courierID string, eta time.Duration, now time.Time) error {
	if err := a.mustHoldOffer(courierID); err != nil {
		return err
	}
	if !now.Before(a.Offer.ExpiresAt) {
		return ErrOfferExpired
	}
	a.Status = AssignmentAssigned
	a.CourierID = courierID
	a.ETASeconds = int(eta.Seconds())
	a.AssignedAt = now
	a.Offer = Offer{}
	a.UpdatedAt = now
	return nil
}

// DeclineOffer: the courier said no. The order waits for the next courier.
func (a *Assignment) DeclineOffer(courierID string, now time.Time) error {
	if err := a.mustHoldOffer(courierID); err != nil {
		return err
	}
	a.backToWaiting(now)
	return nil
}

// ExpireOffer: the courier did not answer in time; counts as a "no". Returns who held it.
func (a *Assignment) ExpireOffer(now time.Time) (string, error) {
	if a.Status != AssignmentOffered {
		return "", ErrInvalidTransition
	}
	if now.Before(a.Offer.ExpiresAt) {
		return "", ErrOfferStillOpen
	}
	courierID := a.Offer.CourierID
	a.backToWaiting(now)
	return courierID, nil
}

// HasDeclined is true if the courier said no (or let the offer expire) in this round.
func (a *Assignment) HasDeclined(courierID string) bool {
	return slices.Contains(a.DeclinedBy, courierID)
}

// StartNewRound forgets who said no: everyone nearby declined, so ask them again
// (pay or their situation may have changed). Only while waiting.
func (a *Assignment) StartNewRound(now time.Time) {
	if a.Status == AssignmentWaiting && len(a.DeclinedBy) > 0 {
		a.DeclinedBy = nil
		a.UpdatedAt = now
	}
}

func (a *Assignment) backToWaiting(now time.Time) {
	a.DeclinedBy = append(a.DeclinedBy, a.Offer.CourierID)
	a.Status = AssignmentWaiting
	a.Offer = Offer{}
	a.DistanceMeters = 0
	a.Trip = Trip{}
	a.PayCents = 0
	a.UpdatedAt = now
}

func (a *Assignment) mustHoldOffer(courierID string) error {
	if a.Status != AssignmentOffered {
		return ErrNoOpenOffer
	}
	if a.Offer.CourierID != courierID {
		return ErrNotYourOffer
	}
	return nil
}
