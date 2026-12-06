package domain

import (
	"errors"
	"testing"

	"github.com/google/uuid"
)

func TestCommitPickedShortPick(t *testing.T) {
	r := pending(t) // lines: 2 of A, 1 of B
	a, b := r.Lines[0].ProductID, r.Lines[1].ProductID

	// The picker found only 1 of A and all of B.
	if err := r.CommitPicked([]ReservationLine{{a, 1}, {b, 1}}, t0); err != nil {
		t.Fatal(err)
	}
	if r.Status != StatusCommitted {
		t.Fatalf("status = %s", r.Status)
	}
	if len(r.Lines) != 2 || r.Lines[0] != (ReservationLine{a, 1}) || r.Lines[1] != (ReservationLine{b, 1}) {
		t.Fatalf("taken = %+v", r.Lines)
	}
	if len(r.Returned) != 1 || r.Returned[0] != (ReservationLine{a, 1}) {
		t.Fatalf("returned = %+v, want 1 of A back on sale", r.Returned)
	}
}

func TestCommitPickedLeavesOutUnpickedProducts(t *testing.T) {
	r := pending(t)
	a, b := r.Lines[0].ProductID, r.Lines[1].ProductID
	if err := r.CommitPicked([]ReservationLine{{a, 2}}, t0); err != nil { // B not found at all
		t.Fatal(err)
	}
	if len(r.Lines) != 1 || len(r.Returned) != 1 || r.Returned[0] != (ReservationLine{b, 1}) {
		t.Fatalf("taken = %+v returned = %+v", r.Lines, r.Returned)
	}
}

func TestCommitWithoutPickedTakesEverything(t *testing.T) {
	r := pending(t)
	if err := r.CommitPicked(nil, t0); err != nil {
		t.Fatal(err)
	}
	if len(r.Lines) != 2 || len(r.Returned) != 0 {
		t.Fatalf("taken = %+v returned = %+v", r.Lines, r.Returned)
	}
}

func TestCommitPickedRejectsBadLines(t *testing.T) {
	tests := []struct {
		name   string
		picked func(r *Reservation) []ReservationLine
		want   error
	}{
		{"not reserved", func(*Reservation) []ReservationLine { return []ReservationLine{{uuid.New(), 1}} }, ErrNotReserved},
		{"zero", func(r *Reservation) []ReservationLine { return []ReservationLine{{r.Lines[0].ProductID, 0}} }, ErrInvalidQuantity},
		{"too many", func(r *Reservation) []ReservationLine { return []ReservationLine{{r.Lines[0].ProductID, 3}} }, ErrPickedTooMany},
		{"twice", func(r *Reservation) []ReservationLine {
			p := r.Lines[0].ProductID
			return []ReservationLine{{p, 1}, {p, 1}}
		}, ErrDuplicateProduct},
	}
	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			r := pending(t)
			if err := r.CommitPicked(tc.picked(r), t0); !errors.Is(err, tc.want) {
				t.Fatalf("got %v, want %v", err, tc.want)
			}
			if r.Status != StatusPending {
				t.Fatal("a refused commit must change nothing")
			}
		})
	}
}
