package outbox_test

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"log/slog"
	"sync"
	"testing"
	"time"

	"github.com/google/uuid"

	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/outbox"
)

// fakeStore behaves like the outbox table: events stay until a publish succeeds.
type fakeStore struct {
	mu      sync.Mutex
	pending []outbox.Event
}

func (s *fakeStore) ProcessOutboxBatch(ctx context.Context, limit int, publish func(context.Context, []outbox.Event) error) (int, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	n := min(limit, len(s.pending))
	if n == 0 {
		return 0, nil
	}
	batch := append([]outbox.Event(nil), s.pending[:n]...)
	if err := publish(ctx, batch); err != nil {
		return 0, err // "rollback": the events stay pending
	}
	s.pending = s.pending[n:]
	return n, nil
}

type fakePublisher struct {
	sent []outbox.Event
	fail bool
}

func (p *fakePublisher) Publish(_ context.Context, events []outbox.Event) error {
	if p.fail {
		return errors.New("kafka is down")
	}
	p.sent = append(p.sent, events...)
	return nil
}

func events(n int) []outbox.Event {
	out := make([]outbox.Event, n)
	for i := range out {
		out[i] = outbox.Event{ID: uuid.New(), AggregateType: "StockItem", AggregateID: "s:p",
			EventType: "StockReserved", Payload: json.RawMessage(`{"quantity":1}`), CreatedAt: time.Now()}
	}
	return out
}

var quiet = slog.New(slog.NewTextHandler(io.Discard, nil))

func TestDrainPublishesEverythingInBatchesAndInOrder(t *testing.T) {
	all := events(25)
	store := &fakeStore{pending: append([]outbox.Event(nil), all...)}
	pub := &fakePublisher{}
	relay := outbox.NewRelay(store, pub, time.Second, 10, quiet)

	n, err := relay.Drain(context.Background())

	if err != nil || n != 25 {
		t.Fatalf("Drain = %d, %v; want 25, nil", n, err)
	}
	for i := range all {
		if pub.sent[i].ID != all[i].ID {
			t.Fatalf("event %d out of order", i)
		}
	}
	if len(store.pending) != 0 {
		t.Errorf("%d events left in the outbox", len(store.pending))
	}
}

func TestEventsStayInTheOutboxWhileKafkaIsDown(t *testing.T) {
	store := &fakeStore{pending: events(5)}
	pub := &fakePublisher{fail: true}
	relay := outbox.NewRelay(store, pub, time.Second, 10, quiet)

	if _, err := relay.Drain(context.Background()); err == nil {
		t.Fatal("expected an error while Kafka is down")
	}
	if len(store.pending) != 5 {
		t.Fatalf("events lost: %d left, want 5", len(store.pending))
	}

	pub.fail = false // Kafka is back
	if n, err := relay.Drain(context.Background()); err != nil || n != 5 {
		t.Fatalf("after recovery Drain = %d, %v; want 5", n, err)
	}
}

func TestRunStopsOnShutdown(t *testing.T) {
	store := &fakeStore{pending: events(3)}
	pub := &fakePublisher{}
	relay := outbox.NewRelay(store, pub, 10*time.Millisecond, 10, quiet)
	ctx, cancel := context.WithCancel(context.Background())

	done := make(chan error)
	go func() { done <- relay.Run(ctx) }()
	time.Sleep(30 * time.Millisecond)
	cancel()

	select {
	case err := <-done:
		if err != nil {
			t.Fatalf("Run returned %v", err)
		}
	case <-time.After(time.Second):
		t.Fatal("Run did not stop after cancel")
	}
	if len(pub.sent) != 3 {
		t.Errorf("published %d, want 3", len(pub.sent))
	}
}

func TestEnvelope(t *testing.T) {
	e := events(1)[0]
	raw, err := e.Envelope()
	if err != nil {
		t.Fatal(err)
	}
	var got map[string]any
	_ = json.Unmarshal(raw, &got)
	if got["eventId"] != e.ID.String() || got["eventType"] != "StockReserved" ||
		got["aggregateId"] != "s:p" || got["version"] != float64(1) {
		t.Errorf("envelope = %s", raw)
	}
	if p, ok := got["payload"].(map[string]any); !ok || p["quantity"] != float64(1) {
		t.Errorf("payload not embedded as JSON: %s", raw)
	}
}
