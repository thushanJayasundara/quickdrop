// Package memory is an in-memory implementation of app.StockRepository.
// Used by the use case tests; it keeps the same all-or-nothing promises as the Postgres
// adapter, using one mutex instead of database transactions.
package memory

import (
	"context"
	"fmt"
	"sort"
	"sync"
	"time"

	"github.com/google/uuid"

	"github.com/thushanJayasundara/quickdrop/services/inventory-service/internal/app"
	"github.com/thushanJayasundara/quickdrop/services/inventory-service/internal/domain"
)

type key struct{ store, product uuid.UUID }

// Repository satisfies app.StockRepository. There is no "implements" keyword in Go:
// having the right methods is enough. The line below makes the compiler check it.
type Repository struct {
	mu           sync.Mutex
	stock        map[key]*domain.StockItem
	lots         map[key][]domain.Lot
	reservations map[uuid.UUID]*domain.Reservation // by order id
	reportedOn   map[uuid.UUID]time.Time           // lot id -> store day of the last LotNearExpiry
	Movements    []domain.Movement
	NearExpiry   []app.NearExpiryLot // every LotNearExpiry "event" written, for tests
}

var _ app.StockRepository = (*Repository)(nil)

// New returns an empty repository.
func New() *Repository {
	return &Repository{
		stock:        map[key]*domain.StockItem{},
		lots:         map[key][]domain.Lot{},
		reservations: map[uuid.UUID]*domain.Reservation{},
		reportedOn:   map[uuid.UUID]time.Time{},
	}
}

// CreateReservation reserves all lines or none.
func (r *Repository) CreateReservation(_ context.Context, res *domain.Reservation) error {
	r.mu.Lock()
	defer r.mu.Unlock()

	if _, exists := r.reservations[res.OrderID]; exists {
		return app.ErrReservationExists
	}
	// Check every line first, then change anything: all or nothing.
	for _, l := range res.Lines {
		s := r.stock[key{res.StoreID, l.ProductID}]
		if s == nil || s.Available() < l.Quantity {
			return domain.ErrInsufficientStock
		}
	}
	for _, l := range res.Lines {
		_ = r.stock[key{res.StoreID, l.ProductID}].Reserve(l.Quantity)
	}
	r.reservations[res.OrderID] = clone(res)
	return nil
}

// FindReservationByOrder returns a copy, like a database would.
func (r *Repository) FindReservationByOrder(_ context.Context, orderID uuid.UUID) (*domain.Reservation, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	res, ok := r.reservations[orderID]
	if !ok {
		return nil, app.ErrNotFound
	}
	return clone(res), nil
}

// SaveCommitted takes the items off the shelf, oldest lots first.
func (r *Repository) SaveCommitted(_ context.Context, res *domain.Reservation, at time.Time) error {
	r.mu.Lock()
	defer r.mu.Unlock()
	stored, ok := r.reservations[res.OrderID]
	from := domain.StatusPending
	if res.Late {
		from = domain.StatusExpired
	}
	if !ok || stored.Status != from {
		return app.ErrConflict
	}
	if res.Late { // all or nothing, like the database transaction
		for _, l := range res.Lines {
			if l.Quantity > r.stock[key{res.StoreID, l.ProductID}].Available() {
				return fmt.Errorf("product %s: %w", l.ProductID, domain.ErrInsufficientStock)
			}
		}
	}
	for _, l := range res.Lines {
		k := key{res.StoreID, l.ProductID}
		take := r.stock[k].Commit
		if res.Late {
			take = r.stock[k].Sell
		}
		if err := take(l.Quantity); err != nil {
			return err
		}
		r.takeFromLots(k, l.Quantity)
		m, _ := domain.NewMovement(res.StoreID, l.ProductID, -l.Quantity, domain.ReasonSale, res.OrderID, at)
		r.Movements = append(r.Movements, m)
	}
	for _, l := range res.Returned { // short picks go back on sale
		if err := r.stock[key{res.StoreID, l.ProductID}].Release(l.Quantity); err != nil {
			return err
		}
	}
	stored.Status = res.Status
	return nil
}

// SaveReleased puts the reserved quantities back on sale.
func (r *Repository) SaveReleased(_ context.Context, res *domain.Reservation) error {
	r.mu.Lock()
	defer r.mu.Unlock()
	stored, ok := r.reservations[res.OrderID]
	if !ok || stored.Status != domain.StatusPending {
		return app.ErrConflict
	}
	for _, l := range res.Lines {
		if err := r.stock[key{res.StoreID, l.ProductID}].Release(l.Quantity); err != nil {
			return err
		}
	}
	stored.Status = res.Status
	return nil
}

// FindExpiredReservations returns pending reservations past their expiry, oldest first.
func (r *Repository) FindExpiredReservations(_ context.Context, now time.Time, limit int) ([]*domain.Reservation, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	var due []*domain.Reservation
	for _, res := range r.reservations {
		if res.IsExpired(now) {
			due = append(due, clone(res))
		}
	}
	sort.Slice(due, func(i, j int) bool { return due[i].ExpiresAt.Before(due[j].ExpiresAt) })
	if len(due) > limit {
		due = due[:limit]
	}
	return due, nil
}

// Receive adds a lot and stock on hand.
func (r *Repository) Receive(_ context.Context, d app.Delivery) error {
	r.mu.Lock()
	defer r.mu.Unlock()
	k := key{d.StoreID, d.ProductID}
	s := r.stock[k]
	if s == nil {
		s = &domain.StockItem{StoreID: d.StoreID, ProductID: d.ProductID}
		r.stock[k] = s
	}
	if err := s.Receive(d.Quantity); err != nil {
		return err
	}
	r.lots[k] = append(r.lots[k], domain.Lot{ID: uuid.New(), Quantity: d.Quantity, ExpiresOn: d.ExpiresOn, ReceivedAt: d.At})
	m, _ := domain.NewMovement(d.StoreID, d.ProductID, d.Quantity, domain.ReasonReceived, d.RefID, d.At)
	r.Movements = append(r.Movements, m)
	return nil
}

// StockLevels returns copies of the stock items that exist.
func (r *Repository) StockLevels(_ context.Context, storeID uuid.UUID, productIDs []uuid.UUID) ([]domain.StockItem, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	var items []domain.StockItem
	for _, p := range productIDs {
		if s := r.stock[key{storeID, p}]; s != nil {
			items = append(items, *s)
		}
	}
	return items, nil
}

// ReportLotsNearExpiry reports each lot with stock that expires in [today, lastDay] once per day.
func (r *Repository) ReportLotsNearExpiry(_ context.Context, today, lastDay time.Time, _ time.Time,
	limit int) ([]app.NearExpiryLot, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	var found []app.NearExpiryLot
	for k, lots := range r.lots {
		for _, l := range lots {
			// Compare whole dates, like a Postgres DATE column: the time of day is ignored.
			day := time.Date(l.ExpiresOn.Year(), l.ExpiresOn.Month(), l.ExpiresOn.Day(), 0, 0, 0, 0, time.UTC)
			if l.Quantity <= 0 || day.Before(today) || day.After(lastDay) {
				continue
			}
			if last, ok := r.reportedOn[l.ID]; ok && !last.Before(today) {
				continue
			}
			found = append(found, app.NearExpiryLot{LotID: l.ID, StoreID: k.store, ProductID: k.product,
				Quantity: l.Quantity, ExpiresOn: day})
		}
	}
	// Same order as the SQL (map order is random in Go), then the limit.
	sort.Slice(found, func(i, j int) bool {
		if !found[i].ExpiresOn.Equal(found[j].ExpiresOn) {
			return found[i].ExpiresOn.Before(found[j].ExpiresOn)
		}
		return found[i].LotID.String() < found[j].LotID.String()
	})
	if len(found) > limit {
		found = found[:limit]
	}
	for _, l := range found {
		r.reportedOn[l.LotID] = today
	}
	r.NearExpiry = append(r.NearExpiry, found...)
	return found, nil
}

// ExpiringLots lists lots of one store with stock that expire on or before lastDay, soonest first.
func (r *Repository) ExpiringLots(_ context.Context, storeID uuid.UUID, lastDay time.Time, limit int) ([]app.NearExpiryLot, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	var found []app.NearExpiryLot
	for k, lots := range r.lots {
		if k.store != storeID {
			continue
		}
		for _, l := range lots {
			day := time.Date(l.ExpiresOn.Year(), l.ExpiresOn.Month(), l.ExpiresOn.Day(), 0, 0, 0, 0, time.UTC)
			if l.Quantity > 0 && !day.After(lastDay) {
				found = append(found, app.NearExpiryLot{LotID: l.ID, StoreID: k.store, ProductID: k.product,
					Quantity: l.Quantity, ExpiresOn: day})
			}
		}
	}
	sort.Slice(found, func(i, j int) bool {
		if !found[i].ExpiresOn.Equal(found[j].ExpiresOn) {
			return found[i].ExpiresOn.Before(found[j].ExpiresOn)
		}
		return found[i].LotID.String() < found[j].LotID.String()
	})
	if len(found) > limit {
		found = found[:limit]
	}
	return found, nil
}

// Lots returns a copy of the lots of one product, for tests.
func (r *Repository) Lots(storeID, productID uuid.UUID) []domain.Lot {
	r.mu.Lock()
	defer r.mu.Unlock()
	return append([]domain.Lot(nil), r.lots[key{storeID, productID}]...)
}

func (r *Repository) takeFromLots(k key, qty int) {
	takes, err := domain.PickFEFO(r.lots[k], qty)
	if err != nil {
		return
	}
	byID := map[uuid.UUID]int{}
	for _, t := range takes {
		byID[t.LotID] = t.Quantity
	}
	for i := range r.lots[k] {
		r.lots[k][i].Quantity -= byID[r.lots[k][i].ID]
	}
}

func clone(res *domain.Reservation) *domain.Reservation {
	c := *res
	c.Lines = append([]domain.ReservationLine(nil), res.Lines...)
	return &c
}
