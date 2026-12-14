package app_test

import (
	"encoding/json"
	"errors"
	"testing"
	"time"

	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/app"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/domain"
)

func newOfferFixture(t *testing.T) *fixture {
	t.Helper()
	return newFixtureWith(t, app.DefaultConfig()) // offer mode, 30 s to answer, €3.00 + €0.80/km
}

func (f *fixture) offerOf(courierID string) *domain.Assignment {
	f.t.Helper()
	v, err := f.svc.CurrentOffer(f.ctx, courierID)
	if err != nil {
		f.t.Fatalf("offer for %s: %v", courierID, err)
	}
	return v.Assignment
}

func (f *fixture) noOfferFor(courierID string) {
	f.t.Helper()
	if _, err := f.svc.CurrentOffer(f.ctx, courierID); !errors.Is(err, domain.ErrNotFound) {
		f.t.Fatalf("%s should have no offer: %v", courierID, err)
	}
}

// lastEvent decodes the newest outbox event (type + payload).
func (f *fixture) lastEvent() (string, map[string]any) {
	f.t.Helper()
	events := f.store.Events()
	if len(events) == 0 {
		f.t.Fatal("no events")
	}
	e := events[len(events)-1]
	var p map[string]any
	if err := json.Unmarshal(e.Payload, &p); err != nil {
		f.t.Fatal(err)
	}
	return e.EventType, p
}

func TestOrderIsOfferedToTheNearestCourierWithPayAndDistance(t *testing.T) {
	f := newOfferFixture(t)
	f.online("far", near(0, 0.036))  // ≈ 2 km
	f.online("near", near(0, 0.009)) // ≈ 500 m

	a := f.dispatch("o1")
	if a.Status != domain.AssignmentOffered || a.Offer.CourierID != "near" {
		t.Fatalf("dispatch: %+v", a)
	}
	// 497 m straight × 1.3 = 646 m by road; no customer address on a grocery order
	if a.Trip.ToPickupMeters < 640 || a.Trip.ToPickupMeters > 650 || a.Trip.ToDropoffMeters != 0 {
		t.Fatalf("trip: %+v", a.Trip)
	}
	if want := int64(300 + (80*a.Trip.TotalMeters()+500)/1000); a.PayCents != want {
		t.Fatalf("pay = %d, want %d", a.PayCents, want)
	}
	if !a.Offer.ExpiresAt.Equal(f.now.Add(30 * time.Second)) {
		t.Fatalf("expires at %v", a.Offer.ExpiresAt)
	}
	f.offerOf("near")
	f.noOfferFor("far")

	typ, p := f.lastEvent()
	if typ != app.EventCourierOffered || p["offeredTo"] != "near" || p["payCents"] == nil || p["offerExpiresAt"] == nil {
		t.Fatalf("event %s %v", typ, p)
	}
	c, _ := f.svc.Courier(f.ctx, "near")
	if c.Status != domain.CourierAvailable {
		t.Fatalf("an offer does not take the courier yet: %v", c.Status)
	}
}

func TestRestaurantOfferPaysForTheRideToTheCustomerToo(t *testing.T) {
	f := newOfferFixture(t)
	f.online("c1", near(0, 0.009))
	customer := near(0.018, 0) // ≈ 2 km north of the pickup
	a, err := f.svc.Dispatch(f.ctx, app.DispatchRequest{OrderID: "r1", OrderType: domain.OrderRestaurant,
		PickupID: vantaa1.ID, Dropoff: &customer})
	if err != nil {
		t.Fatal(err)
	}
	if a.Trip.ToDropoffMeters < 2590 || a.Trip.ToDropoffMeters > 2610 {
		t.Fatalf("ride to the customer: %+v", a.Trip)
	}
	if a.PayCents < 300+260 { // ≥ 3.2 km × 80 c
		t.Fatalf("pay %d cents is missing the ride to the customer", a.PayCents)
	}
}

func TestAcceptingTheOfferAssignsTheCourier(t *testing.T) {
	f := newOfferFixture(t)
	f.online("c1", near(0, 0.009))
	offered := f.dispatch("o1")

	f.advance(10 * time.Second)
	a, err := f.svc.AcceptOffer(f.ctx, "c1", offered.ID)
	if err != nil {
		t.Fatal(err)
	}
	if a.Status != domain.AssignmentAssigned || a.CourierID != "c1" || a.ETASeconds == 0 || a.PayCents != offered.PayCents {
		t.Fatalf("accepted: %+v", a)
	}
	c, _ := f.svc.Courier(f.ctx, "c1")
	if c.Status != domain.CourierBusy || c.AssignmentID != a.ID {
		t.Fatalf("courier: %+v", c)
	}
	if typ, p := f.lastEvent(); typ != app.EventCourierAssigned || p["courierId"] != "c1" {
		t.Fatalf("event %s %v", typ, p)
	}
	f.noOfferFor("c1")
	if cur, err := f.svc.CurrentAssignment(f.ctx, "c1"); err != nil || cur.ID != a.ID {
		t.Fatalf("current assignment: %v %v", cur, err)
	}
}

func TestDecliningMovesTheOfferToTheNextCourier(t *testing.T) {
	f := newOfferFixture(t)
	f.online("near", near(0, 0.009))
	f.online("next", near(0, 0.018))
	offered := f.dispatch("o1")

	if err := f.svc.DeclineOffer(f.ctx, "near", offered.ID); err != nil {
		t.Fatal(err)
	}
	f.noOfferFor("near")
	a := f.offerOf("next")
	if a.Offers != 2 || !a.HasDeclined("near") {
		t.Fatalf("second offer: %+v", a)
	}
	events := f.store.Events()
	if events[len(events)-2].EventType != app.EventOfferDeclined {
		t.Fatalf("expected OfferDeclined before the new offer, got %s", events[len(events)-2].EventType)
	}
}

func TestOnlyTheOfferedCourierCanAcceptOrDecline(t *testing.T) {
	f := newOfferFixture(t)
	f.online("c1", near(0, 0.009))
	f.online("c2", near(0, 0.018))
	offered := f.dispatch("o1")

	if _, err := f.svc.AcceptOffer(f.ctx, "c2", offered.ID); !errors.Is(err, domain.ErrNotYourOffer) {
		t.Fatalf("c2 accepts c1's offer: %v", err)
	}
	if err := f.svc.DeclineOffer(f.ctx, "c2", offered.ID); !errors.Is(err, domain.ErrNotYourOffer) {
		t.Fatalf("c2 declines c1's offer: %v", err)
	}
	f.offerOf("c1") // unchanged
}

func TestAnUnansweredOfferExpiresAndMovesOn(t *testing.T) {
	f := newOfferFixture(t)
	f.online("slow", near(0, 0.009))
	f.online("next", near(0, 0.018))
	offered := f.dispatch("o1")

	f.advance(29 * time.Second)
	if n, _ := f.svc.ExpireOffers(f.ctx, 10); n != 0 {
		t.Fatalf("expired %d offers before the deadline", n)
	}
	f.advance(time.Second)
	if _, err := f.svc.AcceptOffer(f.ctx, "slow", offered.ID); !errors.Is(err, domain.ErrOfferExpired) {
		t.Fatalf("accept after the deadline: %v", err)
	}
	if n, err := f.svc.ExpireOffers(f.ctx, 10); err != nil || n != 1 {
		t.Fatalf("expire: %d %v", n, err)
	}
	f.noOfferFor("slow")
	f.offerOf("next")
}

func TestEveryoneSaidNoThenTheRetryJobStartsANewRound(t *testing.T) {
	f := newOfferFixture(t)
	f.online("only", near(0, 0.009))
	offered := f.dispatch("o1")
	if err := f.svc.DeclineOffer(f.ctx, "only", offered.ID); err != nil {
		t.Fatal(err)
	}
	// right after "no": nobody else nearby, so the order waits (no instant re-offer to the same courier)
	f.noOfferFor("only")
	a, _ := f.svc.AssignmentForOrder(f.ctx, "o1")
	if a.Status != domain.AssignmentWaiting || a.Attempts != 1 {
		t.Fatalf("after the only courier declined: %+v", a)
	}
	f.advance(5 * time.Second)
	if n, err := f.svc.RetryWaiting(f.ctx, 10); err != nil || n != 1 {
		t.Fatalf("retry: %d %v", n, err)
	}
	if a := f.offerOf("only"); a.Offers != 2 || a.HasDeclined("only") {
		t.Fatalf("new round: %+v", a)
	}
}

func TestACourierHoldsOneOfferAtATime(t *testing.T) {
	f := newOfferFixture(t)
	f.online("c1", near(0, 0.009))
	first := f.dispatch("o1")
	second := f.dispatch("o2")
	if first.Offer.CourierID != "c1" {
		t.Fatalf("first: %+v", first)
	}
	if second.Status != domain.AssignmentWaiting {
		t.Fatalf("the only courier already decides on o1, so o2 waits: %+v", second)
	}
	if _, err := f.svc.AcceptOffer(f.ctx, "c1", first.ID); err != nil {
		t.Fatal(err)
	}
	if n, _ := f.svc.RetryWaiting(f.ctx, 10); n != 0 {
		t.Fatal("a busy courier gets no offer")
	}
}

func TestGoingOfflineHandsTheOfferBack(t *testing.T) {
	f := newOfferFixture(t)
	f.online("leaving", near(0, 0.009))
	f.online("next", near(0, 0.018))
	f.dispatch("o1")

	if _, err := f.svc.GoOffline(f.ctx, "leaving"); err != nil {
		t.Fatal(err)
	}
	f.noOfferFor("leaving")
	f.offerOf("next")
}

func TestCancelWhileOfferedClosesTheOffer(t *testing.T) {
	f := newOfferFixture(t)
	f.online("c1", near(0, 0.009))
	offered := f.dispatch("o1")

	if _, err := f.svc.CancelOrder(f.ctx, "o1", "out of stock"); err != nil {
		t.Fatal(err)
	}
	f.noOfferFor("c1")
	typ, p := f.lastEvent()
	if typ != app.EventDispatchCancelled || p["offeredTo"] != "c1" {
		t.Fatalf("event %s %v: c1's app must hear that the offer is gone", typ, p)
	}
	if _, err := f.svc.AcceptOffer(f.ctx, "c1", offered.ID); !errors.Is(err, domain.ErrNoOpenOffer) {
		t.Fatalf("accept a cancelled order: %v", err)
	}
	c, _ := f.svc.Courier(f.ctx, "c1")
	if c.Status != domain.CourierAvailable {
		t.Fatalf("courier: %v", c.Status)
	}
}

func TestAcceptedOfferRunsTheNormalDelivery(t *testing.T) {
	f := newOfferFixture(t)
	f.online("c1", near(0, 0.009))
	offered := f.dispatch("o1")
	a, err := f.svc.AcceptOffer(f.ctx, "c1", offered.ID)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := f.svc.Arrive(f.ctx, "c1", a.ID); err != nil {
		t.Fatal(err)
	}
	if _, err := f.svc.PickedUp(f.ctx, "o1", "c1"); err != nil {
		t.Fatal(err)
	}
	done, err := f.svc.Deliver(f.ctx, "c1", a.ID)
	if err != nil || done.Status != domain.AssignmentDelivered || done.PayCents != offered.PayCents {
		t.Fatalf("delivered: %+v %v", done, err)
	}
}
