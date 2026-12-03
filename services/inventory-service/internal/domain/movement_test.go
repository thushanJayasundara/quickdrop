package domain

import (
	"errors"
	"testing"

	"github.com/google/uuid"
)

func TestNewMovement(t *testing.T) {
	tests := []struct {
		name    string
		delta   int
		reason  MovementReason
		wantErr error
	}{
		{name: "sale", delta: -2, reason: ReasonSale},
		{name: "delivery", delta: 6, reason: ReasonReceived},
		{name: "zero delta", delta: 0, reason: ReasonDamage, wantErr: ErrInvalidQuantity},
		{name: "unknown reason", delta: -1, reason: "STOLEN_BY_ALIENS", wantErr: ErrUnknownReason},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			m, err := NewMovement(uuid.New(), uuid.New(), tt.delta, tt.reason, uuid.New(), t0)
			if !errors.Is(err, tt.wantErr) {
				t.Fatalf("err = %v, want %v", err, tt.wantErr)
			}
			if err == nil && (m.Delta != tt.delta || m.ID == uuid.Nil) {
				t.Errorf("bad movement %+v", m)
			}
		})
	}
}
