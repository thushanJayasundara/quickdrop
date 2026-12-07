package app

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"time"

	"github.com/google/uuid"

	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/domain"
	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/outbox"
)

// Service implements the fulfillment use cases. Plain Go: no framework, no SQL, no gRPC.
type Service struct {
	repo    OrderRepository
	stock   Stock
	catalog Catalog
	now     func() time.Time
	log     *slog.Logger
}

// NewService wires the use cases. now is injected so tests can control time.
func NewService(repo OrderRepository, stock Stock, catalog Catalog, now func() time.Time, log *slog.Logger) *Service {
	if log == nil {
		log = slog.Default()
	}
	return &Service{repo: repo, stock: stock, catalog: catalog, now: now, log: log}
}

// PlaceOrderCommand is a customer's checkout for one dark store.
type PlaceOrderCommand struct {
	OrderID    uuid.UUID // chosen by the caller, so a retried checkout is recognised
	StoreID    uuid.UUID
	CustomerID uuid.UUID
	Lines      []StockLine
}

// PlaceOrder prices the cart with catalog, reserves the stock in inventory, then saves the order
// with an OrderPlaced event. Name and price of every line are copied into the order (snapshot).
//
// Order of the calls: catalog first, because it only READS. A product the store does not sell,
// or catalog being down, stops the checkout before any stock is locked in inventory.
//
// Idempotent: a retry with the same OrderID returns the existing order and reserves nothing twice.
// If saving fails after the reservation worked, the reservation is released again (compensation),
// so stock is never left locked by an order that does not exist. Inventory's reservation
// timeout is the safety net if even the release fails.
func (s *Service) PlaceOrder(ctx context.Context, cmd PlaceOrderCommand) (*domain.Order, error) {
	if existing, err := s.repo.Get(ctx, cmd.OrderID); err == nil {
		return existing, nil
	} else if !errors.Is(err, ErrNotFound) {
		return nil, fmt.Errorf("find order: %w", err)
	}

	ids := make([]uuid.UUID, 0, len(cmd.Lines))
	for _, l := range cmd.Lines {
		ids = append(ids, l.ProductID)
	}
	locations, err := s.repo.Locations(ctx, cmd.StoreID, ids)
	if err != nil {
		return nil, fmt.Errorf("shelf locations: %w", err)
	}
	prices, err := s.catalog.Prices(ctx, cmd.StoreID, ids)
	if err != nil {
		return nil, err
	}
	lines := make([]domain.Line, 0, len(cmd.Lines))
	for _, l := range cmd.Lines {
		price, ok := prices[l.ProductID]
		if !ok {
			return nil, fmt.Errorf("%w: %s", ErrNotSold, l.ProductID)
		}
		lines = append(lines, domain.Line{
			ProductID: l.ProductID, Ordered: l.Quantity, Location: locations[l.ProductID],
			Name: price.Name, UnitPriceCents: price.UnitPriceCents,
		})
	}

	// Validate before calling another service: a bad cart never reaches inventory.
	now := s.now()
	order, err := domain.NewOrder(cmd.OrderID, cmd.StoreID, cmd.CustomerID, lines, now)
	if err != nil {
		return nil, err
	}

	if err := s.stock.Reserve(ctx, order.ID, order.StoreID, cmd.Lines); err != nil {
		return nil, err
	}

	err = s.repo.Create(ctx, order, []outbox.Event{orderEvent(EventOrderPlaced, order, now)})
	switch {
	case err == nil:
		return order, nil
	case errors.Is(err, ErrOrderExists):
		// Two retries raced; the other one saved the order with the same reservation. Keep it.
		return s.repo.Get(ctx, order.ID)
	default:
		s.compensate(ctx, order.ID, err)
		return nil, fmt.Errorf("save order: %w", err)
	}
}

// compensate gives the stock back when the order could not be saved.
func (s *Service) compensate(ctx context.Context, orderID uuid.UUID, cause error) {
	if relErr := s.stock.Release(context.WithoutCancel(ctx), orderID); relErr != nil {
		// Not fatal: inventory expires unpaid reservations on its own (reservation timeout job).
		s.log.Error("release after failed save", "orderId", orderID, "cause", cause, "err", relErr)
	}
}

// StartPicking assigns the order to a picker.
func (s *Service) StartPicking(ctx context.Context, orderID uuid.UUID, pickerID string) (*domain.Order, error) {
	return s.change(ctx, orderID, func(o *domain.Order, now time.Time) (string, error) {
		return EventPickingStarted, o.StartPicking(pickerID, now)
	})
}

// Pick records items put in the bag. No event: picking is many small steps,
// the outside world only needs to know when picking is finished.
func (s *Service) Pick(ctx context.Context, orderID uuid.UUID, pickerID string, productID uuid.UUID, qty int) (*domain.Order, error) {
	return s.change(ctx, orderID, func(o *domain.Order, now time.Time) (string, error) {
		return "", o.Pick(pickerID, productID, qty, now)
	})
}

// MarkShort closes a line the picker cannot fill.
func (s *Service) MarkShort(ctx context.Context, orderID uuid.UUID, pickerID string, productID uuid.UUID) (*domain.Order, error) {
	return s.change(ctx, orderID, func(o *domain.Order, now time.Time) (string, error) {
		return "", o.MarkShort(pickerID, productID, now)
	})
}

// FinishPicking closes picking; the event tells the customer about any missing items.
func (s *Service) FinishPicking(ctx context.Context, orderID uuid.UUID, pickerID string) (*domain.Order, error) {
	return s.change(ctx, orderID, func(o *domain.Order, now time.Time) (string, error) {
		return EventOrderPicked, o.FinishPicking(pickerID, now)
	})
}

// Pack seals the bag. The picked items leave the shelf in inventory BEFORE the order is saved
// as packed: if inventory refuses, the order stays PICKED and the picker can retry.
// Commit is idempotent in inventory, so a retry after a failed save is safe too.
func (s *Service) Pack(ctx context.Context, orderID uuid.UUID) (*domain.Order, error) {
	return s.change(ctx, orderID, func(o *domain.Order, now time.Time) (string, error) {
		if err := o.Pack(now); err != nil {
			return "", err
		}
		var picked []StockLine
		for _, l := range o.PickedLines() {
			picked = append(picked, StockLine{ProductID: l.ProductID, Quantity: l.Picked})
		}
		if err := s.stock.Commit(ctx, o.ID, picked); err != nil {
			return "", err
		}
		return EventOrderPacked, nil
	})
}

// HandOver gives the bag to a courier.
func (s *Service) HandOver(ctx context.Context, orderID uuid.UUID, courierID string) (*domain.Order, error) {
	return s.change(ctx, orderID, func(o *domain.Order, now time.Time) (string, error) {
		return EventOrderHandedOver, o.HandOver(courierID, now)
	})
}

// Cancel stops the order and gives its stock back. Release is idempotent in inventory.
func (s *Service) Cancel(ctx context.Context, orderID uuid.UUID, reason string) (*domain.Order, error) {
	return s.change(ctx, orderID, func(o *domain.Order, now time.Time) (string, error) {
		if err := o.Cancel(reason, now); err != nil {
			return "", err
		}
		if err := s.stock.Release(ctx, o.ID); err != nil {
			return "", err
		}
		return EventOrderCancelled, nil
	})
}

// Order returns one order. ErrNotFound if there is none.
func (s *Service) Order(ctx context.Context, id uuid.UUID) (*domain.Order, error) {
	return s.repo.Get(ctx, id)
}

// PickList returns what is left to pick, in walking order.
func (s *Service) PickList(ctx context.Context, id uuid.UUID) ([]domain.PickTask, error) {
	o, err := s.repo.Get(ctx, id)
	if err != nil {
		return nil, err
	}
	return o.PickList(), nil
}

// Queue is the picker screen: open orders of one store in the given statuses, oldest first.
// No statuses means "still to pick" (PLACED, PICKING). PICKED and PACKED show the bags
// waiting at the door for a courier.
func (s *Service) Queue(ctx context.Context, storeID uuid.UUID, statuses []domain.Status, limit int) ([]*domain.Order, error) {
	if limit <= 0 || limit > 100 {
		limit = 50
	}
	if len(statuses) == 0 {
		statuses = []domain.Status{domain.StatusPlaced, domain.StatusPicking}
	}
	for _, st := range statuses {
		switch st {
		case domain.StatusPlaced, domain.StatusPicking, domain.StatusPicked, domain.StatusPacked:
		default:
			return nil, ErrBadQueueFilter
		}
	}
	return s.repo.ListByStore(ctx, storeID, statuses, limit)
}

// change is the shape of every use case after PlaceOrder: load, apply one domain method,
// save with its event. A concurrent change makes Update fail with ErrConflict (optimistic
// locking), and nothing is saved.
func (s *Service) change(ctx context.Context, id uuid.UUID, apply func(o *domain.Order, now time.Time) (string, error)) (*domain.Order, error) {
	o, err := s.repo.Get(ctx, id)
	if err != nil {
		return nil, err
	}
	now := s.now()
	eventType, err := apply(o, now)
	if err != nil {
		return nil, err
	}
	var events []outbox.Event
	if eventType != "" {
		events = append(events, orderEvent(eventType, o, now))
	}
	if err := s.repo.Update(ctx, o, events); err != nil {
		return nil, err
	}
	return o, nil
}
