// Package telemetry defines the service's Prometheus metrics, scraped from GET /metrics.
// Grafana (infra/observability) turns them into dashboards and alerts.
package telemetry

import (
	"context"
	"time"

	"github.com/prometheus/client_golang/prometheus"
	"github.com/prometheus/client_golang/prometheus/promauto"
	"google.golang.org/grpc"
	"google.golang.org/grpc/status"

	"github.com/thushanJayasundara/quickdrop/services/inventory-service/internal/outbox"
)

var (
	// GRPCDuration answers "how fast is each RPC, and how often does it fail?"
	GRPCDuration = promauto.NewHistogramVec(prometheus.HistogramOpts{
		Name:    "inventory_grpc_request_duration_seconds",
		Help:    "gRPC request duration by method and status code.",
		Buckets: []float64{.001, .0025, .005, .01, .025, .05, .1, .25, .5, 1},
	}, []string{"method", "code"})

	// Reservations is the key business signal: a rising "insufficient_stock" rate means
	// customers are seeing "out of stock", so replenishment is behind.
	Reservations = promauto.NewCounterVec(prometheus.CounterOpts{
		Name: "inventory_reservations_total",
		Help: "Reservation attempts by result: reserved, insufficient_stock, rejected, error.",
	}, []string{"result"})

	// ReservationsExpired counts orders that were never packed in time.
	ReservationsExpired = promauto.NewCounter(prometheus.CounterOpts{
		Name: "inventory_reservations_expired_total",
		Help: "Reservations released by the timeout job.",
	})

	// LotsNearExpiryReported counts LotNearExpiry events: food that catalog can still mark down.
	LotsNearExpiryReported = promauto.NewCounter(prometheus.CounterOpts{
		Name: "inventory_lots_near_expiry_reported_total",
		Help: "Lots reported as close to their expiry date (LotNearExpiry events).",
	})

	// OutboxPublished and OutboxFailures show whether events are reaching Kafka.
	OutboxPublished = promauto.NewCounter(prometheus.CounterOpts{
		Name: "inventory_outbox_published_total",
		Help: "Events published from the outbox to Kafka.",
	})
	OutboxFailures = promauto.NewCounter(prometheus.CounterOpts{
		Name: "inventory_outbox_publish_failures_total",
		Help: "Failed publish attempts (events stay in the outbox and are retried).",
	})
)

// UnaryServerInterceptor times every gRPC call.
func UnaryServerInterceptor() grpc.UnaryServerInterceptor {
	return func(ctx context.Context, req any, info *grpc.UnaryServerInfo, handler grpc.UnaryHandler) (any, error) {
		start := time.Now()
		resp, err := handler(ctx, req)
		GRPCDuration.WithLabelValues(info.FullMethod, status.Code(err).String()).Observe(time.Since(start).Seconds())
		return resp, err
	}
}

// CountingPublisher wraps a publisher and counts what it sends. A decorator: the outbox
// package itself stays free of metrics code.
type CountingPublisher struct {
	Next outbox.Publisher
}

// Publish forwards to the real publisher and records the result.
func (c CountingPublisher) Publish(ctx context.Context, events []outbox.Event) error {
	if err := c.Next.Publish(ctx, events); err != nil {
		OutboxFailures.Inc()
		return err
	}
	OutboxPublished.Add(float64(len(events)))
	return nil
}
