//go:build integration

// Integration tests against a real Postgres in Docker (Testcontainers).
// Run with: go test -tags=integration ./...  (or: make it)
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

	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/adapters/out/memory"
	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/adapters/out/postgres"
	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/app"
	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/domain"
)

var (
	pool *pgxpool.Pool
	repo *postgres.Repository
)

// TestMain starts one Postgres container for every test in this package.
func TestMain(m *testing.M) {
	ctx := context.Background()
	ctr, err := tcpostgres.Run(ctx, "postgres:16-alpine",
		tcpostgres.WithDatabase("fulfillment"),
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
	if err == nil {
		pool, err = pgxpool.New(ctx, dsn)
	}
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

// fakeStock: inventory is not under test here, only the database.
type fakeStock struct{}

func (fakeStock) Reserve(context.Context, uuid.UUID, uuid.UUID, []app.StockLine) error { return nil }
func (fakeStock) Commit(context.Context, uuid.UUID, []app.StockLine) error             { return nil }
func (fakeStock) Release(context.Context, uuid.UUID) error                             { return nil }

var (
	milk  = uuid.MustParse("22222222-2222-2222-2222-222222222222")
	bread = uuid.MustParse("33333333-3333-3333-3333-333333333333")
)

// world is one fresh store per test, so tests never see each other's data.
type world struct {
	store uuid.UUID
	svc   *app.Service
}

func newWorld(t *testing.T) *world {
	t.Helper()
	w := &world{store: uuid.New()}
	ctx := context.Background()
	if err := repo.SetLocation(ctx, w.store, milk, "A-02-1"); err != nil {
		t.Fatal(err)
	}
	if err := repo.SetLocation(ctx, w.store, bread, "B-05-2"); err != nil {
		t.Fatal(err)
	}
	catalog := memory.NewCatalog()
	catalog.SetPrice(milk, "Milk 1 l", 249)
	catalog.SetPrice(bread, "Rye bread", 300)
	w.svc = app.NewService(repo, fakeStock{}, catalog, func() time.Time { return time.Now().UTC().Truncate(time.Microsecond) }, nil)
	return w
}

func (w *world) place(t *testing.T) *domain.Order {
	t.Helper()
	o, err := w.svc.PlaceOrder(context.Background(), app.PlaceOrderCommand{
		OrderID: uuid.New(), StoreID: w.store, CustomerID: uuid.New(),
		Lines: []app.StockLine{{ProductID: milk, Quantity: 3}, {ProductID: bread, Quantity: 1}},
	})
	if err != nil {
		t.Fatalf("place: %v", err)
	}
	return o
}

func outboxCount(t *testing.T, orderID uuid.UUID) map[string]int {
	t.Helper()
	rows, err := pool.Query(context.Background(),
		`SELECT event_type, count(*) FROM outbox WHERE aggregate_id = $1 GROUP BY event_type`, orderID.String())
	if err != nil {
		t.Fatal(err)
	}
	defer rows.Close()
	out := map[string]int{}
	for rows.Next() {
		var typ string
		var n int
		if err := rows.Scan(&typ, &n); err != nil {
			t.Fatal(err)
		}
		out[typ] = n
	}
	return out
}

func TestCreateAndGetRoundTrip(t *testing.T) {
	w := newWorld(t)
	placed := w.place(t)

	got, err := repo.Get(context.Background(), placed.ID)
	if err != nil {
		t.Fatal(err)
	}
	if got.Status != domain.StatusPlaced || len(got.Lines) != 2 || got.Version != 0 {
		t.Fatalf("got %+v", got)
	}
	locations := map[uuid.UUID]string{}
	for _, l := range got.Lines {
		locations[l.ProductID] = l.Location
	}
	if locations[milk] != "A-02-1" || locations[bread] != "B-05-2" {
		t.Fatalf("locations = %v", locations)
	}
	if n := outboxCount(t, placed.ID)[app.EventOrderPlaced]; n != 1 {
		t.Fatalf("OrderPlaced rows = %d, want 1 (saved in the same transaction)", n)
	}
}

func TestGetUnknownOrder(t *testing.T) {
	if _, err := repo.Get(context.Background(), uuid.New()); !errors.Is(err, app.ErrNotFound) {
		t.Fatalf("got %v", err)
	}
}

func TestCreateTwiceIsRejected(t *testing.T) {
	w := newWorld(t)
	o := w.place(t)
	if err := repo.Create(context.Background(), o, nil); !errors.Is(err, app.ErrOrderExists) {
		t.Fatalf("got %v", err)
	}
}

func TestFullFlowIsStored(t *testing.T) {
	w := newWorld(t)
	ctx := context.Background()
	o := w.place(t)

	must := func(_ *domain.Order, err error) {
		t.Helper()
		if err != nil {
			t.Fatal(err)
		}
	}
	must(w.svc.StartPicking(ctx, o.ID, "picker-1"))
	must(w.svc.Pick(ctx, o.ID, "picker-1", milk, 2))
	must(w.svc.MarkShort(ctx, o.ID, "picker-1", milk))
	must(w.svc.Pick(ctx, o.ID, "picker-1", bread, 1))
	must(w.svc.FinishPicking(ctx, o.ID, "picker-1"))
	must(w.svc.Pack(ctx, o.ID))
	must(w.svc.HandOver(ctx, o.ID, "courier-7"))

	got, _ := repo.Get(ctx, o.ID)
	if got.Status != domain.StatusHandedOver || got.CourierID != "courier-7" || got.PickerID != "picker-1" || got.Version != 7 {
		t.Fatalf("got %+v", got)
	}
	for _, l := range got.Lines {
		if l.ProductID == milk && (l.Picked != 2 || !l.Short) {
			t.Fatalf("milk line = %+v", l)
		}
	}
	events := outboxCount(t, o.ID)
	for _, typ := range []string{app.EventOrderPlaced, app.EventPickingStarted, app.EventOrderPicked, app.EventOrderPacked, app.EventOrderHandedOver} {
		if events[typ] != 1 {
			t.Fatalf("events = %v", events)
		}
	}
}

// Two pickers press "start" on the same order at the same moment: exactly one wins.
func TestParallelStartPickingOnlyOneWins(t *testing.T) {
	w := newWorld(t)
	o := w.place(t)

	const pickers = 10
	var wg sync.WaitGroup
	errs := make(chan error, pickers)
	for i := 0; i < pickers; i++ {
		wg.Add(1)
		go func(i int) {
			defer wg.Done()
			_, err := w.svc.StartPicking(context.Background(), o.ID, fmt.Sprintf("picker-%d", i))
			errs <- err
		}(i)
	}
	wg.Wait()
	close(errs)

	won := 0
	for err := range errs {
		switch {
		case err == nil:
			won++
		case errors.Is(err, app.ErrConflict), errors.Is(err, domain.ErrInvalidTransition):
			// lost the race: either at save time (version moved) or at load time (already PICKING)
		default:
			t.Fatalf("unexpected error: %v", err)
		}
	}
	if won != 1 {
		t.Fatalf("%d pickers got the order, want exactly 1", won)
	}
	if n := outboxCount(t, o.ID)[app.EventPickingStarted]; n != 1 {
		t.Fatalf("OrderPickingStarted rows = %d, want 1", n)
	}
}

func TestStaleUpdateGetsConflictAndWritesNoEvent(t *testing.T) {
	w := newWorld(t)
	ctx := context.Background()
	o := w.place(t)

	stale, _ := repo.Get(ctx, o.ID)
	if _, err := w.svc.Cancel(ctx, o.ID, "customer cancelled"); err != nil {
		t.Fatal(err)
	}
	_ = stale.StartPicking("picker-1", time.Now())
	if err := repo.Update(ctx, stale, nil); !errors.Is(err, app.ErrConflict) {
		t.Fatalf("got %v", err)
	}
	got, _ := repo.Get(ctx, o.ID)
	if got.Status != domain.StatusCancelled {
		t.Fatalf("stale write must not overwrite, status = %s", got.Status)
	}
}

func TestQueueOldestFirst(t *testing.T) {
	w := newWorld(t)
	ctx := context.Background()
	first := w.place(t)
	second := w.place(t)
	cancelled := w.place(t)
	_, _ = w.svc.Cancel(ctx, cancelled.ID, "test")

	q, err := w.svc.Queue(ctx, w.store, nil, 10) // nil = the default statuses (waiting to be picked)
	if err != nil {
		t.Fatal(err)
	}
	if len(q) != 2 || q[0].ID != first.ID || q[1].ID != second.ID {
		t.Fatalf("queue = %v", q)
	}
}

func TestLinePricesAreStoredWithTheOrder(t *testing.T) {
	w := newWorld(t)
	o := w.place(t)

	loaded, err := repo.Get(context.Background(), o.ID)
	if err != nil {
		t.Fatal(err)
	}
	byProduct := map[uuid.UUID]domain.Line{}
	for _, l := range loaded.Lines {
		byProduct[l.ProductID] = l
	}
	if l := byProduct[milk]; l.Name != "Milk 1 l" || l.UnitPriceCents != 249 {
		t.Fatalf("milk line = %+v", l)
	}
	if loaded.SubtotalCents() != 3*249+300 {
		t.Fatalf("subtotal = %d", loaded.SubtotalCents())
	}
}
