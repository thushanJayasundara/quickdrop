package scheduler

import (
	"context"
	"log/slog"
	"time"

	"github.com/thushanJayasundara/quickdrop/services/inventory-service/internal/app"
	"github.com/thushanJayasundara/quickdrop/services/inventory-service/internal/telemetry"
)

// NearExpiryJob tells the rest of the platform which lots are about to expire (LotNearExpiry),
// so catalog can mark them down and they sell instead of being thrown away.
type NearExpiryJob struct {
	svc         *app.Service
	interval    time.Duration
	horizonDays int            // report lots expiring within this many days (0 = today only)
	loc         *time.Location // the store's time zone decides what "today" is
	batch       int
	log         *slog.Logger
}

// NewNearExpiryJob creates the job.
func NewNearExpiryJob(svc *app.Service, interval time.Duration, horizonDays int, loc *time.Location,
	batch int, log *slog.Logger) *NearExpiryJob {
	return &NearExpiryJob{svc: svc, interval: interval, horizonDays: horizonDays, loc: loc, batch: batch, log: log}
}

// Run scans every interval until ctx is cancelled. Running often is cheap: a lot is reported at
// most once per store day, and several instances share the work (SKIP LOCKED).
func (j *NearExpiryJob) Run(ctx context.Context) error {
	j.RunOnce(ctx) // at startup too, so a fresh deploy does not wait a whole interval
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

// RunOnce reports batches until nothing is left and returns how many lots were reported.
func (j *NearExpiryJob) RunOnce(ctx context.Context) int {
	total := 0
	for {
		n, err := j.svc.ReportNearExpiry(ctx, j.loc, j.horizonDays, j.batch)
		total += n
		if err != nil {
			if ctx.Err() == nil {
				j.log.Warn("reporting lots near expiry failed", "err", err, "reported", total)
			}
			break
		}
		if n < j.batch {
			break
		}
	}
	if total > 0 {
		telemetry.LotsNearExpiryReported.Add(float64(total))
		j.log.Info("reported lots near expiry", "count", total)
	}
	return total
}
