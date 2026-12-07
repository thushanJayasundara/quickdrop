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
