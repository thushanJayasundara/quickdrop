// Package outbox describes the events courier-service saves in its outbox table.
//
// The delivery change and its event row are saved in the SAME database transaction;
// a relay publishes the rows to Kafka afterwards. Either both exist, or neither does.
package outbox

import (
	"encoding/json"
	"time"
)

// Event is one row of the outbox table.
type Event struct {
	ID            string
	AggregateType string // decides the topic: "Dispatch" -> courier.dispatch
	AggregateID   string // the Kafka key (order id): all events of one order stay in order
	EventType     string // e.g. "CourierAssigned"
	Payload       json.RawMessage
	CreatedAt     time.Time
}

// Envelope is the JSON every quickdrop service puts on Kafka (docs/architecture.md, section 3).
func (e Event) Envelope() ([]byte, error) {
	return json.Marshal(struct {
		EventID     string          `json:"eventId"`
		EventType   string          `json:"eventType"`
		OccurredAt  time.Time       `json:"occurredAt"`
		AggregateID string          `json:"aggregateId"`
		Version     int             `json:"version"`
		Payload     json.RawMessage `json:"payload"`
	}{e.ID, e.EventType, e.CreatedAt.UTC(), e.AggregateID, 1, e.Payload})
}
