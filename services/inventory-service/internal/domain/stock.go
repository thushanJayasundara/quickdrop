package domain

import "github.com/google/uuid"

// StockItem is the stock of one product in one store.
//
//	OnHand    physically on the shelf
//	Reserved  promised to orders that are not packed yet
//	Available OnHand - Reserved: what a new customer can still buy
//
// Invariant: 0 <= Reserved <= OnHand.
//
// In production the Postgres adapter enforces the same rule atomically with a conditional UPDATE,
// so two parallel orders can never both take the last item. These methods are the rule written
// in Go: used by the in-memory fake and the unit tests, and they document what the SQL must do.
type StockItem struct {
	StoreID   uuid.UUID
	ProductID uuid.UUID
	OnHand    int
	Reserved  int
}

// Available is what can still be promised to new orders.
func (s StockItem) Available() int {
	return s.OnHand - s.Reserved
}

// Reserve promises qty to an order. The shelf does not change.
func (s *StockItem) Reserve(qty int) error {
	if qty <= 0 {
		return ErrInvalidQuantity
	}
	if s.Available() < qty {
		return ErrInsufficientStock
	}
	s.Reserved += qty
	return nil
}

// Release takes back a promise (order cancelled or reservation timed out). The shelf does not change.
func (s *StockItem) Release(qty int) error {
	if qty <= 0 {
		return ErrInvalidQuantity
	}
	if qty > s.Reserved {
		return ErrReservedExceeded
	}
	s.Reserved -= qty
	return nil
}

// Commit turns a promise into a sale when the order is packed: the items leave the shelf.
func (s *StockItem) Commit(qty int) error {
	if qty <= 0 {
		return ErrInvalidQuantity
	}
	if qty > s.Reserved {
		return ErrReservedExceeded
	}
	s.Reserved -= qty
	s.OnHand -= qty
	return nil
}

// Sell takes free stock off the shelf with no promise first. Used for a late pack: the
// order's reservation ran out and its stock went back on sale, but the items are already in
// the bag. Only what nobody else is promised can go, so a late pack never steals from an order.
func (s *StockItem) Sell(qty int) error {
	if qty <= 0 {
		return ErrInvalidQuantity
	}
	if qty > s.Available() {
		return ErrInsufficientStock
	}
	s.OnHand -= qty
	return nil
}

// Receive adds a delivery to the shelf.
func (s *StockItem) Receive(qty int) error {
	if qty <= 0 {
		return ErrInvalidQuantity
	}
	s.OnHand += qty
	return nil
}

// Adjust records damage, theft or a stock count correction. Delta may be negative.
// Stock may drop below what is reserved (the milk really did break); the open orders
// for it then show up as short picks. It can never drop below zero.
func (s *StockItem) Adjust(delta int) error {
	if delta == 0 {
		return ErrInvalidQuantity
	}
	if s.OnHand+delta < 0 {
		return ErrNegativeStock
	}
	s.OnHand += delta
	return nil
}
