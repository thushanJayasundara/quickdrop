package domain

import (
	"time"

	"github.com/google/uuid"
)

// ReservationStatus is where a reservation is in its life.
//
//	PENDING ──commit──▶ COMMITTED   (order packed, items left the shelf)
//	   │                    ▲
//	   │                    └── late commit: packed after all, if the stock is still free
//	   ├──release──▶ RELEASED        (order cancelled)
//	   └──timeout──▶ EXPIRED ────────┘  (not packed in time: stock went back on sale meanwhile)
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

	// Returned is set by CommitPicked: what was reserved but not picked (short picks).
	// The repository puts it back on sale in the same transaction as the commit.
	Returned []ReservationLine

	// Late is set by CommitPicked on an EXPIRED reservation: nothing is held for the order any
	// more, so the repository must take the items from FREE stock (and refuse if it is gone).
	Late bool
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

// Commit marks the whole reservation as packed (see CommitPicked).
func (r *Reservation) Commit(now time.Time) error { return r.CommitPicked(nil, now) }

// CommitPicked marks the reservation as packed with what the picker really put in the bag.
// Afterwards Lines holds what leaves the shelf and Returned what goes back on sale.
// An empty picked list means "everything reserved was picked".
//
// A slow picker is normal on a shop floor, so time alone never refuses a pack:
//   - PENDING past its time (the expiry job has not run yet): the stock is still held, commit as usual.
//   - EXPIRED: the stock went back on sale, but the items are in the bag. Commit late (Late = true):
//     the repository takes them from free stock, or refuses with ErrInsufficientStock.
//
// A RELEASED reservation (order cancelled) or a COMMITTED one cannot be committed.
func (r *Reservation) CommitPicked(picked []ReservationLine, now time.Time) error {
	switch r.Status {
	case StatusPending:
	case StatusExpired:
		r.Late = true
	default:
		return ErrReservationNotOpen
	}
	if len(picked) == 0 {
		r.Status = StatusCommitted
		return nil
	}

	reserved := make(map[uuid.UUID]int, len(r.Lines))
	for _, l := range r.Lines {
		reserved[l.ProductID] = l.Quantity
	}
	took := make(map[uuid.UUID]int, len(picked))
	for _, p := range picked {
		q, ok := reserved[p.ProductID]
		switch {
		case !ok:
			return ErrNotReserved
		case p.Quantity <= 0:
			return ErrInvalidQuantity
		case took[p.ProductID] > 0:
			return ErrDuplicateProduct
		case p.Quantity > q:
			return ErrPickedTooMany
		}
		took[p.ProductID] = p.Quantity
	}

	var take, back []ReservationLine
	for _, l := range r.Lines { // keep the reservation's line order
		if q := took[l.ProductID]; q > 0 {
			take = append(take, ReservationLine{ProductID: l.ProductID, Quantity: q})
		}
		if rest := l.Quantity - took[l.ProductID]; rest > 0 {
			back = append(back, ReservationLine{ProductID: l.ProductID, Quantity: rest})
		}
	}
	if r.Late {
		back = nil // an expired reservation holds nothing: the rest is already back on sale
	}
	r.Lines, r.Returned = take, back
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
