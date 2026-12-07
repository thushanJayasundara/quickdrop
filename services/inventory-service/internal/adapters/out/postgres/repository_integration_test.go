//go:build integration

// Integration tests against a real Postgres in Docker (Testcontainers).
// Run with: go test -tags=integration ./...
// The build tag keeps them out of the fast "go test ./..." run.
package postgres_test

import (
	"context"
	"errors"
	"fmt"
	"os"
	"sync"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/testcontainers/testcontainers-go"
	tcpostgres "github.com/testcontainers/testcontainers-go/modules/postgres"
	"github.com/testcontainers/testcontainers-go/wait"

	"github.com/thushanJayasundara/quickdrop/services/inventory-service/internal/adapters/out/postgres"
	"github.com/thushanJayasundara/quickdrop/services/inventory-service/internal/app"
	"github.com/thushanJayasundara/quickdrop/services/inventory-service/internal/domain"
)

var (
	pool *pgxpool.Pool
	repo *postgres.Repository
)

// TestMain starts one Postgres container for all tests in this package.
func TestMain(m *testing.M) {
	ctx := context.Background()
	ctr, err := tcpostgres.Run(ctx, "postgres:16-alpine",
		tcpostgres.WithDatabase("inventory"),
		tcpostgres.WithUsername("test"),
		tcpostgres.WithPassword("test"),
		testcontainers.WithWaitStrategy(
			wait.ForLog("database system is ready to accept connections").
				WithOccurrence(2).WithStartupTimeout(60*time.Second)),
	)
	if err != nil {
		fmt.Println("start postgres:", err)
		os.Exit(1)
	}
	dsn, err := ctr.ConnectionString(ctx, "sslmode=disable")
	if err != nil {
		fmt.Println("dsn:", err)
		os.Exit(1)
	}
	cfg, _ := pgxpool.ParseConfig(dsn)
	cfg.MaxConns = 20 // enough real parallelism for the concurrency tests
	pool, err = pgxpool.NewWithConfig(ctx, cfg)
	if err == nil {
		err = postgres.Migrate(ctx, pool)
	}
	if err != nil {
		fmt.Println("setup:", err)
		os.Exit(1)
	}
	repo = postgres.New(pool)

	code := m.Run()

	pool.Close()
	_ = ctr.Terminate(ctx)
	os.Exit(code)
}

// world is one fresh store per test, so tests never see each other's data.
type world struct {
	store uuid.UUID
	svc   *app.Service
	now   time.Time
}

func newWorld(t *testing.T) *world {
	t.Helper()
	w := &world{store: uuid.New(), now: time.Date(2026, 12, 3, 10, 0, 0, 0, time.UTC)}
	if err := repo.UpsertStore(context.Background(), w.store, "Vantaa-1"); err != nil {
		t.Fatal(err)
	}
	w.svc = app.NewService(repo, func() time.Time { return w.now }, 15*time.Minute)
	return w
}

func (w *world) receive(t *testing.T, product uuid.UUID, qty int, expiresInDays int) {
	t.Helper()
	err := w.svc.Receive(context.Background(), app.ReceiveCommand{
		StoreID: w.store, ProductID: product, Quantity: qty,
		ExpiresOn: w.now.AddDate(0, 0, expiresInDays), RefID: uuid.New()})
	if err != nil {
		t.Fatalf("receive: %v", err)
	}
}

func (w *world) level(t *testing.T, product uuid.UUID) domain.StockItem {
	t.Helper()
	items, err := w.svc.StockLevels(context.Background(), w.store, []uuid.UUID{product})
	if err != nil || len(items) != 1 {
		t.Fatalf("stock level: %v %v", items, err)
	}
	return items[0]
}

func (w *world) reserve(product uuid.UUID, qty int) (*domain.Reservation, error) {
	return w.svc.Reserve(context.Background(), app.ReserveCommand{
		OrderID: uuid.New(), StoreID: w.store,
		Lines: []domain.ReservationLine{{ProductID: product, Quantity: qty}}})
}

func TestParallelOrdersNeverOversell(t *testing.T) {
	w := newWorld(t)
	milk := uuid.New()
	w.receive(t, milk, 10, 5)

	const customers = 50
	var wg sync.WaitGroup
	errs := make(chan error, customers)
	for i := 0; i < customers; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			_, err := w.reserve(milk, 1)
			errs <- err
		}()
	}
	wg.Wait()
	close(errs)

	won := 0
	for err := range errs {
		switch {
		case err == nil:
			won++
		case errors.Is(err, domain.ErrInsufficientStock):
		default:
			t.Fatalf("unexpected error: %v", err)
		}
	}
	if won != 10 {
		t.Errorf("%d orders won, want exactly 10", won)
	}
	if s := w.level(t, milk); s.Reserved != 10 || s.OnHand != 10 {
		t.Errorf("stock = %+v, want on hand 10, reserved 10", s)
	}
}

func TestMultiProductOrdersInOppositeOrderDoNotDeadlock(t *testing.T) {
	w := newWorld(t)
	milk, bread := uuid.New(), uuid.New()
	w.receive(t, milk, 100, 5)
	w.receive(t, bread, 100, 5)

	var wg sync.WaitGroup
	errs := make(chan error, 40)
	for i := 0; i < 40; i++ {
		lines := []domain.ReservationLine{{ProductID: milk, Quantity: 1}, {ProductID: bread, Quantity: 1}}
		if i%2 == 1 {
			lines[0], lines[1] = lines[1], lines[0] // half the orders list bread first
		}
		wg.Add(1)
		go func() {
			defer wg.Done()
			_, err := w.svc.Reserve(context.Background(),
				app.ReserveCommand{OrderID: uuid.New(), StoreID: w.store, Lines: lines})
			errs <- err
		}()
	}
	wg.Wait()
	close(errs)

	for err := range errs {
		if err != nil {
			t.Fatalf("an order failed (deadlock?): %v", err)
		}
	}
	if s := w.level(t, milk); s.Reserved != 40 {
		t.Errorf("milk reserved %d, want 40", s.Reserved)
	}
}

func TestOrderIsAllOrNothing(t *testing.T) {
	w := newWorld(t)
	milk, bread := uuid.New(), uuid.New()
	w.receive(t, milk, 10, 5)
	w.receive(t, bread, 1, 5)

	_, err := w.svc.Reserve(context.Background(), app.ReserveCommand{OrderID: uuid.New(), StoreID: w.store,
		Lines: []domain.ReservationLine{{ProductID: milk, Quantity: 3}, {ProductID: bread, Quantity: 2}}})

	if !errors.Is(err, domain.ErrInsufficientStock) {
		t.Fatalf("err = %v, want ErrInsufficientStock", err)
	}
	if s := w.level(t, milk); s.Reserved != 0 {
		t.Errorf("milk reserved %d; the rolled-back transaction must undo it", s.Reserved)
	}
}

func TestParallelRetriesOfOneOrderReserveOnce(t *testing.T) {
	w := newWorld(t)
	milk := uuid.New()
	w.receive(t, milk, 10, 5)
	cmd := app.ReserveCommand{OrderID: uuid.New(), StoreID: w.store,
		Lines: []domain.ReservationLine{{ProductID: milk, Quantity: 4}}}

	var wg sync.WaitGroup
	ids := make(chan uuid.UUID, 5)
	for i := 0; i < 5; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			r, err := w.svc.Reserve(context.Background(), cmd)
			if err != nil {
				t.Errorf("retry failed: %v", err)
				return
			}
			ids <- r.ID
		}()
	}
	wg.Wait()
	close(ids)

	first := <-ids
	for id := range ids {
		if id != first {
			t.Fatalf("got two different reservations for one order")
		}
	}
	if s := w.level(t, milk); s.Reserved != 4 {
		t.Errorf("reserved %d, want 4 (not 4 x retries)", s.Reserved)
	}
}

func TestCommitShortPickGivesTheRestBack(t *testing.T) {
	ctx := context.Background()
	w := newWorld(t)
	milk := uuid.New()
	w.receive(t, milk, 10, 5)

	r, err := w.reserve(milk, 3)
	if err != nil {
		t.Fatal(err)
	}
	// The picker found only 2 of the 3 reserved milks.
	if _, err := w.svc.Commit(ctx, r.OrderID, []domain.ReservationLine{{ProductID: milk, Quantity: 2}}); err != nil {
		t.Fatalf("commit: %v", err)
	}
	if s := w.level(t, milk); s.OnHand != 8 || s.Reserved != 0 || s.Available() != 8 {
		t.Errorf("stock = %+v, want on hand 8 (2 sold), reserved 0 (1 back on sale)", s)
	}
}

func TestCommitUsesOldestLotFirstAndWritesLedgerAndOutbox(t *testing.T) {
	ctx := context.Background()
	w := newWorld(t)
	milk := uuid.New()
	w.receive(t, milk, 6, 20) // fresh lot
	w.receive(t, milk, 4, 2)  // old lot, received later but expires first

	r, err := w.reserve(milk, 5)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := w.svc.Commit(ctx, r.OrderID, nil); err != nil {
		t.Fatalf("commit: %v", err)
	}

	if s := w.level(t, milk); s.OnHand != 5 || s.Reserved != 0 {
		t.Errorf("stock = %+v, want on hand 5, reserved 0", s)
	}
	var oldLot, freshLot int
	err = pool.QueryRow(ctx,
		`SELECT
		   (SELECT quantity FROM stock_lots WHERE store_id=$1 AND product_id=$2 ORDER BY expires_on ASC LIMIT 1),
		   (SELECT quantity FROM stock_lots WHERE store_id=$1 AND product_id=$2 ORDER BY expires_on DESC LIMIT 1)`,
		w.store, milk).Scan(&oldLot, &freshLot)
	if err != nil || oldLot != 0 || freshLot != 5 {
		t.Errorf("lots old=%d fresh=%d (%v), want 0 and 5 (FEFO)", oldLot, freshLot, err)
	}

	var ledgerSum, saleRows int
	_ = pool.QueryRow(ctx,
		`SELECT COALESCE(SUM(delta),0), COUNT(*) FILTER (WHERE reason='SALE')
		   FROM stock_movements WHERE store_id=$1 AND product_id=$2`, w.store, milk).Scan(&ledgerSum, &saleRows)
	if ledgerSum != 5 || saleRows != 1 {
		t.Errorf("ledger sum=%d sales=%d, want 5 (equals on hand) and 1", ledgerSum, saleRows)
	}

	var events int
	_ = pool.QueryRow(ctx,
		`SELECT COUNT(*) FROM outbox WHERE aggregate_id = $1 AND event_type = 'StockCommitted'`,
		w.store.String()+":"+milk.String()).Scan(&events)
	if events != 1 {
		t.Errorf("StockCommitted events = %d, want 1", events)
	}
}

func TestCommitAndCancelRaceExactlyOneWins(t *testing.T) {
	ctx := context.Background()
	w := newWorld(t)
	milk := uuid.New()
	w.receive(t, milk, 10, 5)
	r, _ := w.reserve(milk, 3)

	var wg sync.WaitGroup
	var commitErr, releaseErr error
	wg.Add(2)
	go func() { defer wg.Done(); _, commitErr = w.svc.Commit(ctx, r.OrderID, nil) }()
	go func() { defer wg.Done(); _, releaseErr = w.svc.Release(ctx, r.OrderID) }()
	wg.Wait()

	s := w.level(t, milk)
	switch {
	case commitErr == nil && s.OnHand == 7 && s.Reserved == 0:
		// packed first; the cancel either lost the race or saw COMMITTED
	case releaseErr == nil && s.OnHand == 10 && s.Reserved == 0:
		// cancelled first; the commit lost the race
	default:
		t.Errorf("inconsistent result: commit=%v release=%v stock=%+v", commitErr, releaseErr, s)
	}
}

func TestExpiredReservationsGoBackOnSale(t *testing.T) {
	ctx := context.Background()
	w := newWorld(t)
	milk := uuid.New()
	w.receive(t, milk, 10, 5)
	r, _ := w.reserve(milk, 4)
	w.now = w.now.Add(16 * time.Minute)

	// Other tests' reservations may also be due; we only check ours.
	if _, err := w.svc.ExpireDue(ctx, 1000); err != nil {
		t.Fatalf("expire: %v", err)
	}

	if s := w.level(t, milk); s.Reserved != 0 {
		t.Errorf("reserved %d, want 0", s.Reserved)
	}
	got, _ := repo.FindReservationByOrder(ctx, r.OrderID)
	if got.Status != domain.StatusExpired {
		t.Errorf("status %s, want EXPIRED", got.Status)
	}
}

func TestDatabaseRefusesNegativeStockEvenIfCodeIsWrong(t *testing.T) {
	ctx := context.Background()
	w := newWorld(t)
	milk := uuid.New()
	w.receive(t, milk, 1, 5)

	_, err := pool.Exec(ctx, `UPDATE stock_items SET on_hand = -1 WHERE store_id=$1 AND product_id=$2`, w.store, milk)

	if err == nil {
		t.Fatal("the CHECK constraint should have rejected negative stock")
	}
}

func TestLateCommitAfterExpiryTakesFreeStock(t *testing.T) {
	ctx := context.Background()
	w := newWorld(t)
	milk := uuid.New()
	w.receive(t, milk, 10, 5)
	r, err := w.reserve(milk, 3)
	if err != nil {
		t.Fatal(err)
	}
	w.now = w.now.Add(16 * time.Minute)
	if _, err := w.svc.ExpireDue(ctx, 1000); err != nil {
		t.Fatalf("expire: %v", err)
	}

	// the slow picker packs 2 of the 3
	if _, err := w.svc.Commit(ctx, r.OrderID, []domain.ReservationLine{{ProductID: milk, Quantity: 2}}); err != nil {
		t.Fatalf("late commit: %v", err)
	}

	if s := w.level(t, milk); s.OnHand != 8 || s.Reserved != 0 {
		t.Errorf("stock = %+v, want on hand 8 (2 sold), reserved 0", s)
	}
	if got, _ := repo.FindReservationByOrder(ctx, r.OrderID); got.Status != domain.StatusCommitted {
		t.Errorf("status %s, want COMMITTED", got.Status)
	}
}

func TestLateCommitNeverTakesStockPromisedToAnotherOrder(t *testing.T) {
	ctx := context.Background()
	w := newWorld(t)
	milk := uuid.New()
	w.receive(t, milk, 3, 5)
	slow, err := w.reserve(milk, 3)
	if err != nil {
		t.Fatal(err)
	}
	w.now = w.now.Add(16 * time.Minute)
	if _, err := w.svc.ExpireDue(ctx, 1000); err != nil {
		t.Fatalf("expire: %v", err)
	}
	if _, err := w.reserve(milk, 3); err != nil { // back on sale, bought by someone else
		t.Fatalf("second order: %v", err)
	}

	_, err = w.svc.Commit(ctx, slow.OrderID, nil)

	if !errors.Is(err, domain.ErrInsufficientStock) {
		t.Fatalf("err = %v, want ErrInsufficientStock", err)
	}
	if s := w.level(t, milk); s.OnHand != 3 || s.Reserved != 3 {
		t.Errorf("stock = %+v; the other order must keep its 3", s)
	}
	if got, _ := repo.FindReservationByOrder(ctx, slow.OrderID); got.Status != domain.StatusExpired {
		t.Errorf("status %s; a refused late pack must roll back", got.Status)
	}
}

func TestExpiringLotsIsAReadOnlyListSoonestFirst(t *testing.T) {
	ctx := context.Background()
	w := newWorld(t)
	milk, bread := uuid.New(), uuid.New()
	w.receive(t, milk, 4, 2)  // expires in 2 days
	w.receive(t, bread, 1, 1) // expires tomorrow
	w.receive(t, milk, 9, 20) // far away

	lots, err := w.svc.ExpiringLots(ctx, w.store, time.UTC, 3, 0)

	if err != nil {
		t.Fatal(err)
	}
	if len(lots) != 2 || lots[0].ProductID != bread || lots[0].DaysLeft != 1 || lots[1].ProductID != milk || lots[1].DaysLeft != 2 {
		t.Fatalf("lots = %+v; want bread (1 day) then milk (2 days)", lots)
	}
	// read only: the near-expiry job still reports them
	if n, err := w.svc.ReportNearExpiry(ctx, time.UTC, 3, 1000); err != nil || n < 2 {
		t.Fatalf("report after listing: %d %v", n, err)
	}
}
