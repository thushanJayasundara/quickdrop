// Package outbox moves events from the outbox table to the message broker.
//
// Why an outbox: saving a stock change and sending a Kafka message are two different systems,
// so they cannot share one transaction. Instead, the change and its event row are saved in the
// SAME database transaction (see the postgres adapter), and this relay publishes the rows
// afterwards. Either both the change and the event exist, or neither does.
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
	AggregateType string // decides the topic, e.g. "StockItem" -> inventory.stock
	AggregateID   string // the Kafka key, e.g. "storeId:productId", keeps per-key order
	EventType     string // e.g. "StockCommitted"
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

// Store claims unpublished events. ProcessBatch must call publish with up to limit events and
// mark them published only if publish returned nil, all in one transaction. Rows being handled
// by another relay instance are skipped, so two instances never publish the same event at once.
type Store interface {
	ProcessOutboxBatch(ctx context.Context, limit int, publish func(context.Context, []Event) error) (int, error)
}

// Publisher sends events to the broker (Kafka in production, a fake in tests).
type Publisher interface {
	Publish(ctx context.Context, events []Event) error
}
