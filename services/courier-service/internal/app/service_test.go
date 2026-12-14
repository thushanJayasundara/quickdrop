package app_test

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"sync"
	"testing"
	"time"

	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/adapters/out/memory"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/app"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/domain"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/outbox"
)

// The demo dark store at Tikkurila, Vantaa. 0.009° east ≈ 500 m, 0.01° north ≈ 1.1 km.
var vantaa1 = domain.Pickup{ID: "11111111-1111-1111-1111-111111111111", Name: "Vantaa-1",
	Point: domain.Point{Lat: 60.2925, Lng: 25.0440}}

func near(dLat, dLng float64) domain.Point {
	return domain.Point{Lat: vantaa1.Point.Lat + dLat, Lng: vantaa1.Point.Lng + dLng}
}

// fixture wires the service with in-memory adapters and a clock the test controls.
type fixture struct {
	t         *testing.T
	ctx       context.Context
	store     *memory.Store
	positions *memory.Positions
	svc       *app.Service
	cfg       app.Config
	now       time.Time
	mu        sync.Mutex
	seq       int
}

// newFixture runs the service in auto mode (assign at once). Offer mode: newOfferFixture.
func newFixture(t *testing.T) *fixture {
	cfg := app.DefaultConfig()
	cfg.Mode = app.ModeAuto
	return newFixtureWith(t, cfg)
}

func newFixtureWith(t *testing.T, cfg app.Config) *fixture {
	f := &fixture{t: t, ctx: context.Background(), store: memory.NewStore(vantaa1),
		positions: memory.NewPositions(), now: time.Date(2026, 12, 7, 10, 0, 0, 0, time.UTC), cfg: cfg}
	f.svc = f.service(f.store)
	return f
}

func (f *fixture) service(store app.Store) *app.Service {
	return app.NewService(store, f.positions, app.NoLocationStream{}, app.NoObserver{}, f.cfg,
		f.clock, f.id, slog.New(slog.NewTextHandler(io.Discard, nil)))
}

func (f *fixture) clock() time.Time { f.mu.Lock(); defer f.mu.Unlock(); return f.now }
func (f *fixture) id() string {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.seq++
	return fmt.Sprintf("id-%d", f.seq)
}
func (f *fixture) advance(d time.Duration) { f.mu.Lock(); f.now = f.now.Add(d); f.mu.Unlock() }

// online puts a courier on the map at p, ready for orders.
func (f *fixture) online(id string, p domain.Point) {
	f.t.Helper()
	if _, err := f.svc.GoOnline(f.ctx, id, "Courier "+id, domain.VehicleBike); err != nil {
		f.t.Fatal(err)
	}
	if err := f.svc.UpdateLocation(f.ctx, id, p); err != nil {
		f.t.Fatal(err)
	}
}

func (f *fixture) dispatch(orderID string) *domain.Assignment {
	f.t.Helper()
	a, err := f.svc.Dispatch(f.ctx, app.DispatchRequest{OrderID: orderID, OrderType: domain.OrderGrocery, PickupID: vantaa1.ID})
	if err != nil {
		f.t.Fatal(err)
	}
	return a
}

func (f *fixture) courier(id string) *domain.Courier {
	f.t.Helper()
	c, err := f.store.Courier(f.ctx, id)
	if err != nil {
		f.t.Fatal(err)
	}
	return c
}

func (f *fixture) eventTypes() []string {
	var out []string
	for _, e := range f.store.Events() {
		out = append(out, e.EventType)
	}
	return out
}

func payload(t *testing.T, e outbox.Event) map[string]any {
	t.Helper()
	var m map[string]any
	if err := json.Unmarshal(e.Payload, &m); err != nil {
		t.Fatal(err)
	}
	return m
}

// ------------------------------------------------------------------ dispatch

func TestDispatchPicksTheNearestFreeCourier(t *testing.T) {
	f := newFixture(t)
	f.online("far", near(0.02, 0))    // ~2.2 km
	f.online("close", near(0, 0.009)) // ~500 m
	f.online("middle", near(0.01, 0)) // ~1.1 km

	a := f.dispatch("o1")

	if a.Status != domain.AssignmentAssigned || a.CourierID != "close" {
		t.Fatalf("got %v / %q, want ASSIGNED to close", a.Status, a.CourierID)
	}
	if a.DistanceMeters < 490 || a.DistanceMeters > 500 {
		t.Fatalf("distance = %d m, want about 496", a.DistanceMeters)
	}
	if a.ETASeconds != 155 { // 496 m × 1.3 at 15 km/h
		t.Fatalf("eta = %d s, want 155", a.ETASeconds)
	}
	if c := f.courier("close"); c.Status != domain.CourierBusy || c.AssignmentID != a.ID {
		t.Fatalf("courier after dispatch: %v %q", c.Status, c.AssignmentID)
	}
	if f.positions.IsFree("close") {
		t.Fatal("a busy courier must leave the free set on the map")
	}

	events := f.store.Events()
	if len(events) != 1 || events[0].EventType != app.EventCourierAssigned || events[0].AggregateID != "o1" {
		t.Fatalf("events = %v, want one CourierAssigned keyed by the order id", f.eventTypes())
	}
	p := payload(t, events[0])
	if p["courierId"] != "close" || p["orderType"] != "GROCERY" || p["pickupId"] != vantaa1.ID || p["etaSeconds"] != 155.0 {
		t.Fatalf("payload = %v", p)
	}
}

func TestDispatchSkipsCouriersWeCannotUse(t *testing.T) {
	f := newFixture(t)
	f.online("stale", near(0, 0.001)) // closest, but its phone went quiet
	f.advance(3 * time.Minute)
	f.online("too-far", near(0.06, 0)) // ~6.7 km, outside the 5 km radius
	f.online("offline", near(0, 0.002))
	if _, err := f.svc.GoOffline(f.ctx, "offline"); err != nil {
		t.Fatal(err)
	}
	f.online("ok", near(0.01, 0))

	a := f.dispatch("o1")

	if a.CourierID != "ok" {
		t.Fatalf("assigned to %q, want ok", a.CourierID)
	}
}

func TestDispatchTwiceForTheSameOrderIsHarmless(t *testing.T) {
	f := newFixture(t)
	f.online("c1", near(0, 0.009))
	f.online("c2", near(0.01, 0))

	first := f.dispatch("o1")
	again := f.dispatch("o1") // Kafka delivered OrderPacked twice

	if again.ID != first.ID || again.CourierID != "c1" {
		t.Fatalf("second dispatch: %+v", again)
	}
	if !f.courier("c2").IsFree() || len(f.store.Events()) != 1 {
		t.Fatalf("second dispatch must not take another courier: events %v", f.eventTypes())
	}
}

func TestOrderWaitsUntilACourierIsFree(t *testing.T) {
	f := newFixture(t)
	f.online("c1", near(0, 0.009))
	first := f.dispatch("o1")
	second := f.dispatch("o2") // c1 is busy, nobody else

	if first.CourierID != "c1" || second.Status != domain.AssignmentWaiting || second.Attempts != 1 {
		t.Fatalf("first %q, second %v (attempts %d)", first.CourierID, second.Status, second.Attempts)
	}

	// still nobody: the retry job counts the attempt and keeps waiting
	if n, err := f.svc.RetryWaiting(f.ctx, 10); err != nil || n != 0 {
		t.Fatalf("retry: %d, %v", n, err)
	}
	// a new courier starts a shift nearby
	f.online("c2", near(0.01, 0))
	if n, err := f.svc.RetryWaiting(f.ctx, 10); err != nil || n != 1 {
		t.Fatalf("retry: %d, %v", n, err)
	}
	got, _ := f.store.AssignmentForOrder(f.ctx, "o2")
	if got.CourierID != "c2" || got.Attempts != 2 {
		t.Fatalf("o2 after retry: %q, attempts %d", got.CourierID, got.Attempts)
	}
}

func TestRetryServesTheOldestOrderFirst(t *testing.T) {
	f := newFixture(t)
	f.dispatch("old")
	f.advance(time.Minute)
	f.dispatch("new")

	f.online("c1", near(0, 0.009))
	if n, _ := f.svc.RetryWaiting(f.ctx, 10); n != 1 {
		t.Fatalf("assigned %d, want 1", n)
	}
	old, _ := f.store.AssignmentForOrder(f.ctx, "old")
	newer, _ := f.store.AssignmentForOrder(f.ctx, "new")
	if old.CourierID != "c1" || newer.Status != domain.AssignmentWaiting {
		t.Fatalf("old %q, new %v", old.CourierID, newer.Status)
	}
}

func TestStaleMapHintIsSkippedAndFixed(t *testing.T) {
	f := newFixture(t)
	f.online("ghost", near(0, 0.001))
	f.online("real", near(0.01, 0))
	// The database says ghost is busy, but Redis still lists them as free
	// (for example the SetFree call after the claim failed).
	ghost := f.courier("ghost")
	_ = f.store.Transact(f.ctx, func(ctx context.Context, tx app.Tx) error {
		_ = ghost.Claim("other-order", f.now)
		return tx.UpdateCourier(ctx, ghost)
	})

	a := f.dispatch("o1")

	if a.CourierID != "real" {
		t.Fatalf("assigned to %q, want real", a.CourierID)
	}
	if f.positions.IsFree("ghost") {
		t.Fatal("the wrong hint must be removed from the map")
	}
}

// conflictOnce makes the first UpdateCourier for one courier fail as if another
// dispatch had claimed them a moment earlier (optimistic lock lost).
type conflictOnce struct {
	*memory.Store
	courierID string
	done      bool
}

func (s *conflictOnce) Transact(ctx context.Context, fn func(context.Context, app.Tx) error) error {
	return s.Store.Transact(ctx, func(ctx context.Context, tx app.Tx) error {
		return fn(ctx, &conflictTx{Tx: tx, s: s})
	})
}

type conflictTx struct {
	app.Tx
	s *conflictOnce
}

func (t *conflictTx) UpdateCourier(ctx context.Context, c *domain.Courier) error {
	if c.ID == t.s.courierID && !t.s.done {
		t.s.done = true
		return domain.ErrConflict
	}
	return t.Tx.UpdateCourier(ctx, c)
}

func TestLostClaimMovesOnToTheNextCourier(t *testing.T) {
	f := newFixture(t)
	f.online("nearest", near(0, 0.009))
	f.online("second", near(0.01, 0))
	svc := f.service(&conflictOnce{Store: f.store, courierID: "nearest"})

	a, err := svc.Dispatch(f.ctx, app.DispatchRequest{OrderID: "o1", OrderType: domain.OrderGrocery, PickupID: vantaa1.ID})

	if err != nil || a.CourierID != "second" {
		t.Fatalf("got %v / %v, want second", a, err)
	}
	if !f.courier("nearest").IsFree() {
		t.Fatal("the lost claim must be rolled back: nearest is still free")
	}
	if len(f.store.Events()) != 1 {
		t.Fatalf("only the winning claim writes an event, got %v", f.eventTypes())
	}
}

func TestParallelOrdersNeverShareACourier(t *testing.T) {
	f := newFixture(t)
	for i := range 5 {
		f.online(fmt.Sprintf("c%d", i), near(float64(i)*0.001, 0.001))
	}

	var wg sync.WaitGroup
	for i := range 20 {
		wg.Add(1)
		go func() {
			defer wg.Done()
			_, _ = f.svc.Dispatch(f.ctx, app.DispatchRequest{OrderID: fmt.Sprintf("o%d", i), OrderType: domain.OrderGrocery, PickupID: vantaa1.ID})
		}()
	}
	wg.Wait()

	taken := map[string]string{}
	assigned := 0
	for i := range 20 {
		a, err := f.store.AssignmentForOrder(f.ctx, fmt.Sprintf("o%d", i))
		if err != nil {
			t.Fatal(err)
		}
		if a.CourierID == "" {
			continue
		}
		assigned++
		if other, dup := taken[a.CourierID]; dup {
			t.Fatalf("courier %s has two orders: %s and %s", a.CourierID, other, a.OrderID)
		}
		taken[a.CourierID] = a.OrderID
	}
	if assigned != 5 {
		t.Fatalf("assigned %d orders, want 5 (one per courier)", assigned)
	}
}

func TestUnknownPickup(t *testing.T) {
	f := newFixture(t)
	_, err := f.svc.Dispatch(f.ctx, app.DispatchRequest{OrderID: "o1", OrderType: domain.OrderGrocery, PickupID: "nowhere"})
	if !errors.Is(err, domain.ErrNotFound) {
		t.Fatalf("err = %v, want ErrNotFound", err)
	}
}

// ------------------------------------------------------------------ the delivery

func TestFullDelivery(t *testing.T) {
	f := newFixture(t)
	f.online("c1", near(0, 0.009))
	a := f.dispatch("o1")

	if _, err := f.svc.Arrive(f.ctx, "c1", a.ID); err != nil {
		t.Fatal(err)
	}
	if _, err := f.svc.PickedUp(f.ctx, "o1", "c1"); err != nil { // fulfillment: OrderHandedOver
		t.Fatal(err)
	}
	done, err := f.svc.Deliver(f.ctx, "c1", a.ID)
	if err != nil || done.Status != domain.AssignmentDelivered {
		t.Fatalf("deliver: %v %v", done, err)
	}

	if c := f.courier("c1"); !c.IsFree() || c.AssignmentID != "" {
		t.Fatalf("courier after delivery: %v %q", c.Status, c.AssignmentID)
	}
	if !f.positions.IsFree("c1") {
		t.Fatal("the courier must be back in the free set")
	}
	want := []string{app.EventCourierAssigned, app.EventCourierArrived, app.EventDeliveryCompleted}
	if fmt.Sprint(f.eventTypes()) != fmt.Sprint(want) {
		t.Fatalf("events = %v, want %v", f.eventTypes(), want)
	}
	if _, err := f.svc.CurrentAssignment(f.ctx, "c1"); !errors.Is(err, domain.ErrNotFound) {
		t.Fatalf("current assignment after delivery: err = %v", err)
	}
}

func TestAFreedCourierTakesTheNextWaitingOrder(t *testing.T) {
	f := newFixture(t)
	f.online("c1", near(0, 0.009))
	first := f.dispatch("o1")
	f.dispatch("o2") // waits

	_, _ = f.svc.PickedUp(f.ctx, "o1", "c1")
	_, _ = f.svc.Deliver(f.ctx, "c1", first.ID)
	_, _ = f.svc.RetryWaiting(f.ctx, 10)

	cur, err := f.svc.CurrentAssignment(f.ctx, "c1")
	if err != nil || cur.OrderID != "o2" {
		t.Fatalf("current = %v, %v; want o2", cur, err)
	}
}

func TestAnotherCourierCannotFinishMyDelivery(t *testing.T) {
	f := newFixture(t)
	f.online("c1", near(0, 0.009))
	f.online("c2", near(0.01, 0))
	a := f.dispatch("o1")

	if _, err := f.svc.Arrive(f.ctx, "c2", a.ID); !errors.Is(err, domain.ErrNotYourAssignment) {
		t.Fatalf("arrive by c2: err = %v", err)
	}
	if _, err := f.svc.PickedUp(f.ctx, "o1", "c2"); !errors.Is(err, domain.ErrNotYourAssignment) {
		t.Fatalf("hand-over to c2: err = %v", err)
	}
}

func TestCancelReleasesTheCourier(t *testing.T) {
	f := newFixture(t)
	f.online("c1", near(0, 0.009))
	f.dispatch("o1")

	a, err := f.svc.CancelOrder(f.ctx, "o1", "customer cancelled")
	if err != nil || a.Status != domain.AssignmentCancelled {
		t.Fatalf("cancel: %v %v", a, err)
	}
	if !f.courier("c1").IsFree() || !f.positions.IsFree("c1") {
		t.Fatal("the courier must be free again")
	}
	// the same OrderCancelled again: no second event
	if _, err := f.svc.CancelOrder(f.ctx, "o1", "customer cancelled"); err != nil {
		t.Fatal(err)
	}
	want := []string{app.EventCourierAssigned, app.EventDispatchCancelled}
	if fmt.Sprint(f.eventTypes()) != fmt.Sprint(want) {
		t.Fatalf("events = %v, want %v", f.eventTypes(), want)
	}
}

func TestCancelBeforeDispatchIsANoOp(t *testing.T) {
	f := newFixture(t)
	a, err := f.svc.CancelOrder(f.ctx, "never-packed", "customer")
	if err != nil || a != nil {
		t.Fatalf("got %v, %v; want nothing", a, err)
	}
}

func TestCancelAfterPickupIsRefused(t *testing.T) {
	f := newFixture(t)
	f.online("c1", near(0, 0.009))
	f.dispatch("o1")
	_, _ = f.svc.PickedUp(f.ctx, "o1", "c1")

	if _, err := f.svc.CancelOrder(f.ctx, "o1", "too late"); !errors.Is(err, domain.ErrAlreadyPickedUp) {
		t.Fatalf("err = %v, want ErrAlreadyPickedUp", err)
	}
	if f.courier("c1").IsFree() {
		t.Fatal("the courier still has the bag")
	}
}

// ------------------------------------------------------------------ shifts

func TestShiftRules(t *testing.T) {
	f := newFixture(t)
	if err := f.svc.UpdateLocation(f.ctx, "nobody", near(0, 0)); !errors.Is(err, domain.ErrNotFound) {
		t.Fatalf("location for unknown courier: err = %v", err)
	}

	f.online("c1", near(0, 0.009))
	if _, err := f.svc.GoOffline(f.ctx, "c1"); err != nil {
		t.Fatal(err)
	}
	if err := f.svc.UpdateLocation(f.ctx, "c1", near(0, 0)); !errors.Is(err, domain.ErrCourierOffline) {
		t.Fatalf("location while offline: err = %v", err)
	}
	if f.positions.IsFree("c1") {
		t.Fatal("an offline courier must leave the free set")
	}

	f.online("c1", near(0, 0.009))
	f.dispatch("o1")
	if _, err := f.svc.GoOffline(f.ctx, "c1"); !errors.Is(err, domain.ErrActiveDelivery) {
		t.Fatalf("offline during delivery: err = %v", err)
	}
	// a busy courier's position is still tracked, but they stay out of the free set
	if err := f.svc.UpdateLocation(f.ctx, "c1", near(0, 0.005)); err != nil || f.positions.IsFree("c1") {
		t.Fatalf("location while busy: %v, free=%v", err, f.positions.IsFree("c1"))
	}
}

func TestGoOnlineRegistersOnceAndKeepsTheVehicle(t *testing.T) {
	f := newFixture(t)
	c, err := f.svc.GoOnline(f.ctx, "c1", "Aino", domain.VehicleScooter)
	if err != nil || c.Version != 1 || c.Vehicle != domain.VehicleScooter {
		t.Fatalf("first online: %+v %v", c, err)
	}
	_, _ = f.svc.GoOffline(f.ctx, "c1")
	c, err = f.svc.GoOnline(f.ctx, "c1", "Aino", domain.VehicleCar)
	if err != nil || c.Vehicle != domain.VehicleCar || !c.IsFree() {
		t.Fatalf("second online: %+v %v", c, err)
	}
}

func TestMapShowsFreeAndBusyCouriersNearestFirst(t *testing.T) {
	f := newFixture(t)
	f.online("far", near(0.02, 0))    // ~2.2 km
	f.online("busy", near(0, 0.009))  // ~500 m, will take the order
	f.online("near", near(0, 0.0045)) // ~250 m
	f.online("gone", near(0.001, 0))  // goes offline: not on the map
	if _, err := f.svc.GoOffline(f.ctx, "gone"); err != nil {
		t.Fatal(err)
	}
	f.dispatch("order-1") // the nearest free courier ("near") gets it

	got, err := f.svc.Map(f.ctx, vantaa1.Point, 3000)
	if err != nil {
		t.Fatal(err)
	}
	var ids []string
	status := map[string]domain.CourierStatus{}
	for _, m := range got {
		ids = append(ids, m.Courier.ID)
		status[m.Courier.ID] = m.Courier.Status
	}
	if len(ids) != 3 || ids[0] != "near" || ids[1] != "busy" || ids[2] != "far" {
		t.Fatalf("map = %v, want near, busy, far (nearest first, offline left out)", ids)
	}
	if status["near"] != domain.CourierBusy || status["busy"] != domain.CourierAvailable {
		t.Fatalf("status = %v; the map must show who is on a delivery", status)
	}

	if got, _ := f.svc.Map(f.ctx, vantaa1.Point, 1000); len(got) != 2 {
		t.Fatalf("1 km radius: %d couriers, want 2", len(got))
	}
}
