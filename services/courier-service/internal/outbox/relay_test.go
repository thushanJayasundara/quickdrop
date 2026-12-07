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

	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/ids"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/outbox"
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
	if err := publish(ctx, append([]outbox.Event(nil), s.pending[:n]...)); err != nil {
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
		out[i] = outbox.Event{ID: ids.New(), AggregateType: "Dispatch", AggregateID: "order-1",
			EventType: "CourierAssigned", Payload: json.RawMessage(`{"etaSeconds":155}`), CreatedAt: time.Now()}
	}
	return out
}

var quiet = slog.New(slog.NewTextHandler(io.Discard, nil))

func TestDrainPublishesTheWholeBacklog(t *testing.T) {
	store := &fakeStore{pending: events(25)}
	pub := &fakePublisher{}

	n, err := outbox.NewRelay(store, pub, time.Second, 10, quiet).Drain(context.Background())

	if err != nil || n != 25 || len(pub.sent) != 25 || len(store.pending) != 0 {
		t.Fatalf("published %d (%v), sent %d, pending %d", n, err, len(pub.sent), len(store.pending))
	}
}

func TestNothingIsLostWhileKafkaIsDown(t *testing.T) {
	store := &fakeStore{pending: events(3)}
	pub := &fakePublisher{fail: true}
	relay := outbox.NewRelay(store, pub, time.Second, 10, quiet)

	if _, err := relay.Drain(context.Background()); err == nil {
		t.Fatal("want an error while Kafka is down")
	}
	if len(store.pending) != 3 {
		t.Fatalf("pending = %d, want 3", len(store.pending))
	}
	pub.fail = false
	if n, err := relay.Drain(context.Background()); err != nil || n != 3 {
		t.Fatalf("after recovery: %d, %v", n, err)
	}
}

func TestEnvelopeFollowsTheArchitectureDoc(t *testing.T) {
	e := events(1)[0]
	raw, err := e.Envelope()
	if err != nil {
		t.Fatal(err)
	}
	var env map[string]any
	_ = json.Unmarshal(raw, &env)
	for _, k := range []string{"eventId", "eventType", "occurredAt", "aggregateId", "version", "payload"} {
		if _, ok := env[k]; !ok {
			t.Errorf("envelope has no %q: %s", k, raw)
		}
	}
	if env["eventId"] != e.ID || env["aggregateId"] != "order-1" || env["version"] != 1.0 {
		t.Fatalf("envelope = %s", raw)
	}
}

func TestRunStopsOnShutdown(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error)
	go func() {
		done <- outbox.NewRelay(&fakeStore{}, &fakePublisher{}, 10*time.Millisecond, 10, quiet).Run(ctx)
	}()
	cancel()
	select {
	case err := <-done:
		if err != nil {
			t.Fatal(err)
		}
	case <-time.After(time.Second):
		t.Fatal("relay did not stop")
	}
}
