package simulator_test

import (
	"context"
	"io"
	"log/slog"
	"math"
	"testing"
	"time"

	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/adapters/in/simulator"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/adapters/out/memory"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/app"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/domain"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/ids"
)

var home = domain.Point{Lat: 60.2925, Lng: 25.0440}

func TestMoveToward(t *testing.T) {
	to := domain.Point{Lat: 60.3025, Lng: 25.0440} // ~1112 m north
	half := simulator.MoveToward(home, to, 556)
	if d := home.DistanceMeters(half); math.Abs(d-556) > 1 {
		t.Fatalf("moved %.1f m, want 556", d)
	}
	if got := simulator.MoveToward(half, to, 10_000); got != to {
		t.Fatalf("a long step must stop at the target, got %v", got)
	}
}

func TestBotIDsAreValidUUIDs(t *testing.T) {
	if id := simulator.BotID(7); !ids.Valid(id) || id != "c0ffee00-0000-4000-8000-000000000007" {
		t.Fatalf("BotID(7) = %s", id)
	}
}

// One simulated courier does a whole delivery through the real use cases.
func TestABotDeliversAnOrder(t *testing.T) {
	ctx := context.Background()
	log := slog.New(slog.NewTextHandler(io.Discard, nil))
	now := time.Date(2026, 12, 7, 10, 0, 0, 0, time.UTC)
	clock := func() time.Time { return now }
	store := memory.NewStore(domain.Pickup{ID: "11111111-1111-1111-1111-111111111111", Name: "Vantaa-1", Point: home})
	svc := app.NewService(store, memory.NewPositions(), app.NoLocationStream{}, app.NoObserver{},
		app.DefaultConfig(), clock, ids.New, log)
	sim := simulator.New(svc, simulator.Config{Couriers: 1, Homes: []domain.Point{home}, Speedup: 1, Seed: 42, AcceptRate: 1}, log)
	if err := sim.Start(ctx); err != nil {
		t.Fatal(err)
	}
	bot := simulator.BotID(1)

	order := ids.New()
	a, err := svc.Dispatch(ctx, app.DispatchRequest{OrderID: order, OrderType: domain.OrderGrocery, PickupID: "11111111-1111-1111-1111-111111111111"})
	if err != nil || a.Status != domain.AssignmentOffered || a.Offer.CourierID != bot {
		t.Fatalf("dispatch: %+v, %v", a, err)
	}

	status := func() domain.AssignmentStatus {
		got, _ := store.AssignmentForOrder(ctx, order)
		return got.Status
	}
	sim.Step(ctx, time.Second) // the bot looks at the offer...
	if status() != domain.AssignmentOffered {
		t.Fatalf("a bot thinks for a moment before answering: %v", status())
	}
	sim.Step(ctx, time.Second) // ...and accepts
	if status() != domain.AssignmentAssigned {
		t.Fatalf("after the second look: %v, want ASSIGNED", status())
	}
	steps := 0
	for status() == domain.AssignmentAssigned && steps < 200 { // 10 s of riding per step
		sim.Step(ctx, 10*time.Second)
		steps++
	}
	if status() != domain.AssignmentAtPickup {
		t.Fatalf("after %d steps: %v, want AT_PICKUP", steps, status())
	}

	sim.Step(ctx, 10*time.Second) // waiting at the door: nothing happens without the bag
	if status() != domain.AssignmentAtPickup {
		t.Fatalf("left the store without the bag: %v", status())
	}

	if _, err := svc.PickedUp(ctx, order, bot); err != nil { // fulfillment: OrderHandedOver
		t.Fatal(err)
	}
	for steps = 0; status() == domain.AssignmentPickedUp && steps < 200; steps++ {
		sim.Step(ctx, 10*time.Second)
	}
	if status() != domain.AssignmentDelivered {
		t.Fatalf("after %d steps: %v, want DELIVERED", steps, status())
	}
	if c, _ := store.Courier(ctx, bot); !c.IsFree() {
		t.Fatalf("bot must be free again, is %v", c.Status)
	}
}

// A bot that says no hands the order back, and is not asked again in the same round.
func TestABotCanDeclineAnOffer(t *testing.T) {
	ctx := context.Background()
	log := slog.New(slog.NewTextHandler(io.Discard, nil))
	store := memory.NewStore(domain.Pickup{ID: "11111111-1111-1111-1111-111111111111", Name: "Vantaa-1", Point: home})
	svc := app.NewService(store, memory.NewPositions(), app.NoLocationStream{}, app.NoObserver{},
		app.DefaultConfig(), time.Now, ids.New, log)
	sim := simulator.New(svc, simulator.Config{Couriers: 1, Homes: []domain.Point{home}, Speedup: 1, Seed: 1, AcceptRate: -1}, log)
	if err := sim.Start(ctx); err != nil {
		t.Fatal(err)
	}
	order := ids.New()
	if _, err := svc.Dispatch(ctx, app.DispatchRequest{OrderID: order, OrderType: domain.OrderGrocery, PickupID: "11111111-1111-1111-1111-111111111111"}); err != nil {
		t.Fatal(err)
	}
	sim.Step(ctx, time.Second)
	sim.Step(ctx, time.Second)
	got, _ := store.AssignmentForOrder(ctx, order)
	if got.Status != domain.AssignmentWaiting || !got.HasDeclined(simulator.BotID(1)) {
		t.Fatalf("after declining: %+v", got)
	}
}

// With three areas, the couriers are shared out round robin and each one starts in its own area,
// so every dark store (and the restaurants near it) has couriers close by.
func TestCouriersAreSpreadOverTheAreas(t *testing.T) {
	ctx := context.Background()
	log := slog.New(slog.NewTextHandler(io.Discard, nil))
	kallio := domain.Point{Lat: 60.1841, Lng: 24.9510}
	tapiola := domain.Point{Lat: 60.1757, Lng: 24.8054}
	positions := memory.NewPositions()
	svc := app.NewService(memory.NewStore(), positions, app.NoLocationStream{}, app.NoObserver{},
		app.DefaultConfig(), time.Now, ids.New, log)
	sim := simulator.New(svc, simulator.Config{Couriers: 7, Homes: []domain.Point{home, kallio, tapiola}, Speedup: 1, Seed: 1}, log)
	if err := sim.Start(ctx); err != nil {
		t.Fatal(err)
	}
	for _, c := range []struct {
		name string
		at   domain.Point
		want int
	}{{"Tikkurila", home, 3}, {"Kallio", kallio, 2}, {"Tapiola", tapiola, 2}} {
		near, err := positions.NearbyFree(ctx, c.at, 3000, 50)
		if err != nil || len(near) != c.want {
			t.Errorf("%s: %d couriers within 3 km, want %d (%v)", c.name, len(near), c.want, err)
		}
	}
}

func TestNoAreaNoCouriers(t *testing.T) {
	log := slog.New(slog.NewTextHandler(io.Discard, nil))
	svc := app.NewService(memory.NewStore(), memory.NewPositions(), app.NoLocationStream{}, app.NoObserver{},
		app.DefaultConfig(), time.Now, ids.New, log)
	sim := simulator.New(svc, simulator.Config{Couriers: 3, Speedup: 1}, log)
	if err := sim.Run(context.Background()); err != nil { // returns at once: nothing to run
		t.Fatal(err)
	}
}
