package domain

import (
	"sort"
	"time"

	"github.com/google/uuid"
)

// Lot is one delivery of a product, with its own expiry date.
type Lot struct {
	ID         uuid.UUID
	Quantity   int
	ExpiresOn  time.Time // a date; the time of day is ignored
	ReceivedAt time.Time
}

// LotTake says how many items to take from which lot.
type LotTake struct {
	LotID    uuid.UUID
	Quantity int
}

// PickFEFO chooses which lots to take qty items from: First Expired, First Out.
// The oldest expiry goes first, so less food is thrown away. If two lots expire on the
// same day, the one received first goes first. The input slice is not modified.
func PickFEFO(lots []Lot, qty int) ([]LotTake, error) {
	if qty <= 0 {
		return nil, ErrInvalidQuantity
	}
	sorted := append([]Lot(nil), lots...)
	sort.SliceStable(sorted, func(i, j int) bool {
		di, dj := dateOnly(sorted[i].ExpiresOn), dateOnly(sorted[j].ExpiresOn)
		if !di.Equal(dj) {
			return di.Before(dj)
		}
		return sorted[i].ReceivedAt.Before(sorted[j].ReceivedAt)
	})

	var takes []LotTake
	remaining := qty
	for _, lot := range sorted {
		if remaining == 0 {
			break
		}
		if lot.Quantity <= 0 {
			continue
		}
		n := min(lot.Quantity, remaining)
		takes = append(takes, LotTake{LotID: lot.ID, Quantity: n})
		remaining -= n
	}
	if remaining > 0 {
		return nil, ErrInsufficientStock
	}
	return takes, nil
}

// NearExpiry returns the lots that expire within the given number of days from today
// (including lots that already expired). These feed the markdown pricing in catalog-service.
func NearExpiry(lots []Lot, today time.Time, withinDays int) []Lot {
	limit := dateOnly(today).AddDate(0, 0, withinDays)
	var result []Lot
	for _, lot := range lots {
		if lot.Quantity > 0 && !dateOnly(lot.ExpiresOn).After(limit) {
			result = append(result, lot)
		}
	}
	return result
}

func dateOnly(t time.Time) time.Time {
	y, m, d := t.UTC().Date()
	return time.Date(y, m, d, 0, 0, 0, 0, time.UTC)
}
