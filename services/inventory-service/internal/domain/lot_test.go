package domain

import (
	"errors"
	"reflect"
	"testing"
	"time"

	"github.com/google/uuid"
)

func day(d int) time.Time { return time.Date(2026, 12, d, 0, 0, 0, 0, time.UTC) }

func TestPickFEFO(t *testing.T) {
	fresh := Lot{ID: uuid.New(), Quantity: 6, ExpiresOn: day(20), ReceivedAt: day(3)}
	old := Lot{ID: uuid.New(), Quantity: 4, ExpiresOn: day(5), ReceivedAt: day(1)}
	sameDayLater := Lot{ID: uuid.New(), Quantity: 2, ExpiresOn: day(5), ReceivedAt: day(2)}
	lots := []Lot{fresh, sameDayLater, old} // deliberately out of order

	tests := []struct {
		name    string
		qty     int
		want    []LotTake
		wantErr error
	}{
		{name: "oldest expiry first", qty: 3, want: []LotTake{{old.ID, 3}}},
		{name: "same expiry: received first goes first, then spills over", qty: 5,
			want: []LotTake{{old.ID, 4}, {sameDayLater.ID, 1}}},
		{name: "spans all lots", qty: 12, want: []LotTake{{old.ID, 4}, {sameDayLater.ID, 2}, {fresh.ID, 6}}},
		{name: "not enough in total", qty: 13, wantErr: ErrInsufficientStock},
		{name: "zero", qty: 0, wantErr: ErrInvalidQuantity},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			got, err := PickFEFO(lots, tt.qty)
			if !errors.Is(err, tt.wantErr) {
				t.Fatalf("err = %v, want %v", err, tt.wantErr)
			}
			if !reflect.DeepEqual(got, tt.want) {
				t.Errorf("takes = %v, want %v", got, tt.want)
			}
		})
	}
	if lots[0].ID != fresh.ID {
		t.Error("PickFEFO reordered the caller's slice")
	}
}

func TestPickFEFO_SkipsEmptyLots(t *testing.T) {
	empty := Lot{ID: uuid.New(), Quantity: 0, ExpiresOn: day(1)}
	full := Lot{ID: uuid.New(), Quantity: 3, ExpiresOn: day(9)}

	got, err := PickFEFO([]Lot{empty, full}, 2)

	if err != nil || len(got) != 1 || got[0].LotID != full.ID {
		t.Fatalf("got %v, %v; want one take from the non-empty lot", got, err)
	}
}

func TestNearExpiry(t *testing.T) {
	expired := Lot{ID: uuid.New(), Quantity: 1, ExpiresOn: day(2)}
	tomorrow := Lot{ID: uuid.New(), Quantity: 5, ExpiresOn: day(4)}
	nextWeek := Lot{ID: uuid.New(), Quantity: 5, ExpiresOn: day(10)}
	soldOut := Lot{ID: uuid.New(), Quantity: 0, ExpiresOn: day(3)}

	today := time.Date(2026, 12, 3, 18, 30, 0, 0, time.UTC) // time of day must not matter
	got := NearExpiry([]Lot{expired, tomorrow, nextWeek, soldOut}, today, 1)

	if len(got) != 2 || got[0].ID != expired.ID || got[1].ID != tomorrow.ID {
		t.Errorf("got %v, want the expired lot and the one expiring tomorrow", got)
	}
}
