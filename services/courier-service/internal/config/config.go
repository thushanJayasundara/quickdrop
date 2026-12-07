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

type Config struct {
	HTTPPort       int
	DatabaseURL    string
	RedisAddr      string
	KafkaBrokers   []string
	AuthEnabled    bool
	JWKSURL        string // where to download Keycloak's public keys
	ExpectedIssuer string // the "iss" a valid token must carry

	OutboxInterval   time.Duration // how often the relay looks for new events
	RetryInterval    time.Duration // how often waiting orders get another chance
	SearchRadius     float64       // meters around the pickup
	MaxPositionAge   time.Duration // older positions are ignored
	ConsumerAttempts int           // tries per Kafka message before the DLQ

	SimCouriers int           // fake couriers for the demo (0 = off)
	SimHome     [2]float64    // lat, lng they cruise around (Vantaa-1)
	SimTick     time.Duration // how often they move
	SimSpeedup  float64       // faster than real life
}

func Load() (Config, error) {
	var err error
	c := Config{
		DatabaseURL:    env("DATABASE_URL", "postgres://quickdrop:quickdrop@localhost:5432/courier_db?sslmode=disable"),
		RedisAddr:      env("REDIS_ADDR", "localhost:6379"),
		KafkaBrokers:   strings.Split(env("KAFKA_BROKERS", "localhost:29092"), ","),
		AuthEnabled:    env("AUTH_ENABLED", "true") != "false",
		JWKSURL:        env("JWKS_URL", "http://localhost:8081/realms/quickdrop/protocol/openid-connect/certs"),
		ExpectedIssuer: env("EXPECTED_ISSUER", "http://localhost:8081/realms/quickdrop"),
		SimHome:        [2]float64{60.2925, 25.0440},
	}
	steps := []func() error{
		func() (e error) { c.HTTPPort, e = envInt("HTTP_PORT", 8090); return },
		func() (e error) { c.OutboxInterval, e = envDuration("OUTBOX_INTERVAL", time.Second); return },
		func() (e error) { c.RetryInterval, e = envDuration("RETRY_INTERVAL", 5*time.Second); return },
		func() (e error) { c.SearchRadius, e = envFloat("SEARCH_RADIUS_METERS", 5000); return },
		func() (e error) { c.MaxPositionAge, e = envDuration("MAX_POSITION_AGE", 2*time.Minute); return },
		func() (e error) { c.ConsumerAttempts, e = envInt("CONSUMER_ATTEMPTS", 3); return },
		func() (e error) { c.SimCouriers, e = envInt("SIMULATOR_COURIERS", 0); return },
		func() (e error) { c.SimTick, e = envDuration("SIMULATOR_TICK", 2*time.Second); return },
		func() (e error) { c.SimSpeedup, e = envFloat("SIMULATOR_SPEEDUP", 5); return },
	}
	for _, step := range steps {
		if err = step(); err != nil {
			return c, err
		}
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

func envFloat(key string, fallback float64) (float64, error) {
	v := env(key, "")
	if v == "" {
		return fallback, nil
	}
	f, err := strconv.ParseFloat(v, 64)
	if err != nil {
		return 0, fmt.Errorf("%s must be a number, got %q", key, v)
	}
	return f, nil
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
