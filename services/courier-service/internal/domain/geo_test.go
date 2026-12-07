package domain_test

import (
	"errors"
	"math"
	"testing"
	"time"

	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/domain"
)

func TestDistanceHelsinkiCentralToTikkurila(t *testing.T) {
	central := domain.Point{Lat: 60.1719, Lng: 24.9414}
	tikkurila := domain.Point{Lat: 60.2925, Lng: 25.0440}

	got := central.DistanceMeters(tikkurila)

	if math.Abs(got-14557) > 5 { // about 14.6 km in a straight line
		t.Fatalf("distance = %.0f m, want about 14557 m", got)
	}
	if back := tikkurila.DistanceMeters(central); math.Abs(back-got) > 0.001 {
		t.Fatalf("distance is not symmetric: %.3f vs %.3f", got, back)
	}
	if central.DistanceMeters(central) != 0 {
		t.Fatal("distance to itself must be 0")
	}
}

func TestNewPointRejectsBadCoordinates(t *testing.T) {
	bad := []struct {
		name     string
		lat, lng float64
	}{
		{"lat too big", 91, 25}, {"lat too small", -91, 25},
		{"lng too big", 60, 181}, {"lng too small", 60, -181},
		{"null island (no GPS fix)", 0, 0}, {"NaN", math.NaN(), 25},
	}
	for _, tc := range bad {
		t.Run(tc.name, func(t *testing.T) {
			if _, err := domain.NewPoint(tc.lat, tc.lng); !errors.Is(err, domain.ErrInvalidLocation) {
				t.Fatalf("err = %v, want ErrInvalidLocation", err)
			}
		})
	}
	if p, err := domain.NewPoint(60.2925, 25.0440); err != nil || p.Lat != 60.2925 {
		t.Fatalf("valid point refused: %v", err)
	}
}

func TestTravelTimeDependsOnVehicle(t *testing.T) {
	// 1 km straight line = 1.3 km of streets.
	bike := domain.TravelTime(1000, domain.VehicleBike)       // 1300 m at 15 km/h
	scooter := domain.TravelTime(1000, domain.VehicleScooter) // at 20 km/h
	car := domain.TravelTime(1000, domain.VehicleCar)         // at 25 km/h

	if bike != 312*time.Second {
		t.Fatalf("bike = %v, want 5m12s", bike)
	}
	if !(car < scooter && scooter < bike) {
		t.Fatalf("want car < scooter < bike, got %v %v %v", car, scooter, bike)
	}
}
