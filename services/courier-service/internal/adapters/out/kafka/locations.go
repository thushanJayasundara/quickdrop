package kafka

import (
	"context"
	"encoding/json"
	"log/slog"
	"time"

	kafkago "github.com/segmentio/kafka-go"

	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/app"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/domain"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/ids"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/outbox"
)

// EventCourierLocationUpdated is the only event on courier.locations.
const EventCourierLocationUpdated = "CourierLocationUpdated"

// LocationStream implements app.LocationStream on the courier.locations topic.
//
// Different trade-off from the outbox on purpose: positions are many, short-lived and
// replaced every few seconds. So no database row, no waiting for Kafka (Async), and one
// broker ack is enough. A lost position costs nothing; a slow location API would.
type LocationStream struct {
	w *kafkago.Writer
}

var _ app.LocationStream = (*LocationStream)(nil)

func NewLocationStream(brokers []string, topic string, log *slog.Logger) *LocationStream {
	return &LocationStream{w: &kafkago.Writer{
		Addr:                   kafkago.TCP(brokers...),
		Topic:                  topic,
		Balancer:               &kafkago.Hash{}, // key = courier id: one courier's positions stay in order
		RequiredAcks:           kafkago.RequireOne,
		AllowAutoTopicCreation: false,
		Async:                  true,
		BatchTimeout:           50 * time.Millisecond,
		Completion: func(msgs []kafkago.Message, err error) {
			if err != nil {
				log.Warn("live locations dropped", "count", len(msgs), "err", err)
			}
		},
	}}
}

type locationPayload struct {
	CourierID string    `json:"courierId"`
	Lat       float64   `json:"lat"`
	Lng       float64   `json:"lng"`
	At        time.Time `json:"at"`
}

// Publish queues the position and returns at once (Async writer).
func (s *LocationStream) Publish(ctx context.Context, courierID string, p domain.Point, at time.Time) error {
	body, _ := json.Marshal(locationPayload{CourierID: courierID, Lat: p.Lat, Lng: p.Lng, At: at.UTC()})
	e := outbox.Event{ID: ids.New(), AggregateID: courierID, EventType: EventCourierLocationUpdated, Payload: body, CreatedAt: at}
	value, err := e.Envelope()
	if err != nil {
		return err
	}
	return s.w.WriteMessages(ctx, kafkago.Message{
		Key: []byte(courierID), Value: value,
		Headers: []kafkago.Header{{Key: "eventType", Value: []byte(EventCourierLocationUpdated)}},
	})
}

func (s *LocationStream) Close() error { return s.w.Close() }
