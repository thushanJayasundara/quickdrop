package domain_test

import (
	"errors"
	"testing"
	"time"

	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/domain"
)

var t0 = time.Date(2026, 12, 7, 10, 0, 0, 0, time.UTC)

func TestParseVehicle(t *testing.T) {
	for in, want := range map[string]domain.Vehicle{"": domain.VehicleBike, "bike": domain.VehicleBike, " Car ": domain.VehicleCar, "SCOOTER": domain.VehicleScooter} {
		if got, err := domain.ParseVehicle(in); err != nil || got != want {
			t.Errorf("ParseVehicle(%q) = %v, %v; want %v", in, got, err, want)
		}
	}
	if _, err := domain.ParseVehicle("rocket"); !errors.Is(err, domain.ErrInvalidVehicle) {
		t.Fatalf("err = %v, want ErrInvalidVehicle", err)
	}
}

func TestCourierShift(t *testing.T) {
	c := domain.NewCourier("c1", "Aino", domain.VehicleBike, t0)
	if c.Status != domain.CourierOffline || c.IsFree() {
		t.Fatal("a new courier starts offline")
	}
	if err := c.Claim("a1", t0); !errors.Is(err, domain.ErrCourierOffline) {
		t.Fatalf("claim offline: err = %v", err)
	}

	c.GoOnline(t0)
	if !c.IsFree() {
		t.Fatal("online courier must be free")
	}
	if err := c.GoOffline(t0); err != nil || c.Status != domain.CourierOffline {
		t.Fatalf("go offline: %v, %v", err, c.Status)
	}
}

func TestOneDeliveryAtATime(t *testing.T) {
	c := domain.NewCourier("c1", "Aino", domain.VehicleBike, t0)
	c.GoOnline(t0)

	if err := c.Claim("a1", t0); err != nil {
		t.Fatal(err)
	}
	if c.Status != domain.CourierBusy || c.AssignmentID != "a1" {
		t.Fatalf("after claim: %v %q", c.Status, c.AssignmentID)
	}
	if err := c.Claim("a2", t0); !errors.Is(err, domain.ErrCourierNotAvailable) {
		t.Fatalf("second claim: err = %v, want ErrCourierNotAvailable", err)
	}
	if err := c.GoOffline(t0); !errors.Is(err, domain.ErrActiveDelivery) {
		t.Fatalf("offline while busy: err = %v, want ErrActiveDelivery", err)
	}
	if err := c.ChangeVehicle(domain.VehicleCar, t0); !errors.Is(err, domain.ErrActiveDelivery) {
		t.Fatalf("change vehicle while busy: err = %v", err)
	}

	c.GoOnline(t0) // the app reconnects mid-delivery: still busy
	if c.Status != domain.CourierBusy {
		t.Fatal("going online again must not drop the delivery")
	}

	if err := c.Release("a2", t0); !errors.Is(err, domain.ErrNotYourAssignment) {
		t.Fatalf("release other assignment: err = %v", err)
	}
	if err := c.Release("a1", t0); err != nil || !c.IsFree() || c.AssignmentID != "" {
		t.Fatalf("release: %v, %v %q", err, c.Status, c.AssignmentID)
	}
}
