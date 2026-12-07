// Package kafka publishes to Kafka (segmentio/kafka-go): outbox events (reliable) and live
// courier positions (best effort).
package kafka

import (
	"context"
	"fmt"
	"time"

	kafkago "github.com/segmentio/kafka-go"

	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/outbox"
)

// Publisher implements outbox.Publisher.
type Publisher struct {
	w      *kafkago.Writer
	topics map[string]string // aggregate type -> topic
}

var _ outbox.Publisher = (*Publisher)(nil)

// NewPublisher connects to the brokers. topics maps an aggregate type to its topic,
// e.g. {"Dispatch": "courier.dispatch"}.
func NewPublisher(brokers []string, topics map[string]string) *Publisher {
	return &Publisher{
		w: &kafkago.Writer{
			Addr: kafkago.TCP(brokers...),
			// Hash on the key (order id): all events of one order go to one partition, in order.
			Balancer: &kafkago.Hash{},
			// Wait until all in-sync replicas have the message before we mark it published.
			RequiredAcks: kafkago.RequireAll,
			// Topics are created by infra/kafka/create-topics.sh, never by accident here.
			AllowAutoTopicCreation: false,
			BatchTimeout:           10 * time.Millisecond, // the relay already batches
		},
		topics: topics,
	}
}

// Publish sends the events and returns only when Kafka has accepted all of them.
func (p *Publisher) Publish(ctx context.Context, events []outbox.Event) error {
	msgs := make([]kafkago.Message, 0, len(events))
	for _, e := range events {
		topic, ok := p.topics[e.AggregateType]
		if !ok {
			return fmt.Errorf("no topic for aggregate type %q", e.AggregateType)
		}
		value, err := e.Envelope()
		if err != nil {
			return err
		}
		msgs = append(msgs, kafkago.Message{
			Topic: topic,
			Key:   []byte(e.AggregateID),
			Value: value,
			Headers: []kafkago.Header{
				{Key: "eventType", Value: []byte(e.EventType)},
				{Key: "eventId", Value: []byte(e.ID)},
			},
		})
	}
	return p.w.WriteMessages(ctx, msgs...)
}

// Close flushes and closes the connection. Called on shutdown.
func (p *Publisher) Close() error { return p.w.Close() }
