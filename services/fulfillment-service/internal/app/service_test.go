package app_test

import (
	"context"
	"errors"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/google/uuid"

	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/adapters/out/memory"
	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/app"
	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/domain"
)

// fakeStock stands in for inventory-service and records every call.
type fakeStock struct {
	mu         sync.Mutex
	reserveErr error
	commitErr  error
	reserved   map[uuid.UUID][]app.StockLine
	committed  map[uuid.UUID][]app.StockLine
	released   []uuid.UUID
}

func newFakeStock() *fakeStock {
	return &fakeStock{reserved: map[uuid.UUID][]app.StockLine{}, committed: map[uuid.UUID][]app.StockLine{}}
}

func (f *fakeStock) Reserve(_ context.Context, orderID, _ uuid.UUID, lines []app.StockLine) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.reserveErr != nil {
		return f.reserveErr
	}
	f.reserved[orderID] = lines
	return nil
}

func (f *fakeStock) Commit(_ context.Context, orderID uuid.UUID, picked []app.StockLine) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.commitErr != nil {
		return f.commitErr
	}
	f.committed[orderID] = picked
	return nil
}

func (f *fakeStock) Release(_ context.Context, orderID uuid.UUID) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.released = append(f.released, orderID)
	return nil
}

type world struct {
	svc     *app.Service
	repo    *memory.Repository
	stock   *fakeStock
	catalog *memory.Catalog
	store   uuid.UUID
}

var (
	milk  = uuid.MustParse("22222222-2222-2222-2222-222222222222")
	bread = uuid.MustParse("33333333-3333-3333-3333-333333333333")
)

func newWorld() *world {
	w := &world{repo: memory.New(), stock: newFakeStock(), catalog: memory.NewCatalog(), store: uuid.New()}
	w.repo.SetLocation(w.store, milk, "A-02-1")
	w.repo.SetLocation(w.store, bread, "B-05-2")
	w.catalog.SetPrice(milk, "Milk 1 l", 249)
	w.catalog.SetPrice(bread, "Rye bread", 300)
	now := time.Date(2026, 12, 6, 12, 0, 0, 0, time.UTC)
	w.svc = app.NewService(w.repo, w.stock, w.catalog, func() time.Time { return now }, nil)
	return w
}

func (w *world) place(t *testing.T) *domain.Order {
	t.Helper()
	o, err := w.svc.PlaceOrder(context.Background(), app.PlaceOrderCommand{
		OrderID: uuid.New(), StoreID: w.store, CustomerID: uuid.New(),
		Lines: []app.StockLine{{ProductID: milk, Quantity: 3}, {ProductID: bread, Quantity: 1}},
	})
	if err != nil {
		t.Fatalf("PlaceOrder: %v", err)
	}
	return o
}

func eventTypes(w *world) []string {
	var out []string
	for _, e := range w.repo.Events {
		out = append(out, e.EventType)
	}
	return out
}

func TestPlaceOrderReservesStockAndSavesEvent(t *testing.T) {
	w := newWorld()
	o := w.place(t)

	if o.Status != domain.StatusPlaced {
		t.Fatalf("status = %s", o.Status)
	}
	if got := w.stock.reserved[o.ID]; len(got) != 2 {
		t.Fatalf("reserved = %+v", got)
	}
	if o.Lines[0].Location != "A-02-1" {
		t.Fatalf("location not filled in: %+v", o.Lines[0])
	}
	if got := eventTypes(w); len(got) != 1 || got[0] != app.EventOrderPlaced {
		t.Fatalf("events = %v", got)
	}
}

func TestPlaceOrderIsIdempotent(t *testing.T) {
	w := newWorld()
	cmd := app.PlaceOrderCommand{OrderID: uuid.New(), StoreID: w.store, CustomerID: uuid.New(),
		Lines: []app.StockLine{{ProductID: milk, Quantity: 1}}}

	first, err1 := w.svc.PlaceOrder(context.Background(), cmd)
	second, err2 := w.svc.PlaceOrder(context.Background(), cmd)
	if err1 != nil || err2 != nil || first.ID != second.ID {
		t.Fatalf("retry should return the same order: %v %v", err1, err2)
	}
	if len(w.repo.Events) != 1 {
		t.Fatalf("a retry must not publish OrderPlaced twice, got %d events", len(w.repo.Events))
	}
}

func TestPlaceOrderOutOfStockSavesNothing(t *testing.T) {
	w := newWorld()
	w.stock.reserveErr = app.ErrOutOfStock
	_, err := w.svc.PlaceOrder(context.Background(), app.PlaceOrderCommand{
		OrderID: uuid.New(), StoreID: w.store, CustomerID: uuid.New(),
		Lines: []app.StockLine{{ProductID: milk, Quantity: 99}}})
	if !errors.Is(err, app.ErrOutOfStock) {
		t.Fatalf("got %v", err)
	}
	if len(w.repo.Events) != 0 {
		t.Fatal("no order and no event may be saved")
	}
}

func TestInvalidCartNeverReachesInventory(t *testing.T) {
	w := newWorld()
	_, err := w.svc.PlaceOrder(context.Background(), app.PlaceOrderCommand{
		OrderID: uuid.New(), StoreID: w.store, CustomerID: uuid.New(),
		Lines: []app.StockLine{{ProductID: milk, Quantity: 0}}})
	if !errors.Is(err, domain.ErrInvalidQuantity) {
		t.Fatalf("got %v", err)
	}
	if len(w.stock.reserved) != 0 {
		t.Fatal("inventory must not be called for an invalid cart")
	}
}

func TestFailedSaveReleasesTheReservation(t *testing.T) {
	w := newWorld()
	w.repo.FailNextCreate = errors.New("database down")
	orderID := uuid.New()
	_, err := w.svc.PlaceOrder(context.Background(), app.PlaceOrderCommand{
		OrderID: orderID, StoreID: w.store, CustomerID: uuid.New(),
		Lines: []app.StockLine{{ProductID: milk, Quantity: 1}}})
	if err == nil {
		t.Fatal("expected an error")
	}
	if len(w.stock.released) != 1 || w.stock.released[0] != orderID {
		t.Fatalf("reservation must be released (compensation), released = %v", w.stock.released)
	}
}

func TestFullFlowWithShortPick(t *testing.T) {
	w := newWorld()
	ctx := context.Background()
	o := w.place(t)

	steps := []func() error{
		func() error { _, err := w.svc.StartPicking(ctx, o.ID, "picker-1"); return err },
		func() error { _, err := w.svc.Pick(ctx, o.ID, "picker-1", milk, 2); return err },
		func() error { _, err := w.svc.MarkShort(ctx, o.ID, "picker-1", milk); return err },
		func() error { _, err := w.svc.Pick(ctx, o.ID, "picker-1", bread, 1); return err },
		func() error { _, err := w.svc.FinishPicking(ctx, o.ID, "picker-1"); return err },
		func() error { _, err := w.svc.Pack(ctx, o.ID); return err },
		func() error { _, err := w.svc.HandOver(ctx, o.ID, "courier-7"); return err },
	}
	for i, step := range steps {
		if err := step(); err != nil {
			t.Fatalf("step %d: %v", i, err)
		}
	}

	// Only what is in the bag leaves the shelf: 2 milk (1 short) and 1 bread.
	got := map[uuid.UUID]int{}
	for _, l := range w.stock.committed[o.ID] {
		got[l.ProductID] = l.Quantity
	}
	if got[milk] != 2 || got[bread] != 1 {
		t.Fatalf("committed = %v", got)
	}

	want := []string{app.EventOrderPlaced, app.EventPickingStarted, app.EventOrderPicked, app.EventOrderPacked, app.EventOrderHandedOver}
	if got := eventTypes(w); len(got) != len(want) {
		t.Fatalf("events = %v, want %v", got, want)
	}
	final, _ := w.svc.Order(ctx, o.ID)
	if final.Status != domain.StatusHandedOver || final.Version != 7 {
		t.Fatalf("final = %s v%d", final.Status, final.Version)
	}
}

func TestPackDoesNothingWhenInventoryFails(t *testing.T) {
	w := newWorld()
	ctx := context.Background()
	o := w.place(t)
	_, _ = w.svc.StartPicking(ctx, o.ID, "p")
	_, _ = w.svc.Pick(ctx, o.ID, "p", milk, 3)
	_, _ = w.svc.Pick(ctx, o.ID, "p", bread, 1)
	_, _ = w.svc.FinishPicking(ctx, o.ID, "p")

	w.stock.commitErr = app.ErrStockUnavailable
	if _, err := w.svc.Pack(ctx, o.ID); !errors.Is(err, app.ErrStockUnavailable) {
		t.Fatalf("got %v", err)
	}
	stored, _ := w.svc.Order(ctx, o.ID)
	if stored.Status != domain.StatusPicked {
		t.Fatalf("order must stay PICKED so the picker can retry, got %s", stored.Status)
	}
}

func TestCancelReleasesStock(t *testing.T) {
	w := newWorld()
	o := w.place(t)
	if _, err := w.svc.Cancel(context.Background(), o.ID, "customer changed mind"); err != nil {
		t.Fatal(err)
	}
	if len(w.stock.released) != 1 {
		t.Fatalf("released = %v", w.stock.released)
	}
}

func TestConcurrentChangesConflict(t *testing.T) {
	w := newWorld()
	ctx := context.Background()
	o := w.place(t)

	// Two pickers press "start" at the same moment on the same order.
	stale, _ := w.repo.Get(ctx, o.ID)
	if _, err := w.svc.StartPicking(ctx, o.ID, "picker-1"); err != nil {
		t.Fatal(err)
	}
	_ = stale.StartPicking("picker-2", time.Now())
	if err := w.repo.Update(ctx, stale, nil); !errors.Is(err, app.ErrConflict) {
		t.Fatalf("second writer must get ErrConflict, got %v", err)
	}
}

func TestQueueIsOldestFirstAndOnlyOpenOrders(t *testing.T) {
	w := newWorld()
	ctx := context.Background()
	a := w.place(t)
	b := w.place(t)
	_, _ = w.svc.Cancel(ctx, b.ID, "test")

	q, err := w.svc.Queue(ctx, w.store, nil, 0)
	if err != nil || len(q) != 1 || q[0].ID != a.ID {
		t.Fatalf("queue = %v, err = %v", q, err)
	}
}

func TestQueueCanListPackedBagsWaitingForACourier(t *testing.T) {
	w := newWorld()
	ctx := context.Background()
	waiting := w.place(t)
	packed := w.place(t) // 3 milk + 1 bread
	mustDo := func(_ *domain.Order, err error) {
		t.Helper()
		if err != nil {
			t.Fatal(err)
		}
	}
	mustDo(w.svc.StartPicking(ctx, packed.ID, "picker-1"))
	mustDo(w.svc.Pick(ctx, packed.ID, "picker-1", milk, 3))
	mustDo(w.svc.Pick(ctx, packed.ID, "picker-1", bread, 1))
	mustDo(w.svc.FinishPicking(ctx, packed.ID, "picker-1"))
	mustDo(w.svc.Pack(ctx, packed.ID))

	atDoor, err := w.svc.Queue(ctx, w.store, []domain.Status{domain.StatusPicked, domain.StatusPacked}, 0)
	if err != nil || len(atDoor) != 1 || atDoor[0].ID != packed.ID {
		t.Fatalf("at the door = %v, err = %v", atDoor, err)
	}
	toPick, _ := w.svc.Queue(ctx, w.store, nil, 0)
	if len(toPick) != 1 || toPick[0].ID != waiting.ID {
		t.Fatalf("to pick = %v", toPick)
	}
}

func TestQueueRefusesClosedStatuses(t *testing.T) {
	w := newWorld()
	for _, st := range []domain.Status{domain.StatusHandedOver, domain.StatusCancelled, "NONSENSE"} {
		if _, err := w.svc.Queue(context.Background(), w.store, []domain.Status{st}, 0); !errors.Is(err, app.ErrBadQueueFilter) {
			t.Fatalf("%s: want ErrBadQueueFilter, got %v", st, err)
		}
	}
}

func TestPlaceOrderCopiesNameAndPriceFromCatalog(t *testing.T) {
	w := newWorld()
	o := w.place(t) // 3 milk at 2.49 + 1 bread at 3.00

	if o.Lines[0].Name != "Milk 1 l" || o.Lines[0].UnitPriceCents != 249 {
		t.Fatalf("milk line = %+v", o.Lines[0])
	}
	if o.SubtotalCents() != 3*249+300 {
		t.Fatalf("subtotal = %d", o.SubtotalCents())
	}
	// A later price change does not touch the placed order: it is a snapshot.
	w.catalog.SetPrice(milk, "Milk 1 l", 99)
	again, _ := w.svc.Order(context.Background(), o.ID)
	if again.Lines[0].UnitPriceCents != 249 {
		t.Fatalf("snapshot changed: %+v", again.Lines[0])
	}
	if !strings.Contains(string(w.repo.Events[0].Payload), `"unitPriceCents":249`) {
		t.Fatalf("OrderPlaced has no prices: %s", w.repo.Events[0].Payload)
	}
}

func TestProductNotSoldStopsTheCheckoutBeforeInventory(t *testing.T) {
	w := newWorld()
	_, err := w.svc.PlaceOrder(context.Background(), app.PlaceOrderCommand{
		OrderID: uuid.New(), StoreID: w.store, CustomerID: uuid.New(),
		Lines: []app.StockLine{{ProductID: milk, Quantity: 1}, {ProductID: uuid.New(), Quantity: 1}},
	})
	if !errors.Is(err, app.ErrNotSold) {
		t.Fatalf("err = %v, want ErrNotSold", err)
	}
	if len(w.stock.reserved) != 0 || len(w.repo.Events) != 0 {
		t.Fatal("nothing may be reserved or saved")
	}
}

func TestCatalogDownStopsTheCheckoutBeforeInventory(t *testing.T) {
	w := newWorld()
	w.catalog.Fail(app.ErrPricesUnavailable)
	_, err := w.svc.PlaceOrder(context.Background(), app.PlaceOrderCommand{
		OrderID: uuid.New(), StoreID: w.store, CustomerID: uuid.New(),
		Lines: []app.StockLine{{ProductID: milk, Quantity: 1}},
	})
	if !errors.Is(err, app.ErrPricesUnavailable) {
		t.Fatalf("err = %v", err)
	}
	if len(w.stock.reserved) != 0 {
		t.Fatal("no stock may be locked while catalog is down")
	}
}

func TestRetriedCheckoutDoesNotAskCatalogAgain(t *testing.T) {
	w := newWorld()
	cmd := app.PlaceOrderCommand{OrderID: uuid.New(), StoreID: w.store, CustomerID: uuid.New(),
		Lines: []app.StockLine{{ProductID: milk, Quantity: 1}}}
	if _, err := w.svc.PlaceOrder(context.Background(), cmd); err != nil {
		t.Fatal(err)
	}
	w.catalog.Fail(app.ErrPricesUnavailable) // even if catalog is down now ...
	if _, err := w.svc.PlaceOrder(context.Background(), cmd); err != nil {
		t.Fatalf("a retry returns the saved order: %v", err) // ... the retry still works
	}
	if w.catalog.Calls() != 1 {
		t.Fatalf("catalog calls = %d, want 1", w.catalog.Calls())
	}
}
