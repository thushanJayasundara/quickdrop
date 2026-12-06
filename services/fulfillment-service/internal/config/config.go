// Package config reads settings from environment variables (12-factor style), with defaults
// that match the local docker-compose setup.
package config

import (
	"fmt"
	"os"
	"strconv"
	"strings"
	"time"
)

// Config holds everything the service needs to start.
type Config struct {
	DatabaseURL      string
	HTTPPort         int
	InventoryAddr    string        // inventory-service gRPC address
	InventoryTimeout time.Duration // deadline per gRPC attempt
	InventoryRetries int           // attempts per gRPC call, including the first
	CatalogAddr      string        // catalog-service gRPC address (GetPrices at checkout)
	CatalogTimeout   time.Duration // deadline per gRPC attempt
	KafkaBrokers     []string
	OutboxInterval   time.Duration // how often the outbox relay looks for new events
	AuthEnabled      bool
	JWKSURL          string // where to download Keycloak's public keys
	ExpectedIssuer   string // the "iss" a valid token must carry
}

// Load reads the environment. Invalid values are an error at startup, not a surprise later.
func Load() (Config, error) {
	var err error
	c := Config{
		DatabaseURL:    env("DATABASE_URL", "postgres://quickdrop:quickdrop@localhost:5432/fulfillment_db?sslmode=disable"),
		InventoryAddr:  env("INVENTORY_GRPC_ADDR", "localhost:9088"),
		CatalogAddr:    env("CATALOG_GRPC_ADDR", "localhost:9086"),
		KafkaBrokers:   strings.Split(env("KAFKA_BROKERS", "localhost:29092"), ","),
		AuthEnabled:    env("AUTH_ENABLED", "true") != "false",
		JWKSURL:        env("JWKS_URL", "http://localhost:8081/realms/quickdrop/protocol/openid-connect/certs"),
		ExpectedIssuer: env("EXPECTED_ISSUER", "http://localhost:8081/realms/quickdrop"),
	}
	if c.HTTPPort, err = envInt("HTTP_PORT", 8089); err != nil {
		return c, err
	}
	if c.InventoryTimeout, err = envDuration("INVENTORY_TIMEOUT", 2*time.Second); err != nil {
		return c, err
	}
	if c.InventoryRetries, err = envInt("INVENTORY_ATTEMPTS", 3); err != nil {
		return c, err
	}
	if c.CatalogTimeout, err = envDuration("CATALOG_TIMEOUT", time.Second); err != nil {
		return c, err
	}
	if c.OutboxInterval, err = envDuration("OUTBOX_INTERVAL", time.Second); err != nil {
		return c, err
	}
	return c, nil
}

func env(key, fallback string) string {
	if v, ok := os.LookupEnv(key); ok && v != "" {
		return v
	}
	return fallback
}

func envInt(key string, fallback int) (int, error) {
	v := env(key, "")
	if v == "" {
		return fallback, nil
	}
	n, err := strconv.Atoi(v)
	if err != nil {
		return 0, fmt.Errorf("%s must be a number, got %q", key, v)
	}
	return n, nil
}

func envDuration(key string, fallback time.Duration) (time.Duration, error) {
	v := env(key, "")
	if v == "" {
		return fallback, nil
	}
	d, err := time.ParseDuration(v)
	if err != nil {
		return 0, fmt.Errorf("%s must be a duration like 2s, got %q", key, v)
	}
	return d, nil
}
