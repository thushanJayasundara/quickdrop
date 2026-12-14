package domain_test

import (
	"errors"
	"testing"
	"time"

	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/domain"
)

const ttl = 30 * time.Second

func newOffered(t *testing.T, courierID string) *domain.Assignment {
	t.Helper()
	a := domain.NewAssignment("a1", "o1", domain.OrderRestaurant, store, nil, t0)
	trip := domain.Trip{ToPickupMeters: 1300, ToDropoffMeters: 2600}
	if err := a.OfferTo(courierID, 1000, trip, 612, ttl, t0); err != nil {
		t.Fatal(err)
	}
	return a
}

func TestPayIsBasePlusPerKmInCents(t *testing.T) {
	rules := domain.PayRules{BaseCents: 300, PerKmCents: 80}
	cases := []struct {
		name string
		trip domain.Trip
		want int64
	}{
		{"courier already at the store, no address", domain.Trip{}, 300},
		{"3.9 km in total", domain.Trip{ToPickupMeters: 1300, ToDropoffMeters: 2600}, 300 + 312},
		{"rounds to the nearest cent", domain.Trip{ToPickupMeters: 1006}, 300 + 80}, // 80.48 → 80
		{"half a cent rounds up", domain.Trip{ToPickupMeters: 1_006, ToDropoffMeters: 1}, 300 + 81},
	}
	for _, c := range cases {
		if got := rules.Pay(c.trip); got != c.want {
			t.Errorf("%s: pay = %d cents, want %d", c.name, got, c.want)
		}
	}
}

func TestTripUsesRoadDistanceAndSkipsAnUnknownDropoff(t *testing.T) {
	pickup := store.Point
	courier := domain.Point{Lat: pickup.Lat, Lng: pickup.Lng + 0.009}  // ≈ 497 m east
	customer := domain.Point{Lat: pickup.Lat + 0.018, Lng: pickup.Lng} // ≈ 2 km north

	noAddress := domain.NewTrip(courier, pickup, nil)
	if noAddress.ToDropoffMeters != 0 || noAddress.ToPickupMeters < 640 || noAddress.ToPickupMeters > 650 {
		t.Fatalf("trip without address = %+v, want ≈ 646 m to the pickup only (497 m × 1.3)", noAddress)
	}
	full := domain.NewTrip(courier, pickup, &customer)
	if full.ToDropoffMeters < 2590 || full.ToDropoffMeters > 2610 || full.TotalMeters() != full.ToPickupMeters+full.ToDropoffMeters {
		t.Fatalf("trip with address = %+v, want ≈ 2600 m to the customer", full)
	}
}

func TestOfferAcceptedInTime(t *testing.T) {
	a := newOffered(t, "c1")
	if a.Status != domain.AssignmentOffered || a.Offer.CourierID != "c1" || a.PayCents != 612 || a.Offers != 1 {
		t.Fatalf("offered: %+v", a)
	}
	if got := a.Offer.SecondsLeft(t0.Add(10 * time.Second)); got != 20 {
		t.Fatalf("seconds left = %d, want 20", got)
	}
	if err := a.AcceptOffer("c1", 2*time.Minute, t0.Add(29*time.Second)); err != nil {
		t.Fatal(err)
	}
	if a.Status != domain.AssignmentAssigned || a.CourierID != "c1" || a.ETASeconds != 120 || a.Offer.Open() {
		t.Fatalf("accepted: %+v", a)
	}
	if a.PayCents != 612 || a.Trip.TotalMeters() != 3900 || a.DistanceMeters != 1000 {
		t.Fatalf("the pay and trip the courier saw must stay: %+v", a)
	}
}

func TestOnlyTheOfferedCourierCanAnswer(t *testing.T) {
	a := newOffered(t, "c1")
	if err := a.AcceptOffer("c2", time.Minute, t0); !errors.Is(err, domain.ErrNotYourOffer) {
		t.Fatalf("accept by c2: %v", err)
	}
	if err := a.DeclineOffer("c2", t0); !errors.Is(err, domain.ErrNotYourOffer) {
		t.Fatalf("decline by c2: %v", err)
	}
}

func TestAcceptAfterTheDeadlineIsRefused(t *testing.T) {
	a := newOffered(t, "c1")
	if err := a.AcceptOffer("c1", time.Minute, t0.Add(ttl)); !errors.Is(err, domain.ErrOfferExpired) {
		t.Fatalf("late accept: %v", err)
	}
	if a.Status != domain.AssignmentOffered {
		t.Fatalf("a refused accept must change nothing: %v", a.Status)
	}
}

func TestDeclineGoesBackToWaitingAndRemembersWhoSaidNo(t *testing.T) {
	a := newOffered(t, "c1")
	if err := a.DeclineOffer("c1", t0.Add(5*time.Second)); err != nil {
		t.Fatal(err)
	}
	if a.Status != domain.AssignmentWaiting || a.Offer.Open() || a.PayCents != 0 || a.Trip.TotalMeters() != 0 {
		t.Fatalf("declined: %+v", a)
	}
	if !a.HasDeclined("c1") {
		t.Fatal("c1 said no")
	}
	if err := a.OfferTo("c1", 1000, domain.Trip{}, 300, ttl, t0.Add(6*time.Second)); !errors.Is(err, domain.ErrAlreadyDeclined) {
		t.Fatalf("asking c1 again in the same round: %v", err)
	}
	if err := a.OfferTo("c2", 900, domain.Trip{ToPickupMeters: 1170}, 394, ttl, t0.Add(6*time.Second)); err != nil {
		t.Fatalf("the next courier: %v", err)
	}
	if a.Offers != 2 {
		t.Fatalf("offers = %d, want 2", a.Offers)
	}
}

func TestExpiredOfferCountsAsNo(t *testing.T) {
	a := newOffered(t, "c1")
	if _, err := a.ExpireOffer(t0.Add(ttl - time.Second)); !errors.Is(err, domain.ErrOfferStillOpen) {
		t.Fatalf("expire too early: %v", err)
	}
	who, err := a.ExpireOffer(t0.Add(ttl))
	if err != nil || who != "c1" {
		t.Fatalf("expire: %q %v", who, err)
	}
	if a.Status != domain.AssignmentWaiting || !a.HasDeclined("c1") {
		t.Fatalf("expired: %+v", a)
	}
}

func TestNewRoundAsksEveryoneAgain(t *testing.T) {
	a := newOffered(t, "c1")
	_ = a.DeclineOffer("c1", t0)
	a.StartNewRound(t0.Add(time.Minute))
	if a.HasDeclined("c1") {
		t.Fatal("a new round forgets who said no")
	}
	if err := a.OfferTo("c1", 1000, domain.Trip{}, 300, ttl, t0.Add(time.Minute)); err != nil {
		t.Fatal(err)
	}
}

func TestOfferStepsInTheWrongStatus(t *testing.T) {
	a := newAssigned(t)
	if err := a.OfferTo("c2", 100, domain.Trip{}, 300, ttl, t0); !errors.Is(err, domain.ErrInvalidTransition) {
		t.Fatalf("offer an assigned order: %v", err)
	}
	if err := a.AcceptOffer("c1", time.Minute, t0); !errors.Is(err, domain.ErrNoOpenOffer) {
		t.Fatalf("accept without an offer: %v", err)
	}
	if _, err := a.ExpireOffer(t0.Add(time.Hour)); !errors.Is(err, domain.ErrInvalidTransition) {
		t.Fatalf("expire without an offer: %v", err)
	}
}

func TestCancelWhileOfferedKeepsWhoHeldIt(t *testing.T) {
	a := newOffered(t, "c1")
	if err := a.Cancel("customer changed their mind", t0); err != nil {
		t.Fatal(err)
	}
	if a.Status != domain.AssignmentCancelled || a.Offer.CourierID != "c1" {
		t.Fatalf("cancelled: %+v (the cancel event needs to tell c1's app)", a)
	}
}
