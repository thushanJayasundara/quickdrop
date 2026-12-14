// Command courier runs courier-service: the REST API for couriers and the store, the Kafka
// consumer for fulfillment's order events, the outbox relay, the retry job and (for demos)
// the courier simulator. Postgres is the truth, Redis the live map.
//
// This file is the composition root: the only place that knows every concrete type.
package main

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"os"
	"os/signal"
	"syscall"
	"time"

	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/prometheus/client_golang/prometheus/promhttp"
	"github.com/redis/go-redis/v9"
	"golang.org/x/sync/errgroup"

	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/adapters/in/auth"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/adapters/in/httpapi"
	kafkain "github.com/thushanJayasundara/quickdrop/services/courier-service/internal/adapters/in/kafka"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/adapters/in/scheduler"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/adapters/in/simulator"
	kafkaout "github.com/thushanJayasundara/quickdrop/services/courier-service/internal/adapters/out/kafka"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/adapters/out/postgres"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/adapters/out/redisgeo"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/app"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/config"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/domain"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/ids"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/outbox"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/requestctx"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/telemetry"
)

func main() {
	log := slog.New(slog.NewJSONHandler(os.Stdout, nil)).With("service", "courier-service")
	if err := run(log); err != nil {
		log.Error("stopped with error", "err", err)
		os.Exit(1)
	}
}

func run(log *slog.Logger) error {
	cfg, err := config.Load()
	if err != nil {
		return err
	}

	// Cancelled on Ctrl+C or SIGTERM from Docker/Kubernetes: that starts the shutdown.
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()

	// --- outbound adapters ---
	pool, err := pgxpool.New(ctx, cfg.DatabaseURL)
	if err != nil {
		return fmt.Errorf("connect to database: %w", err)
	}
	defer pool.Close()
	if err := pool.Ping(ctx); err != nil {
		return fmt.Errorf("database not reachable: %w", err)
	}
	postgres.SetMigrationLogger(log)
	if err := postgres.Migrate(ctx, pool); err != nil {
		return err
	}
	store := postgres.New(pool)

	rdb := redis.NewClient(&redis.Options{Addr: cfg.RedisAddr})
	defer func() { _ = rdb.Close() }()
	if err := rdb.Ping(ctx).Err(); err != nil {
		return fmt.Errorf("redis not reachable at %s: %w", cfg.RedisAddr, err)
	}
	positions := redisgeo.New(rdb, "")

	publisher := kafkaout.NewPublisher(cfg.KafkaBrokers, map[string]string{app.AggregateDispatch: "courier.dispatch"})
	defer func() { _ = publisher.Close() }()
	locations := kafkaout.NewLocationStream(cfg.KafkaBrokers, "courier.locations", log)
	defer func() { _ = locations.Close() }()

	// --- application core ---
	svc := app.NewService(store, positions, locations, telemetry.Observer{},
		app.Config{
			Mode: app.DispatchMode(cfg.DispatchMode), SearchRadiusMeters: cfg.SearchRadius, MaxCandidates: 10,
			MaxPositionAge: cfg.MaxPositionAge, OfferTTL: cfg.OfferTTL,
			Pay: domain.PayRules{BaseCents: int64(cfg.PayBaseCents), PerKmCents: int64(cfg.PayPerKmCents)},
		},
		time.Now, ids.New, log)

	// --- security ---
	var guard httpapi.Guard
	if cfg.AuthEnabled {
		verifier, err := auth.NewKeycloakVerifier(ctx, cfg.JWKSURL, cfg.ExpectedIssuer)
		if err != nil {
			return err
		}
		guard = verifier.RequireRoles
	} else {
		log.Warn("AUTH_ENABLED=false: every caller is an ADMIN, use only for local experiments")
		guard = openGuard
	}

	// --- inbound adapters ---
	mux := http.NewServeMux()
	mux.Handle("GET /metrics", promhttp.Handler()) // scraped by Prometheus
	mux.Handle("/", httpapi.New(svc, log, guard))
	httpServer := &http.Server{
		Addr:              fmt.Sprintf(":%d", cfg.HTTPPort),
		Handler:           telemetry.HTTPMiddleware(mux),
		ReadHeaderTimeout: 5 * time.Second,
	}

	consumer := kafkain.NewConsumer(kafkain.Settings{
		Brokers: cfg.KafkaBrokers, Topic: "fulfillment.orders", GroupID: "courier-service",
		Attempts: cfg.ConsumerAttempts, Backoff: 200 * time.Millisecond,
	}, svc.HandleOrderEvent, log)
	consumer.OnDeadLetter = telemetry.DeadLetters.Inc

	// Restaurant orders: dispatch when the kitchen accepts, hand-over and cancel like grocery.
	restaurantConsumer := kafkain.NewConsumer(kafkain.Settings{
		Brokers: cfg.KafkaBrokers, Topic: "restaurant.orders", GroupID: "courier-service",
		Attempts: cfg.ConsumerAttempts, Backoff: 200 * time.Millisecond,
	}, svc.HandleRestaurantEvent, log)
	restaurantConsumer.OnDeadLetter = telemetry.DeadLetters.Inc

	relay := outbox.NewRelay(store, telemetry.CountingPublisher{Next: publisher}, cfg.OutboxInterval, 100, log)

	sim := simulator.New(svc, simulator.Config{
		Couriers: cfg.SimCouriers, Homes: homes(cfg.SimHomes),
		Tick: cfg.SimTick, Speedup: cfg.SimSpeedup, Seed: time.Now().UnixNano(),
	}, log)

	g, ctx := errgroup.WithContext(ctx)
	g.Go(func() error { return consumer.Run(ctx) })
	g.Go(func() error { return restaurantConsumer.Run(ctx) })
	g.Go(func() error {
		log.Info("outbox relay started", "interval", cfg.OutboxInterval.String(), "brokers", cfg.KafkaBrokers)
		return relay.Run(ctx)
	})
	g.Go(func() error { return scheduler.RetryWaiting(ctx, svc, cfg.RetryInterval, log) })
	g.Go(func() error { return scheduler.ExpireOffers(ctx, svc, cfg.OfferExpiry, log) })
	g.Go(func() error { return scheduler.RefreshStats(ctx, svc, 5*time.Second, telemetry.SetStats, log) })
	g.Go(func() error { return sim.Run(ctx) })
	g.Go(func() error {
		log.Info("HTTP listening", "port", cfg.HTTPPort, "auth", cfg.AuthEnabled, "simulated_couriers", cfg.SimCouriers,
			"dispatch_mode", cfg.DispatchMode, "offer_ttl", cfg.OfferTTL.String())
		if err := httpServer.ListenAndServe(); !errors.Is(err, http.ErrServerClosed) {
			return err // e.g. port already in use: stop the whole service
		}
		return nil
	})
	// Graceful shutdown: stop accepting requests, let running ones finish, then exit.
	g.Go(func() error {
		<-ctx.Done()
		log.Info("shutting down")
		shutdownCtx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		return httpServer.Shutdown(shutdownCtx)
	})
	return g.Wait()
}

func homes(points [][2]float64) []domain.Point {
	out := make([]domain.Point, 0, len(points))
	for _, p := range points {
		out = append(out, domain.Point{Lat: p[0], Lng: p[1]})
	}
	return out
}

// openGuard lets everyone in as a local admin and courier. Only when AUTH_ENABLED=false.
func openGuard(...string) func(http.Handler) http.Handler {
	return func(next http.Handler) http.Handler {
		return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			p := requestctx.Principal{Subject: "00000000-0000-4000-8000-000000000001", Name: "Local",
				Roles: []string{"ADMIN", "COURIER", "PICKER"}}
			next.ServeHTTP(w, r.WithContext(requestctx.WithPrincipal(r.Context(), p)))
		})
	}
}
