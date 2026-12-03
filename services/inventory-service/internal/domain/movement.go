package domain

import (
	"time"

	"github.com/google/uuid"
)

// MovementReason says why stock physically changed.
type MovementReason string

const (
	ReasonReceived        MovementReason = "RECEIVED"         // delivery from a vendor
	ReasonSale            MovementReason = "SALE"             // order packed
	ReasonDamage          MovementReason = "DAMAGE"           // broken, spoiled, thrown away
	ReasonCountCorrection MovementReason = "COUNT_CORRECTION" // stock count found a difference
	ReasonReturn          MovementReason = "RETURN"           // customer return back to the shelf
)

// Valid reports whether r is a known reason.
func (r MovementReason) Valid() bool {
	switch r {
	case ReasonReceived, ReasonSale, ReasonDamage, ReasonCountCorrection, ReasonReturn:
		return true
	}
	return false
}

// Movement is one row in the stock ledger. Rows are only ever added, never changed or deleted,
// so the current OnHand can always be explained as the sum of its movements.
// Reservations are not movements: nothing physical happens when stock is promised.
type Movement struct {
	ID        uuid.UUID
	StoreID   uuid.UUID
	ProductID uuid.UUID
	Delta     int
	Reason    MovementReason
	RefID     uuid.UUID // the order, purchase order or count that caused it
	At        time.Time
}

// NewMovement validates and creates a ledger row.
func NewMovement(storeID, productID uuid.UUID, delta int, reason MovementReason, refID uuid.UUID, at time.Time) (Movement, error) {
	if delta == 0 {
		return Movement{}, ErrInvalidQuantity
	}
	if !reason.Valid() {
		return Movement{}, ErrUnknownReason
	}
	return Movement{ID: uuid.New(), StoreID: storeID, ProductID: productID, Delta: delta, Reason: reason, RefID: refID, At: at}, nil
}
