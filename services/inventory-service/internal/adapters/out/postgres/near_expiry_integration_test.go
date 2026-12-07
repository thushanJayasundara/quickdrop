//go:build integration

package postgres_test

import (
	"context"
	"encoding/json"
	"sync"
	"testing"
	"time"

	"github.com/google/uuid"

	"github.com/thushanJayasundara/quickdrop/services/inventory-service/internal/app"
	"github.com/thushanJayasundara/quickdrop/services/inventory-service/internal/outbox"
)

// day turns w.now into a store date (UTC midnight), the way the use case does.
func day(t time.Time, plus int) time.Time {
	y, m, d := t.Date()
	return time.Date(y, m, d+plus, 0, 0, 0, 0, time.UTC)
}

// ownLots keeps only this test's lots: the database is shared by all tests in the package.
func ownLots(lots []app.NearExpiryLot, store uuid.UUID) []app.NearExpiryLot {
	var own []app.NearExpiryLot
	for _, l := range lots {
		if l.StoreID == store {
			own = append(own, l)
		}
	}
	return own
}

func TestLotsNearExpiryAreReportedOncePerDayWithAnOutboxEvent(t *testing.T) {
	ctx := context.Background()
	w := newWorld(t)
	milk, bread, rice := uuid.New(), uuid.New(), uuid.New()
	w.receive(t, milk, 6, 1)
	w.receive(t, bread, 2, 3)
	w.receive(t, rice, 9, 30) // far away
	today := day(w.now, 0)

	lots, err := repo.ReportLotsNearExpiry(ctx, today, day(w.now, 3), w.now, 1000)
	if err != nil {
		t.Fatal(err)
	}
	own := ownLots(lots, w.store)
	if len(own) != 2 || own[0].ProductID != milk || own[1].ProductID != bread {
		t.Fatalf("want milk then bread (soonest first), got %+v", own)
	}

	var payload []byte
	if err := pool.QueryRow(ctx,
		`SELECT payload FROM outbox WHERE aggregate_id = $1 AND event_type = 'LotNearExpiry'`,
		w.store.String()+":"+milk.String()).Scan(&payload); err != nil {
		t.Fatalf("LotNearExpiry for milk not in the outbox: %v", err)
	}
	var p map[string]any
	_ = json.Unmarshal(payload, &p)
	if p["lotId"] != own[0].LotID.String() || p["expiresOn"] != "2026-12-04" || p["daysLeft"] != float64(1) || p["quantity"] != float64(6) {
		t.Errorf("unexpected payload %s", payload)
	}

	again, _ := repo.ReportLotsNearExpiry(ctx, today, day(w.now, 3), w.now, 1000)
	if n := len(ownLots(again, w.store)); n != 0 {
		t.Errorf("same day reported %d lots again, want 0", n)
	}
	tomorrow, _ := repo.ReportLotsNearExpiry(ctx, day(w.now, 1), day(w.now, 4), w.now.Add(24*time.Hour), 1000)
	if n := len(ownLots(tomorrow, w.store)); n != 2 {
		t.Errorf("next day reported %d lots, want 2", n)
	}
}

func TestTwoInstancesNeverReportTheSameLotTwice(t *testing.T) {
	ctx := context.Background()
	w := newWorld(t)
	for i := 0; i < 20; i++ {
		w.receive(t, uuid.New(), 1, 2)
	}

	var mu sync.Mutex
	counts := map[uuid.UUID]int{}
	var wg sync.WaitGroup
	for instance := 0; instance < 2; instance++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for {
				lots, err := repo.ReportLotsNearExpiry(ctx, day(w.now, 0), day(w.now, 3), w.now, 3)
				if err != nil {
					t.Error(err)
					return
				}
				mu.Lock()
				for _, l := range lots {
					counts[l.LotID]++
				}
				mu.Unlock()
				if len(lots) == 0 {
					return
				}
			}
		}()
	}
	wg.Wait()

	own := 0
	for id, n := range counts {
		if n != 1 {
			t.Errorf("lot %s reported %d times", id, n)
		}
		own++
	}
	if own < 20 {
		t.Errorf("reported %d lots, want at least our 20", own)
	}
}

// Events written in one transaction share created_at; seq keeps them in insert order.
func TestOutboxPublishesInInsertOrder(t *testing.T) {
	ctx := context.Background()
	w := newWorld(t)
	var want []string
	for i := 0; i < 10; i++ {
		p := uuid.New()
		w.receive(t, p, 1, 1)
	}
	lots, err := repo.ReportLotsNearExpiry(ctx, day(w.now, 0), day(w.now, 3), w.now, 1000)
	if err != nil {
		t.Fatal(err)
	}
	for _, l := range ownLots(lots, w.store) {
		want = append(want, l.LotID.String())
	}

	var got []string
	for {
		n, err := repo.ProcessOutboxBatch(ctx, 500, func(_ context.Context, evs []outbox.Event) error {
			for _, e := range evs {
				if e.EventType != "LotNearExpiry" {
					continue
				}
				var p struct {
					StoreID string `json:"storeId"`
					LotID   string `json:"lotId"`
				}
				_ = json.Unmarshal(e.Payload, &p)
				if p.StoreID == w.store.String() {
					got = append(got, p.LotID)
				}
			}
			return nil
		})
		if err != nil {
			t.Fatal(err)
		}
		if n == 0 {
			break
		}
	}
	if len(got) != len(want) {
		t.Fatalf("published %d of our events, want %d", len(got), len(want))
	}
	for i := range want {
		if got[i] != want[i] {
			t.Fatalf("event %d out of order: got %s, want %s", i, got[i], want[i])
		}
	}
}
