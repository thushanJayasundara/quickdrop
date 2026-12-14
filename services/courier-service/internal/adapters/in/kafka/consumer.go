// Package kafka consumes order events (fulfillment.orders, restaurant.orders) and hands each one
// to the application.
//
// Delivery guarantee: AT LEAST ONCE. The offset is committed only after the message was
// handled (or parked in the dead-letter topic). A crash replays it; the handler is idempotent.
package kafka

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"strconv"
	"time"

	kafkago "github.com/segmentio/kafka-go"

	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/app"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/domain"
)

// Handler is app.Service.HandleOrderEvent or HandleRestaurantEvent.
type Handler func(ctx context.Context, e app.OrderEvent) (string, error)

// Settings for the consumer. DLQ topic = <topic>.<group>.dlq, like catalog-service.
type Settings struct {
	Brokers  []string
	Topic    string        // fulfillment.orders or restaurant.orders
	GroupID  string        // courier-service
	Attempts int           // tries per message before the DLQ
	Backoff  time.Duration // doubled after each failed try
}

func (s Settings) DLQTopic() string { return s.Topic + "." + s.GroupID + ".dlq" }

// reader and writer are the parts of kafka-go we use, so tests can replace them.
type reader interface {
	FetchMessage(ctx context.Context) (kafkago.Message, error)
	CommitMessages(ctx context.Context, msgs ...kafkago.Message) error
	Close() error
}

type writer interface {
	WriteMessages(ctx context.Context, msgs ...kafkago.Message) error
	Close() error
}

// Consumer reads one topic in a consumer group.
type Consumer struct {
	settings Settings
	r        reader
	dlq      writer
	handle   Handler
	log      *slog.Logger
	// OnDeadLetter is called for every message parked in the DLQ (metrics). Optional.
	OnDeadLetter func()
}

func NewConsumer(s Settings, handle Handler, log *slog.Logger) *Consumer {
	r := kafkago.NewReader(kafkago.ReaderConfig{
		Brokers:     s.Brokers,
		GroupID:     s.GroupID, // own group: courier-service sees every order event
		Topic:       s.Topic,
		StartOffset: kafkago.FirstOffset, // a new group reads from the start
		MinBytes:    1,
		MaxBytes:    10e6,
		MaxWait:     500 * time.Millisecond,
	})
	dlq := &kafkago.Writer{
		Addr:                   kafkago.TCP(s.Brokers...),
		Topic:                  s.DLQTopic(),
		Balancer:               &kafkago.Hash{},
		RequiredAcks:           kafkago.RequireAll,
		AllowAutoTopicCreation: false,
	}
	return newConsumer(s, r, dlq, handle, log)
}

func newConsumer(s Settings, r reader, dlq writer, handle Handler, log *slog.Logger) *Consumer {
	if s.Attempts < 1 {
		s.Attempts = 3
	}
	if s.Backoff <= 0 {
		s.Backoff = 200 * time.Millisecond
	}
	return &Consumer{settings: s, r: r, dlq: dlq, handle: handle, log: log, OnDeadLetter: func() {}}
}

// Run blocks until ctx is cancelled. Start it as a goroutine from main.go.
func (c *Consumer) Run(ctx context.Context) error {
	c.log.Info("consuming", "topic", c.settings.Topic, "group", c.settings.GroupID)
	defer func() {
		_ = c.r.Close() // leaves the group now, so Kafka gives the partitions to others at once
		_ = c.dlq.Close()
	}()
	for {
		m, err := c.r.FetchMessage(ctx)
		if ctx.Err() != nil {
			return nil
		}
		if err != nil {
			c.log.Warn("fetch failed, retrying", "err", err)
			sleep(ctx, time.Second)
			continue
		}
		if err := c.process(ctx, m); err != nil {
			return nil // only when shutting down mid-message: not committed, replayed later
		}
		if err := c.r.CommitMessages(ctx, m); err != nil && ctx.Err() == nil {
			c.log.Warn("commit failed: the message may be handled again (harmless, idempotent)", "err", err)
		}
	}
}

// process handles one message: retry what can be fixed by waiting, park the rest in the DLQ.
// It returns an error only if ctx was cancelled before the message was safe.
func (c *Consumer) process(ctx context.Context, m kafkago.Message) error {
	e, err := decode(m.Value)
	if err != nil {
		return c.deadLetter(ctx, m, fmt.Errorf("%w: %w", app.ErrPermanent, err), 1)
	}
	delay := c.settings.Backoff
	for attempt := 1; ; attempt++ {
		outcome, err := c.handle(ctx, e)
		if err == nil {
			c.log.Debug("order event handled", "type", e.EventType, "order", e.OrderID, "outcome", outcome)
			return nil
		}
		if ctx.Err() != nil {
			return ctx.Err()
		}
		if errors.Is(err, app.ErrPermanent) || attempt >= c.settings.Attempts {
			return c.deadLetter(ctx, m, err, attempt)
		}
		c.log.Warn("order event failed, retrying", "type", e.EventType, "order", e.OrderID,
			"attempt", attempt, "retry_in", delay, "err", err)
		if !sleep(ctx, delay) {
			return ctx.Err()
		}
		delay *= 2
	}
}

// deadLetter parks the message with the reason in headers, so one bad message never blocks
// the ones behind it. It keeps trying until the DLQ accepts it: the offset may only be
// committed once the message is safe somewhere.
func (c *Consumer) deadLetter(ctx context.Context, m kafkago.Message, cause error, attempts int) error {
	c.log.Error("sending order event to the dead-letter topic", "topic", c.settings.DLQTopic(),
		"partition", m.Partition, "offset", m.Offset, "attempts", attempts, "err", cause)
	out := kafkago.Message{
		Key:   m.Key,
		Value: m.Value,
		Headers: []kafkago.Header{
			{Key: "dlq.error", Value: []byte(cause.Error())},
			{Key: "dlq.original", Value: []byte(fmt.Sprintf("%s-%d@%d", m.Topic, m.Partition, m.Offset))},
			{Key: "dlq.attempts", Value: []byte(strconv.Itoa(attempts))},
		},
	}
	for {
		err := c.dlq.WriteMessages(ctx, out)
		if err == nil {
			c.OnDeadLetter()
			return nil
		}
		c.log.Error("dead-letter topic unavailable, retrying", "err", err)
		if !sleep(ctx, time.Second) {
			return ctx.Err()
		}
	}
}

// envelope is the event shape every quickdrop service publishes (docs/architecture.md §3).
type envelope struct {
	EventID     string          `json:"eventId"`
	EventType   string          `json:"eventType"`
	AggregateID string          `json:"aggregateId"`
	Payload     json.RawMessage `json:"payload"`
}

// orderPayload: only the fields courier-service needs from the order events.
type orderPayload struct {
	OrderID      string `json:"orderId"`
	StoreID      string `json:"storeId"`
	CourierID    string `json:"courierId"`
	CancelReason string `json:"cancelReason"`
	Reason       string `json:"reason"` // order-service's name for it
	Pickup       *struct {
		ID   string  `json:"id"`
		Name string  `json:"name"`
		Lat  float64 `json:"lat"`
		Lng  float64 `json:"lng"`
	} `json:"pickup"` // restaurant.orders OrderAccepted
	Dropoff *struct {
		Lat float64 `json:"lat"`
		Lng float64 `json:"lng"`
	} `json:"dropoff"` // restaurant.orders OrderAccepted: the customer's door
}

func decode(value []byte) (app.OrderEvent, error) {
	var env envelope
	if err := json.Unmarshal(value, &env); err != nil {
		return app.OrderEvent{}, fmt.Errorf("not an event envelope: %w", err)
	}
	if env.EventID == "" || env.EventType == "" {
		return app.OrderEvent{}, errors.New("envelope without eventId or eventType")
	}
	var p orderPayload
	if len(env.Payload) > 0 {
		if err := json.Unmarshal(env.Payload, &p); err != nil {
			return app.OrderEvent{}, fmt.Errorf("bad payload: %w", err)
		}
	}
	if p.OrderID == "" {
		p.OrderID = env.AggregateID // the key is the order id too
	}
	e := app.OrderEvent{EventID: env.EventID, EventType: env.EventType, OrderID: p.OrderID,
		StoreID: p.StoreID, CourierID: p.CourierID, CancelReason: p.CancelReason}
	if e.CancelReason == "" {
		e.CancelReason = p.Reason
	}
	if p.Pickup != nil {
		point, err := domain.NewPoint(p.Pickup.Lat, p.Pickup.Lng)
		if err != nil {
			return app.OrderEvent{}, fmt.Errorf("bad pickup location: %w", err)
		}
		e.Pickup = &domain.Pickup{ID: p.Pickup.ID, Name: p.Pickup.Name, Point: point}
	}
	if p.Dropoff != nil {
		// Only used for the courier's pay estimate: a broken address must not stop the delivery.
		if point, err := domain.NewPoint(p.Dropoff.Lat, p.Dropoff.Lng); err == nil {
			e.Dropoff = &point
		}
	}
	return e, nil
}

// sleep waits d or until ctx is cancelled; false means cancelled.
func sleep(ctx context.Context, d time.Duration) bool {
	t := time.NewTimer(d)
	defer t.Stop()
	select {
	case <-ctx.Done():
		return false
	case <-t.C:
		return true
	}
}
