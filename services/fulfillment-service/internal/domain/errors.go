// Package domain holds the fulfillment business rules: the life of a grocery order inside a
// dark store, from "placed" to "handed to the courier". No database, HTTP, gRPC or Kafka code
// lives here, so every rule is a fast unit test.
package domain

import (
	"errors"
	"fmt"
)

// Errors are plain values. Callers check them with errors.Is, and the adapters map them to
// HTTP / gRPC status codes.
var (
	ErrInvalidOrder       = errors.New("invalid order")
	ErrInvalidQuantity    = errors.New("quantity must be greater than zero")
	ErrDuplicateProduct   = errors.New("a product can appear only once in an order")
	ErrInvalidTransition  = errors.New("invalid status change")
	ErrNotPicking         = errors.New("order is not being picked")
	ErrWrongPicker        = errors.New("order is being picked by someone else")
	ErrUnknownProduct     = errors.New("product is not in this order")
	ErrOverPick           = errors.New("cannot pick more than was ordered")
	ErrLineClosed         = errors.New("line is already fully picked or marked short")
	ErrPickingIncomplete  = errors.New("every line must be fully picked or marked short")
	ErrNothingPicked      = errors.New("nothing was picked; cancel the order instead")
	ErrMissingCourier     = errors.New("courier id is required")
	ErrMissingPicker      = errors.New("picker id is required")
	ErrMissingCancelCause = errors.New("cancel reason is required")
)

// TransitionError says which status change was refused. errors.Is(err, ErrInvalidTransition)
// is true for it, so callers that only care about the kind of error stay simple.
type TransitionError struct {
	From, To Status
}

func (e *TransitionError) Error() string {
	return fmt.Sprintf("invalid status change: %s → %s", e.From, e.To)
}

func (e *TransitionError) Is(target error) bool { return target == ErrInvalidTransition }
