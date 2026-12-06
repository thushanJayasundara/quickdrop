// Package postgres implements app.OrderRepository with PostgreSQL (pgx).
//
// Every write runs in one transaction together with its outbox events, so an order change
// and the event announcing it are saved together or not at all.
package postgres

import (
	"context"
	"errors"
	"fmt"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgconn"
	"github.com/jackc/pgx/v5/pgxpool"

	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/app"
	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/domain"
	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/outbox"
)

// Repository is the Postgres adapter for the OrderRepository port.
type Repository struct {
	pool *pgxpool.Pool
}

var _ app.OrderRepository = (*Repository)(nil)

// New wraps a connection pool.
func New(pool *pgxpool.Pool) *Repository { return &Repository{pool: pool} }

// SetLocation places a product on a shelf slot. Not part of the port: seed data and tests.
func (r *Repository) SetLocation(ctx context.Context, storeID, productID uuid.UUID, location string) error {
	_, err := r.pool.Exec(ctx,
		`INSERT INTO shelf_slots (store_id, product_id, location) VALUES ($1, $2, $3)
		 ON CONFLICT (store_id, product_id) DO UPDATE SET location = EXCLUDED.location`,
		storeID, productID, location)
	return err
}

// Create inserts the order, its lines and its events in one transaction.
func (r *Repository) Create(ctx context.Context, o *domain.Order, events []outbox.Event) error {
	return r.inTx(ctx, func(tx pgx.Tx) error {
		_, err := tx.Exec(ctx,
			`INSERT INTO orders (id, store_id, customer_id, status, picker_id, courier_id, cancel_reason,
			                     version, created_at, updated_at)
			 VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10)`,
			o.ID, o.StoreID, o.CustomerID, string(o.Status), nullable(o.PickerID), nullable(o.CourierID),
			nullable(o.CancelReason), o.Version, o.CreatedAt, o.UpdatedAt)
		if isUniqueViolation(err) {
			return app.ErrOrderExists
		}
		if err != nil {
			return fmt.Errorf("insert order: %w", err)
		}
		for _, l := range o.Lines {
			if _, err := tx.Exec(ctx,
				`INSERT INTO order_lines (order_id, product_id, location, ordered, picked, short, name_snapshot, unit_price_cents)
				 VALUES ($1, $2, $3, $4, $5, $6, $7, $8)`,
				o.ID, l.ProductID, l.Location, l.Ordered, l.Picked, l.Short, l.Name, l.UnitPriceCents); err != nil {
				return fmt.Errorf("insert line: %w", err)
			}
		}
		return insertEvents(ctx, tx, events)
	})
}

// Get loads one order with its lines.
func (r *Repository) Get(ctx context.Context, id uuid.UUID) (*domain.Order, error) {
	orders, err := r.query(ctx, `WHERE o.id = $1`, id)
	if err != nil {
		return nil, err
	}
	if len(orders) == 0 {
		return nil, app.ErrNotFound
	}
	return orders[0], nil
}

// Update saves the order only if its version is still the one that was loaded.
//
// The check and the write are one statement: UPDATE ... WHERE version = $loaded. If another
// request saved first, the version moved on, 0 rows match, and this request gets ErrConflict.
// No row stays locked while a picker thinks; the database only says yes or no at save time.
func (r *Repository) Update(ctx context.Context, o *domain.Order, events []outbox.Event) error {
	err := r.inTx(ctx, func(tx pgx.Tx) error {
		tag, err := tx.Exec(ctx,
			`UPDATE orders
			    SET status = $3, picker_id = $4, courier_id = $5, cancel_reason = $6,
			        updated_at = $7, version = version + 1
			  WHERE id = $1 AND version = $2`,
			o.ID, o.Version, string(o.Status), nullable(o.PickerID), nullable(o.CourierID),
			nullable(o.CancelReason), o.UpdatedAt)
		if err != nil {
			return fmt.Errorf("update order: %w", err)
		}
		if tag.RowsAffected() == 0 {
			var exists bool
			if err := tx.QueryRow(ctx, `SELECT EXISTS (SELECT 1 FROM orders WHERE id = $1)`, o.ID).Scan(&exists); err != nil {
				return err
			}
			if !exists {
				return app.ErrNotFound
			}
			return app.ErrConflict
		}
		for _, l := range o.Lines {
			if _, err := tx.Exec(ctx,
				`UPDATE order_lines SET picked = $3, short = $4 WHERE order_id = $1 AND product_id = $2`,
				o.ID, l.ProductID, l.Picked, l.Short); err != nil {
				return fmt.Errorf("update line: %w", err)
			}
		}
		return insertEvents(ctx, tx, events)
	})
	if err == nil {
		o.Version++ // the caller now holds what is stored
	}
	return err
}

// ListByStore returns orders in the given statuses, oldest first.
func (r *Repository) ListByStore(ctx context.Context, storeID uuid.UUID, statuses []domain.Status, limit int) ([]*domain.Order, error) {
	s := make([]string, len(statuses))
	for i, st := range statuses {
		s[i] = string(st)
	}
	return r.query(ctx, `WHERE o.store_id = $1 AND o.status = ANY($2) ORDER BY o.created_at, o.id LIMIT $3`,
		storeID, s, limit)
}

// Locations returns the shelf slot of each known product.
func (r *Repository) Locations(ctx context.Context, storeID uuid.UUID, productIDs []uuid.UUID) (map[uuid.UUID]string, error) {
	rows, err := r.pool.Query(ctx,
		`SELECT product_id, location FROM shelf_slots WHERE store_id = $1 AND product_id = ANY($2::uuid[])`,
		storeID, uuidStrings(productIDs))
	if err != nil {
		return nil, fmt.Errorf("query shelf slots: %w", err)
	}
	defer rows.Close()
	out := map[uuid.UUID]string{}
	for rows.Next() {
		var id uuid.UUID
		var loc string
		if err := rows.Scan(&id, &loc); err != nil {
			return nil, err
		}
		out[id] = loc
	}
	return out, rows.Err()
}

// --- helpers -----------------------------------------------------------------------------

// query loads orders matching the WHERE/ORDER/LIMIT tail, then their lines in one more query
// (two queries in total, not one per order).
func (r *Repository) query(ctx context.Context, tail string, args ...any) ([]*domain.Order, error) {
	rows, err := r.pool.Query(ctx,
		`SELECT o.id, o.store_id, o.customer_id, o.status, o.picker_id, o.courier_id, o.cancel_reason,
		        o.version, o.created_at, o.updated_at
		   FROM orders o `+tail, args...)
	if err != nil {
		return nil, fmt.Errorf("query orders: %w", err)
	}
	var orders []*domain.Order
	byID := map[uuid.UUID]*domain.Order{}
	ids := []uuid.UUID{}
	for rows.Next() {
		var o domain.Order
		var status string
		var picker, courier, reason *string
		if err := rows.Scan(&o.ID, &o.StoreID, &o.CustomerID, &status, &picker, &courier, &reason,
			&o.Version, &o.CreatedAt, &o.UpdatedAt); err != nil {
			rows.Close()
			return nil, err
		}
		o.Status = domain.Status(status)
		o.PickerID, o.CourierID, o.CancelReason = deref(picker), deref(courier), deref(reason)
		orders = append(orders, &o)
		byID[o.ID] = &o
		ids = append(ids, o.ID)
	}
	rows.Close()
	if err := rows.Err(); err != nil {
		return nil, err
	}
	if len(ids) == 0 {
		return nil, nil
	}

	lineRows, err := r.pool.Query(ctx,
		`SELECT order_id, product_id, location, ordered, picked, short, name_snapshot, unit_price_cents
		   FROM order_lines WHERE order_id = ANY($1::uuid[]) ORDER BY order_id, product_id`, uuidStrings(ids))
	if err != nil {
		return nil, fmt.Errorf("query lines: %w", err)
	}
	defer lineRows.Close()
	for lineRows.Next() {
		var orderID uuid.UUID
		var l domain.Line
		if err := lineRows.Scan(&orderID, &l.ProductID, &l.Location, &l.Ordered, &l.Picked, &l.Short,
			&l.Name, &l.UnitPriceCents); err != nil {
			return nil, err
		}
		byID[orderID].Lines = append(byID[orderID].Lines, l)
	}
	return orders, lineRows.Err()
}

func insertEvents(ctx context.Context, tx pgx.Tx, events []outbox.Event) error {
	for _, e := range events {
		if _, err := tx.Exec(ctx,
			`INSERT INTO outbox (id, aggregate_type, aggregate_id, event_type, payload, created_at)
			 VALUES ($1, $2, $3, $4, $5, $6)`,
			e.ID, e.AggregateType, e.AggregateID, e.EventType, []byte(e.Payload), e.CreatedAt); err != nil {
			return fmt.Errorf("insert outbox event: %w", err)
		}
	}
	return nil
}

// inTx runs fn in a transaction: commit if fn returns nil, roll back otherwise.
func (r *Repository) inTx(ctx context.Context, fn func(pgx.Tx) error) error {
	tx, err := r.pool.Begin(ctx)
	if err != nil {
		return fmt.Errorf("begin: %w", err)
	}
	defer func() { _ = tx.Rollback(ctx) }() // no-op after a successful commit
	if err := fn(tx); err != nil {
		return err
	}
	return tx.Commit(ctx)
}

// uuidStrings sends a list of ids as text[]; the SQL casts it to uuid[].
func uuidStrings(ids []uuid.UUID) []string {
	out := make([]string, len(ids))
	for i, id := range ids {
		out[i] = id.String()
	}
	return out
}

func nullable(s string) *string {
	if s == "" {
		return nil
	}
	return &s
}

func deref(s *string) string {
	if s == nil {
		return ""
	}
	return *s
}

func isUniqueViolation(err error) bool {
	var pgErr *pgconn.PgError
	return errors.As(err, &pgErr) && pgErr.Code == "23505"
}
