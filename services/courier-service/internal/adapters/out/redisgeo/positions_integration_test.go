//go:build integration

// Integration tests against a real Redis in Docker (Testcontainers).
package redisgeo_test

import (
	"context"
	"errors"
	"fmt"
	"math"
	"os"
	"testing"
	"time"

	"github.com/redis/go-redis/v9"
	tcredis "github.com/testcontainers/testcontainers-go/modules/redis"

	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/adapters/out/redisgeo"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/domain"
)

var rdb *redis.Client

func TestMain(m *testing.M) {
	ctx := context.Background()
	ctr, err := tcredis.Run(ctx, "redis:7-alpine")
	if err != nil {
		fmt.Println("start redis:", err)
		os.Exit(1)
	}
	url, err := ctr.ConnectionString(ctx)
	if err == nil {
		var opts *redis.Options
		if opts, err = redis.ParseURL(url); err == nil {
			rdb = redis.NewClient(opts)
		}
	}
	if err != nil {
		fmt.Println("setup:", err)
		os.Exit(1)
	}
	code := m.Run()
	_ = rdb.Close()
	_ = ctr.Terminate(ctx)
	os.Exit(code)
}

// Each test gets its own key prefix, so tests never see each other's couriers.
func newPositions(t *testing.T) *redisgeo.Positions {
	return redisgeo.New(rdb, t.Name()+":")
}

var (
	store = domain.Point{Lat: 60.2925, Lng: 25.0440} // Vantaa-1
	now   = time.Date(2026, 12, 7, 10, 0, 0, 0, time.UTC)
)

func at(dLat, dLng float64) domain.Point {
	return domain.Point{Lat: store.Lat + dLat, Lng: store.Lng + dLng}
}

func TestNearbyFreeIsSortedAndLimitedToTheRadius(t *testing.T) {
	ctx := context.Background()
	p := newPositions(t)
	_ = p.Update(ctx, "far", at(0.02, 0), true, now)     // ~2.2 km
	_ = p.Update(ctx, "close", at(0, 0.009), true, now)  // ~500 m
	_ = p.Update(ctx, "middle", at(0.01, 0), true, now)  // ~1.1 km
	_ = p.Update(ctx, "outside", at(0.06, 0), true, now) // ~6.7 km

	got, err := p.NearbyFree(ctx, store, 5000, 10)
	if err != nil {
		t.Fatal(err)
	}
	var names []string
	for _, c := range got {
		names = append(names, c.CourierID)
	}
	if fmt.Sprint(names) != "[close middle far]" {
		t.Fatalf("order = %v, want [close middle far]", names)
	}
	// Redis computes the same distance as our domain (within a metre).
	if want := store.DistanceMeters(at(0, 0.009)); math.Abs(got[0].DistanceMeters-want) > 1 {
		t.Fatalf("distance = %.1f, want %.1f", got[0].DistanceMeters, want)
	}
	if !got[0].SeenAt.Equal(now) {
		t.Fatalf("seen = %v, want %v", got[0].SeenAt, now)
	}

	two, _ := p.NearbyFree(ctx, store, 5000, 2)
	if len(two) != 2 {
		t.Fatalf("limit 2 returned %d", len(two))
	}
}

func TestBusyCouriersAreNotFoundUntilFreeAgain(t *testing.T) {
	ctx := context.Background()
	p := newPositions(t)
	_ = p.Update(ctx, "c1", at(0, 0.001), true, now)

	if err := p.SetFree(ctx, "c1", false); err != nil {
		t.Fatal(err)
	}
	if got, _ := p.NearbyFree(ctx, store, 5000, 10); len(got) != 0 {
		t.Fatalf("busy courier found: %v", got)
	}
	// a busy courier keeps moving: tracked, still not offered
	_ = p.Update(ctx, "c1", at(0, 0.002), false, now.Add(time.Second))
	if got, _ := p.NearbyFree(ctx, store, 5000, 10); len(got) != 0 {
		t.Fatalf("busy courier found after moving: %v", got)
	}

	// free again: back on the map at the LAST position
	if err := p.SetFree(ctx, "c1", true); err != nil {
		t.Fatal(err)
	}
	got, _ := p.NearbyFree(ctx, store, 5000, 10)
	if len(got) != 1 || math.Abs(got[0].Point.Lng-at(0, 0.002).Lng) > 0.00001 {
		t.Fatalf("free again: %+v", got)
	}
}

func TestSetFreeWithoutAPositionDoesNothing(t *testing.T) {
	ctx := context.Background()
	p := newPositions(t)
	if err := p.SetFree(ctx, "never-seen", true); err != nil {
		t.Fatal(err)
	}
	if got, _ := p.NearbyFree(ctx, store, 5000, 10); len(got) != 0 {
		t.Fatalf("found %v", got)
	}
}

func TestPosition(t *testing.T) {
	ctx := context.Background()
	p := newPositions(t)
	if _, err := p.Position(ctx, "nobody"); !errors.Is(err, domain.ErrNotFound) {
		t.Fatalf("err = %v, want ErrNotFound", err)
	}
	_ = p.Update(ctx, "c1", at(0.001, 0.001), false, now)
	got, err := p.Position(ctx, "c1")
	if err != nil || math.Abs(got.Point.Lat-at(0.001, 0).Lat) > 0.00001 || !got.SeenAt.Equal(now) {
		t.Fatalf("position = %+v, %v", got, err)
	}
}
