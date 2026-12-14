// Package simulator drives fake couriers so the demo has a live map without real phones.
//
// It is an inbound adapter like the REST API: it calls the same use cases a courier app would
// (go online, send location, answer offers, arrived, delivered). No shortcuts into the database,
// so the simulated couriers follow exactly the same rules as real ones.
package simulator

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"math"
	"math/rand"
	"time"

	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/app"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/domain"
)

// Service is the part of app.Service the simulator uses.
type Service interface {
	GoOnline(ctx context.Context, courierID, name string, v domain.Vehicle) (*domain.Courier, error)
	UpdateLocation(ctx context.Context, courierID string, p domain.Point) error
	CurrentAssignment(ctx context.Context, courierID string) (*domain.Assignment, error)
	Arrive(ctx context.Context, courierID, assignmentID string) (*domain.Assignment, error)
	Deliver(ctx context.Context, courierID, assignmentID string) (*domain.Assignment, error)
	CurrentOffer(ctx context.Context, courierID string) (app.OfferView, error)
	AcceptOffer(ctx context.Context, courierID, assignmentID string) (*domain.Assignment, error)
	DeclineOffer(ctx context.Context, courierID, assignmentID string) error
}

type Config struct {
	Couriers int            // how many fake couriers (0 = simulator off)
	Homes    []domain.Point // the areas they cruise in (the dark stores); bot n lives in Homes[n % len]
	Tick     time.Duration  // how often they move and report
	Speedup  float64        // 5 = five times faster than real life, so a demo takes minutes
	Seed     int64          // same seed, same routes (tests)
	// AcceptRate: how often a bot says yes to an offer (0..1). 0 means the default, 0.8;
	// use a negative value for "never" (tests).
	AcceptRate float64
}

// ArriveWithinMeters: GPS is never exact; this close counts as "there".
const ArriveWithinMeters = 25

type Simulator struct {
	svc  Service
	cfg  Config
	log  *slog.Logger
	rnd  *rand.Rand
	bots []*bot
}

type bot struct {
	id, name   string
	vehicle    domain.Vehicle
	home       domain.Point // the area this courier works in
	pos        domain.Point
	target     domain.Point // where a free courier cruises to
	dropFor    string       // assignment the dropoff belongs to
	dropoff    domain.Point // the customer's door (from the order, or invented: grocery orders have no address yet)
	waitLogged string       // assignment we already logged "waiting at the store" for
	thinking   string       // the offer this bot saw last tick: it answers on the next one, like a person
}

func New(svc Service, cfg Config, log *slog.Logger) *Simulator {
	if cfg.Speedup <= 0 {
		cfg.Speedup = 1
	}
	if cfg.AcceptRate == 0 {
		cfg.AcceptRate = 0.8
	}
	s := &Simulator{svc: svc, cfg: cfg, log: log.With("component", "simulator"), rnd: rand.New(rand.NewSource(cfg.Seed))}
	if len(cfg.Homes) == 0 {
		cfg.Couriers = 0 // nowhere to cruise: no bots
	}
	vehicles := []domain.Vehicle{domain.VehicleBike, domain.VehicleScooter, domain.VehicleCar}
	for i := range cfg.Couriers {
		home := cfg.Homes[i%len(cfg.Homes)] // round robin: every area gets its share
		s.bots = append(s.bots, &bot{
			id:      BotID(i + 1),
			name:    fmt.Sprintf("Sim courier %d", i+1),
			vehicle: vehicles[i%len(vehicles)],
			home:    home,
			pos:     randomAround(s.rnd, home, 300, 2500),
		})
	}
	return s
}

// BotID gives simulated courier n a fixed UUID, so they keep their history across restarts.
func BotID(n int) string { return fmt.Sprintf("c0ffee00-0000-4000-8000-%012d", n) }

// Start puts every bot online at its starting point.
func (s *Simulator) Start(ctx context.Context) error {
	for _, b := range s.bots {
		if _, err := s.svc.GoOnline(ctx, b.id, b.name, b.vehicle); err != nil {
			return fmt.Errorf("simulator: %s online: %w", b.name, err)
		}
		if err := s.svc.UpdateLocation(ctx, b.id, b.pos); err != nil {
			return fmt.Errorf("simulator: %s location: %w", b.name, err)
		}
	}
	s.log.Info("simulated couriers online", "count", len(s.bots), "speedup", s.cfg.Speedup)
	return nil
}

// Run moves the bots every tick until ctx is cancelled.
func (s *Simulator) Run(ctx context.Context) error {
	if len(s.bots) == 0 {
		return nil
	}
	if err := s.Start(ctx); err != nil {
		return err
	}
	t := time.NewTicker(s.cfg.Tick)
	defer t.Stop()
	for {
		select {
		case <-ctx.Done():
			return nil
		case <-t.C:
			s.Step(ctx, s.cfg.Tick)
		}
	}
}

// Step moves every bot by dt of (simulated) time. Errors are logged, never fatal:
// one bot's problem must not stop the others.
func (s *Simulator) Step(ctx context.Context, dt time.Duration) {
	for _, b := range s.bots {
		if err := s.stepBot(ctx, b, dt); err != nil && ctx.Err() == nil {
			s.log.Warn("bot step failed", "courier", b.name, "err", err)
		}
	}
}

func (s *Simulator) stepBot(ctx context.Context, b *bot, dt time.Duration) error {
	meters := b.vehicle.SpeedMetersPerSecond() * dt.Seconds() * s.cfg.Speedup
	a, err := s.svc.CurrentAssignment(ctx, b.id)
	switch {
	case errors.Is(err, domain.ErrNotFound): // free: answer an offer, or cruise in its own area
		if err := s.answerOffer(ctx, b); err != nil {
			return err
		}
		if b.target == (domain.Point{}) || b.pos.DistanceMeters(b.target) < ArriveWithinMeters {
			b.target = randomAround(s.rnd, b.home, 200, 2500)
		}
		b.pos = MoveToward(b.pos, b.target, meters)
	case err != nil:
		return err

	case a.Status == domain.AssignmentAssigned: // ride to the pickup (dark store or restaurant)
		b.pos = MoveToward(b.pos, a.Pickup, meters)
		if b.pos.DistanceMeters(a.Pickup) <= ArriveWithinMeters {
			if _, err := s.svc.Arrive(ctx, b.id, a.ID); err != nil {
				return err
			}
			s.log.Info("arrived at the pickup", "courier", b.name, "order", a.OrderID, "type", a.OrderType)
		}

	case a.Status == domain.AssignmentAtPickup: // wait at the door until the store or kitchen hands over
		if b.waitLogged != a.ID {
			s.log.Info("waiting at the door: hand over on the Picker screen (grocery) or the Kitchen screen (restaurant)",
				"courier", b.name, "courierId", b.id, "order", a.OrderID, "type", a.OrderType)
			b.waitLogged = a.ID
		}

	case a.Status == domain.AssignmentPickedUp: // ride to the customer
		if b.dropFor != a.ID {
			b.dropFor, b.dropoff = a.ID, randomAround(s.rnd, a.Pickup, 800, 3000)
			if a.Dropoff != nil {
				b.dropFor, b.dropoff = a.ID, *a.Dropoff // the real customer's door (restaurant orders)
			}
		}
		b.pos = MoveToward(b.pos, b.dropoff, meters)
		if b.pos.DistanceMeters(b.dropoff) <= ArriveWithinMeters {
			if _, err := s.svc.Deliver(ctx, b.id, a.ID); err != nil {
				return err
			}
			s.log.Info("delivered", "courier", b.name, "order", a.OrderID)
			b.target = domain.Point{}
		}
	}
	return s.svc.UpdateLocation(ctx, b.id, b.pos)
}

// answerOffer: a free bot with an offer looks at it for one tick, then mostly accepts
// (AcceptRate) and sometimes declines, so the demo also shows offers moving to the next courier.
func (s *Simulator) answerOffer(ctx context.Context, b *bot) error {
	v, err := s.svc.CurrentOffer(ctx, b.id)
	if errors.Is(err, domain.ErrNotFound) {
		b.thinking = ""
		return nil
	}
	if err != nil {
		return err
	}
	a := v.Assignment
	if b.thinking != a.ID {
		b.thinking = a.ID // first look: decide next tick
		return nil
	}
	b.thinking = ""
	if s.rnd.Float64() < s.cfg.AcceptRate {
		_, err = s.svc.AcceptOffer(ctx, b.id, a.ID)
		if err == nil {
			s.log.Info("offer accepted", "courier", b.name, "order", a.OrderID, "pay_cents", a.PayCents, "trip_m", a.Trip.TotalMeters())
		}
	} else {
		err = s.svc.DeclineOffer(ctx, b.id, a.ID)
		if err == nil {
			s.log.Info("offer declined", "courier", b.name, "order", a.OrderID)
		}
	}
	if errors.Is(err, domain.ErrOfferExpired) || errors.Is(err, domain.ErrNoOpenOffer) || errors.Is(err, domain.ErrNotYourOffer) {
		return nil // too slow, or the order was cancelled: nothing to do
	}
	return err
}

// MoveToward goes at most meters from `from` toward `to`, in a straight line.
// Linear interpolation of lat/lng is accurate enough for city distances.
func MoveToward(from, to domain.Point, meters float64) domain.Point {
	d := from.DistanceMeters(to)
	if d <= meters || d == 0 {
		return to
	}
	f := meters / d
	return domain.Point{Lat: from.Lat + (to.Lat-from.Lat)*f, Lng: from.Lng + (to.Lng-from.Lng)*f}
}

// randomAround picks a point between minM and maxM meters from center, in any direction.
func randomAround(rnd *rand.Rand, center domain.Point, minM, maxM float64) domain.Point {
	dist := minM + rnd.Float64()*(maxM-minM)
	bearing := rnd.Float64() * 2 * math.Pi
	const metersPerDegree = 111_320
	return domain.Point{
		Lat: center.Lat + dist*math.Cos(bearing)/metersPerDegree,
		Lng: center.Lng + dist*math.Sin(bearing)/(metersPerDegree*math.Cos(center.Lat*math.Pi/180)),
	}
}
