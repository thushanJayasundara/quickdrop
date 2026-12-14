package app

import (
	"encoding/json"
	"time"

	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/domain"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/outbox"
)

// Event types on the courier.dispatch topic (key = order id).
const (
	EventCourierAssigned   = "CourierAssigned"
	EventCourierArrived    = "CourierArrived"
	EventDeliveryCompleted = "DeliveryCompleted"
	EventDispatchCancelled = "DispatchCancelled"
	EventCourierOffered    = "CourierOffered" // offer mode: one courier may take the order (pushed to their app)
	EventOfferDeclined     = "OfferDeclined"  // that courier said no, timed out or went offline
)

// AggregateDispatch routes events to the courier.dispatch topic.
const AggregateDispatch = "Dispatch"

// dispatchPayload is the body of every dispatch event: one shape keeps consumers simple.
type dispatchPayload struct {
	AssignmentID   string                  `json:"assignmentId"`
	OrderID        string                  `json:"orderId"`
	OrderType      domain.OrderType        `json:"orderType"`
	PickupID       string                  `json:"pickupId"`
	Status         domain.AssignmentStatus `json:"status"`
	CourierID      string                  `json:"courierId,omitempty"`
	DistanceMeters int                     `json:"distanceMeters,omitempty"`
	ETASeconds     int                     `json:"etaSeconds,omitempty"`
	CancelReason   string                  `json:"cancelReason,omitempty"`

	// Offer mode. offeredTo names the courier whose app shows (or must close) the offer.
	OfferedTo       string     `json:"offeredTo,omitempty"`
	OfferExpiresAt  *time.Time `json:"offerExpiresAt,omitempty"`
	DeclineReason   string     `json:"declineReason,omitempty"` // DECLINED | EXPIRED | OFFLINE
	PayCents        int64      `json:"payCents,omitempty"`
	ToPickupMeters  int        `json:"toPickupMeters,omitempty"`
	ToDropoffMeters int        `json:"toDropoffMeters,omitempty"` // 0 = the customer's address is not known
	TripMeters      int        `json:"tripMeters,omitempty"`
}

func dispatchEvent(id, eventType string, a *domain.Assignment, at time.Time) outbox.Event {
	p := basePayload(a)
	if eventType == EventDispatchCancelled && a.Offer.Open() {
		p.OfferedTo = a.Offer.CourierID // cancelled while offered: that courier's app closes the offer
	}
	return newEvent(id, eventType, a, p, at)
}

// offerEvent: the order is offered to a.Offer.CourierID with the trip and the pay.
func offerEvent(id string, a *domain.Assignment, at time.Time) outbox.Event {
	p := basePayload(a)
	expires := a.Offer.ExpiresAt
	p.OfferedTo, p.OfferExpiresAt = a.Offer.CourierID, &expires
	return newEvent(id, EventCourierOffered, a, p, at)
}

// offerDeclinedEvent: courierID handed the offer back (reason DECLINED, EXPIRED or OFFLINE).
func offerDeclinedEvent(id string, a *domain.Assignment, courierID, reason string, at time.Time) outbox.Event {
	p := basePayload(a)
	p.OfferedTo, p.DeclineReason = courierID, reason
	return newEvent(id, EventOfferDeclined, a, p, at)
}

func basePayload(a *domain.Assignment) dispatchPayload {
	return dispatchPayload{
		AssignmentID: a.ID, OrderID: a.OrderID, OrderType: a.OrderType, PickupID: a.PickupID,
		Status: a.Status, CourierID: a.CourierID, DistanceMeters: a.DistanceMeters,
		ETASeconds: a.ETASeconds, CancelReason: a.CancelReason,
		PayCents: a.PayCents, ToPickupMeters: a.Trip.ToPickupMeters, ToDropoffMeters: a.Trip.ToDropoffMeters,
		TripMeters: a.Trip.TotalMeters(),
	}
}

func newEvent(id, eventType string, a *domain.Assignment, p dispatchPayload, at time.Time) outbox.Event {
	body, _ := json.Marshal(p) // plain struct: cannot fail
	return outbox.Event{
		ID: id, AggregateType: AggregateDispatch, AggregateID: a.OrderID,
		EventType: eventType, Payload: body, CreatedAt: at,
	}
}
