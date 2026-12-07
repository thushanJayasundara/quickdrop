package domain

import (
	"math"
	"time"
)

// Point is a position on Earth in degrees (WGS84, the same as GPS and OpenStreetMap).
type Point struct {
	Lat float64 `json:"lat"`
	Lng float64 `json:"lng"`
}

// NewPoint checks the ranges, so a swapped lat/lng or a 0/0 "no GPS" value is caught early.
func NewPoint(lat, lng float64) (Point, error) {
	if math.IsNaN(lat) || math.IsNaN(lng) || lat < -90 || lat > 90 || lng < -180 || lng > 180 {
		return Point{}, ErrInvalidLocation
	}
	if lat == 0 && lng == 0 {
		return Point{}, ErrInvalidLocation // "null island": a phone without a GPS fix
	}
	return Point{Lat: lat, Lng: lng}, nil
}

const earthRadiusMeters = 6_371_000

// DistanceMeters is the straight-line (great-circle) distance, using the haversine formula.
// Redis GEO uses the same formula, so both agree on who is nearest.
func (p Point) DistanceMeters(q Point) float64 {
	rad := func(d float64) float64 { return d * math.Pi / 180 }
	dLat := rad(q.Lat - p.Lat)
	dLng := rad(q.Lng - p.Lng)
	a := math.Sin(dLat/2)*math.Sin(dLat/2) +
		math.Cos(rad(p.Lat))*math.Cos(rad(q.Lat))*math.Sin(dLng/2)*math.Sin(dLng/2)
	return 2 * earthRadiusMeters * math.Asin(math.Sqrt(a))
}

// roadFactor: streets are not straight lines. 1.3 is a common rule of thumb for cities.
const roadFactor = 1.3

// TravelTime estimates how long a courier needs for a straight-line distance.
// A rough ETA is enough to show the customer; real routing would need a map service.
func TravelTime(distanceMeters float64, v Vehicle) time.Duration {
	seconds := distanceMeters * roadFactor / v.SpeedMetersPerSecond()
	return time.Duration(math.Ceil(seconds)) * time.Second
}

// Pickup is where a courier collects an order: a dark store (grocery) or a restaurant.
// courier-service keeps its own small copy of these locations (database per service).
type Pickup struct {
	ID    string
	Name  string
	Point Point
}
