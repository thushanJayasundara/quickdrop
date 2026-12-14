// Package httpapi is the inbound REST adapter for the courier app, the store screen and ops.
// It translates JSON to use case calls and errors to RFC 9457 problems. No business rules here.
package httpapi

import (
	"encoding/json"
	"errors"
	"log/slog"
	"net/http"
	"strconv"
	"time"

	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/app"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/domain"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/ids"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/requestctx"
)

// Guard returns middleware that lets a request through only for the given roles
// (auth.Verifier.RequireRoles in production, a fake that sets a principal in tests).
type Guard func(roles ...string) func(http.Handler) http.Handler

// Role names from the Keycloak realm.
const (
	roleCourier = "COURIER"
	rolePicker  = "PICKER"
	roleAdmin   = "ADMIN"
)

type Handler struct {
	svc *app.Service
	log *slog.Logger
}

// New builds the router. Each route says which roles may use it.
//
// Ownership: a courier never sends their own id. "me" is always the token's subject,
// so one courier cannot go online, move or deliver as another.
func New(svc *app.Service, log *slog.Logger, guard Guard) http.Handler {
	h := &Handler{svc: svc, log: log}
	route := func(roles []string, fn http.HandlerFunc) http.Handler { return guard(roles...)(fn) }
	couriers := []string{roleCourier}
	store := []string{rolePicker, roleAdmin}
	admins := []string{roleAdmin}

	mux := http.NewServeMux()
	mux.HandleFunc("GET /healthz", h.health) // public: Docker and Kubernetes call it

	// courier app
	mux.Handle("POST /api/couriers/me/online", route(couriers, h.goOnline))
	mux.Handle("POST /api/couriers/me/offline", route(couriers, h.goOffline))
	mux.Handle("PUT /api/couriers/me/location", route(couriers, h.updateLocation))
	mux.Handle("GET /api/couriers/me", route(couriers, h.me))
	mux.Handle("GET /api/couriers/me/assignment", route(couriers, h.myAssignment))
	mux.Handle("POST /api/couriers/me/assignments/{assignmentId}/arrived", route(couriers, h.arrived))
	mux.Handle("POST /api/couriers/me/assignments/{assignmentId}/delivered", route(couriers, h.delivered))
	mux.Handle("GET /api/couriers/me/offer", route(couriers, h.myOffer))
	mux.Handle("POST /api/couriers/me/offers/{assignmentId}/accept", route(couriers, h.acceptOffer))
	mux.Handle("POST /api/couriers/me/offers/{assignmentId}/decline", route(couriers, h.declineOffer))

	// store screen and ops dashboard
	mux.Handle("GET /api/couriers/orders/{orderId}/assignment", route(store, h.assignmentForOrder))
	mux.Handle("GET /api/couriers/nearby", route(store, h.nearby))
	mux.Handle("GET /api/couriers/map", route(store, h.courierMap))
	mux.Handle("GET /api/couriers/stats", route(store, h.stats))
	mux.Handle("GET /api/couriers/{courierId}", route(admins, h.courier))
	mux.Handle("POST /api/couriers/dispatch", route(admins, h.dispatch)) // manual dispatch (demos, restaurant orders later)
	return mux
}

// --- JSON shapes ---------------------------------------------------------------------------

type onlineRequest struct {
	Vehicle string `json:"vehicle,omitempty"` // BIKE (default), SCOOTER, CAR
}

type locationRequest struct {
	Lat *float64 `json:"lat"`
	Lng *float64 `json:"lng"`
}

type dispatchRequest struct {
	OrderID   string `json:"orderId"`
	OrderType string `json:"orderType"`
	PickupID  string `json:"pickupId"`
}

type positionResponse struct {
	Lat    float64   `json:"lat"`
	Lng    float64   `json:"lng"`
	SeenAt time.Time `json:"seenAt"`
}

type courierResponse struct {
	ID           string            `json:"id"`
	Name         string            `json:"name"`
	Vehicle      string            `json:"vehicle"`
	Status       string            `json:"status"`
	AssignmentID string            `json:"assignmentId,omitempty"`
	Position     *positionResponse `json:"position,omitempty"`
}

type assignmentResponse struct {
	ID             string        `json:"id"`
	OrderID        string        `json:"orderId"`
	OrderType      string        `json:"orderType"`
	PickupID       string        `json:"pickupId"`
	Pickup         domain.Point  `json:"pickup"`
	Status         string        `json:"status"`
	CourierID      string        `json:"courierId,omitempty"`
	DistanceMeters int           `json:"distanceMeters,omitempty"`
	ETASeconds     int           `json:"etaSeconds,omitempty"`
	Attempts       int           `json:"attempts"`
	CancelReason   string        `json:"cancelReason,omitempty"`
	Dropoff        *domain.Point `json:"dropoff,omitempty"`
	PayCents       int64         `json:"payCents,omitempty"`
	TripMeters     int           `json:"tripMeters,omitempty"`
	Offers         int           `json:"offers,omitempty"`
	CreatedAt      time.Time     `json:"createdAt"`
	AssignedAt     *time.Time    `json:"assignedAt,omitempty"`
}

// offerResponse is the card the courier app shows: what, where, how far, how much, how long to decide.
type offerResponse struct {
	AssignmentID    string        `json:"assignmentId"`
	OrderID         string        `json:"orderId"`
	OrderType       string        `json:"orderType"`
	PickupID        string        `json:"pickupId"`
	PickupName      string        `json:"pickupName,omitempty"`
	Pickup          domain.Point  `json:"pickup"`
	Dropoff         *domain.Point `json:"dropoff,omitempty"` // omitted when the customer's address is not known
	ToPickupMeters  int           `json:"toPickupMeters"`
	ToDropoffMeters int           `json:"toDropoffMeters"` // 0 when the customer's address is not known
	TripMeters      int           `json:"tripMeters"`
	PayCents        int64         `json:"payCents"`
	Currency        string        `json:"currency"`
	ExpiresAt       time.Time     `json:"expiresAt"`
	SecondsLeft     int           `json:"secondsLeft"` // so a phone with a wrong clock still counts down right
}

type nearbyResponse struct {
	CourierID      string    `json:"courierId"`
	Lat            float64   `json:"lat"`
	Lng            float64   `json:"lng"`
	DistanceMeters int       `json:"distanceMeters"`
	SeenAt         time.Time `json:"seenAt"`
}

// mapCourierResponse is one courier on the ops map.
type mapCourierResponse struct {
	CourierID      string    `json:"courierId"`
	Name           string    `json:"name"`
	Vehicle        string    `json:"vehicle"`
	Status         string    `json:"status"` // AVAILABLE or BUSY
	AssignmentID   string    `json:"assignmentId,omitempty"`
	Lat            float64   `json:"lat"`
	Lng            float64   `json:"lng"`
	DistanceMeters int       `json:"distanceMeters"`
	SeenAt         time.Time `json:"seenAt"`
}

type statsResponse struct {
	Available         int     `json:"available"`
	Busy              int     `json:"busy"`
	Offline           int     `json:"offline"`
	Waiting           int     `json:"waitingOrders"`
	OldestWaitSeconds float64 `json:"oldestWaitSeconds"`
}

// --- courier app ---------------------------------------------------------------------------

// POST /api/couriers/me/online  {"vehicle": "BIKE"}
func (h *Handler) goOnline(w http.ResponseWriter, r *http.Request) {
	p, ok := principal(w, r)
	if !ok {
		return
	}
	var body onlineRequest
	if r.ContentLength != 0 && !decode(w, r, &body) {
		return
	}
	vehicle, err := domain.ParseVehicle(body.Vehicle)
	if err != nil {
		h.fail(w, err)
		return
	}
	name := p.Name
	if name == "" {
		name = "Courier"
	}
	c, err := h.svc.GoOnline(r.Context(), p.Subject, name, vehicle)
	if err != nil {
		h.fail(w, err)
		return
	}
	writeJSON(w, http.StatusOK, h.courierJSON(r, c))
}

// POST /api/couriers/me/offline
func (h *Handler) goOffline(w http.ResponseWriter, r *http.Request) {
	if p, ok := principal(w, r); ok {
		c, err := h.svc.GoOffline(r.Context(), p.Subject)
		if err != nil {
			h.fail(w, err)
			return
		}
		writeJSON(w, http.StatusOK, h.courierJSON(r, c))
	}
}

// PUT /api/couriers/me/location  {"lat": 60.29, "lng": 25.05}  → 204
func (h *Handler) updateLocation(w http.ResponseWriter, r *http.Request) {
	p, ok := principal(w, r)
	if !ok {
		return
	}
	var body locationRequest
	if !decode(w, r, &body) {
		return
	}
	if body.Lat == nil || body.Lng == nil {
		h.fail(w, domain.ErrInvalidLocation)
		return
	}
	pt, err := domain.NewPoint(*body.Lat, *body.Lng)
	if err == nil {
		err = h.svc.UpdateLocation(r.Context(), p.Subject, pt)
	}
	if err != nil {
		h.fail(w, err)
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

// GET /api/couriers/me
func (h *Handler) me(w http.ResponseWriter, r *http.Request) {
	if p, ok := principal(w, r); ok {
		c, err := h.svc.Courier(r.Context(), p.Subject)
		if err != nil {
			h.fail(w, err)
			return
		}
		writeJSON(w, http.StatusOK, h.courierJSON(r, c))
	}
}

// GET /api/couriers/me/assignment → the active delivery, or 404
func (h *Handler) myAssignment(w http.ResponseWriter, r *http.Request) {
	if p, ok := principal(w, r); ok {
		h.replyAssignment(w)(h.svc.CurrentAssignment(r.Context(), p.Subject))
	}
}

// POST /api/couriers/me/assignments/{assignmentId}/arrived
func (h *Handler) arrived(w http.ResponseWriter, r *http.Request) {
	if p, id, ok := principalAndID(w, r, "assignmentId"); ok {
		h.replyAssignment(w)(h.svc.Arrive(r.Context(), p.Subject, id))
	}
}

// POST /api/couriers/me/assignments/{assignmentId}/delivered
func (h *Handler) delivered(w http.ResponseWriter, r *http.Request) {
	if p, id, ok := principalAndID(w, r, "assignmentId"); ok {
		h.replyAssignment(w)(h.svc.Deliver(r.Context(), p.Subject, id))
	}
}

// GET /api/couriers/me/offer → the order offered to me right now, or 204 (nothing on offer).
// 204 instead of 404: the app asks every few seconds and "nothing" is the normal answer.
func (h *Handler) myOffer(w http.ResponseWriter, r *http.Request) {
	p, ok := principal(w, r)
	if !ok {
		return
	}
	v, err := h.svc.CurrentOffer(r.Context(), p.Subject)
	if errors.Is(err, domain.ErrNotFound) {
		w.WriteHeader(http.StatusNoContent)
		return
	}
	if err != nil {
		h.fail(w, err)
		return
	}
	a := v.Assignment
	writeJSON(w, http.StatusOK, offerResponse{
		AssignmentID: a.ID, OrderID: a.OrderID, OrderType: string(a.OrderType), PickupID: a.PickupID,
		PickupName: v.PickupName, Pickup: a.Pickup, Dropoff: a.Dropoff,
		ToPickupMeters: a.Trip.ToPickupMeters, ToDropoffMeters: a.Trip.ToDropoffMeters, TripMeters: a.Trip.TotalMeters(),
		PayCents: a.PayCents, Currency: "EUR", ExpiresAt: a.Offer.ExpiresAt, SecondsLeft: a.Offer.SecondsLeft(time.Now()),
	})
}

// POST /api/couriers/me/offers/{assignmentId}/accept → the assignment (now ASSIGNED to me)
func (h *Handler) acceptOffer(w http.ResponseWriter, r *http.Request) {
	if p, id, ok := principalAndID(w, r, "assignmentId"); ok {
		h.replyAssignment(w)(h.svc.AcceptOffer(r.Context(), p.Subject, id))
	}
}

// POST /api/couriers/me/offers/{assignmentId}/decline → 204; the order goes to the next courier
func (h *Handler) declineOffer(w http.ResponseWriter, r *http.Request) {
	if p, id, ok := principalAndID(w, r, "assignmentId"); ok {
		if err := h.svc.DeclineOffer(r.Context(), p.Subject, id); err != nil {
			h.fail(w, err)
			return
		}
		w.WriteHeader(http.StatusNoContent)
	}
}

// --- store screen and ops ------------------------------------------------------------------

// GET /api/couriers/orders/{orderId}/assignment: who is coming for this bag, and when?
func (h *Handler) assignmentForOrder(w http.ResponseWriter, r *http.Request) {
	if id, ok := pathID(w, r, "orderId"); ok {
		h.replyAssignment(w)(h.svc.AssignmentForOrder(r.Context(), id))
	}
}

// GET /api/couriers/nearby?lat=60.2925&lng=25.044&radius=3000
func (h *Handler) nearby(w http.ResponseWriter, r *http.Request) {
	q := r.URL.Query()
	lat, err1 := strconv.ParseFloat(q.Get("lat"), 64)
	lng, err2 := strconv.ParseFloat(q.Get("lng"), 64)
	if err1 != nil || err2 != nil {
		problem(w, http.StatusBadRequest, "Bad Request", "lat and lng query parameters are required numbers")
		return
	}
	center, err := domain.NewPoint(lat, lng)
	if err != nil {
		h.fail(w, err)
		return
	}
	radius, _ := strconv.ParseFloat(q.Get("radius"), 64) // 0 = the dispatch radius
	list, err := h.svc.NearbyFree(r.Context(), center, radius)
	if err != nil {
		h.fail(w, err)
		return
	}
	out := make([]nearbyResponse, 0, len(list))
	for _, c := range list {
		out = append(out, nearbyResponse{c.CourierID, c.Point.Lat, c.Point.Lng, int(c.DistanceMeters + 0.5), c.SeenAt})
	}
	writeJSON(w, http.StatusOK, out)
}

// GET /api/couriers/stats
func (h *Handler) stats(w http.ResponseWriter, r *http.Request) {
	st, err := h.svc.Stats(r.Context())
	if err != nil {
		h.fail(w, err)
		return
	}
	writeJSON(w, http.StatusOK, statsResponse{st.Available, st.Busy, st.Offline, st.Waiting, st.OldestWait.Seconds()})
}

// GET /api/couriers/map?lat=60.2925&lng=25.044&radius=5000  every online courier, free and busy
func (h *Handler) courierMap(w http.ResponseWriter, r *http.Request) {
	q := r.URL.Query()
	lat, err1 := strconv.ParseFloat(q.Get("lat"), 64)
	lng, err2 := strconv.ParseFloat(q.Get("lng"), 64)
	if err1 != nil || err2 != nil {
		problem(w, http.StatusBadRequest, "Bad Request", "lat and lng query parameters are required numbers")
		return
	}
	center, err := domain.NewPoint(lat, lng)
	if err != nil {
		h.fail(w, err)
		return
	}
	radius, _ := strconv.ParseFloat(q.Get("radius"), 64) // 0 = the dispatch radius
	list, err := h.svc.Map(r.Context(), center, radius)
	if err != nil {
		h.fail(w, err)
		return
	}
	out := make([]mapCourierResponse, 0, len(list))
	for _, m := range list {
		c := m.Courier
		out = append(out, mapCourierResponse{c.ID, c.Name, string(c.Vehicle), string(c.Status), c.AssignmentID,
			m.Point.Lat, m.Point.Lng, int(m.DistanceMeters + 0.5), m.SeenAt})
	}
	writeJSON(w, http.StatusOK, out)
}

// GET /api/couriers/{courierId}
func (h *Handler) courier(w http.ResponseWriter, r *http.Request) {
	if id, ok := pathID(w, r, "courierId"); ok {
		c, err := h.svc.Courier(r.Context(), id)
		if err != nil {
			h.fail(w, err)
			return
		}
		writeJSON(w, http.StatusOK, h.courierJSON(r, c))
	}
}

// POST /api/couriers/dispatch  {"orderId": "...", "orderType": "GROCERY", "pickupId": "..."}
func (h *Handler) dispatch(w http.ResponseWriter, r *http.Request) {
	var body dispatchRequest
	if !decode(w, r, &body) {
		return
	}
	if !ids.Valid(body.OrderID) || !ids.Valid(body.PickupID) {
		problem(w, http.StatusBadRequest, "Bad Request", "orderId and pickupId must be UUIDs")
		return
	}
	t, err := domain.ParseOrderType(body.OrderType)
	if err != nil {
		h.fail(w, err)
		return
	}
	a, err := h.svc.Dispatch(r.Context(), app.DispatchRequest{OrderID: body.OrderID, OrderType: t, PickupID: body.PickupID})
	if err != nil {
		h.fail(w, err)
		return
	}
	code := http.StatusOK
	if a.Status == domain.AssignmentWaiting || a.Status == domain.AssignmentOffered {
		code = http.StatusAccepted // no courier yet: offered to one, or the retry job keeps looking
	}
	writeJSON(w, code, toAssignment(a))
}

func (h *Handler) health(w http.ResponseWriter, _ *http.Request) {
	writeJSON(w, http.StatusOK, map[string]string{"status": "UP"})
}

// --- helpers -------------------------------------------------------------------------------

func (h *Handler) replyAssignment(w http.ResponseWriter) func(*domain.Assignment, error) {
	return func(a *domain.Assignment, err error) {
		if err != nil {
			h.fail(w, err)
			return
		}
		writeJSON(w, http.StatusOK, toAssignment(a))
	}
}

// fail maps errors to status codes, with the same RFC 9457 body as the other services.
func (h *Handler) fail(w http.ResponseWriter, err error) {
	switch {
	case errors.Is(err, domain.ErrInvalidLocation), errors.Is(err, domain.ErrInvalidVehicle),
		errors.Is(err, domain.ErrInvalidOrderType):
		problem(w, http.StatusUnprocessableEntity, "Invalid input", err.Error())
	case errors.Is(err, domain.ErrNotYourAssignment), errors.Is(err, domain.ErrNotYourOffer):
		problem(w, http.StatusForbidden, "Forbidden", err.Error())
	case errors.Is(err, domain.ErrOfferExpired), errors.Is(err, domain.ErrNoOpenOffer):
		problem(w, http.StatusGone, "Offer closed", err.Error()) // too late, or cancelled: the app closes the card
	case errors.Is(err, domain.ErrCourierOffline), errors.Is(err, domain.ErrActiveDelivery),
		errors.Is(err, domain.ErrInvalidTransition), errors.Is(err, domain.ErrConflict),
		errors.Is(err, domain.ErrAlreadyPickedUp), errors.Is(err, domain.ErrCourierNotAvailable):
		problem(w, http.StatusConflict, "Conflict", err.Error())
	case errors.Is(err, domain.ErrNotFound):
		problem(w, http.StatusNotFound, "Not found", err.Error())
	default:
		h.log.Error("internal error", "err", err)
		problem(w, http.StatusInternalServerError, "Internal Server Error", "internal error")
	}
}

func (h *Handler) courierJSON(r *http.Request, c *domain.Courier) courierResponse {
	out := courierResponse{ID: c.ID, Name: c.Name, Vehicle: string(c.Vehicle), Status: string(c.Status), AssignmentID: c.AssignmentID}
	if pos, err := h.svc.LastPosition(r.Context(), c.ID); err == nil {
		out.Position = &positionResponse{pos.Point.Lat, pos.Point.Lng, pos.SeenAt}
	}
	return out
}

func toAssignment(a *domain.Assignment) assignmentResponse {
	out := assignmentResponse{ID: a.ID, OrderID: a.OrderID, OrderType: string(a.OrderType), PickupID: a.PickupID,
		Pickup: a.Pickup, Status: string(a.Status), CourierID: a.CourierID, DistanceMeters: a.DistanceMeters,
		ETASeconds: a.ETASeconds, Attempts: a.Attempts, CancelReason: a.CancelReason, CreatedAt: a.CreatedAt,
		Dropoff: a.Dropoff, PayCents: a.PayCents, TripMeters: a.Trip.TotalMeters(), Offers: a.Offers}
	if !a.AssignedAt.IsZero() {
		t := a.AssignedAt
		out.AssignedAt = &t
	}
	return out
}

func principal(w http.ResponseWriter, r *http.Request) (requestctx.Principal, bool) {
	p, ok := requestctx.PrincipalFrom(r.Context())
	if !ok || !ids.Valid(p.Subject) {
		problem(w, http.StatusUnauthorized, "Unauthorized", "missing caller")
		return requestctx.Principal{}, false
	}
	return p, true
}

func principalAndID(w http.ResponseWriter, r *http.Request, name string) (requestctx.Principal, string, bool) {
	p, ok := principal(w, r)
	if !ok {
		return p, "", false
	}
	id, ok := pathID(w, r, name)
	return p, id, ok
}

func pathID(w http.ResponseWriter, r *http.Request, name string) (string, bool) {
	id := r.PathValue(name)
	if !ids.Valid(id) {
		problem(w, http.StatusBadRequest, "Bad Request", name+" must be a UUID")
		return "", false
	}
	return id, true
}

func decode(w http.ResponseWriter, r *http.Request, v any) bool {
	r.Body = http.MaxBytesReader(w, r.Body, 16<<10)
	if err := json.NewDecoder(r.Body).Decode(v); err != nil {
		problem(w, http.StatusBadRequest, "Bad Request", "body must be valid JSON")
		return false
	}
	return true
}

func problem(w http.ResponseWriter, code int, title, detail string) {
	w.Header().Set("Content-Type", "application/problem+json")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(map[string]any{"title": title, "status": code, "detail": detail})
}

func writeJSON(w http.ResponseWriter, code int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(v)
}
