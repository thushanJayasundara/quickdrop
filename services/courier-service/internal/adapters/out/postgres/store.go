// Package postgres implements app.Store with PostgreSQL (pgx).
//
// Postgres is the source of truth for who is free. The key statement is the courier update:
//
//	UPDATE couriers SET ..., version = version + 1 WHERE id = $1 AND version = $2
//
// Two orders that read the same free courier both try it; the second waits for the first's
// row lock, then finds the version changed, updates 0 rows and gets domain.ErrConflict.
package postgres

import (
	"context"
	"errors"
	"fmt"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgconn"
	"github.com/jackc/pgx/v5/pgxpool"

	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/app"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/domain"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/outbox"
)

// Store is the Postgres adapter for app.Store.
type Store struct {
	pool *pgxpool.Pool
}

var (
	_ app.Store    = (*Store)(nil)
	_ outbox.Store = (*Store)(nil)
)

func New(pool *pgxpool.Pool) *Store { return &Store{pool: pool} }

// querier is what pgxpool.Pool and pgx.Tx have in common, so reads work inside and outside a transaction.
type querier interface {
	Exec(ctx context.Context, sql string, args ...any) (pgconn.CommandTag, error)
	Query(ctx context.Context, sql string, args ...any) (pgx.Rows, error)
	QueryRow(ctx context.Context, sql string, args ...any) pgx.Row
}

// Transact runs fn in one transaction: commit if fn returns nil, roll back otherwise.
func (s *Store) Transact(ctx context.Context, fn func(ctx context.Context, tx app.Tx) error) error {
	t, err := s.pool.Begin(ctx)
	if err != nil {
		return fmt.Errorf("begin: %w", err)
	}
	defer func() { _ = t.Rollback(ctx) }() // no-op after a successful commit
	if err := fn(ctx, &tx{q: t}); err != nil {
		return err
	}
	if err := t.Commit(ctx); err != nil {
		return mapErr(fmt.Errorf("commit: %w", err))
	}
	return nil
}

func (s *Store) Courier(ctx context.Context, id string) (*domain.Courier, error) {
	return getCourier(ctx, s.pool, id)
}

func (s *Store) Assignment(ctx context.Context, id string) (*domain.Assignment, error) {
	return getAssignment(ctx, s.pool, `WHERE id = $1`, id)
}

func (s *Store) AssignmentForOrder(ctx context.Context, orderID string) (*domain.Assignment, error) {
	return getAssignment(ctx, s.pool, `WHERE order_id = $1`, orderID)
}

func (s *Store) WaitingAssignments(ctx context.Context, limit int) ([]*domain.Assignment, error) {
	return queryAssignments(ctx, s.pool, `WHERE status = 'WAITING' ORDER BY created_at, id LIMIT $1`, limit)
}

// OfferForCourier: the order this courier is deciding on right now.
func (s *Store) OfferForCourier(ctx context.Context, courierID string) (*domain.Assignment, error) {
	return getAssignment(ctx, s.pool, `WHERE offered_to = $1 AND status = 'OFFERED'`, courierID)
}

// ExpiredOffers: offers past their deadline (partial index idx_assignments_offer_deadline).
func (s *Store) ExpiredOffers(ctx context.Context, now time.Time, limit int) ([]*domain.Assignment, error) {
	return queryAssignments(ctx, s.pool,
		`WHERE status = 'OFFERED' AND offer_expires_at <= $1 ORDER BY offer_expires_at, id LIMIT $2`, now, limit)
}

func (s *Store) Pickup(ctx context.Context, id string) (domain.Pickup, error) {
	var p domain.Pickup
	err := s.pool.QueryRow(ctx, `SELECT id, name, lat, lng FROM pickups WHERE id = $1`, id).
		Scan(&p.ID, &p.Name, &p.Point.Lat, &p.Point.Lng)
	return p, mapErr(err)
}

// EventProcessed reports whether this Kafka eventId was handled before.
func (s *Store) EventProcessed(ctx context.Context, eventID string) (bool, error) {
	var seen bool
	err := s.pool.QueryRow(ctx, `SELECT EXISTS (SELECT 1 FROM processed_events WHERE event_id = $1)`, eventID).Scan(&seen)
	return seen, err
}

// MarkEventProcessed records a handled eventId. Marking twice is fine.
func (s *Store) MarkEventProcessed(ctx context.Context, eventID string) error {
	_, err := s.pool.Exec(ctx, `INSERT INTO processed_events (event_id) VALUES ($1) ON CONFLICT DO NOTHING`, eventID)
	return err
}

// Stats counts couriers by status and the orders waiting for one (two small aggregate queries).
func (s *Store) Stats(ctx context.Context) (app.StoreStats, error) {
	st := app.StoreStats{Couriers: map[domain.CourierStatus]int{}}
	rows, err := s.pool.Query(ctx, `SELECT status, count(*) FROM couriers GROUP BY status`)
	if err != nil {
		return st, err
	}
	for rows.Next() {
		var status string
		var n int
		if err := rows.Scan(&status, &n); err != nil {
			rows.Close()
			return st, err
		}
		st.Couriers[domain.CourierStatus(status)] = n
	}
	rows.Close()
	if err := rows.Err(); err != nil {
		return st, err
	}
	var oldest *time.Time
	err = s.pool.QueryRow(ctx, `SELECT count(*), min(created_at) FROM assignments WHERE status = 'WAITING'`).
		Scan(&st.Waiting, &oldest)
	if oldest != nil {
		st.OldestWaitingSince = *oldest
	}
	return st, err
}

// SavePickup adds or moves a pickup (restaurants: from order-service's OrderAccepted).
func (s *Store) SavePickup(ctx context.Context, p domain.Pickup, kind string) error {
	_, err := s.pool.Exec(ctx,
		`INSERT INTO pickups (id, name, kind, lat, lng) VALUES ($1, $2, $3, $4, $5)
		 ON CONFLICT (id) DO UPDATE SET name = EXCLUDED.name, kind = EXCLUDED.kind, lat = EXCLUDED.lat, lng = EXCLUDED.lng`,
		p.ID, p.Name, kind, p.Point.Lat, p.Point.Lng)
	return err
}

// ---------------------------------------------------------------------------- transaction

type tx struct{ q querier }

func (t *tx) Courier(ctx context.Context, id string) (*domain.Courier, error) {
	return getCourier(ctx, t.q, id)
}

func (t *tx) Assignment(ctx context.Context, id string) (*domain.Assignment, error) {
	return getAssignment(ctx, t.q, `WHERE id = $1`, id)
}

func (t *tx) AssignmentForOrder(ctx context.Context, orderID string) (*domain.Assignment, error) {
	return getAssignment(ctx, t.q, `WHERE order_id = $1`, orderID)
}

func (t *tx) InsertCourier(ctx context.Context, c *domain.Courier) error {
	_, err := t.q.Exec(ctx,
		`INSERT INTO couriers (id, name, vehicle, status, assignment_id, version, updated_at)
		 VALUES ($1, $2, $3, $4, $5, 1, $6)`,
		c.ID, c.Name, string(c.Vehicle), string(c.Status), nullable(c.AssignmentID), c.UpdatedAt)
	if err := mapErr(err); err != nil {
		return err
	}
	c.Version = 1
	return nil
}

func (t *tx) UpdateCourier(ctx context.Context, c *domain.Courier) error {
	tag, err := t.q.Exec(ctx,
		`UPDATE couriers
		    SET name = $3, vehicle = $4, status = $5, assignment_id = $6, updated_at = $7, version = version + 1
		  WHERE id = $1 AND version = $2`,
		c.ID, c.Version, c.Name, string(c.Vehicle), string(c.Status), nullable(c.AssignmentID), c.UpdatedAt)
	if err := mapErr(err); err != nil {
		return err
	}
	if tag.RowsAffected() == 0 {
		return t.missingOrConflict(ctx, `SELECT EXISTS (SELECT 1 FROM couriers WHERE id = $1)`, c.ID)
	}
	c.Version++
	return nil
}

func (t *tx) InsertAssignment(ctx context.Context, a *domain.Assignment) error {
	dLat, dLng := dropoff(a)
	_, err := t.q.Exec(ctx,
		`INSERT INTO assignments (id, order_id, order_type, pickup_id, pickup_lat, pickup_lng, status, courier_id,
		                          distance_meters, eta_seconds, attempts, cancel_reason, version,
		                          created_at, assigned_at, updated_at,
		                          dropoff_lat, dropoff_lng, offered_to, offered_at, offer_expires_at,
		                          to_pickup_meters, to_dropoff_meters, pay_cents, offers, declined_by)
		 VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, $12, 1, $13, $14, $15,
		         $16, $17, $18, $19, $20, $21, $22, $23, $24, $25)`,
		a.ID, a.OrderID, string(a.OrderType), a.PickupID, a.Pickup.Lat, a.Pickup.Lng, string(a.Status),
		nullable(a.CourierID), a.DistanceMeters, a.ETASeconds, a.Attempts, nullable(a.CancelReason),
		a.CreatedAt, nullableTime(a.AssignedAt), a.UpdatedAt,
		dLat, dLng, nullable(a.Offer.CourierID), nullableTime(a.Offer.OfferedAt), nullableTime(a.Offer.ExpiresAt),
		a.Trip.ToPickupMeters, a.Trip.ToDropoffMeters, a.PayCents, a.Offers, declined(a))
	if err := mapErr(err); err != nil {
		return err // ErrConflict when the order already has an assignment
	}
	a.Version = 1
	return nil
}

func (t *tx) UpdateAssignment(ctx context.Context, a *domain.Assignment) error {
	tag, err := t.q.Exec(ctx,
		`UPDATE assignments
		    SET status = $3, courier_id = $4, distance_meters = $5, eta_seconds = $6, attempts = $7,
		        cancel_reason = $8, assigned_at = $9, updated_at = $10,
		        offered_to = $11, offered_at = $12, offer_expires_at = $13,
		        to_pickup_meters = $14, to_dropoff_meters = $15, pay_cents = $16, offers = $17, declined_by = $18,
		        version = version + 1
		  WHERE id = $1 AND version = $2`,
		a.ID, a.Version, string(a.Status), nullable(a.CourierID), a.DistanceMeters, a.ETASeconds, a.Attempts,
		nullable(a.CancelReason), nullableTime(a.AssignedAt), a.UpdatedAt,
		nullable(a.Offer.CourierID), nullableTime(a.Offer.OfferedAt), nullableTime(a.Offer.ExpiresAt),
		a.Trip.ToPickupMeters, a.Trip.ToDropoffMeters, a.PayCents, a.Offers, declined(a))
	if err := mapErr(err); err != nil {
		return err // ErrConflict also when the courier already has an active delivery or an open offer (unique indexes)
	}
	if tag.RowsAffected() == 0 {
		return t.missingOrConflict(ctx, `SELECT EXISTS (SELECT 1 FROM assignments WHERE id = $1)`, a.ID)
	}
	a.Version++
	return nil
}

func (t *tx) AddEvents(ctx context.Context, events ...outbox.Event) error {
	for _, e := range events {
		if _, err := t.q.Exec(ctx,
			`INSERT INTO outbox (id, aggregate_type, aggregate_id, event_type, payload, created_at)
			 VALUES ($1, $2, $3, $4, $5, $6)`,
			e.ID, e.AggregateType, e.AggregateID, e.EventType, []byte(e.Payload), e.CreatedAt); err != nil {
			return fmt.Errorf("insert outbox event: %w", err)
		}
	}
	return nil
}

// missingOrConflict tells "the row is gone" apart from "someone else saved first".
func (t *tx) missingOrConflict(ctx context.Context, existsSQL, id string) error {
	var exists bool
	if err := t.q.QueryRow(ctx, existsSQL, id).Scan(&exists); err != nil {
		return err
	}
	if !exists {
		return domain.ErrNotFound
	}
	return domain.ErrConflict
}

// ---------------------------------------------------------------------------- outbox

// ProcessOutboxBatch claims up to limit unpublished events in insert order, hands them to
// publish and marks them published, all in one transaction. FOR UPDATE SKIP LOCKED lets
// several instances share the work without publishing the same row at the same moment.
// If publish fails, the rows stay unpublished and are retried (at-least-once delivery).
func (s *Store) ProcessOutboxBatch(ctx context.Context, limit int,
	publish func(context.Context, []outbox.Event) error) (int, error) {
	published := 0
	err := s.Transact(ctx, func(ctx context.Context, t app.Tx) error {
		q := t.(*tx).q
		rows, err := q.Query(ctx,
			`SELECT id, aggregate_type, aggregate_id, event_type, payload, created_at
			   FROM outbox
			  WHERE published_at IS NULL
			  ORDER BY seq
			  LIMIT $1
			  FOR UPDATE SKIP LOCKED`, limit)
		if err != nil {
			return fmt.Errorf("claim outbox rows: %w", err)
		}
		var events []outbox.Event
		var ids []string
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
		if _, err := q.Exec(ctx, `UPDATE outbox SET published_at = now() WHERE id = ANY($1::uuid[])`, ids); err != nil {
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

// ---------------------------------------------------------------------------- reads

const courierColumns = `id, name, vehicle, status, assignment_id, version, updated_at`

func getCourier(ctx context.Context, q querier, id string) (*domain.Courier, error) {
	c, err := scanCourier(q.QueryRow(ctx, `SELECT `+courierColumns+` FROM couriers WHERE id = $1`, id))
	if err != nil {
		return nil, mapErr(err)
	}
	return c, nil
}

// OnlineCouriers returns couriers that are not offline, by id (the live map).
func (s *Store) OnlineCouriers(ctx context.Context, limit int) ([]*domain.Courier, error) {
	rows, err := s.pool.Query(ctx,
		`SELECT `+courierColumns+` FROM couriers WHERE status <> 'OFFLINE' ORDER BY id LIMIT $1`, limit)
	if err != nil {
		return nil, fmt.Errorf("query online couriers: %w", err)
	}
	defer rows.Close()
	var out []*domain.Courier
	for rows.Next() {
		c, err := scanCourier(rows)
		if err != nil {
			return nil, err
		}
		out = append(out, c)
	}
	return out, rows.Err()
}

func scanCourier(row pgx.Row) (*domain.Courier, error) {
	var c domain.Courier
	var vehicle, status string
	var assignmentID *string
	if err := row.Scan(&c.ID, &c.Name, &vehicle, &status, &assignmentID, &c.Version, &c.UpdatedAt); err != nil {
		return nil, err
	}
	c.Vehicle, c.Status, c.AssignmentID = domain.Vehicle(vehicle), domain.CourierStatus(status), deref(assignmentID)
	return &c, nil
}

const assignmentColumns = `id, order_id, order_type, pickup_id, pickup_lat, pickup_lng, status, courier_id,
	distance_meters, eta_seconds, attempts, cancel_reason, version, created_at, assigned_at, updated_at,
	dropoff_lat, dropoff_lng, offered_to, offered_at, offer_expires_at,
	to_pickup_meters, to_dropoff_meters, pay_cents, offers, declined_by`

func getAssignment(ctx context.Context, q querier, where string, arg any) (*domain.Assignment, error) {
	list, err := queryAssignments(ctx, q, where, arg)
	if err != nil {
		return nil, err
	}
	if len(list) == 0 {
		return nil, domain.ErrNotFound
	}
	return list[0], nil
}

func queryAssignments(ctx context.Context, q querier, tail string, args ...any) ([]*domain.Assignment, error) {
	rows, err := q.Query(ctx, `SELECT `+assignmentColumns+` FROM assignments `+tail, args...)
	if err != nil {
		return nil, mapErr(err)
	}
	defer rows.Close()
	var out []*domain.Assignment
	for rows.Next() {
		var a domain.Assignment
		var orderType, status string
		var courierID, reason, offeredTo *string
		var assignedAt, offeredAt, expiresAt *time.Time
		var dLat, dLng *float64
		if err := rows.Scan(&a.ID, &a.OrderID, &orderType, &a.PickupID, &a.Pickup.Lat, &a.Pickup.Lng, &status,
			&courierID, &a.DistanceMeters, &a.ETASeconds, &a.Attempts, &reason, &a.Version,
			&a.CreatedAt, &assignedAt, &a.UpdatedAt,
			&dLat, &dLng, &offeredTo, &offeredAt, &expiresAt,
			&a.Trip.ToPickupMeters, &a.Trip.ToDropoffMeters, &a.PayCents, &a.Offers, &a.DeclinedBy); err != nil {
			return nil, err
		}
		a.OrderType, a.Status = domain.OrderType(orderType), domain.AssignmentStatus(status)
		a.CourierID, a.CancelReason = deref(courierID), deref(reason)
		a.AssignedAt = derefTime(assignedAt)
		if dLat != nil && dLng != nil {
			a.Dropoff = &domain.Point{Lat: *dLat, Lng: *dLng}
		}
		a.Offer = domain.Offer{CourierID: deref(offeredTo), OfferedAt: derefTime(offeredAt), ExpiresAt: derefTime(expiresAt)}
		if len(a.DeclinedBy) == 0 {
			a.DeclinedBy = nil
		}
		out = append(out, &a)
	}
	return out, rows.Err()
}

// ---------------------------------------------------------------------------- helpers

// mapErr turns database errors into domain errors the use cases understand.
func mapErr(err error) error {
	if err == nil {
		return nil
	}
	if errors.Is(err, pgx.ErrNoRows) {
		return domain.ErrNotFound
	}
	var pgErr *pgconn.PgError
	if errors.As(err, &pgErr) {
		switch pgErr.Code {
		case "23505": // unique_violation: order already has an assignment, or courier already busy
			return fmt.Errorf("%w: %s", domain.ErrConflict, pgErr.ConstraintName)
		case "22P02": // invalid_text_representation: an id that is not a UUID cannot exist here
			return domain.ErrNotFound
		case "40P01": // deadlock_detected: Postgres cancelled one side; the caller may retry
			return fmt.Errorf("%w: deadlock", domain.ErrConflict)
		}
	}
	return err
}

func nullable(s string) *string {
	if s == "" {
		return nil
	}
	return &s
}

func nullableTime(t time.Time) *time.Time {
	if t.IsZero() {
		return nil
	}
	return &t
}

func derefTime(t *time.Time) time.Time {
	if t == nil {
		return time.Time{}
	}
	return *t
}

func dropoff(a *domain.Assignment) (lat, lng *float64) {
	if a.Dropoff == nil {
		return nil, nil
	}
	return &a.Dropoff.Lat, &a.Dropoff.Lng
}

// declined is never nil: the column is NOT NULL (an empty array, not NULL).
func declined(a *domain.Assignment) []string {
	if a.DeclinedBy == nil {
		return []string{}
	}
	return a.DeclinedBy
}

func deref(s *string) string {
	if s == nil {
		return ""
	}
	return *s
}
