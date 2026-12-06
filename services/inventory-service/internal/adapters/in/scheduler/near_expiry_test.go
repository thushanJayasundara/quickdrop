package scheduler_test

import (
	"context"
	"io"
	"log/slog"
	"testing"
	"time"

	"github.com/google/uuid"

	"github.com/thushanJayasundara/quickdrop/services/inventory-service/internal/adapters/in/scheduler"
	"github.com/thushanJayasundara/quickdrop/services/inventory-service/internal/adapters/out/memory"
	"github.com/thushanJayasundara/quickdrop/services/inventory-service/internal/app"
)

func helsinki(t *testing.T) *time.Location {
	t.Helper()
	loc, err := time.LoadLocation("Europe/Helsinki")
	if err != nil {
		t.Fatal(err)
	}
	return loc
}

func TestNearExpiryReportsEachLotOncePerStoreDay(t *testing.T) {
	ctx := context.Background()
	now := time.Date(2026, 12, 3, 10, 0, 0, 0, time.UTC) // 12:00 in Helsinki
	repo := memory.New()
	svc := app.NewService(repo, func() time.Time { return now }, 15*time.Minute)
	store, milk, bread := uuid.New(), uuid.New(), uuid.New()
	receive := func(product uuid.UUID, days int) {
		if err := svc.Receive(ctx, app.ReceiveCommand{StoreID: store, ProductID: product, Quantity: 4,
			ExpiresOn: now.AddDate(0, 0, days)}); err != nil {
			t.Fatal(err)
		}
	}
	receive(milk, 1)  // tomorrow: report
	receive(bread, 3) // in 3 days: still inside the horizon
	receive(milk, 5)  // too far away
	job := scheduler.NewNearExpiryJob(svc, time.Minute, 3, helsinki(t), 100, slog.New(slog.NewTextHandler(io.Discard, nil)))

	if n := job.RunOnce(ctx); n != 2 {
		t.Fatalf("first run reported %d lots, want 2", n)
	}
	if n := job.RunOnce(ctx); n != 0 {
		t.Fatalf("second run on the same day reported %d, want 0 (once per store day)", n)
	}

	now = now.AddDate(0, 0, 1) // next day: report again, catalog may apply a deeper markdown tier
	if n := job.RunOnce(ctx); n != 2 {
		t.Fatalf("next day reported %d, want 2", n)
	}
	first := repo.NearExpiry[0]
	if first.ProductID != milk || first.ExpiresOn.Format(time.DateOnly) != "2026-12-04" {
		t.Errorf("soonest lot first, got %+v", first)
	}
}

func TestNearExpiryUsesTheStoreDayNotUTC(t *testing.T) {
	ctx := context.Background()
	// 22:30 UTC on 3 Dec is already 00:30 on 4 Dec in Helsinki: a lot dated 3 Dec has expired.
	now := time.Date(2026, 12, 3, 22, 30, 0, 0, time.UTC)
	repo := memory.New()
	svc := app.NewService(repo, func() time.Time { return now }, 15*time.Minute)
	store := uuid.New()
	expiresOn := time.Date(2026, 12, 3, 0, 0, 0, 0, time.UTC)
	if err := svc.Receive(ctx, app.ReceiveCommand{StoreID: store, ProductID: uuid.New(), Quantity: 1, ExpiresOn: expiresOn}); err != nil {
		t.Fatal(err)
	}

	if n, _ := svc.ReportNearExpiry(ctx, helsinki(t), 3, 100); n != 0 {
		t.Errorf("reported %d lots, want 0: in Helsinki the lot is already past its date", n)
	}
	if n, _ := svc.ReportNearExpiry(ctx, time.UTC, 3, 100); n != 1 {
		t.Errorf("reported %d lots in UTC, want 1: there it is still 3 Dec", n)
	}
}

func TestNearExpiryWorksInBatches(t *testing.T) {
	ctx := context.Background()
	now := time.Date(2026, 12, 3, 10, 0, 0, 0, time.UTC)
	svc := app.NewService(memory.New(), func() time.Time { return now }, 15*time.Minute)
	store := uuid.New()
	for i := 0; i < 7; i++ {
		_ = svc.Receive(ctx, app.ReceiveCommand{StoreID: store, ProductID: uuid.New(), Quantity: 1, ExpiresOn: now})
	}
	job := scheduler.NewNearExpiryJob(svc, time.Minute, 0, time.UTC, 3, slog.New(slog.NewTextHandler(io.Discard, nil)))
	if n := job.RunOnce(ctx); n != 7 {
		t.Errorf("reported %d, want all 7 in batches of 3", n)
	}
	if _, err := svc.ReportNearExpiry(ctx, time.UTC, -1, 10); err == nil {
		t.Error("a negative horizon must be refused")
	}
}
