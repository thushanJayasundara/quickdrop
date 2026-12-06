package app

import (
	"encoding/json"
	"time"

	"github.com/google/uuid"

	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/domain"
	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/outbox"
)

// Event types on the fulfillment.orders topic.
const (
	EventOrderPlaced     = "OrderPlaced"
	EventPickingStarted  = "OrderPickingStarted"
	EventOrderPicked     = "OrderPicked"
	EventOrderPacked     = "OrderPacked"
	EventOrderHandedOver = "OrderHandedOver"
	EventOrderCancelled  = "OrderCancelled"
)

// AggregateOrder routes events to the fulfillment.orders topic.
const AggregateOrder = "Order"

// orderPayload is the body of every order event. One shape for all events keeps
// consumers simple: courier-service and notification-service read only what they need.
type orderPayload struct {
	OrderID      uuid.UUID     `json:"orderId"`
	StoreID      uuid.UUID     `json:"storeId"`
	CustomerID   uuid.UUID     `json:"customerId"`
	Status       domain.Status `json:"status"`
	Lines        []linePayload `json:"lines"`
	PickerID     string        `json:"pickerId,omitempty"`
	CourierID    string        `json:"courierId,omitempty"`
	CancelReason string        `json:"cancelReason,omitempty"`
	// What the ordered items cost, and what is charged for what was really picked (cents).
	SubtotalCents int64 `json:"subtotalCents"`
	ChargedCents  int64 `json:"chargedCents"`
}

type linePayload struct {
	ProductID uuid.UUID `json:"productId"`
	Ordered   int       `json:"ordered"`
	Picked    int       `json:"picked"`
	Short     bool      `json:"short,omitempty"`
	// Snapshots from catalog at checkout.
	Name           string `json:"name,omitempty"`
	UnitPriceCents int64  `json:"unitPriceCents"`
}

func orderEvent(eventType string, o *domain.Order, at time.Time) outbox.Event {
	p := orderPayload{
		OrderID: o.ID, StoreID: o.StoreID, CustomerID: o.CustomerID, Status: o.Status,
		PickerID: o.PickerID, CourierID: o.CourierID, CancelReason: o.CancelReason,
		SubtotalCents: o.SubtotalCents(), ChargedCents: o.ChargedCents(),
	}
	for _, l := range o.Lines {
		p.Lines = append(p.Lines, linePayload{ProductID: l.ProductID, Ordered: l.Ordered, Picked: l.Picked, Short: l.Short,
			Name: l.Name, UnitPriceCents: l.UnitPriceCents})
	}
	body, _ := json.Marshal(p) // plain structs: cannot fail
	return outbox.Event{
		ID:            uuid.New(),
		AggregateType: AggregateOrder,
		AggregateID:   o.ID.String(),
		EventType:     eventType,
		Payload:       body,
		CreatedAt:     at,
	}
}
