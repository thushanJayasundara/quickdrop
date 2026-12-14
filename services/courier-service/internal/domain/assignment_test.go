package domain_test

import (
	"errors"
	"testing"
	"time"

	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/domain"
)

var store = domain.Pickup{ID: "s1", Name: "Vantaa-1", Point: domain.Point{Lat: 60.2925, Lng: 25.0440}}

func newAssigned(t *testing.T) *domain.Assignment {
	t.Helper()
	a := domain.NewAssignment("a1", "o1", domain.OrderGrocery, store, nil, t0)
	if err := a.AssignTo("c1", 496.4, 155*time.Second, t0.Add(time.Second)); err != nil {
		t.Fatal(err)
	}
	return a
}

func TestAssignmentHappyPath(t *testing.T) {
	a := domain.NewAssignment("a1", "o1", domain.OrderGrocery, store, nil, t0)
	if a.Status != domain.AssignmentWaiting || !a.Active() {
		t.Fatalf("new assignment: %v", a.Status)
	}

	if err := a.AssignTo("c1", 496.4, 155*time.Second, t0); err != nil {
		t.Fatal(err)
	}
	if a.CourierID != "c1" || a.DistanceMeters != 496 || a.ETASeconds != 155 {
		t.Fatalf("assigned: %+v", a)
	}
	steps := []struct {
		name string
		do   func() error
		want domain.AssignmentStatus
	}{
		{"arrive", func() error { return a.Arrive("c1", t0) }, domain.AssignmentAtPickup},
		{"pick up", func() error { return a.PickUp("c1", t0) }, domain.AssignmentPickedUp},
		{"deliver", func() error { return a.Deliver("c1", t0) }, domain.AssignmentDelivered},
	}
	for _, s := range steps {
		if err := s.do(); err != nil || a.Status != s.want {
			t.Fatalf("%s: err=%v status=%v, want %v", s.name, err, a.Status, s.want)
		}
	}
	if a.Active() {
		t.Fatal("a delivered assignment is not active")
	}
}

func TestPickUpWithoutArrivedFirst(t *testing.T) {
	a := newAssigned(t)
	if err := a.PickUp("c1", t0); err != nil || a.Status != domain.AssignmentPickedUp {
		t.Fatalf("pick up from ASSIGNED: %v %v", err, a.Status)
	}
}

func TestOnlyTheAssignedCourierMovesTheDelivery(t *testing.T) {
	a := newAssigned(t)
	for name, do := range map[string]func() error{
		"arrive":  func() error { return a.Arrive("c2", t0) },
		"pick up": func() error { return a.PickUp("c2", t0) },
		"deliver": func() error { return a.Deliver("c2", t0) },
	} {
		if err := do(); !errors.Is(err, domain.ErrNotYourAssignment) {
			t.Errorf("%s by another courier: err = %v", name, err)
		}
	}
	waiting := domain.NewAssignment("a2", "o2", domain.OrderGrocery, store, nil, t0)
	if err := waiting.Arrive("", t0); !errors.Is(err, domain.ErrNotYourAssignment) {
		t.Fatalf("arrive on a waiting order: err = %v", err)
	}
}

func TestStepsInTheWrongOrder(t *testing.T) {
	a := newAssigned(t)
	if err := a.Deliver("c1", t0); !errors.Is(err, domain.ErrInvalidTransition) {
		t.Fatalf("deliver before pickup: err = %v", err)
	}
	if err := a.AssignTo("c2", 1, time.Second, t0); !errors.Is(err, domain.ErrInvalidTransition) {
		t.Fatalf("assign twice: err = %v", err)
	}
	_ = a.Arrive("c1", t0)
	if err := a.Arrive("c1", t0); !errors.Is(err, domain.ErrInvalidTransition) {
		t.Fatalf("arrive twice: err = %v", err)
	}
}

func TestCancel(t *testing.T) {
	waiting := domain.NewAssignment("a1", "o1", domain.OrderGrocery, store, nil, t0)
	if err := waiting.Cancel("customer", t0); err != nil || waiting.Status != domain.AssignmentCancelled {
		t.Fatalf("cancel waiting: %v", err)
	}
	if err := waiting.Cancel("again", t0); !errors.Is(err, domain.ErrInvalidTransition) {
		t.Fatalf("cancel twice: err = %v", err)
	}

	atStore := newAssigned(t)
	_ = atStore.Arrive("c1", t0)
	if err := atStore.Cancel("out of stock", t0); err != nil || atStore.CancelReason != "out of stock" {
		t.Fatalf("cancel at pickup: %v", err)
	}

	onTheWay := newAssigned(t)
	_ = onTheWay.PickUp("c1", t0)
	if err := onTheWay.Cancel("too late", t0); !errors.Is(err, domain.ErrAlreadyPickedUp) {
		t.Fatalf("cancel after pickup: err = %v", err)
	}
}

func TestParseOrderType(t *testing.T) {
	if got, err := domain.ParseOrderType("grocery"); err != nil || got != domain.OrderGrocery {
		t.Fatalf("got %v, %v", got, err)
	}
	if _, err := domain.ParseOrderType("pizza"); !errors.Is(err, domain.ErrInvalidOrderType) {
		t.Fatalf("err = %v", err)
	}
}
