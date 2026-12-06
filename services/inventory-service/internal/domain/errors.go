// Package domain holds the inventory business rules. It has no database, HTTP, gRPC or Kafka code,
// so every rule can be unit tested in milliseconds.
package domain

import "errors"

// Errors are plain values. Callers check them with errors.Is(err, domain.ErrInsufficientStock),
// and the adapters map them to gRPC / HTTP status codes.
var (
	ErrInvalidQuantity    = errors.New("quantity must be greater than zero")
	ErrInsufficientStock  = errors.New("insufficient stock")
	ErrNegativeStock      = errors.New("stock cannot go below zero")
	ErrReservedExceeded   = errors.New("cannot release or commit more than is reserved")
	ErrEmptyReservation   = errors.New("a reservation needs at least one line")
	ErrDuplicateProduct   = errors.New("a product can appear only once in a reservation")
	ErrReservationNotOpen = errors.New("reservation is not pending")
	ErrReservationExpired = errors.New("reservation has expired")
	ErrNotReserved        = errors.New("product is not in this reservation")
	ErrPickedTooMany      = errors.New("picked more than was reserved")
	ErrInvalidExpiry      = errors.New("a lot needs an expiry date")
	ErrUnknownReason      = errors.New("unknown movement reason")
)
