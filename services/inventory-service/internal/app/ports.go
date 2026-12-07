// Package app holds the use cases. It depends only on the domain and on the ports below.
// Adapters (Postgres, the in-memory fake) implement the ports; app never imports them.
package app

import (
	"context"
	"errors"
	"time"

	"github.com/google/uuid"

	"github.com/thushanJayasundara/quickdrop/services/inventory-service/internal/domain"
)

// Errors the ports may return, on top of the domain errors.
var (
	ErrNotFound          = errors.New("not found")
	ErrReservationExists = errors.New("a reservation for this order already exists")
	ErrConflict          = errors.New("changed by another request, try again")
	ErrUnknownStore      = errors.New("unknown store")
	// ErrBadHorizon: the expiry list looks 0..60 store days ahead.
	ErrBadHorizon = errors.New("expiringWithinDays must be between 0 and 60")
)

// StockRepository is everything the use cases need from storage.
//
// Each method is one atomic business operation: the adapter must do all of it in one
// transaction, or none of it. That is how the "no overselling" rule survives many
// parallel requests and many service instances.
type StockRepository interface {
	// CreateReservation reserves every line of r and saves r, all or nothing.
	// Returns domain.ErrInsufficientStock if any line cannot be reserved (then nothing is reserved),
	// or ErrReservationExists if the order already has a reservation.
	CreateReservation(ctx context.Context, r *domain.Reservation) error

	// FindReservationByOrder returns ErrNotFound if the order has no reservation.
	FindReservationByOrder(ctx context.Context, orderID uuid.UUID) (*domain.Reservation, error)

	// SaveCommitted stores a reservation the domain just moved PENDING -> COMMITTED:
	// r.Lines leave the shelf (oldest lots first, ledger rows written) and r.Returned
	// goes back on sale, all in one transaction.
	// Returns ErrConflict if the stored reservation is no longer PENDING.
	SaveCommitted(ctx context.Context, r *domain.Reservation, at time.Time) error

	// SaveReleased stores a reservation the domain just moved PENDING -> RELEASED or EXPIRED:
	// the reserved quantities go back on sale. Returns ErrConflict if it is no longer PENDING.
	SaveReleased(ctx context.Context, r *domain.Reservation) error

	// FindExpiredReservations returns up to limit PENDING reservations whose time ran out.
	FindExpiredReservations(ctx context.Context, now time.Time, limit int) ([]*domain.Reservation, error)

	// Receive adds a delivery: a new lot, more stock on hand and a ledger row, in one transaction.
	Receive(ctx context.Context, d Delivery) error

	// StockLevels returns the stock of the given products in one store. Unknown products are left out.
	StockLevels(ctx context.Context, storeID uuid.UUID, productIDs []uuid.UUID) ([]domain.StockItem, error)

	// ReportLotsNearExpiry finds up to limit lots that still have stock, expire between today and
	// lastDay (both included, store days) and were not reported today yet. For each it writes a
	// LotNearExpiry event to the outbox and remembers today, all in one transaction, so a lot is
	// reported at most once per store day even with several instances running.
	ReportLotsNearExpiry(ctx context.Context, today, lastDay time.Time, at time.Time, limit int) ([]NearExpiryLot, error)

	// ExpiringLots lists up to limit lots of one store that still have stock and expire on or
	// before lastDay (already expired ones included), soonest first. Read only.
	ExpiringLots(ctx context.Context, storeID uuid.UUID, lastDay time.Time, limit int) ([]NearExpiryLot, error)
}

// NearExpiryLot is a lot that will expire soon: catalog marks its product down (LotNearExpiry).
type NearExpiryLot struct {
	LotID     uuid.UUID
	StoreID   uuid.UUID
	ProductID uuid.UUID
	Quantity  int
	ExpiresOn time.Time // a date
}

// Delivery is one received lot.
type Delivery struct {
	StoreID   uuid.UUID
	ProductID uuid.UUID
	Quantity  int
	ExpiresOn time.Time
	RefID     uuid.UUID // purchase order id
	At        time.Time
}
