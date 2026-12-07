// Package postgres implements app.StockRepository with PostgreSQL (pgx).
//
// Every port method runs in one transaction. Stock rows are always changed in the same order
// (sorted by product id), so two orders for the same products can never deadlock each other.
package postgres

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"sort"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgconn"
	"github.com/jackc/pgx/v5/pgxpool"

	"github.com/thushanJayasundara/quickdrop/services/inventory-service/internal/app"
	"github.com/thushanJayasundara/quickdrop/services/inventory-service/internal/domain"
)

// Repository is the Postgres adapter for the StockRepository port.
type Repository struct {
	pool *pgxpool.Pool
}

// Compile-time check that the adapter satisfies the port.
var _ app.StockRepository = (*Repository)(nil)

// New wraps a connection pool.
func New(pool *pgxpool.Pool) *Repository {
	return &Repository{pool: pool}
}

// UpsertStore creates or renames a store. Not part of the port: used for seed data and tests.
func (r *Repository) UpsertStore(ctx context.Context, id uuid.UUID, name string) error {
	_, err := r.pool.Exec(ctx,
		`INSERT INTO stores (id, name) VALUES ($1, $2) ON CONFLICT (id) DO UPDATE SET name = EXCLUDED.name`, id, name)
	return err
}

// CreateReservation reserves every line or none, and saves the reservation.
func (r *Repository) CreateReservation(ctx context.Context, res *domain.Reservation) error {
	return r.inTx(ctx, func(tx pgx.Tx) error {
		_, err := tx.Exec(ctx,
			`INSERT INTO reservations (id, order_id, store_id, status, created_at, expires_at)
			 VALUES ($1, $2, $3, $4, $5, $6)`,
			res.ID, res.OrderID, res.StoreID, string(res.Status), res.CreatedAt, res.ExpiresAt)
		if isUniqueViolation(err) {
			return app.ErrReservationExists
		}
		if isForeignKeyViolation(err) {
			return app.ErrUnknownStore
		}
		if err != nil {
			return fmt.Errorf("insert reservation: %w", err)
		}

		for _, l := range sortedLines(res.Lines) {
			// THE line that prevents overselling. The WHERE re-checks availability on the row
			// itself, and Postgres runs concurrent UPDATEs of one row one after the other.
			// The loser sees the winner's change and matches 0 rows. No SELECT first, no app locks.
			tag, err := tx.Exec(ctx,
				`UPDATE stock_items
				    SET reserved = reserved + $3, version = version + 1, updated_at = now()
				  WHERE store_id = $1 AND product_id = $2 AND on_hand - reserved >= $3`,
				res.StoreID, l.ProductID, l.Quantity)
			if err != nil {
				return fmt.Errorf("reserve %s: %w", l.ProductID, err)
			}
			if tag.RowsAffected() == 0 {
				// Returning an error rolls back the whole transaction: lines reserved
				// earlier in this loop are undone too. All or nothing.
				return fmt.Errorf("product %s: %w", l.ProductID, domain.ErrInsufficientStock)
			}
			if _, err := tx.Exec(ctx,
				`INSERT INTO reservation_lines (reservation_id, product_id, quantity) VALUES ($1, $2, $3)`,
				res.ID, l.ProductID, l.Quantity); err != nil {
				return fmt.Errorf("insert reservation line: %w", err)
			}
			if err := insertEvent(ctx, tx, "StockReserved", res.StoreID, l.ProductID, l.Quantity, res.OrderID, res.CreatedAt); err != nil {
				return err
			}
		}
		return nil
	})
}

// FindReservationByOrder loads a reservation and its lines.
func (r *Repository) FindReservationByOrder(ctx context.Context, orderID uuid.UUID) (*domain.Reservation, error) {
	res := &domain.Reservation{}
	var status string
	err := r.pool.QueryRow(ctx,
		`SELECT id, order_id, store_id, status, created_at, expires_at FROM reservations WHERE order_id = $1`, orderID).
		Scan(&res.ID, &res.OrderID, &res.StoreID, &status, &res.CreatedAt, &res.ExpiresAt)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, app.ErrNotFound
	}
	if err != nil {
		return nil, fmt.Errorf("load reservation: %w", err)
	}
	res.Status = domain.ReservationStatus(status)

	lines, err := r.loadLines(ctx, []uuid.UUID{res.ID})
	if err != nil {
		return nil, err
	}
	res.Lines = lines[res.ID]
	return res, nil
}

// SaveCommitted moves the reserved items off the shelf, oldest lots first, and writes the ledger.
//
// A late commit (res.Late: the reservation had EXPIRED) holds nothing any more, so it takes the
// items from FREE stock: on_hand - reserved must cover them, or the whole pack is refused with
// ErrInsufficientStock. Stock promised to other orders is never touched.
func (r *Repository) SaveCommitted(ctx context.Context, res *domain.Reservation, at time.Time) error {
	from, take := domain.StatusPending,
		`UPDATE stock_items
		    SET on_hand = on_hand - $3, reserved = reserved - $3, version = version + 1, updated_at = now()
		  WHERE store_id = $1 AND product_id = $2 AND reserved >= $3 AND on_hand >= $3`
	notEnough := domain.ErrReservedExceeded
	if res.Late {
		from, take = domain.StatusExpired,
			`UPDATE stock_items
			    SET on_hand = on_hand - $3, version = version + 1, updated_at = now()
			  WHERE store_id = $1 AND product_id = $2 AND on_hand - reserved >= $3`
		notEnough = domain.ErrInsufficientStock
	}
	return r.inTx(ctx, func(tx pgx.Tx) error {
		if err := moveStatus(ctx, tx, res.ID, from, domain.StatusCommitted); err != nil {
			return err
		}
		for _, l := range sortedLines(res.Lines) {
			tag, err := tx.Exec(ctx, take, res.StoreID, l.ProductID, l.Quantity)
			if err != nil {
				return fmt.Errorf("commit %s: %w", l.ProductID, err)
			}
			if tag.RowsAffected() == 0 {
				return fmt.Errorf("product %s: %w", l.ProductID, notEnough)
			}
			if err := takeFromLots(ctx, tx, res.StoreID, l.ProductID, l.Quantity); err != nil {
				return err
			}
			if err := insertMovement(ctx, tx, res.StoreID, l.ProductID, -l.Quantity, domain.ReasonSale, res.OrderID, at); err != nil {
				return err
			}
			if err := insertEvent(ctx, tx, "StockCommitted", res.StoreID, l.ProductID, l.Quantity, res.OrderID, at); err != nil {
				return err
			}
		}
		// Short picks: what was reserved but not picked goes back on sale, same transaction.
		for _, l := range sortedLines(res.Returned) {
			tag, err := tx.Exec(ctx,
				`UPDATE stock_items
				    SET reserved = reserved - $3, version = version + 1, updated_at = now()
				  WHERE store_id = $1 AND product_id = $2 AND reserved >= $3`,
				res.StoreID, l.ProductID, l.Quantity)
			if err != nil {
				return fmt.Errorf("return %s: %w", l.ProductID, err)
			}
			if tag.RowsAffected() == 0 {
				return fmt.Errorf("product %s: %w", l.ProductID, domain.ErrReservedExceeded)
			}
			if err := insertEvent(ctx, tx, "StockReleased", res.StoreID, l.ProductID, l.Quantity, res.OrderID, at); err != nil {
				return err
			}
		}
		return nil
	})
}

// SaveReleased gives the reserved quantities back for sale (cancelled or expired).
func (r *Repository) SaveReleased(ctx context.Context, res *domain.Reservation) error {
	return r.inTx(ctx, func(tx pgx.Tx) error {
		if err := moveStatus(ctx, tx, res.ID, domain.StatusPending, res.Status); err != nil {
			return err
		}
		now := time.Now().UTC()
		for _, l := range sortedLines(res.Lines) {
			tag, err := tx.Exec(ctx,
				`UPDATE stock_items
				    SET reserved = reserved - $3, version = version + 1, updated_at = now()
				  WHERE store_id = $1 AND product_id = $2 AND reserved >= $3`,
				res.StoreID, l.ProductID, l.Quantity)
			if err != nil {
				return fmt.Errorf("release %s: %w", l.ProductID, err)
			}
			if tag.RowsAffected() == 0 {
				return fmt.Errorf("product %s: %w", l.ProductID, domain.ErrReservedExceeded)
			}
			if err := insertEvent(ctx, tx, "StockReleased", res.StoreID, l.ProductID, l.Quantity, res.OrderID, now); err != nil {
				return err
			}
		}
		return nil
	})
}

// FindExpiredReservations returns pending reservations past their expiry, oldest first.
func (r *Repository) FindExpiredReservations(ctx context.Context, now time.Time, limit int) ([]*domain.Reservation, error) {
	rows, err := r.pool.Query(ctx,
		`SELECT id, order_id, store_id, status, created_at, expires_at
		   FROM reservations
		  WHERE status = 'PENDING' AND expires_at <= $1
		  ORDER BY expires_at
		  LIMIT $2`, now, limit)
	if err != nil {
		return nil, fmt.Errorf("find expired: %w", err)
	}
	var result []*domain.Reservation
	var ids []uuid.UUID
	for rows.Next() {
		res := &domain.Reservation{}
		var status string
		if err := rows.Scan(&res.ID, &res.OrderID, &res.StoreID, &status, &res.CreatedAt, &res.ExpiresAt); err != nil {
			rows.Close()
			return nil, err
		}
		res.Status = domain.ReservationStatus(status)
		result = append(result, res)
		ids = append(ids, res.ID)
	}
	rows.Close()
	if err := rows.Err(); err != nil {
		return nil, err
	}
	if len(ids) == 0 {
		return nil, nil
	}
	lines, err := r.loadLines(ctx, ids)
	if err != nil {
		return nil, err
	}
	for _, res := range result {
		res.Lines = lines[res.ID]
	}
	return result, nil
}

// Receive adds a delivery as a new lot, raises on-hand stock and writes the ledger.
func (r *Repository) Receive(ctx context.Context, d app.Delivery) error {
	return r.inTx(ctx, func(tx pgx.Tx) error {
		if _, err := tx.Exec(ctx,
			`INSERT INTO stock_items (store_id, product_id, on_hand) VALUES ($1, $2, $3)
			 ON CONFLICT (store_id, product_id) DO UPDATE
			   SET on_hand = stock_items.on_hand + EXCLUDED.on_hand,
			       version = stock_items.version + 1, updated_at = now()`,
			d.StoreID, d.ProductID, d.Quantity); err != nil {
			if isForeignKeyViolation(err) {
				return app.ErrUnknownStore
			}
			return fmt.Errorf("add stock: %w", err)
		}
		if _, err := tx.Exec(ctx,
			`INSERT INTO stock_lots (id, store_id, product_id, quantity, expires_on, received_at)
			 VALUES ($1, $2, $3, $4, $5, $6)`,
			uuid.New(), d.StoreID, d.ProductID, d.Quantity, d.ExpiresOn, d.At); err != nil {
			return fmt.Errorf("insert lot: %w", err)
		}
		if err := insertMovement(ctx, tx, d.StoreID, d.ProductID, d.Quantity, domain.ReasonReceived, d.RefID, d.At); err != nil {
			return err
		}
		return insertEvent(ctx, tx, "StockReceived", d.StoreID, d.ProductID, d.Quantity, d.RefID, d.At)
	})
}

// StockLevels returns the stock of the given products in one store.
func (r *Repository) StockLevels(ctx context.Context, storeID uuid.UUID, productIDs []uuid.UUID) ([]domain.StockItem, error) {
	rows, err := r.pool.Query(ctx,
		`SELECT store_id, product_id, on_hand, reserved FROM stock_items
		  WHERE store_id = $1 AND product_id = ANY($2::uuid[])
		  ORDER BY product_id`, storeID, uuidStrings(productIDs))
	if err != nil {
		return nil, fmt.Errorf("stock levels: %w", err)
	}
	defer rows.Close()
	var items []domain.StockItem
	for rows.Next() {
		var s domain.StockItem
		if err := rows.Scan(&s.StoreID, &s.ProductID, &s.OnHand, &s.Reserved); err != nil {
			return nil, err
		}
		items = append(items, s)
	}
	return items, rows.Err()
}

// --- helpers -----------------------------------------------------------------------------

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

// moveStatus changes a reservation only if it is still in status `from`. Two requests racing to
// commit, cancel or expire the same reservation: exactly one wins, the other gets ErrConflict
// and its transaction changes nothing.
func moveStatus(ctx context.Context, tx pgx.Tx, id uuid.UUID, from, to domain.ReservationStatus) error {
	tag, err := tx.Exec(ctx,
		`UPDATE reservations SET status = $3 WHERE id = $1 AND status = $2`, id, string(from), string(to))
	if err != nil {
		return fmt.Errorf("update reservation status: %w", err)
	}
	if tag.RowsAffected() == 0 {
		return app.ErrConflict
	}
	return nil
}

// takeFromLots locks the product's lots and reduces them oldest-expiry first.
// The FEFO choice itself is the domain function; this only loads and stores.
func takeFromLots(ctx context.Context, tx pgx.Tx, storeID, productID uuid.UUID, qty int) error {
	rows, err := tx.Query(ctx,
		`SELECT id, quantity, expires_on, received_at FROM stock_lots
		  WHERE store_id = $1 AND product_id = $2 AND quantity > 0
		  ORDER BY expires_on, received_at
		  FOR UPDATE`, storeID, productID)
	if err != nil {
		return fmt.Errorf("load lots: %w", err)
	}
	var lots []domain.Lot
	for rows.Next() {
		var l domain.Lot
		if err := rows.Scan(&l.ID, &l.Quantity, &l.ExpiresOn, &l.ReceivedAt); err != nil {
			rows.Close()
			return err
		}
		lots = append(lots, l)
	}
	rows.Close()
	if err := rows.Err(); err != nil {
		return err
	}

	takes, err := domain.PickFEFO(lots, qty)
	if err != nil {
		return fmt.Errorf("lots of %s do not cover %d items: %w", productID, qty, err)
	}
	for _, t := range takes {
		if _, err := tx.Exec(ctx, `UPDATE stock_lots SET quantity = quantity - $2 WHERE id = $1`, t.LotID, t.Quantity); err != nil {
			return fmt.Errorf("reduce lot: %w", err)
		}
	}
	return nil
}

func insertMovement(ctx context.Context, tx pgx.Tx, storeID, productID uuid.UUID, delta int,
	reason domain.MovementReason, refID uuid.UUID, at time.Time) error {
	m, err := domain.NewMovement(storeID, productID, delta, reason, refID, at)
	if err != nil {
		return err
	}
	_, err = tx.Exec(ctx,
		`INSERT INTO stock_movements (id, store_id, product_id, delta, reason, ref_id, at)
		 VALUES ($1, $2, $3, $4, $5, $6, $7)`,
		m.ID, m.StoreID, m.ProductID, m.Delta, string(m.Reason), m.RefID, m.At)
	if err != nil {
		return fmt.Errorf("insert movement: %w", err)
	}
	return nil
}

// insertEvent writes a stock event to the outbox, in the same transaction as the change.
// Key = storeId:productId, so all events for one product in one store stay in order in Kafka.
func insertEvent(ctx context.Context, tx pgx.Tx, eventType string, storeID, productID uuid.UUID,
	qty int, refID uuid.UUID, at time.Time) error {
	payload, err := json.Marshal(map[string]any{
		"storeId": storeID, "productId": productID, "quantity": qty, "refId": refID,
	})
	if err != nil {
		return err
	}
	_, err = tx.Exec(ctx,
		`INSERT INTO outbox (id, aggregate_type, aggregate_id, event_type, payload, created_at)
		 VALUES ($1, 'StockItem', $2, $3, $4, $5)`,
		uuid.New(), storeID.String()+":"+productID.String(), eventType, payload, at)
	if err != nil {
		return fmt.Errorf("insert outbox event: %w", err)
	}
	return nil
}

func (r *Repository) loadLines(ctx context.Context, reservationIDs []uuid.UUID) (map[uuid.UUID][]domain.ReservationLine, error) {
	rows, err := r.pool.Query(ctx,
		`SELECT reservation_id, product_id, quantity FROM reservation_lines
		  WHERE reservation_id = ANY($1::uuid[])
		  ORDER BY product_id`, uuidStrings(reservationIDs))
	if err != nil {
		return nil, fmt.Errorf("load lines: %w", err)
	}
	defer rows.Close()
	result := map[uuid.UUID][]domain.ReservationLine{}
	for rows.Next() {
		var id uuid.UUID
		var l domain.ReservationLine
		if err := rows.Scan(&id, &l.ProductID, &l.Quantity); err != nil {
			return nil, err
		}
		result[id] = append(result[id], l)
	}
	return result, rows.Err()
}

// sortedLines returns the lines ordered by product id. Every transaction touches stock rows
// in this same order, which makes deadlocks between multi-product orders impossible.
func sortedLines(lines []domain.ReservationLine) []domain.ReservationLine {
	s := append([]domain.ReservationLine(nil), lines...)
	sort.Slice(s, func(i, j int) bool { return s[i].ProductID.String() < s[j].ProductID.String() })
	return s
}

func uuidStrings(ids []uuid.UUID) []string {
	s := make([]string, len(ids))
	for i, id := range ids {
		s[i] = id.String()
	}
	return s
}

func isUniqueViolation(err error) bool { return hasCode(err, "23505") }

func isForeignKeyViolation(err error) bool { return hasCode(err, "23503") }

func hasCode(err error, code string) bool {
	var pgErr *pgconn.PgError
	return errors.As(err, &pgErr) && pgErr.Code == code
}
