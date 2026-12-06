// Package outbox describes the events fulfillment saves in its outbox table.
//
// Why an outbox: saving an order and sending a Kafka message are two different systems,
// so they cannot share one transaction. The order change and its event row are saved in the
// SAME database transaction, and a relay (F5) publishes the rows afterwards.
// Either both the change and the event exist, or neither does.
package outbox

import (
	"context"
	"encoding/json"
	"time"

	"github.com/google/uuid"
)

// Event is one row of the outbox table.
type Event struct {
	ID            uuid.UUID
	AggregateType string // decides the topic: "Order" -> fulfillment.orders
	AggregateID   string // the Kafka key (order id), keeps all events of one order in order
	EventType     string // e.g. "OrderPacked"
	Payload       json.RawMessage
	CreatedAt     time.Time
}

// Envelope is the JSON every quickdrop service puts on Kafka (docs/architecture.md, section 3).
// eventId lets consumers drop duplicates, because delivery is at-least-once.
func (e Event) Envelope() ([]byte, error) {
	return json.Marshal(struct {
		EventID     string          `json:"eventId"`
		EventType   string          `json:"eventType"`
		OccurredAt  time.Time       `json:"occurredAt"`
		AggregateID string          `json:"aggregateId"`
		Version     int             `json:"version"`
		Payload     json.RawMessage `json:"payload"`
	}{e.ID.String(), e.EventType, e.CreatedAt.UTC(), e.AggregateID, 1, e.Payload})
}

// Store claims unpublished events (implemented by the postgres adapter in F5).
type Store interface {
	ProcessOutboxBatch(ctx context.Context, limit int, publish func(context.Context, []Event) error) (int, error)
}

// Publisher sends events to the broker (Kafka in production, a fake in tests).
type Publisher interface {
	Publish(ctx context.Context, events []Event) error
}
