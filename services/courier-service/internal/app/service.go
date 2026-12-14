package app

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"sort"
	"time"

	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/domain"
)

// DispatchMode decides how an order reaches a courier.
type DispatchMode string

const (
	// ModeOffer: the nearest free courier gets an offer (pay, km, countdown) and accepts or
	// declines; a "no" or a timeout moves it to the next courier. The default.
	ModeOffer DispatchMode = "OFFER"
	// ModeAuto: the nearest free courier is assigned at once, without asking.
	ModeAuto DispatchMode = "AUTO"
)

// Config holds the dispatch knobs.
type Config struct {
	Mode               DispatchMode
	SearchRadiusMeters float64         // only couriers this close to the pickup are asked
	MaxCandidates      int             // how many of the nearest couriers we try before waiting
	MaxPositionAge     time.Duration   // older positions are ignored (phone lost signal, app closed)
	OfferTTL           time.Duration   // how long a courier has to answer an offer
	Pay                domain.PayRules // what a courier earns per delivery
}

// DefaultConfig fits a city dark store: offers, 5 km, 10 tries, positions younger than 2 minutes,
// 30 seconds to answer, €3.00 + €0.80/km.
func DefaultConfig() Config {
	return Config{Mode: ModeOffer, SearchRadiusMeters: 5000, MaxCandidates: 10, MaxPositionAge: 2 * time.Minute,
		OfferTTL: 30 * time.Second, Pay: domain.DefaultPayRules()}
}

// Observer receives what happened, for metrics. NoObserver ignores it.
type Observer interface {
	Dispatched(outcome string, distanceMeters float64) // outcome: assigned | offered | waiting
	ClaimLost(reason string)                           // reason: conflict | stale_hint
	OrderEvent(outcome string)                         // a fulfillment event was handled
	OfferAnswered(answer string)                       // answer: accepted | declined | expired | offline | cancelled
}

type NoObserver struct{}

func (NoObserver) Dispatched(string, float64) {}
func (NoObserver) ClaimLost(string)           {}
func (NoObserver) OrderEvent(string)          {}
func (NoObserver) OfferAnswered(string)       {}

// Service implements the courier use cases.
type Service struct {
	store     Store
	positions Positions
	stream    LocationStream
	observer  Observer
	cfg       Config
	now       func() time.Time
	newID     func() string
	log       *slog.Logger
}

func NewService(store Store, positions Positions, stream LocationStream, observer Observer,
	cfg Config, now func() time.Time, newID func() string, log *slog.Logger) *Service {
	return &Service{store: store, positions: positions, stream: stream, observer: observer,
		cfg: cfg, now: now, newID: newID, log: log}
}

// ------------------------------------------------------------------ shifts and locations

// GoOnline starts a shift. The first time, the courier is registered (id = Keycloak user id).
func (s *Service) GoOnline(ctx context.Context, courierID, name string, vehicle domain.Vehicle) (*domain.Courier, error) {
	var out *domain.Courier
	err := s.store.Transact(ctx, func(ctx context.Context, tx Tx) error {
		now := s.now()
		c, err := tx.Courier(ctx, courierID)
		switch {
		case errors.Is(err, domain.ErrNotFound):
			c = domain.NewCourier(courierID, name, vehicle, now)
			c.GoOnline(now)
			out = c
			return tx.InsertCourier(ctx, c)
		case err != nil:
			return err
		}
		if err := c.ChangeVehicle(vehicle, now); err != nil {
			return err
		}
		c.GoOnline(now)
		out = c
		return tx.UpdateCourier(ctx, c)
	})
	if err != nil {
		return nil, err
	}
	s.syncHint(ctx, out)
	return out, nil
}

// GoOffline ends a shift (refused during a delivery). An open offer is handed back at once,
// so the order does not wait for the timeout of someone who left.
func (s *Service) GoOffline(ctx context.Context, courierID string) (*domain.Courier, error) {
	if a, err := s.store.OfferForCourier(ctx, courierID); err == nil {
		if err := s.answerNo(ctx, a.ID, courierID, DeclineOffline); err != nil && !errors.Is(err, domain.ErrNoOpenOffer) &&
			!errors.Is(err, domain.ErrNotYourOffer) {
			return nil, err
		}
	} else if !errors.Is(err, domain.ErrNotFound) {
		return nil, err
	}
	var out *domain.Courier
	err := s.store.Transact(ctx, func(ctx context.Context, tx Tx) error {
		c, err := tx.Courier(ctx, courierID)
		if err != nil {
			return err
		}
		if err := c.GoOffline(s.now()); err != nil {
			return err
		}
		out = c
		return tx.UpdateCourier(ctx, c)
	})
	if err != nil {
		return nil, err
	}
	s.syncHint(ctx, out)
	return out, nil
}

// UpdateLocation is called every few seconds by the courier app. It touches only Redis
// (and the live stream), never Postgres: thousands of updates a minute must stay cheap.
func (s *Service) UpdateLocation(ctx context.Context, courierID string, p domain.Point) error {
	c, err := s.store.Courier(ctx, courierID)
	if err != nil {
		return err
	}
	if c.Status == domain.CourierOffline {
		return domain.ErrCourierOffline
	}
	now := s.now()
	if err := s.positions.Update(ctx, courierID, p, c.IsFree(), now); err != nil {
		return fmt.Errorf("save position: %w", err)
	}
	if err := s.stream.Publish(ctx, courierID, p, now); err != nil {
		s.log.WarnContext(ctx, "live location not published", "courier", courierID, "err", err)
	}
	return nil
}

// Courier returns one courier.
func (s *Service) Courier(ctx context.Context, courierID string) (*domain.Courier, error) {
	return s.store.Courier(ctx, courierID)
}

// CurrentAssignment is what the courier app shows: the active delivery, or ErrNotFound.
func (s *Service) CurrentAssignment(ctx context.Context, courierID string) (*domain.Assignment, error) {
	c, err := s.store.Courier(ctx, courierID)
	if err != nil {
		return nil, err
	}
	if c.AssignmentID == "" {
		return nil, domain.ErrNotFound
	}
	return s.store.Assignment(ctx, c.AssignmentID)
}

// AssignmentForOrder is for staff and the order's own pages.
func (s *Service) AssignmentForOrder(ctx context.Context, orderID string) (*domain.Assignment, error) {
	return s.store.AssignmentForOrder(ctx, orderID)
}

// NearbyFree lists free couriers around a point (the store screen and the ops map).
func (s *Service) NearbyFree(ctx context.Context, p domain.Point, radiusMeters float64) ([]Candidate, error) {
	if radiusMeters <= 0 || radiusMeters > 50_000 {
		radiusMeters = s.cfg.SearchRadiusMeters
	}
	return s.positions.NearbyFree(ctx, p, radiusMeters, 50)
}

// LastPosition is where the courier was last seen (domain.ErrNotFound if never).
func (s *Service) LastPosition(ctx context.Context, courierID string) (Candidate, error) {
	return s.positions.Position(ctx, courierID)
}

// MapCourier is one courier on the ops map: who, doing what, and where.
type MapCourier struct {
	Courier        domain.Courier
	Point          domain.Point
	DistanceMeters float64
	SeenAt         time.Time
}

// mapLimit caps the couriers drawn on one map: plenty for a city district, and a bound on
// the Redis reads one request can cause.
const mapLimit = 200

// Map lists online couriers around a point, free AND busy, nearest first: the ops dashboard
// draws them. The status comes from the Store (the truth), the position from Positions.
// Couriers with no position yet are left out: there is nothing to draw.
func (s *Service) Map(ctx context.Context, center domain.Point, radiusMeters float64) ([]MapCourier, error) {
	if radiusMeters <= 0 || radiusMeters > 50_000 {
		radiusMeters = s.cfg.SearchRadiusMeters
	}
	couriers, err := s.store.OnlineCouriers(ctx, mapLimit)
	if err != nil {
		return nil, err
	}
	out := make([]MapCourier, 0, len(couriers))
	for _, c := range couriers {
		pos, err := s.positions.Position(ctx, c.ID)
		if errors.Is(err, domain.ErrNotFound) {
			continue
		}
		if err != nil {
			return nil, err
		}
		if d := center.DistanceMeters(pos.Point); d <= radiusMeters {
			out = append(out, MapCourier{Courier: *c, Point: pos.Point, DistanceMeters: d, SeenAt: pos.SeenAt})
		}
	}
	sort.Slice(out, func(i, j int) bool { return out[i].DistanceMeters < out[j].DistanceMeters })
	return out, nil
}

// Stats is the dispatch health in numbers: who is free, how many orders wait, for how long.
type Stats struct {
	Available, Busy, Offline int
	Waiting                  int
	OldestWait               time.Duration
}

func (s *Service) Stats(ctx context.Context) (Stats, error) {
	st, err := s.store.Stats(ctx)
	if err != nil {
		return Stats{}, err
	}
	out := Stats{Available: st.Couriers[domain.CourierAvailable], Busy: st.Couriers[domain.CourierBusy],
		Offline: st.Couriers[domain.CourierOffline], Waiting: st.Waiting}
	if !st.OldestWaitingSince.IsZero() {
		out.OldestWait = max(0, s.now().Sub(st.OldestWaitingSince))
	}
	return out, nil
}

// ------------------------------------------------------------------ dispatch

// DispatchRequest comes from an event: OrderPacked (grocery) or OrderAccepted (restaurant).
type DispatchRequest struct {
	OrderID   string
	OrderType domain.OrderType
	PickupID  string        // store id or venue id
	Dropoff   *domain.Point // the customer's door, when the order says (restaurant orders); counts for the pay
}

// Dispatch finds the nearest free courier for an order: an offer to them (ModeOffer) or an
// assignment (ModeAuto). Safe to call twice for the same order (Kafka may deliver an event
// again): the second call returns the first assignment.
// If nobody is free, the assignment stays WAITING and RetryWaiting tries again later.
func (s *Service) Dispatch(ctx context.Context, req DispatchRequest) (*domain.Assignment, error) {
	if existing, err := s.store.AssignmentForOrder(ctx, req.OrderID); err == nil {
		return existing, nil
	} else if !errors.Is(err, domain.ErrNotFound) {
		return nil, err
	}
	pickup, err := s.store.Pickup(ctx, req.PickupID)
	if err != nil {
		return nil, fmt.Errorf("pickup %s: %w", req.PickupID, err)
	}
	a := domain.NewAssignment(s.newID(), req.OrderID, req.OrderType, pickup, req.Dropoff, s.now())
	err = s.store.Transact(ctx, func(ctx context.Context, tx Tx) error {
		return tx.InsertAssignment(ctx, a)
	})
	if errors.Is(err, domain.ErrConflict) { // the same event was handled in parallel
		return s.store.AssignmentForOrder(ctx, req.OrderID)
	}
	if err != nil {
		return nil, err
	}
	return s.findCourier(ctx, a.ID, false)
}

// findCourier is the mode switch. newRound: may couriers who said no be asked again
// (only from the retry job, so a "no" is never followed at once by the same offer).
func (s *Service) findCourier(ctx context.Context, assignmentID string, newRound bool) (*domain.Assignment, error) {
	if s.cfg.Mode == ModeAuto {
		return s.tryAssign(ctx, assignmentID)
	}
	return s.tryOffer(ctx, assignmentID, newRound)
}

// RetryWaiting gives waiting orders another chance (called by a job every few seconds).
// Oldest first, so nobody waits forever behind newer orders.
func (s *Service) RetryWaiting(ctx context.Context, limit int) (assigned int, err error) {
	waiting, err := s.store.WaitingAssignments(ctx, limit)
	if err != nil {
		return 0, err
	}
	for _, w := range waiting {
		a, err := s.findCourier(ctx, w.ID, true)
		if err != nil {
			s.log.ErrorContext(ctx, "retry dispatch failed", "order", w.OrderID, "err", err)
			continue
		}
		if a.Status == domain.AssignmentAssigned || a.Status == domain.AssignmentOffered {
			assigned++
		}
	}
	return assigned, nil
}

// tryAssign walks the nearest free couriers and claims the first one it can.
//
// Why "try the next one": two orders can see the same nearest courier at the same moment.
// Both try to claim; the database lets exactly one win (version check) and the other moves on.
func (s *Service) tryAssign(ctx context.Context, assignmentID string) (*domain.Assignment, error) {
	a, err := s.store.Assignment(ctx, assignmentID)
	if err != nil {
		return nil, err
	}
	if a.Status != domain.AssignmentWaiting {
		return a, nil
	}
	candidates, err := s.positions.NearbyFree(ctx, a.Pickup, s.cfg.SearchRadiusMeters, s.cfg.MaxCandidates)
	if err != nil {
		return nil, fmt.Errorf("search couriers: %w", err)
	}
	now := s.now()
	for _, cand := range candidates {
		if now.Sub(cand.SeenAt) > s.cfg.MaxPositionAge {
			continue // we do not know where they are any more
		}
		claimed, err := s.claim(ctx, a.ID, cand)
		switch {
		case err == nil:
			s.setFree(ctx, cand.CourierID, false)
			s.observer.Dispatched("assigned", cand.DistanceMeters)
			s.log.InfoContext(ctx, "courier assigned", "order", claimed.OrderID, "courier", cand.CourierID,
				"distance_m", claimed.DistanceMeters, "eta_s", claimed.ETASeconds)
			return claimed, nil
		case errors.Is(err, domain.ErrConflict):
			s.observer.ClaimLost("conflict") // another order was faster: try the next courier
		case errors.Is(err, domain.ErrCourierNotAvailable), errors.Is(err, domain.ErrCourierOffline),
			errors.Is(err, domain.ErrNotFound):
			s.observer.ClaimLost("stale_hint") // the map was out of date: fix it
			s.setFree(ctx, cand.CourierID, false)
		case errors.Is(err, domain.ErrInvalidTransition):
			return s.store.Assignment(ctx, a.ID) // assigned or cancelled meanwhile
		default:
			return nil, err
		}
	}
	return s.noteNobody(ctx, a.ID)
}

// noteNobody: nobody could take it. Remember the attempt and wait for the next retry.
func (s *Service) noteNobody(ctx context.Context, assignmentID string) (*domain.Assignment, error) {
	var waiting *domain.Assignment
	err := s.store.Transact(ctx, func(ctx context.Context, tx Tx) error {
		w, err := tx.Assignment(ctx, assignmentID)
		if err != nil {
			return err
		}
		waiting = w
		if w.Status != domain.AssignmentWaiting {
			return nil
		}
		w.NoteSearchFailed(s.now())
		return tx.UpdateAssignment(ctx, w)
	})
	if err != nil {
		return nil, err
	}
	if waiting.Status == domain.AssignmentWaiting {
		s.observer.Dispatched("waiting", 0)
	}
	return waiting, nil
}

// claim takes one courier for one order in a single transaction:
// the courier becomes BUSY, the assignment ASSIGNED, and CourierAssigned goes to the outbox.
func (s *Service) claim(ctx context.Context, assignmentID string, cand Candidate) (*domain.Assignment, error) {
	var out *domain.Assignment
	err := s.store.Transact(ctx, func(ctx context.Context, tx Tx) error {
		now := s.now()
		a, err := tx.Assignment(ctx, assignmentID)
		if err != nil {
			return err
		}
		c, err := tx.Courier(ctx, cand.CourierID)
		if err != nil {
			return err
		}
		if err := c.Claim(a.ID, now); err != nil {
			return err
		}
		if err := a.AssignTo(c.ID, cand.DistanceMeters, domain.TravelTime(cand.DistanceMeters, c.Vehicle), now); err != nil {
			return err
		}
		if err := tx.UpdateCourier(ctx, c); err != nil {
			return err
		}
		if err := tx.UpdateAssignment(ctx, a); err != nil {
			return err
		}
		out = a
		return tx.AddEvents(ctx, dispatchEvent(s.newID(), EventCourierAssigned, a, now))
	})
	return out, err
}

// ------------------------------------------------------------------ the delivery

// Arrive: the courier taps "I'm at the store".
func (s *Service) Arrive(ctx context.Context, courierID, assignmentID string) (*domain.Assignment, error) {
	return s.changeAssignment(ctx, assignmentID, func(a *domain.Assignment, _ Tx, now time.Time) (string, error) {
		return EventCourierArrived, a.Arrive(courierID, now)
	})
}

// PickedUp: fulfillment's OrderHandedOver says the bag left the store with this courier.
// No event of our own: fulfillment already announced it.
func (s *Service) PickedUp(ctx context.Context, orderID, courierID string) (*domain.Assignment, error) {
	a, err := s.store.AssignmentForOrder(ctx, orderID)
	if err != nil {
		return nil, err
	}
	return s.changeAssignment(ctx, a.ID, func(a *domain.Assignment, _ Tx, now time.Time) (string, error) {
		return "", a.PickUp(courierID, now)
	})
}

// Deliver: the customer has the order; the courier is free again.
func (s *Service) Deliver(ctx context.Context, courierID, assignmentID string) (*domain.Assignment, error) {
	a, err := s.changeAssignment(ctx, assignmentID, func(a *domain.Assignment, tx Tx, now time.Time) (string, error) {
		if err := a.Deliver(courierID, now); err != nil {
			return "", err
		}
		return EventDeliveryCompleted, s.release(ctx, tx, a, now)
	})
	if err == nil {
		s.setFree(ctx, courierID, true)
	}
	return a, err
}

// CancelOrder: the order was cancelled. If it never had an assignment there is nothing to do
// (most cancels happen before packing). A courier on the way is released.
func (s *Service) CancelOrder(ctx context.Context, orderID, reason string) (*domain.Assignment, error) {
	a, err := s.store.AssignmentForOrder(ctx, orderID)
	if errors.Is(err, domain.ErrNotFound) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	courierID := a.CourierID
	a, err = s.changeAssignment(ctx, a.ID, func(a *domain.Assignment, tx Tx, now time.Time) (string, error) {
		if a.Status == domain.AssignmentCancelled {
			return "", nil // cancelled before: nothing new
		}
		if a.Status == domain.AssignmentOffered {
			s.observer.OfferAnswered("cancelled")
		}
		if err := a.Cancel(reason, now); err != nil {
			return "", err
		}
		return EventDispatchCancelled, s.release(ctx, tx, a, now)
	})
	if err == nil && courierID != "" {
		s.setFree(ctx, courierID, true)
	}
	return a, err
}

// release frees the courier of a finished or cancelled assignment (same transaction).
func (s *Service) release(ctx context.Context, tx Tx, a *domain.Assignment, now time.Time) error {
	if a.CourierID == "" {
		return nil
	}
	c, err := tx.Courier(ctx, a.CourierID)
	if err != nil {
		return err
	}
	if err := c.Release(a.ID, now); err != nil {
		return err
	}
	return tx.UpdateCourier(ctx, c)
}

// changeAssignment loads, changes and saves one assignment plus its event in one transaction.
// change returns the event type to publish ("" = none).
func (s *Service) changeAssignment(ctx context.Context, assignmentID string,
	change func(a *domain.Assignment, tx Tx, now time.Time) (string, error)) (*domain.Assignment, error) {
	var out *domain.Assignment
	err := s.store.Transact(ctx, func(ctx context.Context, tx Tx) error {
		now := s.now()
		a, err := tx.Assignment(ctx, assignmentID)
		if err != nil {
			return err
		}
		before := a.Status
		eventType, err := change(a, tx, now)
		if err != nil {
			return err
		}
		out = a
		if a.Status == before {
			return nil
		}
		if err := tx.UpdateAssignment(ctx, a); err != nil {
			return err
		}
		if eventType == "" {
			return nil
		}
		return tx.AddEvents(ctx, dispatchEvent(s.newID(), eventType, a, now))
	})
	return out, err
}

// ------------------------------------------------------------------ the map hint

// syncHint puts the courier in (or takes them out of) the free set after a shift change.
func (s *Service) syncHint(ctx context.Context, c *domain.Courier) {
	s.setFree(ctx, c.ID, c.IsFree())
}

// setFree updates the Redis hint. A failure is only logged: the Store stays correct, and the
// next location update (every few seconds) writes the hint again.
func (s *Service) setFree(ctx context.Context, courierID string, free bool) {
	if err := s.positions.SetFree(ctx, courierID, free); err != nil {
		s.log.WarnContext(ctx, "courier map hint not updated", "courier", courierID, "free", free, "err", err)
	}
}
