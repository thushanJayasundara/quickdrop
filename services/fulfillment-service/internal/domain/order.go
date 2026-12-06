package domain

import (
	"strings"
	"time"

	"github.com/google/uuid"
)

// Status is where a grocery order is in the dark store.
//
//	PLACED ──start──▶ PICKING ──finish──▶ PICKED ──pack──▶ PACKED ──hand over──▶ HANDED_OVER
//	   │                 │                   │
//	   └────────────────┴───────cancel──────┴──▶ CANCELLED
//
// An order is only created after inventory has reserved its stock, so PLACED already means
// "the items are held for this customer". After PACKED the stock has left the shelf
// (reservation committed), so a packed order can no longer be cancelled here.
type Status string

const (
	StatusPlaced     Status = "PLACED"
	StatusPicking    Status = "PICKING"
	StatusPicked     Status = "PICKED"
	StatusPacked     Status = "PACKED"
	StatusHandedOver Status = "HANDED_OVER"
	StatusCancelled  Status = "CANCELLED"
)

// allowed lists every legal status change. Anything not here is refused.
var allowed = map[Status][]Status{
	StatusPlaced:  {StatusPicking, StatusCancelled},
	StatusPicking: {StatusPicked, StatusCancelled},
	StatusPicked:  {StatusPacked, StatusCancelled},
	StatusPacked:  {StatusHandedOver},
}

// CanMove reports whether an order may go from one status to another.
func CanMove(from, to Status) bool {
	for _, s := range allowed[from] {
		if s == to {
			return true
		}
	}
	return false
}

// Line is one product in the order: where it sits on the shelf, how many were ordered,
// and how many the picker has put in the bag so far.
type Line struct {
	ProductID uuid.UUID
	Location  string // shelf slot, e.g. "B-04-2" (aisle-bay-level); used for walking order
	Ordered   int
	Picked    int
	Short     bool // the picker could not find more; the rest of the line is dropped

	// Snapshots from catalog at checkout. They never change afterwards: if milk is cheaper
	// tomorrow, today's order still shows what this customer agreed to pay.
	Name           string
	UnitPriceCents int64 // money is integer cents (golden rule 3)
}

// Done is true when the picker needs to do nothing more for this line.
func (l Line) Done() bool { return l.Short || l.Picked == l.Ordered }

// Remaining is how many the picker still has to pick.
func (l Line) Remaining() int {
	if l.Done() {
		return 0
	}
	return l.Ordered - l.Picked
}

// Order is the fulfillment aggregate: one customer's grocery order in one dark store.
// Every change goes through a method, so the rules above can never be skipped.
type Order struct {
	ID           uuid.UUID
	StoreID      uuid.UUID
	CustomerID   uuid.UUID
	Status       Status
	Lines        []Line
	PickerID     string // Keycloak user id of the picker (JWT sub)
	CourierID    string
	CancelReason string
	Version      int // optimistic locking; the repository bumps it on every save
	CreatedAt    time.Time
	UpdatedAt    time.Time
}

// NewOrder validates the lines and creates a PLACED order. Call it only after the stock
// has been reserved in inventory.
func NewOrder(id, storeID, customerID uuid.UUID, lines []Line, now time.Time) (*Order, error) {
	if id == uuid.Nil || storeID == uuid.Nil || customerID == uuid.Nil || len(lines) == 0 {
		return nil, ErrInvalidOrder
	}
	seen := make(map[uuid.UUID]bool, len(lines))
	clean := make([]Line, 0, len(lines))
	for _, l := range lines {
		if l.ProductID == uuid.Nil {
			return nil, ErrInvalidOrder
		}
		if l.Ordered <= 0 {
			return nil, ErrInvalidQuantity
		}
		if l.UnitPriceCents < 0 {
			return nil, ErrInvalidOrder
		}
		if seen[l.ProductID] {
			return nil, ErrDuplicateProduct
		}
		seen[l.ProductID] = true
		// copy, and start every line unpicked whatever the caller sent
		clean = append(clean, Line{ProductID: l.ProductID, Location: strings.TrimSpace(l.Location), Ordered: l.Ordered,
			Name: strings.TrimSpace(l.Name), UnitPriceCents: l.UnitPriceCents})
	}
	return &Order{
		ID:         id,
		StoreID:    storeID,
		CustomerID: customerID,
		Status:     StatusPlaced,
		Lines:      clean,
		CreatedAt:  now,
		UpdatedAt:  now,
	}, nil
}

// SubtotalCents is what the ordered items cost at checkout.
func (o *Order) SubtotalCents() int64 {
	var sum int64
	for _, l := range o.Lines {
		sum += int64(l.Ordered) * l.UnitPriceCents
	}
	return sum
}

// ChargedCents is what the customer pays for what is in the bag: short-picked items
// are not charged. Equals SubtotalCents when everything was found.
func (o *Order) ChargedCents() int64 {
	var sum int64
	for _, l := range o.Lines {
		sum += int64(l.Picked) * l.UnitPriceCents
	}
	return sum
}

// StartPicking assigns the order to a picker.
func (o *Order) StartPicking(pickerID string, now time.Time) error {
	if strings.TrimSpace(pickerID) == "" {
		return ErrMissingPicker
	}
	if err := o.moveTo(StatusPicking, now); err != nil {
		return err
	}
	o.PickerID = pickerID
	return nil
}

// Pick records that the picker put qty of a product in the bag.
func (o *Order) Pick(pickerID string, productID uuid.UUID, qty int, now time.Time) error {
	line, err := o.openLine(pickerID, productID)
	if err != nil {
		return err
	}
	if qty <= 0 {
		return ErrInvalidQuantity
	}
	if line.Picked+qty > line.Ordered {
		return ErrOverPick
	}
	line.Picked += qty
	o.UpdatedAt = now
	return nil
}

// MarkShort closes a line the picker cannot fully fill (shelf empty, item damaged).
// What was already picked stays; the rest is dropped and given back to inventory later.
func (o *Order) MarkShort(pickerID string, productID uuid.UUID, now time.Time) error {
	line, err := o.openLine(pickerID, productID)
	if err != nil {
		return err
	}
	line.Short = true
	o.UpdatedAt = now
	return nil
}

// FinishPicking closes picking. Every line must be done, and at least one item picked:
// an empty bag is not an order, it is a cancellation.
func (o *Order) FinishPicking(pickerID string, now time.Time) error {
	if err := o.checkPicker(pickerID); err != nil {
		return err
	}
	total := 0
	for _, l := range o.Lines {
		if !l.Done() {
			return ErrPickingIncomplete
		}
		total += l.Picked
	}
	if total == 0 {
		return ErrNothingPicked
	}
	return o.moveTo(StatusPicked, now)
}

// Pack marks the bag as sealed and ready for a courier.
func (o *Order) Pack(now time.Time) error { return o.moveTo(StatusPacked, now) }

// HandOver gives the bag to a courier. This is the end of the dark store's work.
func (o *Order) HandOver(courierID string, now time.Time) error {
	if strings.TrimSpace(courierID) == "" {
		return ErrMissingCourier
	}
	if err := o.moveTo(StatusHandedOver, now); err != nil {
		return err
	}
	o.CourierID = courierID
	return nil
}

// Cancel stops the order. Allowed until it is packed.
func (o *Order) Cancel(reason string, now time.Time) error {
	if strings.TrimSpace(reason) == "" {
		return ErrMissingCancelCause
	}
	if err := o.moveTo(StatusCancelled, now); err != nil {
		return err
	}
	o.CancelReason = reason
	return nil
}

// PickedLines are the lines with something in the bag: what inventory should commit.
func (o *Order) PickedLines() []Line {
	var out []Line
	for _, l := range o.Lines {
		if l.Picked > 0 {
			out = append(out, l)
		}
	}
	return out
}

// ShortLines are the lines the picker could not fully fill.
func (o *Order) ShortLines() []Line {
	var out []Line
	for _, l := range o.Lines {
		if l.Short {
			out = append(out, l)
		}
	}
	return out
}

// Finished is true when nothing more can happen to the order.
func (o *Order) Finished() bool {
	return o.Status == StatusHandedOver || o.Status == StatusCancelled
}

func (o *Order) moveTo(to Status, now time.Time) error {
	if !CanMove(o.Status, to) {
		return &TransitionError{From: o.Status, To: to}
	}
	o.Status = to
	o.UpdatedAt = now
	return nil
}

func (o *Order) checkPicker(pickerID string) error {
	if o.Status != StatusPicking {
		return ErrNotPicking
	}
	if pickerID != o.PickerID {
		return ErrWrongPicker
	}
	return nil
}

// openLine returns a pointer to a line the picker may still change.
func (o *Order) openLine(pickerID string, productID uuid.UUID) (*Line, error) {
	if err := o.checkPicker(pickerID); err != nil {
		return nil, err
	}
	for i := range o.Lines {
		if o.Lines[i].ProductID == productID {
			if o.Lines[i].Done() {
				return nil, ErrLineClosed
			}
			return &o.Lines[i], nil
		}
	}
	return nil, ErrUnknownProduct
}
