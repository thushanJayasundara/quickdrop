package domain

import (
	"strings"
	"time"
)

// Vehicle decides the travel speed and therefore the ETA.
type Vehicle string

const (
	VehicleBike    Vehicle = "BIKE"
	VehicleScooter Vehicle = "SCOOTER"
	VehicleCar     Vehicle = "CAR"
)

// ParseVehicle accepts any letter case; empty means BIKE (the most common in Helsinki).
func ParseVehicle(s string) (Vehicle, error) {
	switch v := Vehicle(strings.ToUpper(strings.TrimSpace(s))); v {
	case "":
		return VehicleBike, nil
	case VehicleBike, VehicleScooter, VehicleCar:
		return v, nil
	default:
		return "", ErrInvalidVehicle
	}
}

// SpeedMetersPerSecond is an average city speed including stops.
func (v Vehicle) SpeedMetersPerSecond() float64 {
	switch v {
	case VehicleCar:
		return 25 / 3.6 // 25 km/h: traffic lights and parking
	case VehicleScooter:
		return 20 / 3.6
	default:
		return 15 / 3.6
	}
}

// CourierStatus: OFFLINE (not working), AVAILABLE (waiting for an order), BUSY (on a delivery).
type CourierStatus string

const (
	CourierOffline   CourierStatus = "OFFLINE"
	CourierAvailable CourierStatus = "AVAILABLE"
	CourierBusy      CourierStatus = "BUSY"
)

// Courier is the aggregate that guarantees the key rule: one courier, one delivery at a time.
// The ID is the courier's Keycloak user id (JWT "sub"), so no separate mapping table is needed.
type Courier struct {
	ID           string
	Name         string
	Vehicle      Vehicle
	Status       CourierStatus
	AssignmentID string // the active delivery while BUSY
	Version      int    // optimistic locking: two dispatches cannot both take this courier
	UpdatedAt    time.Time
}

// NewCourier registers a courier the first time they go online.
func NewCourier(id, name string, v Vehicle, now time.Time) *Courier {
	return &Courier{ID: id, Name: name, Vehicle: v, Status: CourierOffline, UpdatedAt: now}
}

// IsFree is true when the courier can take a new order.
func (c *Courier) IsFree() bool { return c.Status == CourierAvailable }

// GoOnline starts a shift. A busy courier stays busy (the app may reconnect mid-delivery).
func (c *Courier) GoOnline(now time.Time) {
	if c.Status == CourierOffline {
		c.Status = CourierAvailable
		c.UpdatedAt = now
	}
}

// GoOffline ends a shift. Not allowed with a bag on the bike.
func (c *Courier) GoOffline(now time.Time) error {
	if c.Status == CourierBusy {
		return ErrActiveDelivery
	}
	c.Status = CourierOffline
	c.UpdatedAt = now
	return nil
}

// ChangeVehicle is allowed between deliveries only (the ETA of an active delivery would be wrong).
func (c *Courier) ChangeVehicle(v Vehicle, now time.Time) error {
	if c.Status == CourierBusy && v != c.Vehicle {
		return ErrActiveDelivery
	}
	c.Vehicle = v
	c.UpdatedAt = now
	return nil
}

// Claim gives the courier a delivery. Only a free courier can be claimed.
func (c *Courier) Claim(assignmentID string, now time.Time) error {
	switch c.Status {
	case CourierAvailable:
		c.Status = CourierBusy
		c.AssignmentID = assignmentID
		c.UpdatedAt = now
		return nil
	case CourierOffline:
		return ErrCourierOffline
	default:
		return ErrCourierNotAvailable
	}
}

// Release ends the delivery (delivered or cancelled) and makes the courier free again.
// Releasing a different assignment is a bug in the caller, so it is refused.
func (c *Courier) Release(assignmentID string, now time.Time) error {
	if c.Status != CourierBusy || c.AssignmentID != assignmentID {
		return ErrNotYourAssignment
	}
	c.Status = CourierAvailable
	c.AssignmentID = ""
	c.UpdatedAt = now
	return nil
}
