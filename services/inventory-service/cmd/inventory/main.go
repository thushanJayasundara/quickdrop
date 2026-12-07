// Command inventory runs the inventory-service: a gRPC API for other services and a REST API
// for the store operations dashboard, on top of Postgres.
//
// This file is the only place that knows every concrete type. It builds the adapters, hands
// them to the use cases and starts the servers: the "composition root", like Spring's config
// classes, written out by hand.
package main

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"net"
	"net/http"
	"os"
	"os/signal"
	"syscall"
	"time"
	_ "time/tzdata" // time zone database inside the binary: STORE_TIMEZONE works on any base image

	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/prometheus/client_golang/prometheus/promhttp"
	"golang.org/x/sync/errgroup"
	"google.golang.org/grpc"
	"google.golang.org/grpc/health"
	healthpb "google.golang.org/grpc/health/grpc_health_v1"
	"google.golang.org/grpc/reflection"

	inventoryv1 "github.com/thushanJayasundara/quickdrop/services/inventory-service/gen/inventory/v1"
	"github.com/thushanJayasundara/quickdrop/services/inventory-service/internal/adapters/in/auth"
	"github.com/thushanJayasundara/quickdrop/services/inventory-service/internal/adapters/in/grpcserver"
	"github.com/thushanJayasundara/quickdrop/services/inventory-service/internal/adapters/in/httpapi"
	"github.com/thushanJayasundara/quickdrop/services/inventory-service/internal/adapters/in/scheduler"
	"github.com/thushanJayasundara/quickdrop/services/inventory-service/internal/adapters/out/kafka"
	"github.com/thushanJayasundara/quickdrop/services/inventory-service/internal/adapters/out/postgres"
	"github.com/thushanJayasundara/quickdrop/services/inventory-service/internal/app"
	"github.com/thushanJayasundara/quickdrop/services/inventory-service/internal/config"
	"github.com/thushanJayasundara/quickdrop/services/inventory-service/internal/outbox"
	"github.com/thushanJayasundara/quickdrop/services/inventory-service/internal/telemetry"
)

func main() {
	// JSON logs, like the Spring services, so one log tool can read all of them.
	log := slog.New(slog.NewJSONHandler(os.Stdout, nil)).With("service", "inventory-service")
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

	// ctx is cancelled on Ctrl+C or when Docker/Kubernetes sends SIGTERM: that starts the shutdown.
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

	publisher := kafka.NewPublisher(cfg.KafkaBrokers, map[string]string{"StockItem": "inventory.stock"})
	defer func() { _ = publisher.Close() }()

	// --- application core ---
	svc := app.NewService(repo, time.Now, cfg.ReservationTTL)

	// --- security ---
	interceptors := []grpc.UnaryServerInterceptor{telemetry.UnaryServerInterceptor()}
	var guard httpapi.Guard
	if cfg.AuthEnabled {
		verifier, err := auth.NewKeycloakVerifier(ctx, cfg.JWKSURL, cfg.ExpectedIssuer)
		if err != nil {
			return err
		}
		interceptors = append(interceptors, verifier.UnaryServerInterceptor(auth.MethodRoles{
			"/inventory.v1.InventoryService/ReceiveStock": {"ADMIN"},
		}))
		guard = verifier.RequireRoles
	} else {
		log.Warn("AUTH_ENABLED=false: APIs are open, use only for local experiments")
	}

	// --- inbound adapters ---
	grpcServer := grpc.NewServer(grpc.ChainUnaryInterceptor(interceptors...))
	inventoryv1.RegisterInventoryServiceServer(grpcServer, grpcserver.New(svc, log))
	healthServer := health.NewServer() // standard health check that Docker, Kubernetes and load balancers understand
	healthpb.RegisterHealthServer(grpcServer, healthServer)
	reflection.Register(grpcServer) // lets grpcurl, Postman and IntelliJ discover the API without the .proto file

	httpMux := http.NewServeMux()
	httpMux.Handle("GET /metrics", promhttp.Handler()) // scraped by Prometheus
	httpMux.Handle("/", httpapi.New(svc, log, guard, cfg.StoreLocation))
	httpServer := &http.Server{
		Addr:              fmt.Sprintf(":%d", cfg.HTTPPort),
		Handler:           httpMux,
		ReadHeaderTimeout: 5 * time.Second,
	}

	// --- background workers ---
	relay := outbox.NewRelay(repo, telemetry.CountingPublisher{Next: publisher}, cfg.OutboxInterval, 100, log)
	expiry := scheduler.NewExpiryJob(svc, cfg.ExpiryInterval, 100, log)
	nearExpiry := scheduler.NewNearExpiryJob(svc, cfg.NearExpiryInterval, cfg.NearExpiryDays, cfg.StoreLocation, 100, log)

	// errgroup: run servers and workers side by side; if one fails, ctx is cancelled and everything stops.
	g, ctx := errgroup.WithContext(ctx)

	g.Go(func() error {
		log.Info("outbox relay started", "interval", cfg.OutboxInterval.String(), "brokers", cfg.KafkaBrokers)
		return relay.Run(ctx)
	})

	g.Go(func() error {
		log.Info("reservation timeout job started", "interval", cfg.ExpiryInterval.String())
		return expiry.Run(ctx)
	})

	g.Go(func() error {
		log.Info("near-expiry job started", "interval", cfg.NearExpiryInterval.String(),
			"days", cfg.NearExpiryDays, "timezone", cfg.StoreLocation.String())
		return nearExpiry.Run(ctx)
	})

	g.Go(func() error {
		lis, err := net.Listen("tcp", fmt.Sprintf(":%d", cfg.GRPCPort))
		if err != nil {
			return err
		}
		log.Info("gRPC listening", "port", cfg.GRPCPort)
		return grpcServer.Serve(lis)
	})

	g.Go(func() error {
		log.Info("HTTP listening", "port", cfg.HTTPPort, "auth", cfg.AuthEnabled)
		if err := httpServer.ListenAndServe(); !errors.Is(err, http.ErrServerClosed) {
			return err
		}
		return nil
	})

	// Graceful shutdown: stop accepting new calls, let running ones finish, then exit.
	g.Go(func() error {
		<-ctx.Done()
		log.Info("shutting down")
		healthServer.Shutdown() // report NOT_SERVING so load balancers stop sending traffic
		shutdownCtx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		grpcServer.GracefulStop()
		return httpServer.Shutdown(shutdownCtx)
	})

	return g.Wait()
}
