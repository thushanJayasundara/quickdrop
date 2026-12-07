package domain

import (
	"math"
	"strings"
	"time"
)

// OrderType: grocery orders come from fulfillment, restaurant orders from order-service (later).
type OrderType string

const (
	OrderGrocery    OrderType = "GROCERY"
	OrderRestaurant OrderType = "RESTAURANT"
)

func ParseOrderType(s string) (OrderType, error) {
	switch t := OrderType(strings.ToUpper(strings.TrimSpace(s))); t {
	case OrderGrocery, OrderRestaurant:
		return t, nil
	default:
		return "", ErrInvalidOrderType
	}
}

// AssignmentStatus is one delivery's journey:
//
//	WAITING ──► ASSIGNED ──► AT_PICKUP ──► PICKED_UP ──► DELIVERED
//	   └───────────┴────────────┴──► CANCELLED (only before pickup)
type AssignmentStatus string

const (
	AssignmentWaiting   AssignmentStatus = "WAITING"   // no free courier nearby yet; retried by a job
	AssignmentAssigned  AssignmentStatus = "ASSIGNED"  // courier on the way to the pickup
	AssignmentAtPickup  AssignmentStatus = "AT_PICKUP" // courier is at the store door
	AssignmentPickedUp  AssignmentStatus = "PICKED_UP" // bag handed over, on the way to the customer
	AssignmentDelivered AssignmentStatus = "DELIVERED"
	AssignmentCancelled AssignmentStatus = "CANCELLED"
)

// Assignment links one order to one courier. One assignment per order (unique order id).
type Assignment struct {
	ID             string
	OrderID        string
	OrderType      OrderType
	PickupID       string
	Pickup         Point
	Status         AssignmentStatus
	CourierID      string
	DistanceMeters int // courier → pickup when assigned
	ETASeconds     int // courier → pickup when assigned
	Attempts       int // searches that found nobody (shown on the ops dashboard)
	CancelReason   string
	Version        int
	CreatedAt      time.Time
	AssignedAt     time.Time
	UpdatedAt      time.Time
}

// NewAssignment starts the search for a courier.
func NewAssignment(id, orderID string, t OrderType, pickup Pickup, now time.Time) *Assignment {
	return &Assignment{
		ID: id, OrderID: orderID, OrderType: t, PickupID: pickup.ID, Pickup: pickup.Point,
		Status: AssignmentWaiting, CreatedAt: now, UpdatedAt: now,
	}
}

// Active is true until the delivery is finished or cancelled.
func (a *Assignment) Active() bool {
	return a.Status != AssignmentDelivered && a.Status != AssignmentCancelled
}

// NoteSearchFailed counts a search that found no free courier.
func (a *Assignment) NoteSearchFailed(now time.Time) {
	a.Attempts++
	a.UpdatedAt = now
}

// AssignTo gives the order to a courier who is distanceMeters away from the pickup.
func (a *Assignment) AssignTo(courierID string, distanceMeters float64, eta time.Duration, now time.Time) error {
	if a.Status != AssignmentWaiting {
		return ErrInvalidTransition
	}
	a.Status = AssignmentAssigned
	a.CourierID = courierID
	a.DistanceMeters = int(math.Round(distanceMeters))
	a.ETASeconds = int(eta.Seconds())
	a.AssignedAt = now
	a.UpdatedAt = now
	return nil
}

// Arrive: the courier is at the pickup.
func (a *Assignment) Arrive(courierID string, now time.Time) error {
	if err := a.mustBelongTo(courierID); err != nil {
		return err
	}
	if a.Status != AssignmentAssigned {
		return ErrInvalidTransition
	}
	a.Status = AssignmentAtPickup
	a.UpdatedAt = now
	return nil
}

// PickUp: the store handed the bag to the courier (fulfillment's OrderHandedOver).
// Allowed without "arrived" first: couriers often forget to tap the button.
func (a *Assignment) PickUp(courierID string, now time.Time) error {
	if err := a.mustBelongTo(courierID); err != nil {
		return err
	}
	if a.Status != AssignmentAssigned && a.Status != AssignmentAtPickup {
		return ErrInvalidTransition
	}
	a.Status = AssignmentPickedUp
	a.UpdatedAt = now
	return nil
}

// Deliver: the customer has the order.
func (a *Assignment) Deliver(courierID string, now time.Time) error {
	if err := a.mustBelongTo(courierID); err != nil {
		return err
	}
	if a.Status != AssignmentPickedUp {
		return ErrInvalidTransition
	}
	a.Status = AssignmentDelivered
	a.UpdatedAt = now
	return nil
}

// Cancel stops the delivery. Once the courier has the bag, a cancel needs a human
// (return the bag to the store), so it is refused here.
func (a *Assignment) Cancel(reason string, now time.Time) error {
	switch a.Status {
	case AssignmentWaiting, AssignmentAssigned, AssignmentAtPickup:
		a.Status = AssignmentCancelled
		a.CancelReason = reason
		a.UpdatedAt = now
		return nil
	case AssignmentPickedUp:
		return ErrAlreadyPickedUp
	default:
		return ErrInvalidTransition
	}
}

func (a *Assignment) mustBelongTo(courierID string) error {
	if a.CourierID == "" || a.CourierID != courierID {
		return ErrNotYourAssignment
	}
	return nil
}
