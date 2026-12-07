package domain

import (
	"errors"
	"testing"
)

// Table-driven test: each row is one case. t.Run gives each its own name in the output,
// so a failure reads like "TestStockItem_Reserve/more_than_available".
func TestStockItem_Reserve(t *testing.T) {
	tests := []struct {
		name         string
		onHand       int
		reserved     int
		qty          int
		wantErr      error
		wantReserved int
	}{
		{name: "reserves when enough is available", onHand: 10, reserved: 3, qty: 5, wantReserved: 8},
		{name: "can reserve the very last item", onHand: 4, reserved: 3, qty: 1, wantReserved: 4},
		{name: "more than available", onHand: 4, reserved: 3, qty: 2, wantErr: ErrInsufficientStock, wantReserved: 3},
		{name: "empty shelf", onHand: 0, reserved: 0, qty: 1, wantErr: ErrInsufficientStock},
		{name: "zero quantity", onHand: 10, qty: 0, wantErr: ErrInvalidQuantity},
		{name: "negative quantity", onHand: 10, qty: -1, wantErr: ErrInvalidQuantity},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			s := StockItem{OnHand: tt.onHand, Reserved: tt.reserved}

			err := s.Reserve(tt.qty)

			if !errors.Is(err, tt.wantErr) {
				t.Fatalf("Reserve(%d) error = %v, want %v", tt.qty, err, tt.wantErr)
			}
			if s.Reserved != tt.wantReserved {
				t.Errorf("Reserved = %d, want %d", s.Reserved, tt.wantReserved)
			}
			if s.OnHand != tt.onHand {
				t.Errorf("OnHand changed to %d; reserving must never touch the shelf", s.OnHand)
			}
		})
	}
}

func TestStockItem_Commit_TakesItemsOffTheShelf(t *testing.T) {
	s := StockItem{OnHand: 10, Reserved: 4}

	if err := s.Commit(3); err != nil {
		t.Fatalf("Commit: %v", err)
	}

	if s.OnHand != 7 || s.Reserved != 1 {
		t.Errorf("got OnHand=%d Reserved=%d, want 7 and 1", s.OnHand, s.Reserved)
	}
	if s.Available() != 6 {
		t.Errorf("Available = %d, want 6 (committing must not change what others can buy)", s.Available())
	}
}

func TestStockItem_CannotCommitOrReleaseMoreThanReserved(t *testing.T) {
	for _, op := range []struct {
		name string
		do   func(*StockItem, int) error
	}{
		{"commit", (*StockItem).Commit},
		{"release", (*StockItem).Release},
	} {
		t.Run(op.name, func(t *testing.T) {
			s := StockItem{OnHand: 10, Reserved: 2}
			if err := op.do(&s, 3); !errors.Is(err, ErrReservedExceeded) {
				t.Fatalf("err = %v, want ErrReservedExceeded", err)
			}
			if s.OnHand != 10 || s.Reserved != 2 {
				t.Errorf("stock changed after a rejected call: %+v", s)
			}
		})
	}
}

func TestStockItem_Release_GivesStockBackForSale(t *testing.T) {
	s := StockItem{OnHand: 5, Reserved: 5}

	if err := s.Release(2); err != nil {
		t.Fatalf("Release: %v", err)
	}

	if s.Available() != 2 || s.OnHand != 5 {
		t.Errorf("got Available=%d OnHand=%d, want 2 and 5", s.Available(), s.OnHand)
	}
}

func TestStockItem_Adjust(t *testing.T) {
	tests := []struct {
		name       string
		onHand     int
		reserved   int
		delta      int
		wantErr    error
		wantOnHand int
	}{
		{name: "damage", onHand: 10, delta: -2, wantOnHand: 8},
		{name: "count finds extra", onHand: 10, delta: 3, wantOnHand: 13},
		{name: "damage may drop below reserved", onHand: 5, reserved: 5, delta: -1, wantOnHand: 4},
		{name: "never below zero", onHand: 2, delta: -3, wantErr: ErrNegativeStock, wantOnHand: 2},
		{name: "zero is not an adjustment", onHand: 2, delta: 0, wantErr: ErrInvalidQuantity, wantOnHand: 2},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			s := StockItem{OnHand: tt.onHand, Reserved: tt.reserved}
			err := s.Adjust(tt.delta)
			if !errors.Is(err, tt.wantErr) {
				t.Fatalf("err = %v, want %v", err, tt.wantErr)
			}
			if s.OnHand != tt.wantOnHand {
				t.Errorf("OnHand = %d, want %d", s.OnHand, tt.wantOnHand)
			}
		})
	}
}

func TestStockItem_Receive(t *testing.T) {
	s := StockItem{OnHand: 1}
	if err := s.Receive(6); err != nil || s.OnHand != 7 {
		t.Fatalf("Receive(6): err=%v OnHand=%d, want nil and 7", err, s.OnHand)
	}
	if err := s.Receive(0); !errors.Is(err, ErrInvalidQuantity) {
		t.Errorf("Receive(0) err = %v, want ErrInvalidQuantity", err)
	}
}

func TestStockItem_Sell_TakesOnlyFreeStock(t *testing.T) {
	s := StockItem{OnHand: 5, Reserved: 3} // 2 free

	if err := s.Sell(3); !errors.Is(err, ErrInsufficientStock) {
		t.Fatalf("selling 3 with 2 free: err = %v, want ErrInsufficientStock", err)
	}
	if err := s.Sell(0); !errors.Is(err, ErrInvalidQuantity) {
		t.Fatalf("selling 0: err = %v, want ErrInvalidQuantity", err)
	}
	if err := s.Sell(2); err != nil {
		t.Fatalf("Sell(2): %v", err)
	}
	if s.OnHand != 3 || s.Reserved != 3 {
		t.Errorf("stock = %+v, want on hand 3 and the 3 promised to other orders untouched", s)
	}
}
