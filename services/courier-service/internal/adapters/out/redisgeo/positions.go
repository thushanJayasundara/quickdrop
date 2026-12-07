// Package redisgeo keeps the live courier map in Redis GEO sets.
//
// Three keys:
//
//	courier:geo:all   every courier's last position (GEOADD member = courier id)
//	courier:geo:free  only couriers who can take an order (what dispatch searches)
//	courier:seen      hash courier id -> last update time in unix milliseconds
//
// GEOSEARCH on the free set returns the nearest couriers with their distance in one call,
// in O(N+log M): no table scan, no distance maths in Go.
package redisgeo

import (
	"context"
	"errors"
	"fmt"
	"strconv"
	"time"

	"github.com/redis/go-redis/v9"

	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/app"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/domain"
)

const (
	keyAll  = "courier:geo:all"
	keyFree = "courier:geo:free"
	keySeen = "courier:seen"
)

// Positions implements app.Positions.
type Positions struct {
	rdb    redis.UniversalClient
	prefix string // lets tests (or several environments) share one Redis
}

var _ app.Positions = (*Positions)(nil)

func New(rdb redis.UniversalClient, prefix string) *Positions {
	return &Positions{rdb: rdb, prefix: prefix}
}

func (p *Positions) key(k string) string { return p.prefix + k }

// Update writes the position, the free flag and the time in one MULTI/EXEC, so a reader never
// sees a courier in the free set with an old position.
func (p *Positions) Update(ctx context.Context, id string, pt domain.Point, free bool, at time.Time) error {
	loc := &redis.GeoLocation{Name: id, Longitude: pt.Lng, Latitude: pt.Lat}
	_, err := p.rdb.TxPipelined(ctx, func(pipe redis.Pipeliner) error {
		pipe.GeoAdd(ctx, p.key(keyAll), loc)
		if free {
			pipe.GeoAdd(ctx, p.key(keyFree), loc)
		} else {
			pipe.ZRem(ctx, p.key(keyFree), id)
		}
		pipe.HSet(ctx, p.key(keySeen), id, at.UnixMilli())
		return nil
	})
	if err != nil {
		return fmt.Errorf("redis update position: %w", err)
	}
	return nil
}

// SetFree moves the courier in or out of the free set at their last known position.
// Without a known position there is nothing to search for yet: the next Update adds them.
func (p *Positions) SetFree(ctx context.Context, id string, free bool) error {
	if !free {
		if err := p.rdb.ZRem(ctx, p.key(keyFree), id).Err(); err != nil {
			return fmt.Errorf("redis remove from free set: %w", err)
		}
		return nil
	}
	pos, err := p.rdb.GeoPos(ctx, p.key(keyAll), id).Result()
	if err != nil {
		return fmt.Errorf("redis read position: %w", err)
	}
	if len(pos) == 0 || pos[0] == nil {
		return nil
	}
	loc := &redis.GeoLocation{Name: id, Longitude: pos[0].Longitude, Latitude: pos[0].Latitude}
	if err := p.rdb.GeoAdd(ctx, p.key(keyFree), loc).Err(); err != nil {
		return fmt.Errorf("redis add to free set: %w", err)
	}
	return nil
}

// NearbyFree: GEOSEARCH courier:geo:free FROMLONLAT lng lat BYRADIUS r m ASC COUNT n WITHCOORD WITHDIST
func (p *Positions) NearbyFree(ctx context.Context, center domain.Point, radius float64, limit int) ([]app.Candidate, error) {
	locs, err := p.rdb.GeoSearchLocation(ctx, p.key(keyFree), &redis.GeoSearchLocationQuery{
		GeoSearchQuery: redis.GeoSearchQuery{
			Longitude: center.Lng, Latitude: center.Lat,
			Radius: radius, RadiusUnit: "m",
			Sort: "ASC", Count: limit,
		},
		WithCoord: true,
		WithDist:  true,
	}).Result()
	if err != nil {
		return nil, fmt.Errorf("redis geosearch: %w", err)
	}
	if len(locs) == 0 {
		return nil, nil
	}
	names := make([]string, len(locs))
	for i, l := range locs {
		names[i] = l.Name
	}
	seen, err := p.rdb.HMGet(ctx, p.key(keySeen), names...).Result()
	if err != nil {
		return nil, fmt.Errorf("redis read seen times: %w", err)
	}
	out := make([]app.Candidate, len(locs))
	for i, l := range locs {
		out[i] = app.Candidate{
			CourierID:      l.Name,
			Point:          domain.Point{Lat: l.Latitude, Lng: l.Longitude},
			DistanceMeters: l.Dist,
			SeenAt:         parseMillis(seen[i]),
		}
	}
	return out, nil
}

// Position returns the last known position and when it was sent.
func (p *Positions) Position(ctx context.Context, id string) (app.Candidate, error) {
	pos, err := p.rdb.GeoPos(ctx, p.key(keyAll), id).Result()
	if err != nil {
		return app.Candidate{}, fmt.Errorf("redis read position: %w", err)
	}
	if len(pos) == 0 || pos[0] == nil {
		return app.Candidate{}, domain.ErrNotFound
	}
	seen, err := p.rdb.HGet(ctx, p.key(keySeen), id).Result()
	if err != nil && !errors.Is(err, redis.Nil) {
		return app.Candidate{}, fmt.Errorf("redis read seen time: %w", err)
	}
	return app.Candidate{
		CourierID: id,
		Point:     domain.Point{Lat: pos[0].Latitude, Lng: pos[0].Longitude},
		SeenAt:    parseMillis(seen),
	}, nil
}

// parseMillis reads a value from HGET/HMGET; missing or broken means "long ago" (zero time),
// so dispatch treats the courier as stale instead of failing.
func parseMillis(v any) time.Time {
	s, ok := v.(string)
	if !ok || s == "" {
		return time.Time{}
	}
	ms, err := strconv.ParseInt(s, 10, 64)
	if err != nil {
		return time.Time{}
	}
	return time.UnixMilli(ms).UTC()
}
