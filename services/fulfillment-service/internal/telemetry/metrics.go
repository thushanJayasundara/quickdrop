// Package telemetry defines the service's Prometheus metrics, scraped from GET /metrics.
package telemetry

import (
	"context"
	"net/http"
	"strconv"
	"time"

	"github.com/prometheus/client_golang/prometheus"
	"github.com/prometheus/client_golang/prometheus/promauto"
	"google.golang.org/grpc"
	"google.golang.org/grpc/status"

	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/outbox"
)

var (
	// HTTPDuration: how fast is each endpoint for customers and pickers, and how often does it fail?
	HTTPDuration = promauto.NewHistogramVec(prometheus.HistogramOpts{
		Name:    "fulfillment_http_request_duration_seconds",
		Help:    "HTTP request duration by route and status code.",
		Buckets: []float64{.005, .01, .025, .05, .1, .25, .5, 1, 2.5},
	}, []string{"route", "code"})

	// InventoryCalls: the health of the service we depend on, seen from our side.
	// One observation per attempt, so retries are visible as extra UNAVAILABLE samples.
	InventoryCalls = promauto.NewHistogramVec(prometheus.HistogramOpts{
		Name:    "fulfillment_inventory_call_duration_seconds",
		Help:    "gRPC calls to inventory-service by method and status code (one per attempt).",
		Buckets: []float64{.001, .0025, .005, .01, .025, .05, .1, .25, .5, 1, 2},
	}, []string{"method", "code"})

	// OrderEvents is the business signal: placed vs packed vs cancelled per minute.
	// Counted when the event reaches Kafka, so it also proves the outbox is moving.
	OrderEvents = promauto.NewCounterVec(prometheus.CounterOpts{
		Name: "fulfillment_order_events_total",
		Help: "Order events published to Kafka, by event type (OrderPlaced, OrderPacked, ...).",
	}, []string{"event"})

	// OutboxFailures shows events stuck because Kafka is unreachable (they are retried).
	OutboxFailures = promauto.NewCounter(prometheus.CounterOpts{
		Name: "fulfillment_outbox_publish_failures_total",
		Help: "Failed publish attempts (events stay in the outbox and are retried).",
	})
)

// HTTPMiddleware times every request. It wraps the router, so r.Pattern ("POST
// /api/fulfillment/orders/{orderId}/pack") is known after the call: one label per route,
// not one per order id, which keeps the number of time series small.
func HTTPMiddleware(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		start := time.Now()
		rec := &statusRecorder{ResponseWriter: w, code: http.StatusOK}
		next.ServeHTTP(rec, r)
		route := r.Pattern
		if route == "" {
			route = "unmatched"
		}
		HTTPDuration.WithLabelValues(route, strconv.Itoa(rec.code)).Observe(time.Since(start).Seconds())
	})
}

type statusRecorder struct {
	http.ResponseWriter
	code int
}

func (s *statusRecorder) WriteHeader(code int) {
	s.code = code
	s.ResponseWriter.WriteHeader(code)
}

// InventoryClientInterceptor times every outgoing gRPC attempt to inventory.
func InventoryClientInterceptor() grpc.UnaryClientInterceptor {
	return func(ctx context.Context, method string, req, reply any, cc *grpc.ClientConn,
		invoker grpc.UnaryInvoker, opts ...grpc.CallOption) error {
		start := time.Now()
		err := invoker(ctx, method, req, reply, cc, opts...)
		InventoryCalls.WithLabelValues(method, status.Code(err).String()).Observe(time.Since(start).Seconds())
		return err
	}
}

// CountingPublisher wraps the Kafka publisher and counts what it sends (a decorator:
// the outbox package stays free of metrics code).
type CountingPublisher struct {
	Next outbox.Publisher
}

// Publish forwards to the real publisher and records the result.
func (c CountingPublisher) Publish(ctx context.Context, events []outbox.Event) error {
	if err := c.Next.Publish(ctx, events); err != nil {
		OutboxFailures.Inc()
		return err
	}
	for _, e := range events {
		OrderEvents.WithLabelValues(e.EventType).Inc()
	}
	return nil
}
