package app

import (
	"context"
	"errors"
	"fmt"

	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/domain"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/ids"
)

// Event types courier-service reacts to on the fulfillment.orders topic. Others are ignored.
const (
	FulfillmentOrderPacked     = "OrderPacked"
	FulfillmentOrderHandedOver = "OrderHandedOver"
	FulfillmentOrderCancelled  = "OrderCancelled"
)

// OrderEvent is the part of a fulfillment event courier-service needs (decoded by the Kafka adapter).
type OrderEvent struct {
	EventID      string
	EventType    string
	OrderID      string
	StoreID      string
	CourierID    string
	CancelReason string
}

// ErrPermanent marks a message that retrying cannot fix (broken message, or a business rule
// says no). The consumer parks it in the dead-letter topic for a human instead of retrying.
var ErrPermanent = errors.New("permanent failure")

func permanent(err error) error { return fmt.Errorf("%w: %w", ErrPermanent, err) }

// Outcomes of HandleOrderEvent (also the metric label).
const (
	OutcomeDispatched = "dispatched"
	OutcomePickedUp   = "picked_up"
	OutcomeCancelled  = "cancelled"
	OutcomeIgnored    = "ignored"   // an event type we do not need
	OutcomeDuplicate  = "duplicate" // this eventId was handled before (Kafka redelivery)
	OutcomeSkipped    = "skipped"   // nothing to do (e.g. hand-over of an order we never dispatched)
)

// HandleOrderEvent reacts to one fulfillment event. Idempotent in two layers:
//
//  1. processed_events: an eventId seen before is dropped at once.
//  2. every use case is idempotent by itself (one assignment per order, a second cancel
//     changes nothing), so even a crash between "handled" and "marked" does no harm.
//
// A nil error means "done, commit the offset". An error wrapping ErrPermanent means
// "dead-letter it"; any other error means "retry, maybe the database is restarting".
func (s *Service) HandleOrderEvent(ctx context.Context, e OrderEvent) (string, error) {
	if !ids.Valid(e.EventID) || !ids.Valid(e.OrderID) {
		return "", permanent(fmt.Errorf("event %q: eventId and orderId must be UUIDs", e.EventType))
	}
	seen, err := s.store.EventProcessed(ctx, e.EventID)
	if err != nil {
		return "", err
	}
	if seen {
		s.observer.OrderEvent(OutcomeDuplicate)
		return OutcomeDuplicate, nil
	}

	outcome, err := s.routeOrderEvent(ctx, e)
	if err != nil {
		return "", err
	}
	if err := s.store.MarkEventProcessed(ctx, e.EventID); err != nil {
		return "", err
	}
	s.observer.OrderEvent(outcome)
	return outcome, nil
}

func (s *Service) routeOrderEvent(ctx context.Context, e OrderEvent) (string, error) {
	switch e.EventType {
	case FulfillmentOrderPacked:
		// The bag is ready: find a courier. The pickup is the dark store.
		if !ids.Valid(e.StoreID) {
			return "", permanent(errors.New("OrderPacked without a valid storeId"))
		}
		_, err := s.Dispatch(ctx, DispatchRequest{OrderID: e.OrderID, OrderType: domain.OrderGrocery, PickupID: e.StoreID})
		if errors.Is(err, domain.ErrNotFound) {
			return "", permanent(fmt.Errorf("store %s is not a known pickup: %w", e.StoreID, err))
		}
		return OutcomeDispatched, err

	case FulfillmentOrderHandedOver:
		_, err := s.PickedUp(ctx, e.OrderID, e.CourierID)
		switch {
		case err == nil:
			return OutcomePickedUp, nil
		case errors.Is(err, domain.ErrNotFound):
			// Handed to a courier we never dispatched (e.g. a walk-in courier): not our delivery.
			s.log.WarnContext(ctx, "hand-over for an order without assignment", "order", e.OrderID, "courier", e.CourierID)
			return OutcomeSkipped, nil
		case errors.Is(err, domain.ErrInvalidTransition):
			return OutcomeSkipped, nil // already picked up or finished: nothing new
		case errors.Is(err, domain.ErrNotYourAssignment):
			// The store gave the bag to a different courier than we assigned: a human must look.
			return "", permanent(err)
		default:
			return "", err
		}

	case FulfillmentOrderCancelled:
		_, err := s.CancelOrder(ctx, e.OrderID, e.CancelReason)
		switch {
		case err == nil:
			return OutcomeCancelled, nil
		case errors.Is(err, domain.ErrAlreadyPickedUp), errors.Is(err, domain.ErrInvalidTransition):
			return "", permanent(err) // the courier has the bag, or it was delivered: support must act
		default:
			return "", err
		}

	default:
		return OutcomeIgnored, nil // OrderPlaced, OrderPicked, ...: not courier business
	}
}
