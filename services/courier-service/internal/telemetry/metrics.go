// Package telemetry defines the service's Prometheus metrics, scraped from GET /metrics.
package telemetry

import (
	"context"
	"net/http"
	"strconv"
	"time"

	"github.com/prometheus/client_golang/prometheus"
	"github.com/prometheus/client_golang/prometheus/promauto"

	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/app"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/outbox"
)

var (
	HTTPDuration = promauto.NewHistogramVec(prometheus.HistogramOpts{
		Name:    "courier_http_request_duration_seconds",
		Help:    "HTTP request duration by route and status code.",
		Buckets: []float64{.005, .01, .025, .05, .1, .25, .5, 1, 2.5},
	}, []string{"route", "code"})

	// Dispatches: assigned vs waiting is the core business signal (are there enough couriers?).
	Dispatches = promauto.NewCounterVec(prometheus.CounterOpts{
		Name: "courier_dispatch_total",
		Help: "Dispatch attempts by outcome: assigned (got a courier), offered (a courier is deciding) or waiting (nobody free nearby).",
	}, []string{"outcome"})

	// PickupDistance: how far the assigned courier was from the store. Growing = too few couriers nearby.
	PickupDistance = promauto.NewHistogram(prometheus.HistogramOpts{
		Name:    "courier_dispatch_pickup_distance_meters",
		Help:    "Straight-line distance from the assigned courier to the pickup.",
		Buckets: []float64{100, 250, 500, 1000, 1500, 2000, 3000, 5000},
	})

	// ClaimsLost: two orders raced for one courier (conflict) or the Redis map was out of date (stale_hint).
	ClaimsLost = promauto.NewCounterVec(prometheus.CounterOpts{
		Name: "courier_claims_lost_total",
		Help: "Claims that did not win: conflict (another order was faster) or stale_hint (map out of date).",
	}, []string{"reason"})

	// OfferAnswers: how couriers answer offers. Many "expired" = couriers do not see them (push broken?);
	// many "declined" = the pay or the distance does not appeal.
	OfferAnswers = promauto.NewCounterVec(prometheus.CounterOpts{
		Name: "courier_offer_answers_total",
		Help: "Offers closed, by answer: accepted, declined, expired, offline or cancelled.",
	}, []string{"answer"})

	OrderEvents = promauto.NewCounterVec(prometheus.CounterOpts{
		Name: "courier_order_events_total",
		Help: "fulfillment.orders events handled, by outcome (dispatched, picked_up, cancelled, duplicate, ...).",
	}, []string{"outcome"})

	DeadLetters = promauto.NewCounter(prometheus.CounterOpts{
		Name: "courier_dead_letters_total",
		Help: "Messages parked in the dead-letter topic.",
	})

	DispatchEvents = promauto.NewCounterVec(prometheus.CounterOpts{
		Name: "courier_dispatch_events_published_total",
		Help: "Events published to courier.dispatch, by type.",
	}, []string{"event"})

	OutboxFailures = promauto.NewCounter(prometheus.CounterOpts{
		Name: "courier_outbox_publish_failures_total",
		Help: "Failed publish attempts (events stay in the outbox and are retried).",
	})

	// Gauges refreshed every few seconds from the database (scheduler.RefreshStats).
	Couriers = promauto.NewGaugeVec(prometheus.GaugeOpts{
		Name: "courier_couriers",
		Help: "Couriers by status (AVAILABLE, BUSY, OFFLINE).",
	}, []string{"status"})

	WaitingOrders = promauto.NewGauge(prometheus.GaugeOpts{
		Name: "courier_waiting_orders",
		Help: "Packed orders still without a courier.",
	})

	OldestWait = promauto.NewGauge(prometheus.GaugeOpts{
		Name: "courier_oldest_wait_seconds",
		Help: "How long the oldest waiting order has waited for a courier.",
	})
)

// Observer implements app.Observer with the metrics above.
type Observer struct{}

var _ app.Observer = Observer{}

func (Observer) Dispatched(outcome string, distanceMeters float64) {
	Dispatches.WithLabelValues(outcome).Inc()
	if outcome == "assigned" {
		PickupDistance.Observe(distanceMeters)
	}
}

func (Observer) ClaimLost(reason string)   { ClaimsLost.WithLabelValues(reason).Inc() }
func (Observer) OrderEvent(outcome string) { OrderEvents.WithLabelValues(outcome).Inc() }
func (Observer) OfferAnswered(answer string) {
	if answer != "" {
		OfferAnswers.WithLabelValues(answer).Inc()
	}
}

// SetStats updates the gauges.
func SetStats(st app.Stats) {
	Couriers.WithLabelValues("AVAILABLE").Set(float64(st.Available))
	Couriers.WithLabelValues("BUSY").Set(float64(st.Busy))
	Couriers.WithLabelValues("OFFLINE").Set(float64(st.Offline))
	WaitingOrders.Set(float64(st.Waiting))
	OldestWait.Set(st.OldestWait.Seconds())
}

// HTTPMiddleware times every request, one label per route pattern (not per id).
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

// CountingPublisher wraps the Kafka publisher and counts what it sends (decorator).
type CountingPublisher struct {
	Next outbox.Publisher
}

func (c CountingPublisher) Publish(ctx context.Context, events []outbox.Event) error {
	if err := c.Next.Publish(ctx, events); err != nil {
		OutboxFailures.Inc()
		return err
	}
	for _, e := range events {
		DispatchEvents.WithLabelValues(e.EventType).Inc()
	}
	return nil
}
