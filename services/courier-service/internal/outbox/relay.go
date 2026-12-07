package outbox

import (
	"context"
	"log/slog"
	"time"
)

// Relay polls the outbox and publishes new events. Started as a goroutine from main.go.
// Copied from fulfillment-service (no shared libraries between services).
type Relay struct {
	store    Store
	pub      Publisher
	interval time.Duration
	batch    int
	log      *slog.Logger
}

// NewRelay creates a relay that checks the outbox every interval, batch events at a time.
func NewRelay(store Store, pub Publisher, interval time.Duration, batch int, log *slog.Logger) *Relay {
	return &Relay{store: store, pub: pub, interval: interval, batch: batch, log: log}
}

// Run keeps publishing until ctx is cancelled (shutdown). A failed round is logged and retried
// on the next tick: the events stay unpublished, so nothing is lost while Kafka is down.
func (r *Relay) Run(ctx context.Context) error {
	ticker := time.NewTicker(r.interval)
	defer ticker.Stop()
	for {
		if n, err := r.Drain(ctx); err != nil && ctx.Err() == nil {
			r.log.Warn("outbox publish failed, will retry", "err", err, "published", n)
		}
		select {
		case <-ctx.Done():
			return nil
		case <-ticker.C:
		}
	}
}

// Drain publishes batches until the outbox is empty, so a backlog after an outage clears fast.
func (r *Relay) Drain(ctx context.Context) (int, error) {
	total := 0
	for {
		n, err := r.store.ProcessOutboxBatch(ctx, r.batch, r.pub.Publish)
		total += n
		if err != nil || n < r.batch {
			return total, err
		}
	}
}
