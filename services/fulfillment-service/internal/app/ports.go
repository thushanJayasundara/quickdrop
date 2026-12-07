// Package app holds the fulfillment use cases. It depends only on the domain and on the
// ports below. Adapters (Postgres, the inventory gRPC client, in-memory fakes) implement
// the ports; app never imports them.
package app

import (
	"context"
	"errors"

	"github.com/google/uuid"

	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/domain"
	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/outbox"
)

// Errors the ports may return, on top of the domain errors.
var (
	ErrNotFound    = errors.New("order not found")
	ErrOrderExists = errors.New("order already exists")
	ErrConflict    = errors.New("order was changed by another request, reload and try again")

	// ErrOutOfStock: inventory could not reserve every line. The customer must change the cart.
	ErrOutOfStock = errors.New("not enough stock for this order")
	// ErrStockUnavailable: inventory did not answer (down, timeout). Safe to retry later.
	ErrStockUnavailable = errors.New("inventory is not available, try again")
	// ErrReservationLost: inventory no longer holds stock for this order and could not take it
	// from free stock either (the hold ran out and the items were sold meanwhile, or the
	// reservation was released). A late pack whose stock is still free succeeds in inventory,
	// so this means: put the items back and cancel the order.
	ErrReservationLost = errors.New("the stock for this order is gone: its hold ran out and the items were sold meanwhile")

	// ErrNotSold: catalog has no price for a product in this store. The cart must change.
	ErrNotSold = errors.New("product is not sold in this store")
	// ErrPricesUnavailable: catalog did not answer (down, timeout). Safe to retry later.
	ErrPricesUnavailable = errors.New("catalog is not available, try again")

	// ErrBadQueueFilter: the queue lists open orders only. Closed ones grow forever and
	// belong in reports, not on the picker screen.
	ErrBadQueueFilter = errors.New("queue lists open orders only: PLACED, PICKING, PICKED or PACKED")
)

// OrderRepository is everything the use cases need from storage.
// Create and Update save the order AND its events in one transaction (transactional outbox).
type OrderRepository interface {
	// Create saves a new order. Returns ErrOrderExists if the id is taken.
	Create(ctx context.Context, o *domain.Order, events []outbox.Event) error

	// Get returns ErrNotFound if there is no such order.
	Get(ctx context.Context, id uuid.UUID) (*domain.Order, error)

	// Update saves o only if nobody saved it since it was loaded (o.Version must still match),
	// then bumps o.Version. Returns ErrConflict otherwise: optimistic locking.
	Update(ctx context.Context, o *domain.Order, events []outbox.Event) error

	// ListByStore returns orders of one store in the given statuses, oldest first (picker queue).
	ListByStore(ctx context.Context, storeID uuid.UUID, statuses []domain.Status, limit int) ([]*domain.Order, error)

	// Locations returns the shelf slot of each product in a store. Unknown products are left out.
	Locations(ctx context.Context, storeID uuid.UUID, productIDs []uuid.UUID) (map[uuid.UUID]string, error)
}

// StockLine is one product and quantity sent to inventory.
type StockLine struct {
	ProductID uuid.UUID
	Quantity  int
}

// Stock is inventory-service as fulfillment sees it. The gRPC client (F3) implements it.
// Every call is keyed by order id and idempotent on the inventory side, so retries are safe.
type Stock interface {
	// Reserve holds every line or none. ErrOutOfStock if any line is short.
	Reserve(ctx context.Context, orderID, storeID uuid.UUID, lines []StockLine) error
	// Commit takes the picked items off the shelf. Lines not picked (short picks) go back on sale.
	Commit(ctx context.Context, orderID uuid.UUID, picked []StockLine) error
	// Release puts the whole reservation back on sale (order cancelled).
	Release(ctx context.Context, orderID uuid.UUID) error
}

// Price is what catalog says one product costs right now in one store.
type Price struct {
	ProductID      uuid.UUID
	Name           string
	UnitPriceCents int64
}

// Catalog is catalog-service as fulfillment sees it. The gRPC client implements it.
type Catalog interface {
	// Prices returns the current price of each product in the store. Products the store does
	// not sell are simply missing from the map. ErrPricesUnavailable if catalog cannot answer.
	Prices(ctx context.Context, storeID uuid.UUID, productIDs []uuid.UUID) (map[uuid.UUID]Price, error)
}
