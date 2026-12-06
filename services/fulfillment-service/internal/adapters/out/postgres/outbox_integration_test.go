//go:build integration

package postgres_test

import (
	"context"
	"encoding/json"
	"errors"
	"testing"

	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/app"
	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/outbox"
)

// drainAll publishes everything currently in the outbox and returns the events, so each test
// starts from an empty outbox (tests share one database).
func drainAll(t *testing.T) []outbox.Event {
	t.Helper()
	var got []outbox.Event
	for {
		n, err := repo.ProcessOutboxBatch(context.Background(), 100, func(_ context.Context, es []outbox.Event) error {
			got = append(got, es...)
			return nil
		})
		if err != nil {
			t.Fatal(err)
		}
		if n == 0 {
			return got
		}
	}
}

func TestOutboxDeliversOrderEventsOnce(t *testing.T) {
	_ = drainAll(t)
	w := newWorld(t)
	o := w.place(t)
	if _, err := w.svc.Cancel(context.Background(), o.ID, "changed my mind"); err != nil {
		t.Fatal(err)
	}

	got := drainAll(t)
	if len(got) != 2 || got[0].EventType != app.EventOrderPlaced || got[1].EventType != app.EventOrderCancelled {
		t.Fatalf("events = %+v", got)
	}
	if got[0].AggregateID != o.ID.String() || got[0].AggregateType != app.AggregateOrder {
		t.Fatalf("key/topic routing wrong: %+v", got[0])
	}
	var body map[string]any
	if err := json.Unmarshal(got[1].Payload, &body); err != nil || body["status"] != "CANCELLED" || body["cancelReason"] != "changed my mind" {
		t.Fatalf("payload = %s (%v)", got[1].Payload, err)
	}
	if again := drainAll(t); len(again) != 0 {
		t.Fatalf("published events must not be sent again, got %d", len(again))
	}
}

func TestOutboxKeepsEventsWhenKafkaIsDown(t *testing.T) {
	_ = drainAll(t)
	w := newWorld(t)
	w.place(t)

	_, err := repo.ProcessOutboxBatch(context.Background(), 100, func(context.Context, []outbox.Event) error {
		return errors.New("kafka unreachable")
	})
	if err == nil {
		t.Fatal("expected the publish error")
	}
	if got := drainAll(t); len(got) != 1 {
		t.Fatalf("the event must still be there after the failure, got %d", len(got))
	}
}
