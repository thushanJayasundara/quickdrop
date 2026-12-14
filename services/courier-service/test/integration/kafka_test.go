//go:build integration

// End-to-end through a real Kafka (Testcontainers):
// fulfillment's OrderPacked in → order offered (CourierOffered) → courier accepts → CourierAssigned out,
// both through the outbox relay.
package integration

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"log/slog"
	"net"
	"os"
	"strconv"
	"sync"
	"testing"
	"time"

	kafkago "github.com/segmentio/kafka-go"
	tckafka "github.com/testcontainers/testcontainers-go/modules/kafka"

	kafkain "github.com/thushanJayasundara/quickdrop/services/courier-service/internal/adapters/in/kafka"
	kafkaout "github.com/thushanJayasundara/quickdrop/services/courier-service/internal/adapters/out/kafka"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/adapters/out/memory"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/app"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/domain"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/ids"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/outbox"
)

var brokers []string

const (
	ordersTopic   = "fulfillment.orders"
	dispatchTopic = "courier.dispatch"
	dlqTopic      = "fulfillment.orders.courier-service.dlq"
)

var vantaa1 = domain.Pickup{ID: "11111111-1111-1111-1111-111111111111", Name: "Vantaa-1",
	Point: domain.Point{Lat: 60.2925, Lng: 25.0440}}

func TestMain(m *testing.M) {
	ctx := context.Background()
	// The Testcontainers Kafka module (v0.45) starts the broker with Confluent's launch script,
	// so it needs Confluent's single-node image (same Kafka protocol as apache/kafka in compose).
	ctr, err := tckafka.Run(ctx, "confluentinc/confluent-local:7.5.0", tckafka.WithClusterID("courier-test"))
	if err != nil {
		fmt.Println("start kafka:", err)
		os.Exit(1)
	}
	if brokers, err = ctr.Brokers(ctx); err == nil {
		err = createTopics(brokers[0], ordersTopic, dispatchTopic, dlqTopic, "courier.locations")
	}
	if err != nil {
		fmt.Println("setup:", err)
		os.Exit(1)
	}
	code := m.Run()
	_ = ctr.Terminate(ctx)
	os.Exit(code)
}

// createTopics does what infra/kafka/create-topics.sh does in docker-compose.
func createTopics(broker string, topics ...string) error {
	conn, err := kafkago.Dial("tcp", broker)
	if err != nil {
		return err
	}
	defer conn.Close()
	controller, err := conn.Controller()
	if err != nil {
		return err
	}
	cc, err := kafkago.Dial("tcp", net.JoinHostPort(controller.Host, strconv.Itoa(controller.Port)))
	if err != nil {
		return err
	}
	defer cc.Close()
	var cfg []kafkago.TopicConfig
	for _, t := range topics {
		cfg = append(cfg, kafkago.TopicConfig{Topic: t, NumPartitions: 3, ReplicationFactor: 1})
	}
	return cc.CreateTopics(cfg...)
}

// outboxOf adapts the in-memory store's event list to an outbox.Store for the relay.
type outboxOf struct {
	mu    sync.Mutex
	store *memory.Store
	sent  int
}

func (o *outboxOf) ProcessOutboxBatch(ctx context.Context, limit int, publish func(context.Context, []outbox.Event) error) (int, error) {
	o.mu.Lock()
	defer o.mu.Unlock()
	pending := o.store.Events()[o.sent:]
	n := min(limit, len(pending))
	if n == 0 {
		return 0, nil
	}
	if err := publish(ctx, pending[:n]); err != nil {
		return 0, err
	}
	o.sent += n
	return n, nil
}

func envelope(eventType, orderID string, payload map[string]any) []byte {
	payload["orderId"] = orderID
	p, _ := json.Marshal(payload)
	b, _ := json.Marshal(map[string]any{"eventId": ids.New(), "eventType": eventType,
		"occurredAt": time.Now().UTC(), "aggregateId": orderID, "version": 1, "payload": json.RawMessage(p)})
	return b
}

// readOne waits for the first message on a topic (fresh group, from the start).
func readOne(t *testing.T, topic string, match func(kafkago.Message) bool) kafkago.Message {
	t.Helper()
	r := kafkago.NewReader(kafkago.ReaderConfig{Brokers: brokers, Topic: topic, GroupID: "test-" + ids.New(),
		StartOffset: kafkago.FirstOffset, MaxWait: 200 * time.Millisecond})
	defer r.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	for {
		m, err := r.ReadMessage(ctx)
		if err != nil {
			t.Fatalf("no matching message on %s: %v", topic, err)
		}
		if match(m) {
			return m
		}
	}
}

func TestOrderPackedInCourierAssignedOut(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	log := slog.New(slog.NewTextHandler(io.Discard, nil))

	store := memory.NewStore(vantaa1)
	svc := app.NewService(store, memory.NewPositions(), app.NoLocationStream{}, app.NoObserver{},
		app.DefaultConfig(), time.Now, ids.New, log)
	courier := ids.New()
	if _, err := svc.GoOnline(ctx, courier, "Aino", domain.VehicleBike); err != nil {
		t.Fatal(err)
	}
	if err := svc.UpdateLocation(ctx, courier, domain.Point{Lat: 60.2925, Lng: 25.0530}); err != nil {
		t.Fatal(err)
	}

	consumer := kafkain.NewConsumer(kafkain.Settings{Brokers: brokers, Topic: ordersTopic, GroupID: "courier-service",
		Attempts: 3, Backoff: 50 * time.Millisecond}, svc.HandleOrderEvent, log)
	go func() { _ = consumer.Run(ctx) }()
	pub := kafkaout.NewPublisher(brokers, map[string]string{app.AggregateDispatch: dispatchTopic})
	defer pub.Close()
	go func() { _ = outbox.NewRelay(&outboxOf{store: store}, pub, 100*time.Millisecond, 50, log).Run(ctx) }()

	// fulfillment says: order packed (twice, as Kafka may), plus one broken message
	order := ids.New()
	packed := envelope("OrderPacked", order, map[string]any{"storeId": vantaa1.ID, "status": "PACKED"})
	w := &kafkago.Writer{Addr: kafkago.TCP(brokers...), Topic: ordersTopic, Balancer: &kafkago.Hash{}}
	defer w.Close()
	if err := w.WriteMessages(ctx,
		kafkago.Message{Key: []byte(order), Value: packed},
		kafkago.Message{Key: []byte(order), Value: packed}, // redelivery
		kafkago.Message{Key: []byte(order), Value: []byte("{broken")},
	); err != nil {
		t.Fatal(err)
	}

	// CourierOffered arrives on courier.dispatch, keyed by the order id, with the pay and the trip
	offered := readEvent(t, order, app.EventCourierOffered)
	if offered.Payload.OfferedTo != courier || offered.Payload.PayCents < 300 || offered.Payload.TripMeters == 0 {
		t.Fatalf("offer event = %+v", offered)
	}

	// the broken message is parked with its reason
	dead := readOne(t, dlqTopic, func(m kafkago.Message) bool { return string(m.Key) == order })
	if string(dead.Value) != "{broken" {
		t.Fatalf("dlq value = %s", dead.Value)
	}

	// the duplicate did not create a second assignment or offer
	time.Sleep(time.Second)
	if n := len(store.Events()); n != 1 {
		t.Fatalf("outbox has %d events, want 1 (one offer)", n)
	}

	// the courier accepts: CourierAssigned follows, exactly as in auto mode
	v, err := svc.CurrentOffer(ctx, courier)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := svc.AcceptOffer(ctx, courier, v.Assignment.ID); err != nil {
		t.Fatal(err)
	}
	assigned := readEvent(t, order, app.EventCourierAssigned)
	if assigned.Payload.CourierID != courier || assigned.Payload.ETASeconds == 0 ||
		assigned.Payload.PayCents != offered.Payload.PayCents {
		t.Fatalf("assigned event = %+v", assigned)
	}
}

type dispatchEnvelope struct {
	EventType string `json:"eventType"`
	Payload   struct {
		CourierID  string `json:"courierId"`
		ETASeconds int    `json:"etaSeconds"`
		OfferedTo  string `json:"offeredTo"`
		PayCents   int64  `json:"payCents"`
		TripMeters int    `json:"tripMeters"`
	} `json:"payload"`
}

// readEvent waits for the dispatch event of this type for this order.
func readEvent(t *testing.T, order, eventType string) dispatchEnvelope {
	t.Helper()
	var env dispatchEnvelope
	readOne(t, dispatchTopic, func(m kafkago.Message) bool {
		if string(m.Key) != order {
			return false
		}
		env = dispatchEnvelope{}
		_ = json.Unmarshal(m.Value, &env)
		return env.EventType == eventType
	})
	return env
}

func TestLiveLocationsAreStreamed(t *testing.T) {
	stream := kafkaout.NewLocationStream(brokers, "courier.locations", slog.New(slog.NewTextHandler(io.Discard, nil)))
	courier := ids.New()
	if err := stream.Publish(context.Background(), courier, domain.Point{Lat: 60.29, Lng: 25.05}, time.Now()); err != nil {
		t.Fatal(err)
	}
	_ = stream.Close() // flushes the async writer

	m := readOne(t, "courier.locations", func(m kafkago.Message) bool { return string(m.Key) == courier })
	var env struct {
		EventType string `json:"eventType"`
		Payload   struct {
			Lat float64 `json:"lat"`
		} `json:"payload"`
	}
	_ = json.Unmarshal(m.Value, &env)
	if env.EventType != kafkaout.EventCourierLocationUpdated || env.Payload.Lat != 60.29 {
		t.Fatalf("location event = %s", m.Value)
	}
}
