// Package scheduler is an inbound adapter driven by time instead of by a request:
// a ticker "calls" the use cases, the same way gRPC or HTTP would.
package scheduler

import (
	"context"
	"log/slog"
	"time"

	"github.com/thushanJayasundara/quickdrop/services/inventory-service/internal/app"
	"github.com/thushanJayasundara/quickdrop/services/inventory-service/internal/telemetry"
)

// ExpiryJob gives stock back when a reservation was never packed in time.
type ExpiryJob struct {
	svc      *app.Service
	interval time.Duration
	batch    int
	log      *slog.Logger
}

// NewExpiryJob creates the job. batch limits how many reservations one round handles.
func NewExpiryJob(svc *app.Service, interval time.Duration, batch int, log *slog.Logger) *ExpiryJob {
	return &ExpiryJob{svc: svc, interval: interval, batch: batch, log: log}
}

// Run expires due reservations every interval until ctx is cancelled.
// Safe with several instances: a reservation another instance already expired is skipped.
func (j *ExpiryJob) Run(ctx context.Context) error {
	ticker := time.NewTicker(j.interval)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return nil
		case <-ticker.C:
			j.RunOnce(ctx)
		}
	}
}

// RunOnce does one round and returns how many reservations were expired.
func (j *ExpiryJob) RunOnce(ctx context.Context) int {
	n, err := j.svc.ExpireDue(ctx, j.batch)
	if err != nil && ctx.Err() == nil {
		j.log.Warn("expiring reservations failed", "err", err, "expired", n)
	}
	if n > 0 {
		telemetry.ReservationsExpired.Add(float64(n))
		j.log.Info("expired reservations, stock is back on sale", "count", n)
	}
	return n
}
