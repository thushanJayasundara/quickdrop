package app

import (
	"encoding/json"
	"time"

	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/domain"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/outbox"
)

// Event types on the courier.dispatch topic (key = order id).
const (
	EventCourierAssigned   = "CourierAssigned"
	EventCourierArrived    = "CourierArrived"
	EventDeliveryCompleted = "DeliveryCompleted"
	EventDispatchCancelled = "DispatchCancelled"
)

// AggregateDispatch routes events to the courier.dispatch topic.
const AggregateDispatch = "Dispatch"

// dispatchPayload is the body of every dispatch event: one shape keeps consumers simple.
type dispatchPayload struct {
	AssignmentID   string                  `json:"assignmentId"`
	OrderID        string                  `json:"orderId"`
	OrderType      domain.OrderType        `json:"orderType"`
	PickupID       string                  `json:"pickupId"`
	Status         domain.AssignmentStatus `json:"status"`
	CourierID      string                  `json:"courierId,omitempty"`
	DistanceMeters int                     `json:"distanceMeters,omitempty"`
	ETASeconds     int                     `json:"etaSeconds,omitempty"`
	CancelReason   string                  `json:"cancelReason,omitempty"`
}

func dispatchEvent(id, eventType string, a *domain.Assignment, at time.Time) outbox.Event {
	body, _ := json.Marshal(dispatchPayload{ // plain struct: cannot fail
		AssignmentID: a.ID, OrderID: a.OrderID, OrderType: a.OrderType, PickupID: a.PickupID,
		Status: a.Status, CourierID: a.CourierID, DistanceMeters: a.DistanceMeters,
		ETASeconds: a.ETASeconds, CancelReason: a.CancelReason,
	})
	return outbox.Event{
		ID: id, AggregateType: AggregateDispatch, AggregateID: a.OrderID,
		EventType: eventType, Payload: body, CreatedAt: at,
	}
}
