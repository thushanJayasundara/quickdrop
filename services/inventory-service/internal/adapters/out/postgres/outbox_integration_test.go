//go:build integration

package postgres_test

import (
	"context"
	"errors"
	"sync"
	"testing"
	"time"

	"github.com/google/uuid"

	"github.com/thushanJayasundara/quickdrop/services/inventory-service/internal/outbox"
)

// countUnpublished counts this test's own events that are still waiting in the outbox.
func countUnpublished(t *testing.T, key string) int {
	t.Helper()
	var n int
	if err := pool.QueryRow(context.Background(),
		`SELECT COUNT(*) FROM outbox WHERE aggregate_id = $1 AND published_at IS NULL`, key).Scan(&n); err != nil {
		t.Fatal(err)
	}
	return n
}

func TestOutboxEventsArePublishedAndMarked(t *testing.T) {
	ctx := context.Background()
	w := newWorld(t)
	milk := uuid.New()
	key := w.store.String() + ":" + milk.String()
	w.receive(t, milk, 5, 5) // writes a StockReceived event in the same transaction

	if countUnpublished(t, key) != 1 {
		t.Fatalf("expected 1 unpublished event before the relay runs")
	}

	var seen []outbox.Event
	for {
		n, err := repo.ProcessOutboxBatch(ctx, 500, func(_ context.Context, evs []outbox.Event) error {
			seen = append(seen, evs...)
			return nil
		})
		if err != nil {
			t.Fatal(err)
		}
		if n == 0 {
			break
		}
	}

	found := false
	for _, e := range seen {
		if e.AggregateID == key && e.EventType == "StockReceived" {
			found = true
		}
	}
	if !found {
		t.Error("our StockReceived event was not handed to the publisher")
	}
	if countUnpublished(t, key) != 0 {
		t.Error("event was published but not marked as published")
	}
}

func TestOutboxKeepsEventsWhenPublishFails(t *testing.T) {
	ctx := context.Background()
	w := newWorld(t)
	milk := uuid.New()
	key := w.store.String() + ":" + milk.String()
	w.receive(t, milk, 5, 5)

	_, err := repo.ProcessOutboxBatch(ctx, 500, func(context.Context, []outbox.Event) error {
		return errors.New("kafka is down")
	})

	if err == nil {
		t.Fatal("expected the publish error to come back")
	}
	if countUnpublished(t, key) != 1 {
		t.Error("the event must stay unpublished so it is retried")
	}
}

// Two relay instances at the same time: SKIP LOCKED must give every event to exactly one of them.
func TestTwoRelaysNeverPublishTheSameEvent(t *testing.T) {
	ctx := context.Background()
	w := newWorld(t)
	for i := 0; i < 30; i++ {
		w.receive(t, uuid.New(), 1, 5)
	}

	var mu sync.Mutex
	counts := map[uuid.UUID]int{}
	slowPublish := func(_ context.Context, evs []outbox.Event) error {
		time.Sleep(20 * time.Millisecond) // hold the row locks a while, like a real network call
		mu.Lock()
		defer mu.Unlock()
		for _, e := range evs {
			counts[e.ID]++
		}
		return nil
	}

	var wg sync.WaitGroup
	for relay := 0; relay < 2; relay++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for {
				n, err := repo.ProcessOutboxBatch(ctx, 5, slowPublish)
				if err != nil {
					t.Error(err)
					return
				}
				if n == 0 {
					return
				}
			}
		}()
	}
	wg.Wait()

	for id, c := range counts {
		if c != 1 {
			t.Errorf("event %s published %d times, want exactly 1", id, c)
		}
	}
	if len(counts) < 30 {
		t.Errorf("only %d events published, want at least our 30", len(counts))
	}
}
