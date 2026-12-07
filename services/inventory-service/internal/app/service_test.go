// External test package (app_test): tests only see what other packages see,
// and can import the memory adapter without an import cycle.
package app_test

import (
	"context"
	"errors"
	"sync"
	"testing"
	"time"

	"github.com/google/uuid"

	"github.com/thushanJayasundara/quickdrop/services/inventory-service/internal/adapters/out/memory"
	"github.com/thushanJayasundara/quickdrop/services/inventory-service/internal/app"
	"github.com/thushanJayasundara/quickdrop/services/inventory-service/internal/domain"
)

var (
	ctx   = context.Background()
	start = time.Date(2026, 12, 3, 10, 0, 0, 0, time.UTC)
	store = uuid.New()
	milk  = uuid.New()
	bread = uuid.New()
)

// fixture gives a service with a controllable clock and some stock on the shelf.
type fixture struct {
	repo *memory.Repository
	svc  *app.Service
	now  time.Time
}

func newFixture(t *testing.T, stock map[uuid.UUID]int) *fixture {
	t.Helper()
	f := &fixture{repo: memory.New(), now: start}
	f.svc = app.NewService(f.repo, func() time.Time { return f.now }, 15*time.Minute)
	for product, qty := range stock {
		err := f.svc.Receive(ctx, app.ReceiveCommand{StoreID: store, ProductID: product, Quantity: qty,
			ExpiresOn: start.AddDate(0, 0, 5), RefID: uuid.New()})
		if err != nil {
			t.Fatalf("receive: %v", err)
		}
	}
	return f
}

func (f *fixture) level(t *testing.T, product uuid.UUID) domain.StockItem {
	t.Helper()
	items, _ := f.svc.StockLevels(ctx, store, []uuid.UUID{product})
	if len(items) != 1 {
		t.Fatalf("no stock item for %s", product)
	}
	return items[0]
}

func order(lines ...domain.ReservationLine) app.ReserveCommand {
	return app.ReserveCommand{OrderID: uuid.New(), StoreID: store, Lines: lines}
}

func line(p uuid.UUID, q int) domain.ReservationLine {
	return domain.ReservationLine{ProductID: p, Quantity: q}
}

func TestReserve_HoldsStockForAllLines(t *testing.T) {
	f := newFixture(t, map[uuid.UUID]int{milk: 10, bread: 5})

	r, err := f.svc.Reserve(ctx, order(line(milk, 3), line(bread, 2)))

	if err != nil || r.Status != domain.StatusPending {
		t.Fatalf("Reserve: %v, status %v", err, r)
	}
	if m := f.level(t, milk); m.Reserved != 3 || m.OnHand != 10 {
		t.Errorf("milk = %+v, want reserved 3, on hand 10", m)
	}
}

func TestReserve_IsAllOrNothing(t *testing.T) {
	f := newFixture(t, map[uuid.UUID]int{milk: 10, bread: 1})

	_, err := f.svc.Reserve(ctx, order(line(milk, 3), line(bread, 2)))

	if !errors.Is(err, domain.ErrInsufficientStock) {
		t.Fatalf("err = %v, want ErrInsufficientStock", err)
	}
	if m := f.level(t, milk); m.Reserved != 0 {
		t.Errorf("milk reserved %d; a failed order must reserve nothing", m.Reserved)
	}
}

func TestReserve_IsIdempotentPerOrder(t *testing.T) {
	f := newFixture(t, map[uuid.UUID]int{milk: 10})
	cmd := order(line(milk, 4))

	first, _ := f.svc.Reserve(ctx, cmd)
	second, err := f.svc.Reserve(ctx, cmd) // fulfillment retried after a timeout

	if err != nil || second.ID != first.ID {
		t.Fatalf("retry gave %v / %v, want the same reservation", second, err)
	}
	if m := f.level(t, milk); m.Reserved != 4 {
		t.Errorf("reserved %d after a retry, want 4 (not 8)", m.Reserved)
	}
}

// The headline test: many customers, few items, no overselling.
// Run with -race: Go's race detector also checks the code for unsafe shared memory.
func TestReserve_ParallelOrdersNeverOversell(t *testing.T) {
	f := newFixture(t, map[uuid.UUID]int{milk: 10})

	const customers = 50
	var wg sync.WaitGroup
	results := make(chan error, customers)
	for i := 0; i < customers; i++ {
		wg.Add(1)
		go func() { // a goroutine: a very cheap thread
			defer wg.Done()
			_, err := f.svc.Reserve(ctx, order(line(milk, 1)))
			results <- err
		}()
	}
	wg.Wait()
	close(results)

	won, refused := 0, 0
	for err := range results {
		switch {
		case err == nil:
			won++
		case errors.Is(err, domain.ErrInsufficientStock):
			refused++
		default:
			t.Fatalf("unexpected error: %v", err)
		}
	}
	if won != 10 || refused != 40 {
		t.Errorf("won=%d refused=%d, want exactly 10 and 40", won, refused)
	}
	if m := f.level(t, milk); m.Reserved != 10 || m.Available() != 0 {
		t.Errorf("milk = %+v, want reserved 10, available 0", m)
	}
}

func TestCommit_TakesItemsOffTheShelfAndWritesTheLedger(t *testing.T) {
	f := newFixture(t, map[uuid.UUID]int{milk: 10})
	r, _ := f.svc.Reserve(ctx, order(line(milk, 3)))

	committed, err := f.svc.Commit(ctx, r.OrderID, nil)

	if err != nil || committed.Status != domain.StatusCommitted {
		t.Fatalf("Commit: %v", err)
	}
	if m := f.level(t, milk); m.OnHand != 7 || m.Reserved != 0 {
		t.Errorf("milk = %+v, want on hand 7, reserved 0", m)
	}
	last := f.repo.Movements[len(f.repo.Movements)-1]
	if last.Delta != -3 || last.Reason != domain.ReasonSale || last.RefID != r.OrderID {
		t.Errorf("ledger row = %+v, want -3 SALE for the order", last)
	}
	if lots := f.repo.Lots(store, milk); lots[0].Quantity != 7 {
		t.Errorf("lot quantity = %d, want 7", lots[0].Quantity)
	}
}

func TestCommit_IsIdempotent(t *testing.T) {
	f := newFixture(t, map[uuid.UUID]int{milk: 10})
	r, _ := f.svc.Reserve(ctx, order(line(milk, 3)))
	_, _ = f.svc.Commit(ctx, r.OrderID, nil)

	_, err := f.svc.Commit(ctx, r.OrderID, nil)

	if err != nil {
		t.Fatalf("second commit: %v", err)
	}
	if m := f.level(t, milk); m.OnHand != 7 {
		t.Errorf("on hand %d after committing twice, want 7", m.OnHand)
	}
}

func TestCommit_PastItsTimeBeforeTheExpiryJobIsANormalCommit(t *testing.T) {
	f := newFixture(t, map[uuid.UUID]int{milk: 10})
	r, _ := f.svc.Reserve(ctx, order(line(milk, 3)))
	f.now = start.Add(16 * time.Minute) // too late, but the expiry job has not run yet

	if _, err := f.svc.Commit(ctx, r.OrderID, nil); err != nil {
		t.Fatalf("commit: %v", err)
	}
	if m := f.level(t, milk); m.OnHand != 7 || m.Reserved != 0 {
		t.Errorf("milk = %+v, want on hand 7, reserved 0", m)
	}
}

func TestCommit_LateAfterExpiryTakesFreeStock(t *testing.T) {
	f := newFixture(t, map[uuid.UUID]int{milk: 10})
	r, _ := f.svc.Reserve(ctx, order(line(milk, 3)))
	f.now = start.Add(16 * time.Minute)
	if n, err := f.svc.ExpireDue(ctx, 10); err != nil || n != 1 {
		t.Fatalf("expire: %d %v", n, err)
	}

	// the slow picker packs 2 of the 3
	got, err := f.svc.Commit(ctx, r.OrderID, []domain.ReservationLine{line(milk, 2)})

	if err != nil || got.Status != domain.StatusCommitted {
		t.Fatalf("late commit: %v %v", got, err)
	}
	if m := f.level(t, milk); m.OnHand != 8 || m.Reserved != 0 {
		t.Errorf("milk = %+v, want on hand 8 (2 sold), reserved 0", m)
	}
}

func TestCommit_LateNeverTakesStockPromisedToAnotherOrder(t *testing.T) {
	f := newFixture(t, map[uuid.UUID]int{milk: 3})
	slow, _ := f.svc.Reserve(ctx, order(line(milk, 3)))
	f.now = start.Add(16 * time.Minute)
	_, _ = f.svc.ExpireDue(ctx, 10)
	// the milk went back on sale and another customer bought it
	if _, err := f.svc.Reserve(ctx, order(line(milk, 3))); err != nil {
		t.Fatalf("second order: %v", err)
	}

	_, err := f.svc.Commit(ctx, slow.OrderID, nil)

	if !errors.Is(err, domain.ErrInsufficientStock) {
		t.Fatalf("err = %v, want ErrInsufficientStock", err)
	}
	if m := f.level(t, milk); m.OnHand != 3 || m.Reserved != 3 {
		t.Errorf("milk = %+v; the other order must keep its 3", m)
	}
	if r, _ := f.repo.FindReservationByOrder(ctx, slow.OrderID); r.Status != domain.StatusExpired {
		t.Errorf("status %s; a refused late pack changes nothing", r.Status)
	}
}

func TestRelease_GivesStockBackAndIsIdempotent(t *testing.T) {
	f := newFixture(t, map[uuid.UUID]int{milk: 10})
	r, _ := f.svc.Reserve(ctx, order(line(milk, 4)))

	for i := 0; i < 2; i++ { // the second cancel arrives twice from Kafka
		if _, err := f.svc.Release(ctx, r.OrderID); err != nil {
			t.Fatalf("release %d: %v", i+1, err)
		}
	}

	if m := f.level(t, milk); m.Reserved != 0 || m.Available() != 10 {
		t.Errorf("milk = %+v, want everything back on sale", m)
	}
}

func TestRelease_CommittedOrderCannotBeReleased(t *testing.T) {
	f := newFixture(t, map[uuid.UUID]int{milk: 10})
	r, _ := f.svc.Reserve(ctx, order(line(milk, 4)))
	_, _ = f.svc.Commit(ctx, r.OrderID, nil)

	_, err := f.svc.Release(ctx, r.OrderID)

	if !errors.Is(err, domain.ErrReservationNotOpen) {
		t.Fatalf("err = %v, want ErrReservationNotOpen", err)
	}
}

func TestExpireDue_ReturnsForgottenStock(t *testing.T) {
	f := newFixture(t, map[uuid.UUID]int{milk: 10})
	old, _ := f.svc.Reserve(ctx, order(line(milk, 4)))
	f.now = start.Add(10 * time.Minute)
	fresh, _ := f.svc.Reserve(ctx, order(line(milk, 2)))
	f.now = start.Add(16 * time.Minute) // only the first one is past 15 minutes

	n, err := f.svc.ExpireDue(ctx, 100)

	if err != nil || n != 1 {
		t.Fatalf("ExpireDue = %d, %v; want 1", n, err)
	}
	if m := f.level(t, milk); m.Reserved != 2 {
		t.Errorf("reserved %d, want 2 (only the fresh order)", m.Reserved)
	}
	if r, _ := f.repo.FindReservationByOrder(ctx, old.OrderID); r.Status != domain.StatusExpired {
		t.Errorf("old status %s, want EXPIRED", r.Status)
	}
	if r, _ := f.repo.FindReservationByOrder(ctx, fresh.OrderID); r.Status != domain.StatusPending {
		t.Errorf("fresh status %s, want PENDING", r.Status)
	}
}

func TestReceive_Validates(t *testing.T) {
	f := newFixture(t, nil)
	tests := []struct {
		name    string
		cmd     app.ReceiveCommand
		wantErr error
	}{
		{"zero quantity", app.ReceiveCommand{StoreID: store, ProductID: milk, ExpiresOn: start}, domain.ErrInvalidQuantity},
		{"no expiry date", app.ReceiveCommand{StoreID: store, ProductID: milk, Quantity: 3}, domain.ErrInvalidExpiry},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			if err := f.svc.Receive(ctx, tt.cmd); !errors.Is(err, tt.wantErr) {
				t.Errorf("err = %v, want %v", err, tt.wantErr)
			}
		})
	}
}

func TestUnknownOrderIsNotFound(t *testing.T) {
	f := newFixture(t, nil)
	if _, err := f.svc.Commit(ctx, uuid.New(), nil); !errors.Is(err, app.ErrNotFound) {
		t.Errorf("err = %v, want ErrNotFound", err)
	}
}

func TestExpiringLots_SoonestFirstWithDaysLeftAndExpiredIncluded(t *testing.T) {
	f := newFixture(t, nil)
	helsinki, _ := time.LoadLocation("Europe/Helsinki")
	// 23:30 UTC on 3 Dec is already 4 Dec in Helsinki: "today" is the store's day
	f.now = time.Date(2026, 12, 3, 23, 30, 0, 0, time.UTC)
	day := func(d int) time.Time { return time.Date(2026, 12, d, 0, 0, 0, 0, time.UTC) }
	receive := func(storeID, product uuid.UUID, qty int, expires time.Time) {
		t.Helper()
		if err := f.svc.Receive(ctx, app.ReceiveCommand{StoreID: storeID, ProductID: product, Quantity: qty,
			ExpiresOn: expires, RefID: uuid.New()}); err != nil {
			t.Fatal(err)
		}
	}
	receive(store, milk, 4, day(6))      // 2 days left
	receive(store, bread, 2, day(3))     // expired yesterday (store time)
	receive(store, milk, 9, day(20))     // far away: not listed
	receive(uuid.New(), milk, 5, day(4)) // another store: not listed

	lots, err := f.svc.ExpiringLots(ctx, store, helsinki, 3, 0)

	if err != nil {
		t.Fatal(err)
	}
	if len(lots) != 2 {
		t.Fatalf("lots = %+v, want 2", lots)
	}
	if lots[0].ProductID != bread || lots[0].DaysLeft != -1 || lots[1].ProductID != milk || lots[1].DaysLeft != 2 || lots[1].Quantity != 4 {
		t.Errorf("lots = %+v; want bread (-1 day) then milk (2 days, 4 items)", lots)
	}
	if _, err := f.svc.ExpiringLots(ctx, store, helsinki, -1, 0); !errors.Is(err, app.ErrBadHorizon) {
		t.Errorf("negative horizon: err = %v, want ErrBadHorizon", err)
	}
}
