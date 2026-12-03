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
	"github.com/thushanJayasundara/quickdrop/services/inventory-service/internal/domain"
)

func TestExpiryJobReturnsForgottenStock(t *testing.T) {
	ctx := context.Background()
	now := time.Date(2026, 12, 3, 10, 0, 0, 0, time.UTC)
	svc := app.NewService(memory.New(), func() time.Time { return now }, 15*time.Minute)
	store, milk := uuid.New(), uuid.New()
	_ = svc.Receive(ctx, app.ReceiveCommand{StoreID: store, ProductID: milk, Quantity: 5, ExpiresOn: now.AddDate(0, 0, 5)})
	_, _ = svc.Reserve(ctx, app.ReserveCommand{OrderID: uuid.New(), StoreID: store,
		Lines: []domain.ReservationLine{{ProductID: milk, Quantity: 5}}})
	job := scheduler.NewExpiryJob(svc, time.Minute, 100, slog.New(slog.NewTextHandler(io.Discard, nil)))

	if n := job.RunOnce(ctx); n != 0 {
		t.Fatalf("expired %d before the timeout, want 0", n)
	}
	now = now.Add(16 * time.Minute)
	if n := job.RunOnce(ctx); n != 1 {
		t.Fatalf("expired %d after the timeout, want 1", n)
	}

	levels, _ := svc.StockLevels(ctx, store, []uuid.UUID{milk})
	if levels[0].Available() != 5 {
		t.Errorf("available %d, want all 5 back on sale", levels[0].Available())
	}
}
