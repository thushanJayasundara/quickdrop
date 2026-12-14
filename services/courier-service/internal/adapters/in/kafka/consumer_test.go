package kafka

import (
	"context"
	"errors"
	"io"
	"log/slog"
	"sync"
	"testing"
	"time"

	kafkago "github.com/segmentio/kafka-go"

	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/app"
)

// fakeReader serves a fixed list of messages, then blocks until the test stops the consumer.
type fakeReader struct {
	mu        sync.Mutex
	msgs      []kafkago.Message
	committed []int64
	done      chan struct{}
}

func (r *fakeReader) FetchMessage(ctx context.Context) (kafkago.Message, error) {
	r.mu.Lock()
	if len(r.msgs) > 0 {
		m := r.msgs[0]
		r.msgs = r.msgs[1:]
		r.mu.Unlock()
		return m, nil
	}
	r.mu.Unlock()
	close(r.done) // everything was fetched
	<-ctx.Done()
	return kafkago.Message{}, ctx.Err()
}

func (r *fakeReader) CommitMessages(_ context.Context, msgs ...kafkago.Message) error {
	r.mu.Lock()
	defer r.mu.Unlock()
	for _, m := range msgs {
		r.committed = append(r.committed, m.Offset)
	}
	return nil
}

func (r *fakeReader) Close() error { return nil }

type fakeWriter struct {
	mu   sync.Mutex
	msgs []kafkago.Message
}

func (w *fakeWriter) WriteMessages(_ context.Context, msgs ...kafkago.Message) error {
	w.mu.Lock()
	defer w.mu.Unlock()
	w.msgs = append(w.msgs, msgs...)
	return nil
}

func (w *fakeWriter) Close() error { return nil }

const packed = `{"eventId":"0d4f1a2b-3c4d-4e5f-8a9b-0c1d2e3f4a5b","eventType":"OrderPacked",` +
	`"aggregateId":"7a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d","version":1,` +
	`"payload":{"orderId":"7a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d","storeId":"11111111-1111-1111-1111-111111111111","status":"PACKED"}}`

// run feeds the messages through a consumer and returns what the handler saw and the DLQ got.
func run(t *testing.T, handle Handler, values ...string) (*fakeReader, *fakeWriter) {
	t.Helper()
	r := &fakeReader{done: make(chan struct{})}
	for i, v := range values {
		r.msgs = append(r.msgs, kafkago.Message{Topic: "fulfillment.orders", Offset: int64(i), Value: []byte(v)})
	}
	w := &fakeWriter{}
	c := newConsumer(Settings{Topic: "fulfillment.orders", GroupID: "courier-service", Attempts: 3, Backoff: time.Millisecond},
		r, w, handle, slog.New(slog.NewTextHandler(io.Discard, nil)))

	ctx, cancel := context.WithCancel(context.Background())
	stopped := make(chan struct{})
	go func() { _ = c.Run(ctx); close(stopped) }()
	<-r.done
	cancel()
	<-stopped
	return r, w
}

func TestDecodesTheFulfillmentEnvelope(t *testing.T) {
	var got app.OrderEvent
	r, w := run(t, func(_ context.Context, e app.OrderEvent) (string, error) { got = e; return "dispatched", nil }, packed)

	want := app.OrderEvent{EventID: "0d4f1a2b-3c4d-4e5f-8a9b-0c1d2e3f4a5b", EventType: "OrderPacked",
		OrderID: "7a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d", StoreID: "11111111-1111-1111-1111-111111111111"}
	if got != want {
		t.Fatalf("decoded %+v\nwant    %+v", got, want)
	}
	if len(r.committed) != 1 || len(w.msgs) != 0 {
		t.Fatalf("committed %v, dlq %d", r.committed, len(w.msgs))
	}
}

func TestBrokenMessageGoesStraightToTheDLQ(t *testing.T) {
	calls := 0
	r, w := run(t, func(context.Context, app.OrderEvent) (string, error) { calls++; return "", nil }, `not json`, packed)

	if calls != 1 { // only the good message reached the handler
		t.Fatalf("handler called %d times, want 1", calls)
	}
	if len(w.msgs) != 1 || string(w.msgs[0].Value) != "not json" || header(w.msgs[0], "dlq.attempts") != "1" {
		t.Fatalf("dlq = %+v", w.msgs)
	}
	if len(r.committed) != 2 {
		t.Fatalf("both offsets must be committed, got %v", r.committed)
	}
}

func TestTemporaryErrorsAreRetriedThenParked(t *testing.T) {
	calls := 0
	_, w := run(t, func(context.Context, app.OrderEvent) (string, error) {
		calls++
		return "", errors.New("database restarting")
	}, packed)

	if calls != 3 || len(w.msgs) != 1 || header(w.msgs[0], "dlq.attempts") != "3" {
		t.Fatalf("calls %d, dlq %d", calls, len(w.msgs))
	}
	if header(w.msgs[0], "dlq.original") != "fulfillment.orders-0@0" {
		t.Fatalf("original = %q", header(w.msgs[0], "dlq.original"))
	}
}

func TestARecoveredErrorIsNotParked(t *testing.T) {
	calls := 0
	_, w := run(t, func(context.Context, app.OrderEvent) (string, error) {
		calls++
		if calls < 2 {
			return "", errors.New("blip")
		}
		return "dispatched", nil
	}, packed)

	if calls != 2 || len(w.msgs) != 0 {
		t.Fatalf("calls %d, dlq %d", calls, len(w.msgs))
	}
}

func TestPermanentErrorsAreNotRetried(t *testing.T) {
	calls := 0
	_, w := run(t, func(context.Context, app.OrderEvent) (string, error) {
		calls++
		return "", errors.Join(app.ErrPermanent, errors.New("unknown store"))
	}, packed)

	if calls != 1 || len(w.msgs) != 1 {
		t.Fatalf("calls %d, dlq %d", calls, len(w.msgs))
	}
}

func header(m kafkago.Message, key string) string {
	for _, h := range m.Headers {
		if h.Key == key {
			return string(h.Value)
		}
	}
	return ""
}

func TestDecodesARestaurantEnvelopeWithItsPickup(t *testing.T) {
	accepted := []byte(`{"eventId":"0d4f1a2b-3c4d-4e5f-8a9b-0c1d2e3f4a5b","eventType":"OrderAccepted",
		"aggregateId":"7a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d","occurredAt":"2026-12-07T10:00:00Z","version":1,
		"payload":{"orderId":"7a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d","orderType":"RESTAURANT",
		"pickup":{"id":"bee00000-0000-4000-8000-000000000001","name":"Kuja Burger","lat":60.2941,"lng":25.0412}}}`)
	e, err := decode(accepted)
	if err != nil || e.Pickup == nil || e.Pickup.Name != "Kuja Burger" || e.Pickup.Point.Lat != 60.2941 {
		t.Fatalf("decoded %+v, %v", e, err)
	}
	cancelled := []byte(`{"eventId":"0d4f1a2b-3c4d-4e5f-8a9b-0c1d2e3f4a5b","eventType":"OrderCancelled",
		"aggregateId":"7a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d","payload":{"reason":"out of buns"}}`)
	if e, _ := decode(cancelled); e.CancelReason != "out of buns" || e.OrderID == "" {
		t.Fatalf("order-service's reason field: %+v", e)
	}
	if _, err := decode([]byte(`{"eventId":"x","eventType":"OrderAccepted","payload":{"pickup":{"id":"p","lat":95,"lng":25}}}`)); err == nil {
		t.Fatal("a pickup off the planet must be refused")
	}
}

func TestDecodesTheCustomersDoorForThePay(t *testing.T) {
	withDoor := []byte(`{"eventId":"0d4f1a2b-3c4d-4e5f-8a9b-0c1d2e3f4a5b","eventType":"OrderAccepted",
		"aggregateId":"7a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d","payload":{"orderType":"RESTAURANT",
		"pickup":{"id":"bee00000-0000-4000-8000-000000000001","name":"Kuja Burger","lat":60.2941,"lng":25.0412},
		"dropoff":{"lat":60.3101,"lng":25.0333}}}`)
	e, err := decode(withDoor)
	if err != nil || e.Dropoff == nil || e.Dropoff.Lat != 60.3101 {
		t.Fatalf("decoded %+v, %v", e, err)
	}
	// a broken door only costs the pay estimate, never the delivery
	broken := []byte(`{"eventId":"x","eventType":"OrderAccepted","payload":{"pickup":{"id":"p","lat":60.29,"lng":25.04},
		"dropoff":{"lat":0,"lng":0}}}`)
	if e, err := decode(broken); err != nil || e.Dropoff != nil || e.Pickup == nil {
		t.Fatalf("broken dropoff: %+v, %v", e, err)
	}
}
