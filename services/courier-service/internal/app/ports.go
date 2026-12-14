// Package app holds the use cases: go online, share a location, find the nearest free
// courier for an order, and move a delivery forward. It talks to the outside only through
// the interfaces in this file (ports), so the tests run with in-memory fakes.
package app

import (
	"context"
	"time"

	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/domain"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/outbox"
)

// Store is the database (Postgres). It is the source of truth for who is free.
type Store interface {
	// Transact runs fn in one transaction: all changes and outbox events are saved, or none.
	Transact(ctx context.Context, fn func(ctx context.Context, tx Tx) error) error

	Courier(ctx context.Context, id string) (*domain.Courier, error)
	Assignment(ctx context.Context, id string) (*domain.Assignment, error)
	AssignmentForOrder(ctx context.Context, orderID string) (*domain.Assignment, error)
	// WaitingAssignments returns orders still without a courier, oldest first.
	WaitingAssignments(ctx context.Context, limit int) ([]*domain.Assignment, error)
	// OfferForCourier returns the order offered to this courier right now (domain.ErrNotFound if none).
	OfferForCourier(ctx context.Context, courierID string) (*domain.Assignment, error)
	// ExpiredOffers returns OFFERED assignments whose deadline is at or before now, oldest deadline first.
	ExpiredOffers(ctx context.Context, now time.Time, limit int) ([]*domain.Assignment, error)
	Pickup(ctx context.Context, id string) (domain.Pickup, error)
	// SavePickup adds or moves a pickup point. Restaurants arrive this way: their location comes
	// with their first accepted order (OrderAccepted), so courier-service never calls venue-service.
	SavePickup(ctx context.Context, p domain.Pickup, kind string) error

	// EventProcessed / MarkEventProcessed remember Kafka eventIds already handled (idempotent consumer).
	EventProcessed(ctx context.Context, eventID string) (bool, error)
	MarkEventProcessed(ctx context.Context, eventID string) error

	// Stats is for the ops dashboard and the metrics gauges.
	Stats(ctx context.Context) (StoreStats, error)

	// OnlineCouriers returns up to limit couriers that are not OFFLINE (free or on a delivery),
	// for the live map on the ops dashboard.
	OnlineCouriers(ctx context.Context, limit int) ([]*domain.Courier, error)
}

// StoreStats counts couriers by status and orders still waiting for one.
type StoreStats struct {
	Couriers           map[domain.CourierStatus]int
	Waiting            int
	OldestWaitingSince time.Time // zero when nobody waits
}

// Tx is one open transaction.
type Tx interface {
	Courier(ctx context.Context, id string) (*domain.Courier, error)
	Assignment(ctx context.Context, id string) (*domain.Assignment, error)
	AssignmentForOrder(ctx context.Context, orderID string) (*domain.Assignment, error)
	InsertCourier(ctx context.Context, c *domain.Courier) error
	// UpdateCourier saves only if nobody changed the row since it was read
	// (version check), then bumps c.Version. Otherwise domain.ErrConflict.
	UpdateCourier(ctx context.Context, c *domain.Courier) error
	// InsertAssignment returns domain.ErrConflict if the order already has one.
	InsertAssignment(ctx context.Context, a *domain.Assignment) error
	// UpdateAssignment saves with a version check. domain.ErrConflict also when the courier
	// would get a second active delivery or a second open offer (unique indexes).
	UpdateAssignment(ctx context.Context, a *domain.Assignment) error
	AddEvents(ctx context.Context, events ...outbox.Event) error
}

// Positions is the live map (Redis GEO). It is fast but only a HINT about who is free:
// the claim in the Store decides. If the two disagree, the Store wins and the hint is fixed.
type Positions interface {
	// Update saves where the courier is and whether they can take an order.
	Update(ctx context.Context, courierID string, p domain.Point, free bool, at time.Time) error
	// SetFree adds or removes the courier from the "free" set at their last known position.
	SetFree(ctx context.Context, courierID string, free bool) error
	// NearbyFree returns free couriers within radiusMeters, nearest first.
	NearbyFree(ctx context.Context, center domain.Point, radiusMeters float64, limit int) ([]Candidate, error)
	// Position returns the last known position (domain.ErrNotFound if none).
	Position(ctx context.Context, courierID string) (Candidate, error)
}

// Candidate is a courier found on the map.
type Candidate struct {
	CourierID      string
	Point          domain.Point
	DistanceMeters float64
	SeenAt         time.Time
}

// LocationStream sends live positions to the courier.locations topic for the live map.
// Best effort, no outbox: a lost position is replaced by the next one a few seconds later.
type LocationStream interface {
	Publish(ctx context.Context, courierID string, p domain.Point, at time.Time) error
}

// NoLocationStream is used until Kafka is wired (and in tests).
type NoLocationStream struct{}

func (NoLocationStream) Publish(context.Context, string, domain.Point, time.Time) error { return nil }
