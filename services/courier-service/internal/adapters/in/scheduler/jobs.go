// Package scheduler runs the background jobs: retry waiting orders, expire unanswered offers,
// refresh the stats gauges.
package scheduler

import (
	"context"
	"log/slog"
	"time"

	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/app"
)

// RetryWaiting gives orders without a courier another chance every interval.
// Several instances may run it at once: the claim in Postgres keeps it safe.
func RetryWaiting(ctx context.Context, svc *app.Service, interval time.Duration, log *slog.Logger) error {
	return every(ctx, interval, func() {
		n, err := svc.RetryWaiting(ctx, 50)
		if err != nil && ctx.Err() == nil {
			log.Warn("retry waiting orders failed", "err", err)
		}
		if n > 0 {
			log.Info("waiting orders got a courier", "count", n)
		}
	})
}

// ExpireOffers hands back offers nobody answered in time, so the order moves to the next
// courier. Every second: a courier sees "30 s" and the order must not wait much longer.
func ExpireOffers(ctx context.Context, svc *app.Service, interval time.Duration, log *slog.Logger) error {
	return every(ctx, interval, func() {
		n, err := svc.ExpireOffers(ctx, 50)
		if err != nil && ctx.Err() == nil {
			log.Warn("offer expiry failed", "err", err)
		}
		if n > 0 {
			log.Info("unanswered offers moved on", "count", n)
		}
	})
}

// RefreshStats reads the dispatch numbers and hands them to set (the metrics gauges).
func RefreshStats(ctx context.Context, svc *app.Service, interval time.Duration, set func(app.Stats), log *slog.Logger) error {
	return every(ctx, interval, func() {
		st, err := svc.Stats(ctx)
		if err != nil {
			if ctx.Err() == nil {
				log.Warn("stats refresh failed", "err", err)
			}
			return
		}
		set(st)
	})
}

func every(ctx context.Context, interval time.Duration, fn func()) error {
	t := time.NewTicker(interval)
	defer t.Stop()
	for {
		select {
		case <-ctx.Done():
			return nil
		case <-t.C:
			fn()
		}
	}
}
