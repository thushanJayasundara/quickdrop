package postgres

import (
	"context"
	"encoding/json"
	"fmt"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"

	"github.com/thushanJayasundara/quickdrop/services/inventory-service/internal/app"
)

// ReportLotsNearExpiry claims the lots to report with FOR UPDATE SKIP LOCKED (two instances
// never report the same lot at the same moment), writes one outbox event per lot and stamps
// near_expiry_reported_on, all in one transaction.
func (r *Repository) ReportLotsNearExpiry(ctx context.Context, today, lastDay time.Time, at time.Time,
	limit int) ([]app.NearExpiryLot, error) {
	var lots []app.NearExpiryLot
	err := r.inTx(ctx, func(tx pgx.Tx) error {
		rows, err := tx.Query(ctx,
			`SELECT id, store_id, product_id, quantity, expires_on
			   FROM stock_lots
			  WHERE quantity > 0
			    AND expires_on BETWEEN $1 AND $2
			    AND (near_expiry_reported_on IS NULL OR near_expiry_reported_on < $1)
			  ORDER BY expires_on, id
			  LIMIT $3
			  FOR UPDATE SKIP LOCKED`, today, lastDay, limit)
		if err != nil {
			return fmt.Errorf("find lots near expiry: %w", err)
		}
		for rows.Next() {
			var l app.NearExpiryLot
			if err := rows.Scan(&l.LotID, &l.StoreID, &l.ProductID, &l.Quantity, &l.ExpiresOn); err != nil {
				rows.Close()
				return err
			}
			lots = append(lots, l)
		}
		rows.Close()
		if err := rows.Err(); err != nil {
			return err
		}
		if len(lots) == 0 {
			return nil
		}

		ids := make([]uuid.UUID, len(lots))
		for i, l := range lots {
			ids[i] = l.LotID
			if err := insertNearExpiryEvent(ctx, tx, l, today, at); err != nil {
				return err
			}
		}
		if _, err := tx.Exec(ctx,
			`UPDATE stock_lots SET near_expiry_reported_on = $1 WHERE id = ANY($2::uuid[])`,
			today, uuidStrings(ids)); err != nil {
			return fmt.Errorf("mark lots reported: %w", err)
		}
		return nil
	})
	if err != nil {
		return nil, err
	}
	return lots, nil
}

// insertNearExpiryEvent writes LotNearExpiry with the same key as the other stock events
// (storeId:productId), so it lands on inventory.stock in order with them.
func insertNearExpiryEvent(ctx context.Context, tx pgx.Tx, l app.NearExpiryLot, today, at time.Time) error {
	payload, err := json.Marshal(map[string]any{
		"storeId":   l.StoreID,
		"productId": l.ProductID,
		"lotId":     l.LotID,
		"quantity":  l.Quantity,
		"expiresOn": l.ExpiresOn.Format(time.DateOnly), // "2026-12-07"
		"daysLeft":  int(l.ExpiresOn.Sub(today).Hours() / 24),
	})
	if err != nil {
		return err
	}
	_, err = tx.Exec(ctx,
		`INSERT INTO outbox (id, aggregate_type, aggregate_id, event_type, payload, created_at)
		 VALUES ($1, 'StockItem', $2, 'LotNearExpiry', $3, $4)`,
		uuid.New(), l.StoreID.String()+":"+l.ProductID.String(), payload, at)
	if err != nil {
		return fmt.Errorf("insert outbox event: %w", err)
	}
	return nil
}

// ExpiringLots lists lots of one store with stock that expire on or before lastDay, soonest first.
// A plain read: no locks, no events (the dashboard polls it).
func (r *Repository) ExpiringLots(ctx context.Context, storeID uuid.UUID, lastDay time.Time, limit int) ([]app.NearExpiryLot, error) {
	rows, err := r.pool.Query(ctx,
		`SELECT id, store_id, product_id, quantity, expires_on
		   FROM stock_lots
		  WHERE store_id = $1 AND quantity > 0 AND expires_on <= $2
		  ORDER BY expires_on, id
		  LIMIT $3`, storeID, lastDay, limit)
	if err != nil {
		return nil, fmt.Errorf("query expiring lots: %w", err)
	}
	defer rows.Close()
	var lots []app.NearExpiryLot
	for rows.Next() {
		var l app.NearExpiryLot
		if err := rows.Scan(&l.LotID, &l.StoreID, &l.ProductID, &l.Quantity, &l.ExpiresOn); err != nil {
			return nil, err
		}
		lots = append(lots, l)
	}
	return lots, rows.Err()
}
