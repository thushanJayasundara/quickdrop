package domain

import (
	"errors"
	"testing"
	"time"

	"github.com/google/uuid"
)

var (
	now    = time.Date(2026, 12, 6, 12, 0, 0, 0, time.UTC)
	milk   = uuid.MustParse("22222222-2222-2222-2222-222222222222")
	bread  = uuid.MustParse("33333333-3333-3333-3333-333333333333")
	picker = "picker-1"
)

func newTestOrder(t *testing.T) *Order {
	t.Helper()
	o, err := NewOrder(uuid.New(), uuid.New(), uuid.New(), []Line{
		{ProductID: milk, Location: "A-02-1", Ordered: 3},
		{ProductID: bread, Location: "B-05-2", Ordered: 1},
	}, now)
	if err != nil {
		t.Fatalf("NewOrder: %v", err)
	}
	return o
}

func picking(t *testing.T) *Order {
	t.Helper()
	o := newTestOrder(t)
	if err := o.StartPicking(picker, now); err != nil {
		t.Fatalf("StartPicking: %v", err)
	}
	return o
}

func TestNewOrder(t *testing.T) {
	store, customer := uuid.New(), uuid.New()
	tests := []struct {
		name  string
		lines []Line
		want  error
	}{
		{"valid", []Line{{ProductID: milk, Ordered: 2}}, nil},
		{"no lines", nil, ErrInvalidOrder},
		{"zero quantity", []Line{{ProductID: milk, Ordered: 0}}, ErrInvalidQuantity},
		{"nil product", []Line{{ProductID: uuid.Nil, Ordered: 1}}, ErrInvalidOrder},
		{"duplicate product", []Line{{ProductID: milk, Ordered: 1}, {ProductID: milk, Ordered: 2}}, ErrDuplicateProduct},
	}
	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			o, err := NewOrder(uuid.New(), store, customer, tc.lines, now)
			if !errors.Is(err, tc.want) {
				t.Fatalf("got %v, want %v", err, tc.want)
			}
			if tc.want == nil && o.Status != StatusPlaced {
				t.Fatalf("status = %s, want PLACED", o.Status)
			}
		})
	}
}

func TestNewOrderIgnoresPickedValuesFromCaller(t *testing.T) {
	o, _ := NewOrder(uuid.New(), uuid.New(), uuid.New(), []Line{{ProductID: milk, Ordered: 2, Picked: 2, Short: true}}, now)
	if l := o.Lines[0]; l.Picked != 0 || l.Short {
		t.Fatalf("new line must start unpicked, got %+v", l)
	}
}

func TestStatusChanges(t *testing.T) {
	all := []Status{StatusPlaced, StatusPicking, StatusPicked, StatusPacked, StatusHandedOver, StatusCancelled}
	legal := map[[2]Status]bool{
		{StatusPlaced, StatusPicking}:    true,
		{StatusPlaced, StatusCancelled}:  true,
		{StatusPicking, StatusPicked}:    true,
		{StatusPicking, StatusCancelled}: true,
		{StatusPicked, StatusPacked}:     true,
		{StatusPicked, StatusCancelled}:  true,
		{StatusPacked, StatusHandedOver}: true,
	}
	for _, from := range all {
		for _, to := range all {
			if got, want := CanMove(from, to), legal[[2]Status{from, to}]; got != want {
				t.Errorf("CanMove(%s, %s) = %v, want %v", from, to, got, want)
			}
		}
	}
}

func TestHappyPath(t *testing.T) {
	o := picking(t)
	steps := []struct {
		name string
		do   func() error
	}{
		{"pick 2 milk", func() error { return o.Pick(picker, milk, 2, now) }},
		{"pick 1 milk", func() error { return o.Pick(picker, milk, 1, now) }},
		{"pick bread", func() error { return o.Pick(picker, bread, 1, now) }},
		{"finish", func() error { return o.FinishPicking(picker, now) }},
		{"pack", func() error { return o.Pack(now) }},
		{"hand over", func() error { return o.HandOver("courier-7", now) }},
	}
	for _, s := range steps {
		if err := s.do(); err != nil {
			t.Fatalf("%s: %v", s.name, err)
		}
	}
	if o.Status != StatusHandedOver || o.CourierID != "courier-7" || !o.Finished() {
		t.Fatalf("unexpected end state: %+v", o)
	}
}

func TestPickRules(t *testing.T) {
	tests := []struct {
		name string
		do   func(o *Order) error
		want error
	}{
		{"before picking started", func(o *Order) error { o.Status = StatusPlaced; return o.Pick(picker, milk, 1, now) }, ErrNotPicking},
		{"another picker", func(o *Order) error { return o.Pick("picker-2", milk, 1, now) }, ErrWrongPicker},
		{"product not in order", func(o *Order) error { return o.Pick(picker, uuid.New(), 1, now) }, ErrUnknownProduct},
		{"zero quantity", func(o *Order) error { return o.Pick(picker, milk, 0, now) }, ErrInvalidQuantity},
		{"more than ordered", func(o *Order) error { return o.Pick(picker, milk, 4, now) }, ErrOverPick},
		{"line already full", func(o *Order) error {
			_ = o.Pick(picker, bread, 1, now)
			return o.Pick(picker, bread, 1, now)
		}, ErrLineClosed},
		{"line marked short", func(o *Order) error {
			_ = o.MarkShort(picker, milk, now)
			return o.Pick(picker, milk, 1, now)
		}, ErrLineClosed},
	}
	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			if err := tc.do(picking(t)); !errors.Is(err, tc.want) {
				t.Fatalf("got %v, want %v", err, tc.want)
			}
		})
	}
}

func TestShortPick(t *testing.T) {
	o := picking(t)
	_ = o.Pick(picker, milk, 1, now) // only 1 of 3 milk on the shelf
	_ = o.MarkShort(picker, milk, now)
	_ = o.Pick(picker, bread, 1, now)

	if err := o.FinishPicking(picker, now); err != nil {
		t.Fatalf("FinishPicking: %v", err)
	}
	if got := o.ShortLines(); len(got) != 1 || got[0].ProductID != milk || got[0].Picked != 1 {
		t.Fatalf("ShortLines = %+v", got)
	}
	if got := o.PickedLines(); len(got) != 2 {
		t.Fatalf("PickedLines = %+v, want milk and bread", got)
	}
}

func TestFinishPicking(t *testing.T) {
	t.Run("lines still open", func(t *testing.T) {
		o := picking(t)
		_ = o.Pick(picker, milk, 3, now)
		if err := o.FinishPicking(picker, now); !errors.Is(err, ErrPickingIncomplete) {
			t.Fatalf("got %v", err)
		}
	})
	t.Run("everything short means cancel, not finish", func(t *testing.T) {
		o := picking(t)
		_ = o.MarkShort(picker, milk, now)
		_ = o.MarkShort(picker, bread, now)
		if err := o.FinishPicking(picker, now); !errors.Is(err, ErrNothingPicked) {
			t.Fatalf("got %v", err)
		}
	})
	t.Run("another picker", func(t *testing.T) {
		if err := picking(t).FinishPicking("picker-2", now); !errors.Is(err, ErrWrongPicker) {
			t.Fatalf("got %v", err)
		}
	})
}

func TestCancel(t *testing.T) {
	t.Run("allowed while picking", func(t *testing.T) {
		o := picking(t)
		if err := o.Cancel("customer cancelled", now); err != nil || o.Status != StatusCancelled {
			t.Fatalf("err=%v status=%s", err, o.Status)
		}
	})
	t.Run("reason required", func(t *testing.T) {
		if err := newTestOrder(t).Cancel(" ", now); !errors.Is(err, ErrMissingCancelCause) {
			t.Fatalf("got %v", err)
		}
	})
	t.Run("not after packing", func(t *testing.T) {
		o := picking(t)
		_ = o.Pick(picker, milk, 3, now)
		_ = o.Pick(picker, bread, 1, now)
		_ = o.FinishPicking(picker, now)
		_ = o.Pack(now)
		err := o.Cancel("too late", now)
		var te *TransitionError
		if !errors.Is(err, ErrInvalidTransition) || !errors.As(err, &te) || te.From != StatusPacked {
			t.Fatalf("got %v", err)
		}
	})
}

func TestRequiredIDs(t *testing.T) {
	if err := newTestOrder(t).StartPicking("", now); !errors.Is(err, ErrMissingPicker) {
		t.Fatalf("StartPicking: %v", err)
	}
	o := newTestOrder(t)
	o.Status = StatusPacked
	if err := o.HandOver("", now); !errors.Is(err, ErrMissingCourier) {
		t.Fatalf("HandOver: %v", err)
	}
}

func TestPackOnlyAfterPicking(t *testing.T) {
	if err := picking(t).Pack(now); !errors.Is(err, ErrInvalidTransition) {
		t.Fatalf("got %v", err)
	}
}

func TestPricesAreSnapshotsAndShortPicksAreNotCharged(t *testing.T) {
	o, err := NewOrder(uuid.New(), uuid.New(), uuid.New(), []Line{
		{ProductID: milk, Ordered: 3, Name: " Milk 1 l ", UnitPriceCents: 249},
		{ProductID: bread, Ordered: 1, Name: "Rye bread", UnitPriceCents: 300},
	}, now)
	if err != nil {
		t.Fatal(err)
	}
	if o.Lines[0].Name != "Milk 1 l" || o.Lines[0].UnitPriceCents != 249 {
		t.Fatalf("snapshot not kept: %+v", o.Lines[0])
	}
	if got := o.SubtotalCents(); got != 3*249+300 {
		t.Fatalf("subtotal = %d", got)
	}
	if got := o.ChargedCents(); got != 0 {
		t.Fatalf("nothing picked yet, charged = %d", got)
	}

	_ = o.StartPicking(picker, now)
	_ = o.Pick(picker, milk, 2, now)
	_ = o.MarkShort(picker, milk, now) // the third milk was not found
	_ = o.Pick(picker, bread, 1, now)
	if got := o.ChargedCents(); got != 2*249+300 {
		t.Fatalf("charged = %d, want only what is in the bag", got)
	}

	if _, err := NewOrder(uuid.New(), uuid.New(), uuid.New(), []Line{{ProductID: milk, Ordered: 1, UnitPriceCents: -1}}, now); !errors.Is(err, ErrInvalidOrder) {
		t.Fatalf("negative price: err = %v", err)
	}
}
