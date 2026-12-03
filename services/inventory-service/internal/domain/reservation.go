package domain

import (
	"time"

	"github.com/google/uuid"
)

// ReservationStatus is where a reservation is in its life.
//
//	PENDING ──commit──▶ COMMITTED   (order packed, items left the shelf)
//	   │
//	   ├──release──▶ RELEASED        (order cancelled)
//	   └──timeout──▶ EXPIRED         (never packed in time, stock goes back on sale)
type ReservationStatus string

const (
	StatusPending   ReservationStatus = "PENDING"
	StatusCommitted ReservationStatus = "COMMITTED"
	StatusReleased  ReservationStatus = "RELEASED"
	StatusExpired   ReservationStatus = "EXPIRED"
)

// ReservationLine is one product and how many of it.
type ReservationLine struct {
	ProductID uuid.UUID
	Quantity  int
}

// Reservation holds stock for one order in one store until it is packed, cancelled or times out.
type Reservation struct {
	ID        uuid.UUID
	OrderID   uuid.UUID
	StoreID   uuid.UUID
	Lines     []ReservationLine
	Status    ReservationStatus
	CreatedAt time.Time
	ExpiresAt time.Time
}

// NewReservation validates the lines and creates a PENDING reservation that expires after ttl.
func NewReservation(orderID, storeID uuid.UUID, lines []ReservationLine, now time.Time, ttl time.Duration) (*Reservation, error) {
	if len(lines) == 0 {
		return nil, ErrEmptyReservation
	}
	seen := make(map[uuid.UUID]bool, len(lines))
	for _, l := range lines {
		if l.Quantity <= 0 {
			return nil, ErrInvalidQuantity
		}
		if seen[l.ProductID] {
			return nil, ErrDuplicateProduct
		}
		seen[l.ProductID] = true
	}
	return &Reservation{
		ID:        uuid.New(),
		OrderID:   orderID,
		StoreID:   storeID,
		Lines:     append([]ReservationLine(nil), lines...), // copy, so the caller cannot change our lines later
		Status:    StatusPending,
		CreatedAt: now,
		ExpiresAt: now.Add(ttl),
	}, nil
}

// IsExpired reports whether a pending reservation has run out of time.
func (r *Reservation) IsExpired(now time.Time) bool {
	return r.Status == StatusPending && !now.Before(r.ExpiresAt)
}

// Commit marks the reservation as packed. Only a pending, unexpired reservation can be committed.
func (r *Reservation) Commit(now time.Time) error {
	if r.Status != StatusPending {
		return ErrReservationNotOpen
	}
	if r.IsExpired(now) {
		return ErrReservationExpired
	}
	r.Status = StatusCommitted
	return nil
}

// Release cancels a pending reservation. Releasing twice is a no-op (changed=false), because
// "cancel" may be retried by a caller or arrive twice from Kafka. A committed reservation
// cannot be released: the items have already left the shelf.
func (r *Reservation) Release() (changed bool, err error) {
	switch r.Status {
	case StatusPending:
		r.Status = StatusReleased
		return true, nil
	case StatusReleased, StatusExpired:
		return false, nil
	default:
		return false, ErrReservationNotOpen
	}
}

// Expire moves a timed-out pending reservation to EXPIRED. Returns true if it changed.
func (r *Reservation) Expire(now time.Time) bool {
	if !r.IsExpired(now) {
		return false
	}
	r.Status = StatusExpired
	return true
}

// TotalQuantity is the number of items across all lines.
func (r *Reservation) TotalQuantity() int {
	total := 0
	for _, l := range r.Lines {
		total += l.Quantity
	}
	return total
}
