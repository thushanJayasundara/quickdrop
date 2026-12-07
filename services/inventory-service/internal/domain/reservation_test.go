package domain

import (
	"errors"
	"testing"
	"time"

	"github.com/google/uuid"
)

var t0 = time.Date(2026, 12, 3, 10, 0, 0, 0, time.UTC)

const ttl = 15 * time.Minute

func line(qty int) ReservationLine {
	return ReservationLine{ProductID: uuid.New(), Quantity: qty}
}

func pending(t *testing.T) *Reservation {
	t.Helper()
	r, err := NewReservation(uuid.New(), uuid.New(), []ReservationLine{line(2), line(1)}, t0, ttl)
	if err != nil {
		t.Fatalf("NewReservation: %v", err)
	}
	return r
}

func TestNewReservation(t *testing.T) {
	same := uuid.New()
	tests := []struct {
		name    string
		lines   []ReservationLine
		wantErr error
	}{
		{name: "valid", lines: []ReservationLine{line(2), line(1)}},
		{name: "no lines", lines: nil, wantErr: ErrEmptyReservation},
		{name: "zero quantity", lines: []ReservationLine{line(0)}, wantErr: ErrInvalidQuantity},
		{name: "same product twice", lines: []ReservationLine{{same, 1}, {same, 2}}, wantErr: ErrDuplicateProduct},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			r, err := NewReservation(uuid.New(), uuid.New(), tt.lines, t0, ttl)
			if !errors.Is(err, tt.wantErr) {
				t.Fatalf("err = %v, want %v", err, tt.wantErr)
			}
			if err == nil {
				if r.Status != StatusPending {
					t.Errorf("Status = %s, want PENDING", r.Status)
				}
				if !r.ExpiresAt.Equal(t0.Add(ttl)) {
					t.Errorf("ExpiresAt = %v, want %v", r.ExpiresAt, t0.Add(ttl))
				}
			}
		})
	}
}

func TestNewReservation_CopiesTheLines(t *testing.T) {
	lines := []ReservationLine{line(2)}
	r, _ := NewReservation(uuid.New(), uuid.New(), lines, t0, ttl)

	lines[0].Quantity = 99

	if r.Lines[0].Quantity != 2 {
		t.Errorf("changing the caller's slice changed the reservation to %d", r.Lines[0].Quantity)
	}
}

func TestReservation_CommitBeforeExpiry(t *testing.T) {
	r := pending(t)
	if err := r.Commit(t0.Add(ttl - time.Second)); err != nil {
		t.Fatalf("Commit: %v", err)
	}
	if r.Status != StatusCommitted {
		t.Errorf("Status = %s, want COMMITTED", r.Status)
	}
}

func TestReservation_CommitPastItsTimeWorksUntilTheExpiryJobRuns(t *testing.T) {
	r := pending(t)
	// a slow picker: the time ran out, but the stock is still held until the expiry job runs
	if err := r.Commit(t0.Add(ttl + time.Minute)); err != nil {
		t.Fatalf("Commit: %v", err)
	}
	if r.Status != StatusCommitted || r.Late {
		t.Errorf("status %s, late %v; want a normal COMMITTED", r.Status, r.Late)
	}
}

func TestReservation_ExpiredIsCommittedLateWithNothingToGiveBack(t *testing.T) {
	r := pending(t) // lines: 2 of one product, 1 of another
	first := r.Lines[0]
	if !r.Expire(t0.Add(ttl)) {
		t.Fatal("Expire did nothing")
	}

	err := r.CommitPicked([]ReservationLine{{ProductID: first.ProductID, Quantity: 1}}, t0.Add(ttl+time.Minute))

	if err != nil {
		t.Fatalf("CommitPicked: %v", err)
	}
	if !r.Late || r.Status != StatusCommitted {
		t.Errorf("late %v, status %s; want a late COMMITTED", r.Late, r.Status)
	}
	if len(r.Lines) != 1 || r.Lines[0] != (ReservationLine{ProductID: first.ProductID, Quantity: 1}) {
		t.Errorf("Lines = %v, want only the 1 picked item", r.Lines)
	}
	if r.Returned != nil {
		t.Errorf("Returned = %v; an expired reservation holds nothing, so nothing goes back", r.Returned)
	}
}

func TestReservation_CancelledCannotBeCommitted(t *testing.T) {
	r := pending(t)
	if _, err := r.Release(); err != nil {
		t.Fatal(err)
	}
	if err := r.Commit(t0); !errors.Is(err, ErrReservationNotOpen) {
		t.Fatalf("err = %v, want ErrReservationNotOpen", err)
	}
	if r.Status != StatusReleased || r.Late {
		t.Errorf("status %s, late %v; a refused commit must change nothing", r.Status, r.Late)
	}
}

func TestReservation_CannotCommitTwice(t *testing.T) {
	r := pending(t)
	_ = r.Commit(t0)
	if err := r.Commit(t0); !errors.Is(err, ErrReservationNotOpen) {
		t.Fatalf("err = %v, want ErrReservationNotOpen", err)
	}
}

func TestReservation_Release(t *testing.T) {
	tests := []struct {
		name        string
		start       ReservationStatus
		wantChanged bool
		wantErr     error
		wantStatus  ReservationStatus
	}{
		{name: "pending is released", start: StatusPending, wantChanged: true, wantStatus: StatusReleased},
		{name: "releasing twice is a no-op", start: StatusReleased, wantStatus: StatusReleased},
		{name: "expired stays expired", start: StatusExpired, wantStatus: StatusExpired},
		{name: "committed cannot be released", start: StatusCommitted, wantErr: ErrReservationNotOpen, wantStatus: StatusCommitted},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			r := pending(t)
			r.Status = tt.start

			changed, err := r.Release()

			if !errors.Is(err, tt.wantErr) || changed != tt.wantChanged || r.Status != tt.wantStatus {
				t.Errorf("got changed=%v err=%v status=%s, want %v %v %s",
					changed, err, r.Status, tt.wantChanged, tt.wantErr, tt.wantStatus)
			}
		})
	}
}

func TestReservation_Expire(t *testing.T) {
	r := pending(t)

	if r.Expire(t0.Add(ttl - time.Second)) {
		t.Fatal("expired too early")
	}
	if !r.Expire(t0.Add(ttl)) || r.Status != StatusExpired {
		t.Fatalf("did not expire at ExpiresAt; status %s", r.Status)
	}
	if r.Expire(t0.Add(2 * ttl)) {
		t.Error("expiring twice reported a change")
	}
}

func TestReservation_TotalQuantity(t *testing.T) {
	if got := pending(t).TotalQuantity(); got != 3 {
		t.Errorf("TotalQuantity = %d, want 3", got)
	}
}
