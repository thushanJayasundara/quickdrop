package postgres

import (
	"context"
	"fmt"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"

	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/outbox"
)

// Compile-time check: the repository is also the outbox store.
var _ outbox.Store = (*Repository)(nil)

// ProcessOutboxBatch claims up to limit unpublished events, hands them to publish, and marks
// them published, all in one transaction.
//
//   - FOR UPDATE locks the claimed rows until this transaction ends.
//   - SKIP LOCKED makes a second relay instance skip rows that are already claimed instead of
//     waiting for them, so several instances share the work and never publish the same row at
//     the same moment.
//   - If publish fails, the transaction rolls back: the rows stay unpublished and are retried.
//   - If the service crashes after publish but before commit, the rows are published again
//     later. That is at-least-once delivery; consumers drop duplicates by eventId.
func (r *Repository) ProcessOutboxBatch(ctx context.Context, limit int,
	publish func(context.Context, []outbox.Event) error) (int, error) {
	published := 0
	err := r.inTx(ctx, func(tx pgx.Tx) error {
		rows, err := tx.Query(ctx,
			`SELECT id, aggregate_type, aggregate_id, event_type, payload, created_at
			   FROM outbox
			  WHERE published_at IS NULL
			  ORDER BY seq -- insert order (migration 00003)
			  LIMIT $1
			  FOR UPDATE SKIP LOCKED`, limit)
		if err != nil {
			return fmt.Errorf("claim outbox rows: %w", err)
		}
		var events []outbox.Event
		var ids []uuid.UUID
		for rows.Next() {
			var e outbox.Event
			var payload []byte
			if err := rows.Scan(&e.ID, &e.AggregateType, &e.AggregateID, &e.EventType, &payload, &e.CreatedAt); err != nil {
				rows.Close()
				return err
			}
			e.Payload = payload
			events = append(events, e)
			ids = append(ids, e.ID)
		}
		rows.Close()
		if err := rows.Err(); err != nil {
			return err
		}
		if len(events) == 0 {
			return nil
		}

		if err := publish(ctx, events); err != nil {
			return fmt.Errorf("publish: %w", err)
		}
		if _, err := tx.Exec(ctx,
			`UPDATE outbox SET published_at = now() WHERE id = ANY($1::uuid[])`, uuidStrings(ids)); err != nil {
			return fmt.Errorf("mark published: %w", err)
		}
		published = len(events)
		return nil
	})
	if err != nil {
		return 0, err
	}
	return published, nil
}
