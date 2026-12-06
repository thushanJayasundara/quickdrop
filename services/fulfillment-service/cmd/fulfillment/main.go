// Command fulfillment runs the fulfillment-service: the REST API for customers and pickers,
// on top of Postgres, calling inventory-service over gRPC and publishing order events to
// Kafka through the transactional outbox.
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
	"golang.org/x/sync/errgroup"
	"google.golang.org/grpc"

	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/adapters/in/auth"
	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/adapters/in/httpapi"
	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/adapters/out/catalogclient"
	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/adapters/out/inventoryclient"
	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/adapters/out/kafka"
	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/adapters/out/postgres"
	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/app"
	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/config"
	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/outbox"
	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/requestctx"
	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/telemetry"
)

func main() {
	log := slog.New(slog.NewJSONHandler(os.Stdout, nil)).With("service", "fulfillment-service")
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
	repo := postgres.New(pool)

	// Lazy connection: fulfillment starts even if inventory is still booting.
	stock, err := inventoryclient.Dial(cfg.InventoryAddr, inventoryclient.Config{
		Timeout: cfg.InventoryTimeout, Attempts: cfg.InventoryRetries,
	}, grpc.WithChainUnaryInterceptor(telemetry.InventoryClientInterceptor()))
	if err != nil {
		return err
	}
	defer func() { _ = stock.Close() }()

	// Prices for the order lines at checkout; lazy connection too.
	catalog, err := catalogclient.Dial(cfg.CatalogAddr, catalogclient.Config{Timeout: cfg.CatalogTimeout})
	if err != nil {
		return err
	}
	defer func() { _ = catalog.Close() }()

	publisher := kafka.NewPublisher(cfg.KafkaBrokers, map[string]string{app.AggregateOrder: "fulfillment.orders"})
	defer func() { _ = publisher.Close() }()

	// --- application core ---
	svc := app.NewService(repo, stock, catalog, time.Now, log)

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

	// --- inbound adapter ---
	mux := http.NewServeMux()
	mux.Handle("GET /metrics", promhttp.Handler()) // scraped by Prometheus
	mux.Handle("/", httpapi.New(svc, log, guard))
	httpServer := &http.Server{
		Addr:              fmt.Sprintf(":%d", cfg.HTTPPort),
		Handler:           telemetry.HTTPMiddleware(mux),
		ReadHeaderTimeout: 5 * time.Second,
	}

	// --- background worker: order events from the outbox table to Kafka ---
	relay := outbox.NewRelay(repo, telemetry.CountingPublisher{Next: publisher}, cfg.OutboxInterval, 100, log)

	g, ctx := errgroup.WithContext(ctx)
	g.Go(func() error {
		log.Info("outbox relay started", "interval", cfg.OutboxInterval.String(), "brokers", cfg.KafkaBrokers)
		return relay.Run(ctx)
	})
	g.Go(func() error {
		log.Info("HTTP listening", "port", cfg.HTTPPort, "auth", cfg.AuthEnabled, "inventory", cfg.InventoryAddr)
		if err := httpServer.ListenAndServe(); !errors.Is(err, http.ErrServerClosed) {
			return err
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

// openGuard lets everyone in as a local admin. Only when AUTH_ENABLED=false.
func openGuard(...string) func(http.Handler) http.Handler {
	return func(next http.Handler) http.Handler {
		return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			p := requestctx.Principal{Subject: "00000000-0000-0000-0000-000000000001", Roles: []string{"ADMIN"}}
			next.ServeHTTP(w, r.WithContext(requestctx.WithPrincipal(r.Context(), p)))
		})
	}
}
