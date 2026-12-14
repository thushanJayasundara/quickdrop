// Package memory keeps couriers, assignments and positions in maps. Used by the unit tests
// and by `go run` without Docker; Postgres and Redis replace it in production.
package memory

import (
	"context"
	"sort"
	"sync"
	"time"

	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/app"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/domain"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/outbox"
)

// Store implements app.Store. One lock for everything: transactions run one at a time,
// and a failed transaction is rolled back by restoring a copy of the data.
type Store struct {
	mu   sync.Mutex
	data data
}

type data struct {
	couriers    map[string]domain.Courier
	assignments map[string]domain.Assignment
	byOrder     map[string]string // order id -> assignment id
	pickups     map[string]domain.Pickup
	events      []outbox.Event
	processed   map[string]bool
}

var _ app.Store = (*Store)(nil)

func NewStore(pickups ...domain.Pickup) *Store {
	s := &Store{data: data{
		couriers: map[string]domain.Courier{}, assignments: map[string]domain.Assignment{},
		byOrder: map[string]string{}, pickups: map[string]domain.Pickup{}, processed: map[string]bool{},
	}}
	for _, p := range pickups {
		s.data.pickups[p.ID] = p
	}
	return s
}

func (d data) clone() data {
	c := data{
		couriers: make(map[string]domain.Courier, len(d.couriers)), assignments: make(map[string]domain.Assignment, len(d.assignments)),
		byOrder: make(map[string]string, len(d.byOrder)), pickups: d.pickups,
		events: append([]outbox.Event(nil), d.events...), processed: d.processed,
	}
	for k, v := range d.couriers {
		c.couriers[k] = v
	}
	for k, v := range d.assignments {
		c.assignments[k] = v
	}
	for k, v := range d.byOrder {
		c.byOrder[k] = v
	}
	return c
}

func (s *Store) Transact(ctx context.Context, fn func(ctx context.Context, tx app.Tx) error) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	backup := s.data.clone()
	if err := fn(ctx, &tx{d: &s.data}); err != nil {
		s.data = backup
		return err
	}
	return nil
}

func (s *Store) Courier(ctx context.Context, id string) (*domain.Courier, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	return (&tx{d: &s.data}).Courier(ctx, id)
}

func (s *Store) Assignment(ctx context.Context, id string) (*domain.Assignment, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	return (&tx{d: &s.data}).Assignment(ctx, id)
}

func (s *Store) AssignmentForOrder(ctx context.Context, orderID string) (*domain.Assignment, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	return (&tx{d: &s.data}).AssignmentForOrder(ctx, orderID)
}

func (s *Store) WaitingAssignments(_ context.Context, limit int) ([]*domain.Assignment, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	var out []*domain.Assignment
	for _, a := range s.data.assignments {
		if a.Status == domain.AssignmentWaiting {
			a := a
			out = append(out, &a)
		}
	}
	sort.Slice(out, func(i, j int) bool { return out[i].CreatedAt.Before(out[j].CreatedAt) })
	if len(out) > limit {
		out = out[:limit]
	}
	return out, nil
}

func (s *Store) OfferForCourier(_ context.Context, courierID string) (*domain.Assignment, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, a := range s.data.assignments {
		if a.Status == domain.AssignmentOffered && a.Offer.CourierID == courierID {
			return &a, nil
		}
	}
	return nil, domain.ErrNotFound
}

func (s *Store) ExpiredOffers(_ context.Context, now time.Time, limit int) ([]*domain.Assignment, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	var out []*domain.Assignment
	for _, a := range s.data.assignments {
		if a.Status == domain.AssignmentOffered && !a.Offer.ExpiresAt.After(now) {
			out = append(out, &a)
		}
	}
	sort.Slice(out, func(i, j int) bool { return out[i].Offer.ExpiresAt.Before(out[j].Offer.ExpiresAt) })
	if len(out) > limit {
		out = out[:limit]
	}
	return out, nil
}

func (s *Store) Pickup(_ context.Context, id string) (domain.Pickup, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	p, ok := s.data.pickups[id]
	if !ok {
		return domain.Pickup{}, domain.ErrNotFound
	}
	return p, nil
}

func (s *Store) SavePickup(_ context.Context, p domain.Pickup, _ string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.data.pickups[p.ID] = p
	return nil
}

func (s *Store) EventProcessed(_ context.Context, eventID string) (bool, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.data.processed[eventID], nil
}

func (s *Store) MarkEventProcessed(_ context.Context, eventID string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.data.processed[eventID] = true
	return nil
}

func (s *Store) Stats(context.Context) (app.StoreStats, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	st := app.StoreStats{Couriers: map[domain.CourierStatus]int{}}
	for _, c := range s.data.couriers {
		st.Couriers[c.Status]++
	}
	for _, a := range s.data.assignments {
		if a.Status != domain.AssignmentWaiting {
			continue
		}
		st.Waiting++
		if st.OldestWaitingSince.IsZero() || a.CreatedAt.Before(st.OldestWaitingSince) {
			st.OldestWaitingSince = a.CreatedAt
		}
	}
	return st, nil
}

// OnlineCouriers returns couriers that are not offline, by id.
func (s *Store) OnlineCouriers(_ context.Context, limit int) ([]*domain.Courier, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	var out []*domain.Courier
	for _, c := range s.data.couriers {
		if c.Status != domain.CourierOffline {
			cp := c
			out = append(out, &cp)
		}
	}
	sort.Slice(out, func(i, j int) bool { return out[i].ID < out[j].ID })
	if len(out) > limit {
		out = out[:limit]
	}
	return out, nil
}

// Events returns everything written to the outbox (for tests).
func (s *Store) Events() []outbox.Event {
	s.mu.Lock()
	defer s.mu.Unlock()
	return append([]outbox.Event(nil), s.data.events...)
}

type tx struct{ d *data }

func (t *tx) Courier(_ context.Context, id string) (*domain.Courier, error) {
	c, ok := t.d.couriers[id]
	if !ok {
		return nil, domain.ErrNotFound
	}
	return &c, nil
}

func (t *tx) Assignment(_ context.Context, id string) (*domain.Assignment, error) {
	a, ok := t.d.assignments[id]
	if !ok {
		return nil, domain.ErrNotFound
	}
	return &a, nil
}

func (t *tx) AssignmentForOrder(ctx context.Context, orderID string) (*domain.Assignment, error) {
	id, ok := t.d.byOrder[orderID]
	if !ok {
		return nil, domain.ErrNotFound
	}
	return t.Assignment(ctx, id)
}

func (t *tx) InsertCourier(_ context.Context, c *domain.Courier) error {
	if _, ok := t.d.couriers[c.ID]; ok {
		return domain.ErrConflict
	}
	c.Version = 1
	t.d.couriers[c.ID] = *c
	return nil
}

func (t *tx) UpdateCourier(_ context.Context, c *domain.Courier) error {
	stored, ok := t.d.couriers[c.ID]
	if !ok {
		return domain.ErrNotFound
	}
	if stored.Version != c.Version {
		return domain.ErrConflict
	}
	c.Version++
	t.d.couriers[c.ID] = *c
	return nil
}

func (t *tx) InsertAssignment(_ context.Context, a *domain.Assignment) error {
	if _, ok := t.d.byOrder[a.OrderID]; ok {
		return domain.ErrConflict
	}
	a.Version = 1
	t.d.assignments[a.ID] = *a
	t.d.byOrder[a.OrderID] = a.ID
	return nil
}

func (t *tx) UpdateAssignment(_ context.Context, a *domain.Assignment) error {
	stored, ok := t.d.assignments[a.ID]
	if !ok {
		return domain.ErrNotFound
	}
	if stored.Version != a.Version {
		return domain.ErrConflict
	}
	if a.Status == domain.AssignmentOffered { // like the unique index in Postgres: one open offer per courier
		for id, other := range t.d.assignments {
			if id != a.ID && other.Status == domain.AssignmentOffered && other.Offer.CourierID == a.Offer.CourierID {
				return domain.ErrConflict
			}
		}
	}
	a.Version++
	a.DeclinedBy = append([]string(nil), a.DeclinedBy...) // no slice shared with the caller
	t.d.assignments[a.ID] = *a
	return nil
}

func (t *tx) AddEvents(_ context.Context, events ...outbox.Event) error {
	t.d.events = append(t.d.events, events...)
	return nil
}
