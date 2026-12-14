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

	DispatchMode  string        // OFFER (couriers accept or decline) or AUTO (assign the nearest at once)
	OfferTTL      time.Duration // how long a courier has to answer an offer
	OfferExpiry   time.Duration // how often unanswered offers are handed back
	PayBaseCents  int           // courier pay per delivery, integer cents
	PayPerKmCents int           // courier pay per km of the whole trip, integer cents

	OutboxInterval   time.Duration // how often the relay looks for new events
	RetryInterval    time.Duration // how often waiting orders get another chance
	SearchRadius     float64       // meters around the pickup
	MaxPositionAge   time.Duration // older positions are ignored
	ConsumerAttempts int           // tries per Kafka message before the DLQ

	SimCouriers int           // fake couriers for the demo (0 = off)
	SimHomes    [][2]float64  // lat, lng of the areas they cruise in (the dark stores)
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
		DispatchMode:   strings.ToUpper(env("DISPATCH_MODE", "OFFER")),
	}
	if c.DispatchMode != "OFFER" && c.DispatchMode != "AUTO" {
		return c, fmt.Errorf("DISPATCH_MODE must be OFFER or AUTO, got %q", c.DispatchMode)
	}
	steps := []func() error{
		func() (e error) { c.HTTPPort, e = envInt("HTTP_PORT", 8090); return },
		func() (e error) { c.OutboxInterval, e = envDuration("OUTBOX_INTERVAL", time.Second); return },
		func() (e error) { c.RetryInterval, e = envDuration("RETRY_INTERVAL", 5*time.Second); return },
		func() (e error) { c.SearchRadius, e = envFloat("SEARCH_RADIUS_METERS", 5000); return },
		func() (e error) { c.MaxPositionAge, e = envDuration("MAX_POSITION_AGE", 2*time.Minute); return },
		func() (e error) { c.ConsumerAttempts, e = envInt("CONSUMER_ATTEMPTS", 3); return },
		func() (e error) { c.OfferTTL, e = envDuration("OFFER_TTL", 30*time.Second); return },
		func() (e error) { c.OfferExpiry, e = envDuration("OFFER_EXPIRY_INTERVAL", time.Second); return },
		func() (e error) { c.PayBaseCents, e = envInt("PAY_BASE_CENTS", 300); return },
		func() (e error) { c.PayPerKmCents, e = envInt("PAY_PER_KM_CENTS", 80); return },
		func() (e error) { c.SimCouriers, e = envInt("SIMULATOR_COURIERS", 0); return },
		func() (e error) { c.SimTick, e = envDuration("SIMULATOR_TICK", 2*time.Second); return },
		func() (e error) { c.SimSpeedup, e = envFloat("SIMULATOR_SPEEDUP", 5); return },
		func() (e error) {
			c.SimHomes, e = parsePoints("SIMULATOR_HOMES", env("SIMULATOR_HOMES", DefaultSimHomes))
			return
		},
	}
	for _, step := range steps {
		if err = step(); err != nil {
			return c, err
		}
	}
	if c.OfferTTL < 5*time.Second || c.PayBaseCents < 0 || c.PayPerKmCents < 0 {
		return c, fmt.Errorf("OFFER_TTL must be at least 5s and the pay settings not negative")
	}
	return c, nil
}

// DefaultSimHomes: the three demo dark stores, Vantaa-1 (Tikkurila), Helsinki-1 (Kallio), Espoo-1 (Tapiola).
const DefaultSimHomes = "60.2925,25.0440;60.1841,24.9510;60.1757,24.8054"

// parsePoints reads "lat,lng;lat,lng;...".
func parsePoints(key, v string) ([][2]float64, error) {
	var out [][2]float64
	for _, part := range strings.Split(v, ";") {
		if strings.TrimSpace(part) == "" {
			continue
		}
		ll := strings.Split(part, ",")
		if len(ll) != 2 {
			return nil, fmt.Errorf("%s must look like 60.29,25.04;60.18,24.95, got %q", key, v)
		}
		lat, err1 := strconv.ParseFloat(strings.TrimSpace(ll[0]), 64)
		lng, err2 := strconv.ParseFloat(strings.TrimSpace(ll[1]), 64)
		if err1 != nil || err2 != nil || lat < -90 || lat > 90 || lng < -180 || lng > 180 {
			return nil, fmt.Errorf("%s has an invalid point %q", key, part)
		}
		out = append(out, [2]float64{lat, lng})
	}
	if len(out) == 0 {
		return nil, fmt.Errorf("%s needs at least one point", key)
	}
	return out, nil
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
