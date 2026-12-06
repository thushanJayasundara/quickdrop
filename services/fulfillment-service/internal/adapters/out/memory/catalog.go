package memory

import (
	"context"
	"sync"

	"github.com/google/uuid"

	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/app"
)

// Catalog is an in-memory app.Catalog for tests: it knows the prices set with SetPrice, and
// answers like catalog-service does (unknown products are left out).
type Catalog struct {
	mu     sync.Mutex
	prices map[uuid.UUID]app.Price
	err    error
	calls  int
}

var _ app.Catalog = (*Catalog)(nil)

// NewCatalog returns a catalog that sells nothing yet.
func NewCatalog() *Catalog { return &Catalog{prices: map[uuid.UUID]app.Price{}} }

// SetPrice makes the store sell a product at a price (all stores share it in tests).
func (c *Catalog) SetPrice(productID uuid.UUID, name string, cents int64) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.prices[productID] = app.Price{ProductID: productID, Name: name, UnitPriceCents: cents}
}

// Fail makes every call return err (nil = answer normally again), e.g. app.ErrPricesUnavailable.
func (c *Catalog) Fail(err error) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.err = err
}

// Calls says how often Prices was called.
func (c *Catalog) Calls() int {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.calls
}

// Prices returns the known prices of the asked products.
func (c *Catalog) Prices(_ context.Context, _ uuid.UUID, productIDs []uuid.UUID) (map[uuid.UUID]app.Price, error) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.calls++
	if c.err != nil {
		return nil, c.err
	}
	out := make(map[uuid.UUID]app.Price, len(productIDs))
	for _, id := range productIDs {
		if p, ok := c.prices[id]; ok {
			out[id] = p
		}
	}
	return out, nil
}
