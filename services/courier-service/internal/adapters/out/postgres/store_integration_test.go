//go:build integration

// Integration tests against a real Postgres in Docker (Testcontainers).
// Run with: go test -tags=integration ./...
package postgres_test

import (
	"context"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"os"
	"sync"
	"testing"
	"time"

	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/testcontainers/testcontainers-go"
	tcpostgres "github.com/testcontainers/testcontainers-go/modules/postgres"
	"github.com/testcontainers/testcontainers-go/wait"

	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/adapters/out/memory"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/adapters/out/postgres"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/app"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/domain"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/ids"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/outbox"
)

var (
	pool  *pgxpool.Pool
	store *postgres.Store
)

const vantaa1 = "11111111-1111-1111-1111-111111111111" // seeded by migration 00002

func TestMain(m *testing.M) {
	ctx := context.Background()
	ctr, err := tcpostgres.Run(ctx, "postgres:16-alpine",
		tcpostgres.WithDatabase("courier"),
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
	store = postgres.New(pool)

	code := m.Run()
	pool.Close()
	_ = ctr.Terminate(ctx)
	os.Exit(code)
}

// reset empties the tables so every test starts clean (the seeded pickup stays).
func reset(t *testing.T) {
	t.Helper()
	if _, err := pool.Exec(context.Background(),
		`TRUNCATE processed_events, outbox, assignments, couriers`); err != nil {
		t.Fatal(err)
	}
}

var t0 = time.Date(2026, 12, 7, 10, 0, 0, 0, time.UTC)

func insertCourier(t *testing.T, ctx context.Context, status domain.CourierStatus) *domain.Courier {
	t.Helper()
	c := domain.NewCourier(ids.New(), "Aino", domain.VehicleBike, t0)
	if status == domain.CourierAvailable {
		c.GoOnline(t0)
	}
	if err := store.Transact(ctx, func(ctx context.Context, tx app.Tx) error { return tx.InsertCourier(ctx, c) }); err != nil {
		t.Fatal(err)
	}
	return c
}

func insertWaiting(t *testing.T, ctx context.Context, created time.Time) *domain.Assignment {
	t.Helper()
	pickup, err := store.Pickup(ctx, vantaa1)
	if err != nil {
		t.Fatal(err)
	}
	a := domain.NewAssignment(ids.New(), ids.New(), domain.OrderGrocery, pickup, nil, created)
	if err := store.Transact(ctx, func(ctx context.Context, tx app.Tx) error { return tx.InsertAssignment(ctx, a) }); err != nil {
		t.Fatal(err)
	}
	return a
}

// ---------------------------------------------------------------------------- basics

func TestDemoPickupIsSeeded(t *testing.T) {
	p, err := store.Pickup(context.Background(), vantaa1)
	if err != nil || p.Point.Lat != 60.2925 || p.Point.Lng != 25.0440 {
		t.Fatalf("pickup = %+v, %v", p, err)
	}
	if _, err := store.Pickup(context.Background(), ids.New()); !errors.Is(err, domain.ErrNotFound) {
		t.Fatalf("unknown pickup: err = %v", err)
	}
	if _, err := store.Courier(context.Background(), "not-a-uuid"); !errors.Is(err, domain.ErrNotFound) {
		t.Fatalf("bad id: err = %v", err)
	}
}

func TestCourierRoundTripAndVersionCheck(t *testing.T) {
	reset(t)
	ctx := context.Background()
	c := insertCourier(t, ctx, domain.CourierAvailable)

	got, err := store.Courier(ctx, c.ID)
	if err != nil || got.Status != domain.CourierAvailable || got.Version != 1 || got.Vehicle != domain.VehicleBike {
		t.Fatalf("read back: %+v, %v", got, err)
	}

	// Two copies read at version 1. The first save wins, the second is told it is stale.
	first, _ := store.Courier(ctx, c.ID)
	second, _ := store.Courier(ctx, c.ID)
	save := func(c *domain.Courier) error {
		return store.Transact(ctx, func(ctx context.Context, tx app.Tx) error { return tx.UpdateCourier(ctx, c) })
	}
	_ = first.Claim(ids.New(), t0)
	if err := save(first); err != nil || first.Version != 2 {
		t.Fatalf("first save: %v (version %d)", err, first.Version)
	}
	_ = second.GoOffline(t0)
	if err := save(second); !errors.Is(err, domain.ErrConflict) {
		t.Fatalf("stale save: err = %v, want ErrConflict", err)
	}

	ghost := domain.NewCourier(ids.New(), "Ghost", domain.VehicleCar, t0)
	ghost.Version = 1
	if err := save(ghost); !errors.Is(err, domain.ErrNotFound) {
		t.Fatalf("update missing courier: err = %v, want ErrNotFound", err)
	}
}

func TestOneAssignmentPerOrder(t *testing.T) {
	reset(t)
	ctx := context.Background()
	a := insertWaiting(t, ctx, t0)

	dup := domain.NewAssignment(ids.New(), a.OrderID, domain.OrderGrocery, domain.Pickup{ID: vantaa1}, nil, t0)
	err := store.Transact(ctx, func(ctx context.Context, tx app.Tx) error { return tx.InsertAssignment(ctx, dup) })
	if !errors.Is(err, domain.ErrConflict) {
		t.Fatalf("second assignment for the same order: err = %v, want ErrConflict", err)
	}
	got, err := store.AssignmentForOrder(ctx, a.OrderID)
	if err != nil || got.ID != a.ID || got.Status != domain.AssignmentWaiting || got.Pickup.Lat != 60.2925 {
		t.Fatalf("by order: %+v, %v", got, err)
	}
}

func TestWaitingListIsOldestFirst(t *testing.T) {
	reset(t)
	ctx := context.Background()
	newer := insertWaiting(t, ctx, t0.Add(2*time.Minute))
	oldest := insertWaiting(t, ctx, t0)
	middle := insertWaiting(t, ctx, t0.Add(time.Minute))

	got, err := store.WaitingAssignments(ctx, 2)
	if err != nil || len(got) != 2 || got[0].ID != oldest.ID || got[1].ID != middle.ID {
		t.Fatalf("waiting = %v, %v", got, err)
	}
	_ = newer
}

func TestFailedTransactionSavesNothing(t *testing.T) {
	reset(t)
	ctx := context.Background()
	c := domain.NewCourier(ids.New(), "Aino", domain.VehicleBike, t0)
	boom := errors.New("boom")

	err := store.Transact(ctx, func(ctx context.Context, tx app.Tx) error {
		if err := tx.InsertCourier(ctx, c); err != nil {
			return err
		}
		if err := tx.AddEvents(ctx, outbox.Event{ID: ids.New(), AggregateType: "Dispatch", AggregateID: "o",
			EventType: "X", Payload: []byte(`{}`), CreatedAt: t0}); err != nil {
			return err
		}
		return boom
	})

	if !errors.Is(err, boom) {
		t.Fatalf("err = %v", err)
	}
	if _, err := store.Courier(ctx, c.ID); !errors.Is(err, domain.ErrNotFound) {
		t.Fatalf("courier must not exist: %v", err)
	}
	var n int
	_ = pool.QueryRow(ctx, `SELECT count(*) FROM outbox`).Scan(&n)
	if n != 0 {
		t.Fatalf("outbox has %d rows, want 0", n)
	}
}

// The database itself refuses a second active delivery for one courier, even if the code
// forgot the rule (unique partial index).
func TestDatabaseRefusesTwoActiveDeliveriesForOneCourier(t *testing.T) {
	reset(t)
	ctx := context.Background()
	c := insertCourier(t, ctx, domain.CourierAvailable)
	first := insertWaiting(t, ctx, t0)
	second := insertWaiting(t, ctx, t0)

	assign := func(a *domain.Assignment) error {
		return store.Transact(ctx, func(ctx context.Context, tx app.Tx) error {
			_ = a.AssignTo(c.ID, 100, time.Minute, t0)
			return tx.UpdateAssignment(ctx, a)
		})
	}
	if err := assign(first); err != nil {
		t.Fatal(err)
	}
	if err := assign(second); !errors.Is(err, domain.ErrConflict) {
		t.Fatalf("second active delivery: err = %v, want ErrConflict", err)
	}
}

func TestProcessedEventsRememberEachEventOnce(t *testing.T) {
	reset(t)
	ctx := context.Background()
	id := ids.New()
	if seen, err := store.EventProcessed(ctx, id); err != nil || seen {
		t.Fatalf("new event: seen=%v, %v", seen, err)
	}
	for range 2 { // marking twice is fine (a replay after a crash)
		if err := store.MarkEventProcessed(ctx, id); err != nil {
			t.Fatal(err)
		}
	}
	if seen, err := store.EventProcessed(ctx, id); err != nil || !seen {
		t.Fatalf("marked event: seen=%v, %v", seen, err)
	}
}

// ---------------------------------------------------------------------------- outbox

func TestOutboxPublishesInInsertOrderAndOnlyOnce(t *testing.T) {
	reset(t)
	ctx := context.Background()
	var want []string
	err := store.Transact(ctx, func(ctx context.Context, tx app.Tx) error {
		for i := range 5 {
			e := outbox.Event{ID: ids.New(), AggregateType: "Dispatch", AggregateID: "order-1",
				EventType: fmt.Sprintf("E%d", i), Payload: []byte(`{"n":1}`), CreatedAt: t0}
			want = append(want, e.EventType)
			if err := tx.AddEvents(ctx, e); err != nil {
				return err
			}
		}
		return nil
	})
	if err != nil {
		t.Fatal(err)
	}

	// A failing publish leaves everything unpublished.
	failed := errors.New("kafka down")
	if _, err := store.ProcessOutboxBatch(ctx, 10, func(context.Context, []outbox.Event) error { return failed }); !errors.Is(err, failed) {
		t.Fatalf("err = %v", err)
	}

	var got []string
	n, err := store.ProcessOutboxBatch(ctx, 10, func(_ context.Context, events []outbox.Event) error {
		for _, e := range events {
			got = append(got, e.EventType)
		}
		return nil
	})
	if err != nil || n != 5 || fmt.Sprint(got) != fmt.Sprint(want) {
		t.Fatalf("published %d %v, want %v (%v)", n, got, want, err)
	}
	n, err = store.ProcessOutboxBatch(ctx, 10, func(context.Context, []outbox.Event) error { return nil })
	if err != nil || n != 0 {
		t.Fatalf("second run published %d, want 0 (%v)", n, err)
	}
}

// ---------------------------------------------------------------------------- the use cases on Postgres

// newServiceWith runs in auto mode (assign at once); newOfferService in offer mode.
func newServiceWith(positions app.Positions) *app.Service {
	cfg := app.DefaultConfig()
	cfg.Mode = app.ModeAuto
	return app.NewService(store, positions, app.NoLocationStream{}, app.NoObserver{},
		cfg, time.Now, ids.New, slog.New(slog.NewTextHandler(io.Discard, nil)))
}

func newOfferService(positions app.Positions) *app.Service {
	return app.NewService(store, positions, app.NoLocationStream{}, app.NoObserver{},
		app.DefaultConfig(), time.Now, ids.New, slog.New(slog.NewTextHandler(io.Discard, nil)))
}

func TestFullDeliveryOnPostgres(t *testing.T) {
	reset(t)
	ctx := context.Background()
	positions := memory.NewPositions()
	svc := newServiceWith(positions)
	courier := ids.New()
	if _, err := svc.GoOnline(ctx, courier, "Aino", domain.VehicleBike); err != nil {
		t.Fatal(err)
	}
	if err := svc.UpdateLocation(ctx, courier, domain.Point{Lat: 60.2925, Lng: 25.0530}); err != nil {
		t.Fatal(err)
	}

	order := ids.New()
	a, err := svc.Dispatch(ctx, app.DispatchRequest{OrderID: order, OrderType: domain.OrderGrocery, PickupID: vantaa1})
	if err != nil || a.CourierID != courier || a.ETASeconds == 0 {
		t.Fatalf("dispatch: %+v, %v", a, err)
	}
	if _, err := svc.Arrive(ctx, courier, a.ID); err != nil {
		t.Fatal(err)
	}
	if _, err := svc.PickedUp(ctx, order, courier); err != nil {
		t.Fatal(err)
	}
	if _, err := svc.Deliver(ctx, courier, a.ID); err != nil {
		t.Fatal(err)
	}

	c, _ := store.Courier(ctx, courier)
	if !c.IsFree() || c.AssignmentID != "" {
		t.Fatalf("courier after delivery: %+v", c)
	}
	var types []string
	rows, _ := pool.Query(ctx, `SELECT event_type FROM outbox WHERE aggregate_id = $1 ORDER BY seq`, order)
	for rows.Next() {
		var s string
		_ = rows.Scan(&s)
		types = append(types, s)
	}
	rows.Close()
	want := []string{app.EventCourierAssigned, app.EventCourierArrived, app.EventDeliveryCompleted}
	if fmt.Sprint(types) != fmt.Sprint(want) {
		t.Fatalf("events = %v, want %v", types, want)
	}
}

// The key guarantee, proven against real Postgres row locks:
// 50 orders packed at the same moment, 10 free couriers. Exactly 10 orders get a courier,
// no courier gets two, and the other 40 wait for the retry job.
func TestParallelDispatchNeverGivesACourierTwoOrders(t *testing.T) {
	reset(t)
	ctx := context.Background()
	positions := memory.NewPositions()
	svc := newServiceWith(positions)

	const couriers, orders = 10, 50
	for i := range couriers {
		id := ids.New()
		if _, err := svc.GoOnline(ctx, id, fmt.Sprintf("Courier %d", i), domain.VehicleBike); err != nil {
			t.Fatal(err)
		}
		// all close together, so every order sees almost the same "nearest" couriers
		if err := svc.UpdateLocation(ctx, id, domain.Point{Lat: 60.2925 + float64(i)*0.0005, Lng: 25.0450}); err != nil {
			t.Fatal(err)
		}
	}

	var wg sync.WaitGroup
	errs := make(chan error, orders)
	start := make(chan struct{})
	for range orders {
		wg.Add(1)
		go func() {
			defer wg.Done()
			<-start // release all goroutines at once
			_, err := svc.Dispatch(ctx, app.DispatchRequest{OrderID: ids.New(), OrderType: domain.OrderGrocery, PickupID: vantaa1})
			errs <- err
		}()
	}
	close(start)
	wg.Wait()
	close(errs)
	for err := range errs {
		if err != nil {
			t.Fatalf("dispatch failed: %v", err)
		}
	}

	var assigned, waiting, distinctCouriers, busy, events int
	_ = pool.QueryRow(ctx, `SELECT count(*) FILTER (WHERE status = 'ASSIGNED'),
	                               count(*) FILTER (WHERE status = 'WAITING'),
	                               count(DISTINCT courier_id)
	                          FROM assignments`).Scan(&assigned, &waiting, &distinctCouriers)
	_ = pool.QueryRow(ctx, `SELECT count(*) FROM couriers WHERE status = 'BUSY'`).Scan(&busy)
	_ = pool.QueryRow(ctx, `SELECT count(*) FROM outbox WHERE event_type = 'CourierAssigned'`).Scan(&events)

	if assigned != couriers || waiting != orders-couriers {
		t.Fatalf("assigned %d / waiting %d, want %d / %d", assigned, waiting, couriers, orders-couriers)
	}
	if distinctCouriers != couriers || busy != couriers {
		t.Fatalf("%d distinct couriers, %d busy; want %d each (nobody twice)", distinctCouriers, busy, couriers)
	}
	if events != couriers {
		t.Fatalf("%d CourierAssigned events, want %d (one per real claim)", events, couriers)
	}
}

func TestOnlineCouriersLeavesOfflineOut(t *testing.T) {
	reset(t)
	ctx := context.Background()
	free := insertCourier(t, ctx, domain.CourierAvailable)
	off := insertCourier(t, ctx, domain.CourierOffline)

	got, err := store.OnlineCouriers(ctx, 50)
	if err != nil {
		t.Fatal(err)
	}
	ids := map[string]bool{}
	for _, c := range got {
		ids[c.ID] = true
	}
	if !ids[free.ID] || ids[off.ID] {
		t.Fatalf("online = %v; want the free courier and not the offline one", ids)
	}
}

// ---------------------------------------------------------------------------- offers

func offer(t *testing.T, ctx context.Context, a *domain.Assignment, courierID string, at time.Time) error {
	t.Helper()
	return store.Transact(ctx, func(ctx context.Context, tx app.Tx) error {
		if err := a.OfferTo(courierID, 500, domain.Trip{ToPickupMeters: 650, ToDropoffMeters: 2600}, 552, 30*time.Second, at); err != nil {
			return err
		}
		return tx.UpdateAssignment(ctx, a)
	})
}

func TestOfferFieldsRoundTrip(t *testing.T) {
	reset(t)
	ctx := context.Background()
	c := insertCourier(t, ctx, domain.CourierAvailable)
	pickup, _ := store.Pickup(ctx, vantaa1)
	door := domain.Point{Lat: 60.31, Lng: 25.04}
	a := domain.NewAssignment(ids.New(), ids.New(), domain.OrderRestaurant, pickup, &door, t0)
	if err := store.Transact(ctx, func(ctx context.Context, tx app.Tx) error { return tx.InsertAssignment(ctx, a) }); err != nil {
		t.Fatal(err)
	}
	if err := offer(t, ctx, a, c.ID, t0); err != nil {
		t.Fatal(err)
	}

	got, err := store.OfferForCourier(ctx, c.ID)
	if err != nil {
		t.Fatal(err)
	}
	if got.ID != a.ID || got.Status != domain.AssignmentOffered || got.Offer.CourierID != c.ID ||
		!got.Offer.ExpiresAt.Equal(t0.Add(30*time.Second)) || got.PayCents != 552 ||
		got.Trip != (domain.Trip{ToPickupMeters: 650, ToDropoffMeters: 2600}) || got.Offers != 1 ||
		got.Dropoff == nil || *got.Dropoff != door {
		t.Fatalf("read back: %+v", got)
	}

	// decline: back to waiting, the courier remembered, no open offer
	if err := store.Transact(ctx, func(ctx context.Context, tx app.Tx) error {
		if err := got.DeclineOffer(c.ID, t0.Add(time.Second)); err != nil {
			return err
		}
		return tx.UpdateAssignment(ctx, got)
	}); err != nil {
		t.Fatal(err)
	}
	if _, err := store.OfferForCourier(ctx, c.ID); !errors.Is(err, domain.ErrNotFound) {
		t.Fatalf("offer after decline: %v", err)
	}
	back, _ := store.Assignment(ctx, a.ID)
	if back.Status != domain.AssignmentWaiting || !back.HasDeclined(c.ID) || back.PayCents != 0 {
		t.Fatalf("after decline: %+v", back)
	}
}

// The database itself refuses a second open offer for one courier (unique partial index).
func TestDatabaseRefusesTwoOpenOffersForOneCourier(t *testing.T) {
	reset(t)
	ctx := context.Background()
	c := insertCourier(t, ctx, domain.CourierAvailable)
	if err := offer(t, ctx, insertWaiting(t, ctx, t0), c.ID, t0); err != nil {
		t.Fatal(err)
	}
	if err := offer(t, ctx, insertWaiting(t, ctx, t0), c.ID, t0); !errors.Is(err, domain.ErrConflict) {
		t.Fatalf("second open offer: err = %v, want ErrConflict", err)
	}
}

func TestExpiredOffersAreThoseAtOrPastTheDeadline(t *testing.T) {
	reset(t)
	ctx := context.Background()
	early, late := insertWaiting(t, ctx, t0), insertWaiting(t, ctx, t0)
	if err := offer(t, ctx, late, insertCourier(t, ctx, domain.CourierAvailable).ID, t0.Add(10*time.Second)); err != nil {
		t.Fatal(err)
	}
	if err := offer(t, ctx, early, insertCourier(t, ctx, domain.CourierAvailable).ID, t0); err != nil {
		t.Fatal(err)
	}
	got, err := store.ExpiredOffers(ctx, t0.Add(30*time.Second), 10)
	if err != nil || len(got) != 1 || got[0].ID != early.ID {
		t.Fatalf("expired at +30s: %v %v", got, err)
	}
	got, _ = store.ExpiredOffers(ctx, t0.Add(time.Minute), 10)
	if len(got) != 2 || got[0].ID != early.ID {
		t.Fatalf("expired at +60s, oldest deadline first: %v", got)
	}
}

// Offer mode under load: 50 orders at the same moment, 10 free couriers. Each courier gets
// exactly one offer, the other 40 orders wait; the accepts then never double-book anyone.
func TestParallelOffersNeverGiveACourierTwoOffers(t *testing.T) {
	reset(t)
	ctx := context.Background()
	positions := memory.NewPositions()
	svc := newOfferService(positions)

	const couriers, orders = 10, 50
	var courierIDs []string
	for i := range couriers {
		id := ids.New()
		courierIDs = append(courierIDs, id)
		if _, err := svc.GoOnline(ctx, id, fmt.Sprintf("Courier %d", i), domain.VehicleBike); err != nil {
			t.Fatal(err)
		}
		if err := svc.UpdateLocation(ctx, id, domain.Point{Lat: 60.2925 + float64(i)*0.0005, Lng: 25.0450}); err != nil {
			t.Fatal(err)
		}
	}
	var wg sync.WaitGroup
	start := make(chan struct{})
	errs := make(chan error, orders)
	for range orders {
		wg.Add(1)
		go func() {
			defer wg.Done()
			<-start
			_, err := svc.Dispatch(ctx, app.DispatchRequest{OrderID: ids.New(), OrderType: domain.OrderGrocery, PickupID: vantaa1})
			errs <- err
		}()
	}
	close(start)
	wg.Wait()
	close(errs)
	for err := range errs {
		if err != nil {
			t.Fatalf("dispatch failed: %v", err)
		}
	}
	var offered, waiting, distinct int
	_ = pool.QueryRow(ctx, `SELECT count(*) FILTER (WHERE status = 'OFFERED'),
	                               count(*) FILTER (WHERE status = 'WAITING'),
	                               count(DISTINCT offered_to) FILTER (WHERE status = 'OFFERED')
	                          FROM assignments`).Scan(&offered, &waiting, &distinct)
	if offered != couriers || distinct != couriers || waiting != orders-couriers {
		t.Fatalf("offered=%d distinct=%d waiting=%d, want %d %d %d", offered, distinct, waiting, couriers, couriers, orders-couriers)
	}
	for _, c := range courierIDs {
		v, err := svc.CurrentOffer(ctx, c)
		if err != nil {
			t.Fatal(err)
		}
		if _, err := svc.AcceptOffer(ctx, c, v.Assignment.ID); err != nil {
			t.Fatalf("accept: %v", err)
		}
	}
	var busy int
	_ = pool.QueryRow(ctx, `SELECT count(*) FROM couriers WHERE status = 'BUSY'`).Scan(&busy)
	if busy != couriers {
		t.Fatalf("busy = %d, want %d", busy, couriers)
	}
}
