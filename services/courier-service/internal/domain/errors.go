// Package domain holds the courier rules: who is free, how an order gets a courier,
// and which steps a delivery may take. No database, Redis, Kafka or HTTP code here.
package domain

import "errors"

var (
	ErrNotFound            = errors.New("not found")
	ErrInvalidLocation     = errors.New("invalid location: lat must be -90..90 and lng -180..180")
	ErrInvalidVehicle      = errors.New("invalid vehicle: use BIKE, SCOOTER or CAR")
	ErrInvalidOrderType    = errors.New("invalid order type: use GROCERY or RESTAURANT")
	ErrCourierNotAvailable = errors.New("courier is not available")
	ErrCourierOffline      = errors.New("courier is offline: go online first")
	ErrActiveDelivery      = errors.New("courier has an active delivery")
	ErrNotYourAssignment   = errors.New("this assignment belongs to another courier")
	ErrInvalidTransition   = errors.New("this step is not allowed in the current status")
	ErrAlreadyPickedUp     = errors.New("the courier already has the order: it can no longer be cancelled here")
	// ErrConflict: someone else changed the row since we read it (optimistic locking). Retry or try the next courier.
	ErrConflict = errors.New("changed by someone else, try again")
)
