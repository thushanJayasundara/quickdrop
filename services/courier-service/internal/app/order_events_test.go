package app_test

import (
	"errors"
	"testing"

	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/app"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/domain"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/ids"
)

func packed(orderID string) app.OrderEvent {
	return app.OrderEvent{EventID: ids.New(), EventType: app.FulfillmentOrderPacked, OrderID: orderID, StoreID: vantaa1.ID}
}

func (f *fixture) handle(e app.OrderEvent) (string, error) {
	return f.svc.HandleOrderEvent(f.ctx, e)
}

func TestOrderPackedDispatchesACourier(t *testing.T) {
	f := newFixture(t)
	f.online("c1", near(0, 0.009))
	order := ids.New()

	out, err := f.handle(packed(order))

	if err != nil || out != app.OutcomeDispatched {
		t.Fatalf("got %q, %v", out, err)
	}
	a, _ := f.store.AssignmentForOrder(f.ctx, order)
	if a.CourierID != "c1" || a.OrderType != domain.OrderGrocery || a.PickupID != vantaa1.ID {
		t.Fatalf("assignment = %+v", a)
	}
}

func TestTheSameEventTwiceIsHandledOnce(t *testing.T) {
	f := newFixture(t)
	f.online("c1", near(0, 0.009))
	e := packed(ids.New())

	_, _ = f.handle(e)
	out, err := f.handle(e) // Kafka redelivery

	if err != nil || out != app.OutcomeDuplicate || len(f.store.Events()) != 1 {
		t.Fatalf("got %q, %v, events %v", out, err, f.eventTypes())
	}
}

func TestHandOverAndCancelEvents(t *testing.T) {
	f := newFixture(t)
	f.online("c1", near(0, 0.009))
	f.online("c2", near(0.01, 0))
	delivered, cancelled := ids.New(), ids.New()
	_, _ = f.handle(packed(delivered))
	_, _ = f.handle(packed(cancelled))

	out, err := f.handle(app.OrderEvent{EventID: ids.New(), EventType: app.FulfillmentOrderHandedOver, OrderID: delivered, CourierID: "c1"})
	if err != nil || out != app.OutcomePickedUp {
		t.Fatalf("hand-over: %q, %v", out, err)
	}
	out, err = f.handle(app.OrderEvent{EventID: ids.New(), EventType: app.FulfillmentOrderCancelled, OrderID: cancelled, CancelReason: "customer"})
	if err != nil || out != app.OutcomeCancelled || !f.courier("c2").IsFree() {
		t.Fatalf("cancel: %q, %v", out, err)
	}
}

func TestEventsWeDoNotNeedOrCannotUse(t *testing.T) {
	f := newFixture(t)
	cases := []struct {
		name string
		e    app.OrderEvent
		want string
	}{
		{"other event type", app.OrderEvent{EventID: ids.New(), EventType: "OrderPlaced", OrderID: ids.New()}, app.OutcomeIgnored},
		{"hand-over of an order we never dispatched", app.OrderEvent{EventID: ids.New(), EventType: app.FulfillmentOrderHandedOver,
			OrderID: ids.New(), CourierID: "walk-in"}, app.OutcomeSkipped},
		{"cancel before packing", app.OrderEvent{EventID: ids.New(), EventType: app.FulfillmentOrderCancelled, OrderID: ids.New()}, app.OutcomeCancelled},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			if out, err := f.handle(tc.e); err != nil || out != tc.want {
				t.Fatalf("got %q, %v; want %q", out, err, tc.want)
			}
		})
	}
}

func TestPermanentFailuresGoToTheDeadLetterTopic(t *testing.T) {
	f := newFixture(t)
	f.online("c1", near(0, 0.009))
	order := ids.New()
	_, _ = f.handle(packed(order))
	pickedUp := ids.New()
	_, _ = f.handle(packed(pickedUp)) // waits: only one courier
	// c1 takes the first order away from the store
	_, _ = f.handle(app.OrderEvent{EventID: ids.New(), EventType: app.FulfillmentOrderHandedOver, OrderID: order, CourierID: "c1"})

	cases := map[string]app.OrderEvent{
		"eventId is not a UUID": {EventID: "x", EventType: app.FulfillmentOrderPacked, OrderID: ids.New(), StoreID: vantaa1.ID},
		"orderId is not a UUID": {EventID: ids.New(), EventType: app.FulfillmentOrderPacked, OrderID: "o-1", StoreID: vantaa1.ID},
		"unknown store":         {EventID: ids.New(), EventType: app.FulfillmentOrderPacked, OrderID: ids.New(), StoreID: ids.New()},
		"packed without store":  {EventID: ids.New(), EventType: app.FulfillmentOrderPacked, OrderID: ids.New()},
		"cancel after pickup":   {EventID: ids.New(), EventType: app.FulfillmentOrderCancelled, OrderID: order},
		"bag given to another courier": {EventID: ids.New(), EventType: app.FulfillmentOrderHandedOver,
			OrderID: pickedUp, CourierID: "someone-else"},
	}
	for name, e := range cases {
		t.Run(name, func(t *testing.T) {
			if _, err := f.handle(e); !errors.Is(err, app.ErrPermanent) {
				t.Fatalf("err = %v, want ErrPermanent", err)
			}
			if seen, _ := f.store.EventProcessed(f.ctx, e.EventID); seen {
				t.Fatal("a failed event must not be marked as processed")
			}
		})
	}
}

func accepted(orderID string, pickup domain.Pickup) app.OrderEvent {
	return app.OrderEvent{EventID: ids.New(), EventType: app.RestaurantOrderAccepted, OrderID: orderID, Pickup: &pickup}
}

func TestRestaurantAcceptRegistersThePickupAndDispatchesACourier(t *testing.T) {
	f := newFixture(t)
	f.online("c1", near(0.002, 0)) // ~200 m from the store, ~100 m from the restaurant
	kuja := domain.Pickup{ID: "bee00000-0000-4000-8000-000000000001", Name: "Kuja Burger", Point: near(0.0016, -0.0028)}
	order := ids.New()

	out, err := f.svc.HandleRestaurantEvent(f.ctx, accepted(order, kuja))

	if err != nil || out != app.OutcomeDispatched {
		t.Fatalf("got %q, %v", out, err)
	}
	a, _ := f.store.AssignmentForOrder(f.ctx, order)
	if a.CourierID != "c1" || a.OrderType != domain.OrderRestaurant || a.PickupID != kuja.ID || a.Pickup != kuja.Point {
		t.Fatalf("assignment = %+v", a)
	}
	if p, err := f.store.Pickup(f.ctx, kuja.ID); err != nil || p.Name != "Kuja Burger" {
		t.Fatalf("pickup saved = %+v, %v", p, err)
	}
}

func TestRestaurantHandOverAndCancel(t *testing.T) {
	f := newFixture(t)
	f.online("c1", near(0, 0.009))
	f.online("c2", near(0.01, 0))
	kuja := domain.Pickup{ID: "bee00000-0000-4000-8000-000000000001", Name: "Kuja Burger", Point: near(0.0016, -0.0028)}
	eaten, rejected := ids.New(), ids.New()
	_, _ = f.svc.HandleRestaurantEvent(f.ctx, accepted(eaten, kuja))
	_, _ = f.svc.HandleRestaurantEvent(f.ctx, accepted(rejected, kuja))
	first, _ := f.store.AssignmentForOrder(f.ctx, eaten)

	out, err := f.svc.HandleRestaurantEvent(f.ctx, app.OrderEvent{EventID: ids.New(), EventType: app.RestaurantOrderPickedUp,
		OrderID: eaten, CourierID: first.CourierID})
	if err != nil || out != app.OutcomePickedUp {
		t.Fatalf("pickup: %q, %v", out, err)
	}
	second, _ := f.store.AssignmentForOrder(f.ctx, rejected)
	out, err = f.svc.HandleRestaurantEvent(f.ctx, app.OrderEvent{EventID: ids.New(), EventType: app.RestaurantOrderCancelled,
		OrderID: rejected, CancelReason: "out of buns"})
	if err != nil || out != app.OutcomeCancelled || !f.courier(second.CourierID).IsFree() {
		t.Fatalf("cancel: %q, %v", out, err)
	}
	// a restaurant rejecting BEFORE accept never had a courier: nothing to do
	if out, err := f.svc.HandleRestaurantEvent(f.ctx, app.OrderEvent{EventID: ids.New(), EventType: app.RestaurantOrderCancelled,
		OrderID: ids.New()}); err != nil || out != app.OutcomeCancelled {
		t.Fatalf("early cancel: %q, %v", out, err)
	}
}

func TestRestaurantEventsWeDoNotNeedOrCannotUse(t *testing.T) {
	f := newFixture(t)
	if out, err := f.svc.HandleRestaurantEvent(f.ctx, app.OrderEvent{EventID: ids.New(), EventType: "OrderReady", OrderID: ids.New()}); err != nil || out != app.OutcomeIgnored {
		t.Fatalf("OrderReady: %q, %v", out, err)
	}
	_, err := f.svc.HandleRestaurantEvent(f.ctx, app.OrderEvent{EventID: ids.New(), EventType: app.RestaurantOrderAccepted, OrderID: ids.New()})
	if !errors.Is(err, app.ErrPermanent) {
		t.Fatalf("accept without a pickup must go to the DLQ, got %v", err)
	}
}
