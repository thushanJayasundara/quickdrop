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
	DatabaseURL        string
	GRPCPort           int
	HTTPPort           int
	ReservationTTL     time.Duration
	ExpiryInterval     time.Duration  // how often the reservation timeout job runs
	OutboxInterval     time.Duration  // how often the outbox relay looks for new events
	NearExpiryInterval time.Duration  // how often lots are checked for LotNearExpiry
	NearExpiryDays     int            // report lots expiring within this many store days
	StoreLocation      *time.Location // store time zone: decides what "today" is for expiry dates
	KafkaBrokers       []string
	AuthEnabled        bool
	JWKSURL            string // where to download Keycloak's public keys
	ExpectedIssuer     string // the "iss" a valid token must carry
}

// Load reads the environment. Unknown or invalid values are an error at startup,
// not a surprise later.
func Load() (Config, error) {
	var err error
	c := Config{
		DatabaseURL:    env("DATABASE_URL", "postgres://quickdrop:quickdrop@localhost:5432/inventory_db?sslmode=disable"),
		KafkaBrokers:   strings.Split(env("KAFKA_BROKERS", "localhost:29092"), ","),
		AuthEnabled:    env("AUTH_ENABLED", "true") != "false",
		JWKSURL:        env("JWKS_URL", "http://localhost:8081/realms/quickdrop/protocol/openid-connect/certs"),
		ExpectedIssuer: env("EXPECTED_ISSUER", "http://localhost:8081/realms/quickdrop"),
	}
	if c.GRPCPort, err = envInt("GRPC_PORT", 9088); err != nil {
		return c, err
	}
	if c.HTTPPort, err = envInt("HTTP_PORT", 8088); err != nil {
		return c, err
	}
	if c.ReservationTTL, err = envDuration("RESERVATION_TTL", 15*time.Minute); err != nil {
		return c, err
	}
	if c.ExpiryInterval, err = envDuration("EXPIRY_INTERVAL", 30*time.Second); err != nil {
		return c, err
	}
	if c.OutboxInterval, err = envDuration("OUTBOX_INTERVAL", time.Second); err != nil {
		return c, err
	}
	if c.NearExpiryInterval, err = envDuration("NEAR_EXPIRY_INTERVAL", 5*time.Minute); err != nil {
		return c, err
	}
	if c.NearExpiryDays, err = envInt("NEAR_EXPIRY_DAYS", 3); err != nil {
		return c, err
	}
	if c.NearExpiryDays < 0 {
		return c, fmt.Errorf("NEAR_EXPIRY_DAYS must not be negative, got %d", c.NearExpiryDays)
	}
	zone := env("STORE_TIMEZONE", "Europe/Helsinki")
	if c.StoreLocation, err = time.LoadLocation(zone); err != nil {
		return c, fmt.Errorf("STORE_TIMEZONE %q: %w", zone, err)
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
		return 0, fmt.Errorf("%s must be a duration like 15m, got %q", key, v)
	}
	return d, nil
}
