package app

import (
	"context"
	"errors"
	"fmt"
	"time"

	"github.com/google/uuid"

	"github.com/thushanJayasundara/quickdrop/services/inventory-service/internal/domain"
)

// DefaultReservationTTL is how long stock stays promised to an order that is not packed yet.
const DefaultReservationTTL = 15 * time.Minute

// Service implements the inventory use cases. Plain Go: no framework, no SQL.
type Service struct {
	repo StockRepository
	now  func() time.Time
	ttl  time.Duration
}

// NewService wires the use cases. now is injected so tests can control time.
func NewService(repo StockRepository, now func() time.Time, ttl time.Duration) *Service {
	if ttl <= 0 {
		ttl = DefaultReservationTTL
	}
	return &Service{repo: repo, now: now, ttl: ttl}
}

// ReserveCommand asks to hold stock for one order.
type ReserveCommand struct {
	OrderID uuid.UUID
	StoreID uuid.UUID
	Lines   []domain.ReservationLine
}

// Reserve holds stock for an order, all lines or none.
//
// Idempotent: fulfillment may retry after a timeout without knowing whether the first call
// worked. A second call for the same order returns the existing reservation instead of
// reserving the stock twice.
func (s *Service) Reserve(ctx context.Context, cmd ReserveCommand) (*domain.Reservation, error) {
	if existing, err := s.repo.FindReservationByOrder(ctx, cmd.OrderID); err == nil {
		return existing, nil
	} else if !errors.Is(err, ErrNotFound) {
		return nil, fmt.Errorf("find reservation: %w", err)
	}

	r, err := domain.NewReservation(cmd.OrderID, cmd.StoreID, cmd.Lines, s.now(), s.ttl)
	if err != nil {
		return nil, err
	}

	err = s.repo.CreateReservation(ctx, r)
	if errors.Is(err, ErrReservationExists) {
		// Two retries raced each other; the other one won. Return what it created.
		return s.repo.FindReservationByOrder(ctx, cmd.OrderID)
	}
	if err != nil {
		return nil, err
	}
	return r, nil
}

// Commit is called when the order is packed: the picked items leave the shelf and any
// short-picked rest goes back on sale. picked may be empty: then everything reserved leaves.
// Idempotent: committing an already committed reservation returns it unchanged.
func (s *Service) Commit(ctx context.Context, orderID uuid.UUID, picked []domain.ReservationLine) (*domain.Reservation, error) {
	r, err := s.repo.FindReservationByOrder(ctx, orderID)
	if err != nil {
		return nil, err
	}
	if r.Status == domain.StatusCommitted {
		return r, nil
	}
	now := s.now()
	if err := r.CommitPicked(picked, now); err != nil {
		return nil, err
	}
	if err := s.repo.SaveCommitted(ctx, r, now); err != nil {
		return nil, err
	}
	return r, nil
}

// Release is called when the order is cancelled: the stock goes back on sale.
// Idempotent: releasing twice, or releasing an expired reservation, does nothing.
func (s *Service) Release(ctx context.Context, orderID uuid.UUID) (*domain.Reservation, error) {
	r, err := s.repo.FindReservationByOrder(ctx, orderID)
	if err != nil {
		return nil, err
	}
	changed, err := r.Release()
	if err != nil || !changed {
		return r, err
	}
	if err := s.repo.SaveReleased(ctx, r); err != nil {
		return nil, err
	}
	return r, nil
}

// ExpireDue releases reservations that were never packed in time. Run by a scheduler (G4).
// Returns how many were expired. A reservation committed or released meanwhile by another
// request is skipped (ErrConflict), not treated as a failure.
func (s *Service) ExpireDue(ctx context.Context, limit int) (int, error) {
	now := s.now()
	due, err := s.repo.FindExpiredReservations(ctx, now, limit)
	if err != nil {
		return 0, err
	}
	expired := 0
	for _, r := range due {
		if !r.Expire(now) {
			continue
		}
		err := s.repo.SaveReleased(ctx, r)
		switch {
		case err == nil:
			expired++
		case errors.Is(err, ErrConflict):
			// someone packed or cancelled it at the same moment: fine
		default:
			return expired, fmt.Errorf("expire reservation %s: %w", r.ID, err)
		}
	}
	return expired, nil
}

// ReceiveCommand records a delivery from a vendor.
type ReceiveCommand struct {
	StoreID   uuid.UUID
	ProductID uuid.UUID
	Quantity  int
	ExpiresOn time.Time
	RefID     uuid.UUID
}

// Receive puts a delivery on the shelf as a new lot.
func (s *Service) Receive(ctx context.Context, cmd ReceiveCommand) error {
	if cmd.Quantity <= 0 {
		return domain.ErrInvalidQuantity
	}
	if cmd.ExpiresOn.IsZero() {
		return domain.ErrInvalidExpiry
	}
	return s.repo.Receive(ctx, Delivery{
		StoreID: cmd.StoreID, ProductID: cmd.ProductID, Quantity: cmd.Quantity,
		ExpiresOn: cmd.ExpiresOn, RefID: cmd.RefID, At: s.now(),
	})
}

// Reservation returns the reservation of one order, for the dashboard. ErrNotFound if there is none.
func (s *Service) Reservation(ctx context.Context, orderID uuid.UUID) (*domain.Reservation, error) {
	return s.repo.FindReservationByOrder(ctx, orderID)
}

// StockLevels returns current stock for the dashboard and for replenishment.
func (s *Service) StockLevels(ctx context.Context, storeID uuid.UUID, productIDs []uuid.UUID) ([]domain.StockItem, error) {
	return s.repo.StockLevels(ctx, storeID, productIDs)
}

// ReportNearExpiry writes a LotNearExpiry event for every lot with stock left that expires within
// horizonDays store days (0 = today only). Each lot is reported at most once per store day.
// loc is the store's time zone: "today" in Helsinki starts at 22:00 UTC the evening before.
// Returns how many lots were reported. Run by a scheduler.
func (s *Service) ReportNearExpiry(ctx context.Context, loc *time.Location, horizonDays, limit int) (int, error) {
	if horizonDays < 0 {
		return 0, fmt.Errorf("horizon must not be negative, got %d", horizonDays)
	}
	now := s.now()
	today := storeDay(now, loc)
	lots, err := s.repo.ReportLotsNearExpiry(ctx, today, today.AddDate(0, 0, horizonDays), now, limit)
	if err != nil {
		return 0, fmt.Errorf("report lots near expiry: %w", err)
	}
	return len(lots), nil
}

// ExpiringLot is one lot on the ops dashboard: sell it first, mark it down or take it off the shelf.
type ExpiringLot struct {
	NearExpiryLot
	DaysLeft int // 0 = expires today, negative = already expired (take it off the shelf)
}

// ExpiringLots lists the lots of a store with stock left that expire within days store days,
// soonest first, including lots already past their date. Read only: unlike ReportNearExpiry it
// writes no events, so the dashboard can ask as often as it likes.
func (s *Service) ExpiringLots(ctx context.Context, storeID uuid.UUID, loc *time.Location, days, limit int) ([]ExpiringLot, error) {
	if days < 0 || days > 60 {
		return nil, ErrBadHorizon
	}
	if limit <= 0 || limit > 500 {
		limit = 200
	}
	today := storeDay(s.now(), loc)
	lots, err := s.repo.ExpiringLots(ctx, storeID, today.AddDate(0, 0, days), limit)
	if err != nil {
		return nil, fmt.Errorf("expiring lots: %w", err)
	}
	out := make([]ExpiringLot, len(lots))
	for i, l := range lots {
		out[i] = ExpiringLot{NearExpiryLot: l, DaysLeft: int(l.ExpiresOn.Sub(today).Hours() / 24)}
	}
	return out, nil
}

// storeDay is today's date in the store's time zone, as a UTC midnight like lot expiry dates.
// "Today" in Helsinki starts at 22:00 UTC the evening before.
func storeDay(now time.Time, loc *time.Location) time.Time {
	if loc == nil {
		loc = time.UTC
	}
	y, m, d := now.In(loc).Date()
	return time.Date(y, m, d, 0, 0, 0, 0, time.UTC)
}
