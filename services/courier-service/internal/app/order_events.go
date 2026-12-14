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

// Event types courier-service reacts to on the restaurant.orders topic (order-service).
const (
	RestaurantOrderAccepted  = "OrderAccepted"  // the kitchen starts cooking: send a courier now
	RestaurantOrderPickedUp  = "OrderPickedUp"  // the kitchen handed the bag to our courier
	RestaurantOrderCancelled = "OrderCancelled" // rejected or cancelled before pickup
)

// PickupKindRestaurant is the pickups.kind of a restaurant.
const PickupKindRestaurant = "RESTAURANT"

// OrderEvent is the part of an order event courier-service needs (decoded by the Kafka adapter),
// from fulfillment.orders or restaurant.orders.
type OrderEvent struct {
	EventID      string
	EventType    string
	OrderID      string
	StoreID      string
	CourierID    string
	CancelReason string
	Pickup       *domain.Pickup // restaurant events only: where to collect the food
	Dropoff      *domain.Point  // restaurant OrderAccepted: the customer's door (counts for the courier's pay)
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
	return s.handleOnce(ctx, e, s.routeOrderEvent)
}

// HandleRestaurantEvent reacts to one restaurant.orders event, with the same two layers of
// idempotency as HandleOrderEvent.
func (s *Service) HandleRestaurantEvent(ctx context.Context, e OrderEvent) (string, error) {
	return s.handleOnce(ctx, e, s.routeRestaurantEvent)
}

func (s *Service) handleOnce(ctx context.Context, e OrderEvent,
	route func(context.Context, OrderEvent) (string, error)) (string, error) {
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

	outcome, err := route(ctx, e)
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
		return s.handedOver(ctx, e)

	case FulfillmentOrderCancelled:
		return s.orderCancelled(ctx, e)

	default:
		return OutcomeIgnored, nil // OrderPlaced, OrderPicked, ...: not courier business
	}
}

func (s *Service) routeRestaurantEvent(ctx context.Context, e OrderEvent) (string, error) {
	switch e.EventType {
	case RestaurantOrderAccepted:
		// Dispatch at ACCEPT, not at "ready": the courier rides while the kitchen cooks, and
		// waits at the door if the food is not ready yet.
		if e.Pickup == nil || !ids.Valid(e.Pickup.ID) {
			return "", permanent(errors.New("OrderAccepted without a valid pickup"))
		}
		if err := s.store.SavePickup(ctx, *e.Pickup, PickupKindRestaurant); err != nil {
			return "", err // database hiccup: retry
		}
		_, err := s.Dispatch(ctx, DispatchRequest{OrderID: e.OrderID, OrderType: domain.OrderRestaurant,
			PickupID: e.Pickup.ID, Dropoff: e.Dropoff})
		return OutcomeDispatched, err

	case RestaurantOrderPickedUp:
		return s.handedOver(ctx, e)

	case RestaurantOrderCancelled:
		return s.orderCancelled(ctx, e)

	default:
		return OutcomeIgnored, nil // OrderPlaced, OrderReady, OrderDelivered (we sent that one)
	}
}

// handedOver: the store or the kitchen gave the bag to a courier.
func (s *Service) handedOver(ctx context.Context, e OrderEvent) (string, error) {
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
		// The bag went to a different courier than we assigned: a human must look.
		return "", permanent(err)
	default:
		return "", err
	}
}

// orderCancelled releases the courier, if one was on the way.
func (s *Service) orderCancelled(ctx context.Context, e OrderEvent) (string, error) {
	_, err := s.CancelOrder(ctx, e.OrderID, e.CancelReason)
	switch {
	case err == nil:
		return OutcomeCancelled, nil
	case errors.Is(err, domain.ErrAlreadyPickedUp), errors.Is(err, domain.ErrInvalidTransition):
		return "", permanent(err) // the courier has the bag, or it was delivered: support must act
	default:
		return "", err
	}
}
