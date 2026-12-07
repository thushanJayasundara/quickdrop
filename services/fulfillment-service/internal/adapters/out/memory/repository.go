// Package memory is an in-memory app.OrderRepository for the use case tests.
// It keeps the same promises as the Postgres adapter (optimistic locking, events saved
// together with the order), using one mutex instead of database transactions.
package memory

import (
	"context"
	"sort"
	"sync"

	"github.com/google/uuid"

	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/app"
	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/domain"
	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/outbox"
)

type slotKey struct{ store, product uuid.UUID }

// Repository satisfies app.OrderRepository.
type Repository struct {
	mu     sync.Mutex
	orders map[uuid.UUID]*domain.Order
	slots  map[slotKey]string
	Events []outbox.Event // everything "published" to the outbox, for assertions

	// FailNextCreate makes the next Create fail, to test compensation.
	FailNextCreate error
}

var _ app.OrderRepository = (*Repository)(nil)

// New returns an empty repository.
func New() *Repository {
	return &Repository{orders: map[uuid.UUID]*domain.Order{}, slots: map[slotKey]string{}}
}

// SetLocation places a product on a shelf slot.
func (r *Repository) SetLocation(store, product uuid.UUID, location string) {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.slots[slotKey{store, product}] = location
}

func (r *Repository) Create(_ context.Context, o *domain.Order, events []outbox.Event) error {
	r.mu.Lock()
	defer r.mu.Unlock()
	if err := r.FailNextCreate; err != nil {
		r.FailNextCreate = nil
		return err
	}
	if _, ok := r.orders[o.ID]; ok {
		return app.ErrOrderExists
	}
	r.orders[o.ID] = clone(o)
	r.Events = append(r.Events, events...)
	return nil
}

func (r *Repository) Get(_ context.Context, id uuid.UUID) (*domain.Order, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	o, ok := r.orders[id]
	if !ok {
		return nil, app.ErrNotFound
	}
	return clone(o), nil
}

func (r *Repository) Update(_ context.Context, o *domain.Order, events []outbox.Event) error {
	r.mu.Lock()
	defer r.mu.Unlock()
	stored, ok := r.orders[o.ID]
	if !ok {
		return app.ErrNotFound
	}
	if stored.Version != o.Version {
		return app.ErrConflict
	}
	o.Version++
	r.orders[o.ID] = clone(o)
	r.Events = append(r.Events, events...)
	return nil
}

func (r *Repository) ListByStore(_ context.Context, storeID uuid.UUID, statuses []domain.Status, limit int) ([]*domain.Order, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	want := map[domain.Status]bool{}
	for _, s := range statuses {
		want[s] = true
	}
	var out []*domain.Order
	for _, o := range r.orders {
		if o.StoreID == storeID && want[o.Status] {
			out = append(out, clone(o))
		}
	}
	sort.Slice(out, func(i, j int) bool { return out[i].CreatedAt.Before(out[j].CreatedAt) })
	if len(out) > limit {
		out = out[:limit]
	}
	return out, nil
}

func (r *Repository) Locations(_ context.Context, storeID uuid.UUID, productIDs []uuid.UUID) (map[uuid.UUID]string, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	out := map[uuid.UUID]string{}
	for _, p := range productIDs {
		if loc, ok := r.slots[slotKey{storeID, p}]; ok {
			out[p] = loc
		}
	}
	return out, nil
}

// clone copies an order so callers can never change the stored one by accident.
func clone(o *domain.Order) *domain.Order {
	c := *o
	c.Lines = append([]domain.Line(nil), o.Lines...)
	return &c
}
