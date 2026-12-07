package memory

import (
	"context"
	"sort"
	"sync"
	"time"

	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/app"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/domain"
)

// Positions implements app.Positions with a map (Redis GEO in production).
type Positions struct {
	mu  sync.Mutex
	all map[string]position
}

type position struct {
	p    domain.Point
	free bool
	seen time.Time
}

var _ app.Positions = (*Positions)(nil)

func NewPositions() *Positions { return &Positions{all: map[string]position{}} }

func (m *Positions) Update(_ context.Context, id string, p domain.Point, free bool, at time.Time) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.all[id] = position{p: p, free: free, seen: at}
	return nil
}

func (m *Positions) SetFree(_ context.Context, id string, free bool) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	if pos, ok := m.all[id]; ok {
		pos.free = free
		m.all[id] = pos
	}
	return nil
}

func (m *Positions) NearbyFree(_ context.Context, center domain.Point, radius float64, limit int) ([]app.Candidate, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	var out []app.Candidate
	for id, pos := range m.all {
		if !pos.free {
			continue
		}
		if d := center.DistanceMeters(pos.p); d <= radius {
			out = append(out, app.Candidate{CourierID: id, Point: pos.p, DistanceMeters: d, SeenAt: pos.seen})
		}
	}
	sort.Slice(out, func(i, j int) bool { return out[i].DistanceMeters < out[j].DistanceMeters })
	if len(out) > limit {
		out = out[:limit]
	}
	return out, nil
}

func (m *Positions) Position(_ context.Context, id string) (app.Candidate, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	pos, ok := m.all[id]
	if !ok {
		return app.Candidate{}, domain.ErrNotFound
	}
	return app.Candidate{CourierID: id, Point: pos.p, SeenAt: pos.seen}, nil
}

// IsFree tells tests whether the courier is in the free set.
func (m *Positions) IsFree(id string) bool {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.all[id].free
}
