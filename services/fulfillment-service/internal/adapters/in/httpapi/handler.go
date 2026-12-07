// Package httpapi is the inbound REST adapter for the customer app and the picker screen.
// It translates JSON to use case calls and errors to RFC 9457 problems. No business rules here.
package httpapi

import (
	"encoding/json"
	"errors"
	"log/slog"
	"net/http"
	"strings"
	"time"

	"github.com/google/uuid"

	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/app"
	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/domain"
	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/requestctx"
)

// Guard returns middleware that lets a request through only for the given roles
// (auth.Verifier.RequireRoles in production, a fake that sets a principal in tests).
type Guard func(roles ...string) func(http.Handler) http.Handler

// Role names from the Keycloak realm.
const (
	roleCustomer = "CUSTOMER"
	rolePicker   = "PICKER"
	roleCourier  = "COURIER"
	roleAdmin    = "ADMIN"
)

// Handler serves the REST API.
type Handler struct {
	svc *app.Service
	log *slog.Logger
}

// New builds the router. Each route says which roles may use it.
func New(svc *app.Service, log *slog.Logger, guard Guard) http.Handler {
	if log == nil {
		log = slog.Default()
	}
	h := &Handler{svc: svc, log: log}
	route := func(roles []string, fn http.HandlerFunc) http.Handler { return guard(roles...)(fn) }
	customers := []string{roleCustomer, roleAdmin}
	staff := []string{roleCustomer, rolePicker, roleCourier, roleAdmin} // ownership checked in the handler
	pickers := []string{rolePicker, roleAdmin}
	handover := []string{rolePicker, roleCourier, roleAdmin}

	mux := http.NewServeMux()
	mux.HandleFunc("GET /healthz", h.health) // public: Docker and Kubernetes call it

	// customer app
	mux.Handle("POST /api/fulfillment/orders", route(customers, h.placeOrder))
	mux.Handle("GET /api/fulfillment/orders/{orderId}", route(staff, h.getOrder))
	mux.Handle("POST /api/fulfillment/orders/{orderId}/cancel", route(staff, h.cancel))

	// picker screen
	mux.Handle("GET /api/fulfillment/stores/{storeId}/queue", route(pickers, h.queue))
	mux.Handle("GET /api/fulfillment/orders/{orderId}/pick-list", route(pickers, h.pickList))
	mux.Handle("POST /api/fulfillment/orders/{orderId}/start-picking", route(pickers, h.startPicking))
	mux.Handle("POST /api/fulfillment/orders/{orderId}/picks", route(pickers, h.pick))
	mux.Handle("POST /api/fulfillment/orders/{orderId}/shorts", route(pickers, h.markShort))
	mux.Handle("POST /api/fulfillment/orders/{orderId}/finish-picking", route(pickers, h.finishPicking))
	mux.Handle("POST /api/fulfillment/orders/{orderId}/pack", route(pickers, h.pack))

	// hand-over at the store door
	mux.Handle("POST /api/fulfillment/orders/{orderId}/hand-over", route(handover, h.handOver))
	return mux
}

// --- JSON shapes ---------------------------------------------------------------------------

type lineRequest struct {
	ProductID string `json:"productId"`
	Quantity  int    `json:"quantity"`
}

type placeOrderRequest struct {
	OrderID string        `json:"orderId,omitempty"` // send one so a retried checkout is recognised
	StoreID string        `json:"storeId"`
	Lines   []lineRequest `json:"lines"`
}

type lineResponse struct {
	ProductID      string `json:"productId"`
	Location       string `json:"location"`
	Ordered        int    `json:"ordered"`
	Picked         int    `json:"picked"`
	Short          bool   `json:"short"`
	Name           string `json:"name"`
	UnitPriceCents int64  `json:"unitPriceCents"`
}

type orderResponse struct {
	ID            string         `json:"id"`
	StoreID       string         `json:"storeId"`
	CustomerID    string         `json:"customerId"`
	Status        string         `json:"status"`
	PickerID      string         `json:"pickerId,omitempty"`
	CourierID     string         `json:"courierId,omitempty"`
	CancelReason  string         `json:"cancelReason,omitempty"`
	Version       int            `json:"version"`
	CreatedAt     time.Time      `json:"createdAt"`
	UpdatedAt     time.Time      `json:"updatedAt"`
	Lines         []lineResponse `json:"lines"`
	SubtotalCents int64          `json:"subtotalCents"` // ordered items at checkout prices
	ChargedCents  int64          `json:"chargedCents"`  // only what was really picked
}

type pickTaskResponse struct {
	ProductID string `json:"productId"`
	Location  string `json:"location"`
	Quantity  int    `json:"quantity"`
}

type pickRequest struct {
	ProductID string `json:"productId"`
	Quantity  int    `json:"quantity"`
}

type cancelRequest struct {
	Reason string `json:"reason"`
}

type handOverRequest struct {
	CourierID string `json:"courierId,omitempty"` // a courier hands over to themselves: taken from the token
}

// --- customer app --------------------------------------------------------------------------

// POST /api/fulfillment/orders
func (h *Handler) placeOrder(w http.ResponseWriter, r *http.Request) {
	p, ok := principal(w, r)
	if !ok {
		return
	}
	// The customer is whoever the token says, never a field in the body.
	customerID, err := uuid.Parse(p.Subject)
	if err != nil {
		problem(w, http.StatusBadRequest, "Bad Request", "token subject is not a user id")
		return
	}
	var body placeOrderRequest
	if !decode(w, r, &body) {
		return
	}
	storeID, err := uuid.Parse(body.StoreID)
	if err != nil {
		problem(w, http.StatusBadRequest, "Bad Request", "storeId must be a UUID")
		return
	}
	orderID := uuid.New()
	if body.OrderID != "" {
		if orderID, err = uuid.Parse(body.OrderID); err != nil {
			problem(w, http.StatusBadRequest, "Bad Request", "orderId must be a UUID")
			return
		}
	}
	lines := make([]app.StockLine, 0, len(body.Lines))
	for _, l := range body.Lines {
		id, err := uuid.Parse(l.ProductID)
		if err != nil {
			problem(w, http.StatusBadRequest, "Bad Request", "productId must be a UUID")
			return
		}
		lines = append(lines, app.StockLine{ProductID: id, Quantity: l.Quantity})
	}

	o, err := h.svc.PlaceOrder(r.Context(), app.PlaceOrderCommand{
		OrderID: orderID, StoreID: storeID, CustomerID: customerID, Lines: lines,
	})
	if err != nil {
		h.fail(w, err)
		return
	}
	if o.CustomerID != customerID { // someone reused another customer's order id
		problem(w, http.StatusConflict, "Conflict", "orderId is already used")
		return
	}
	w.Header().Set("Location", "/api/fulfillment/orders/"+o.ID.String())
	writeJSON(w, http.StatusCreated, toResponse(o))
}

// GET /api/fulfillment/orders/{orderId}
func (h *Handler) getOrder(w http.ResponseWriter, r *http.Request) {
	o, ok := h.visibleOrder(w, r)
	if !ok {
		return
	}
	writeJSON(w, http.StatusOK, toResponse(o))
}

// POST /api/fulfillment/orders/{orderId}/cancel
func (h *Handler) cancel(w http.ResponseWriter, r *http.Request) {
	o, ok := h.visibleOrder(w, r)
	if !ok {
		return
	}
	var body cancelRequest
	if !decode(w, r, &body) {
		return
	}
	h.reply(w)(h.svc.Cancel(r.Context(), o.ID, body.Reason))
}

// visibleOrder loads the order if the caller may see it. Staff see every order; a customer
// sees only their own, and gets 404 (not 403) for others so ids cannot be probed.
func (h *Handler) visibleOrder(w http.ResponseWriter, r *http.Request) (*domain.Order, bool) {
	p, ok := principal(w, r)
	if !ok {
		return nil, false
	}
	id, ok := pathID(w, r, "orderId")
	if !ok {
		return nil, false
	}
	o, err := h.svc.Order(r.Context(), id)
	if err != nil {
		h.fail(w, err)
		return nil, false
	}
	if !p.HasAny(rolePicker, roleCourier, roleAdmin) && o.CustomerID.String() != p.Subject {
		h.fail(w, app.ErrNotFound)
		return nil, false
	}
	return o, true
}

// --- picker screen -------------------------------------------------------------------------

// GET /api/fulfillment/stores/{storeId}/queue?status=PICKED,PACKED  (no status: still to pick)
func (h *Handler) queue(w http.ResponseWriter, r *http.Request) {
	storeID, ok := pathID(w, r, "storeId")
	if !ok {
		return
	}
	var statuses []domain.Status
	for _, s := range strings.Split(r.URL.Query().Get("status"), ",") {
		if s = strings.TrimSpace(s); s != "" {
			statuses = append(statuses, domain.Status(strings.ToUpper(s)))
		}
	}
	orders, err := h.svc.Queue(r.Context(), storeID, statuses, 50)
	if err != nil {
		h.fail(w, err)
		return
	}
	out := make([]orderResponse, 0, len(orders))
	for _, o := range orders {
		out = append(out, toResponse(o))
	}
	writeJSON(w, http.StatusOK, out)
}

// GET /api/fulfillment/orders/{orderId}/pick-list
func (h *Handler) pickList(w http.ResponseWriter, r *http.Request) {
	id, ok := pathID(w, r, "orderId")
	if !ok {
		return
	}
	tasks, err := h.svc.PickList(r.Context(), id)
	if err != nil {
		h.fail(w, err)
		return
	}
	out := make([]pickTaskResponse, 0, len(tasks))
	for _, t := range tasks {
		out = append(out, pickTaskResponse{t.ProductID.String(), t.Location, t.Quantity})
	}
	writeJSON(w, http.StatusOK, out)
}

// POST /api/fulfillment/orders/{orderId}/start-picking
func (h *Handler) startPicking(w http.ResponseWriter, r *http.Request) {
	id, p, ok := idAndPrincipal(w, r)
	if ok {
		h.reply(w)(h.svc.StartPicking(r.Context(), id, p.Subject))
	}
}

// POST /api/fulfillment/orders/{orderId}/picks  {"productId": "...", "quantity": 2}
func (h *Handler) pick(w http.ResponseWriter, r *http.Request) {
	id, p, ok := idAndPrincipal(w, r)
	if !ok {
		return
	}
	var body pickRequest
	if !decode(w, r, &body) {
		return
	}
	productID, err := uuid.Parse(body.ProductID)
	if err != nil {
		problem(w, http.StatusBadRequest, "Bad Request", "productId must be a UUID")
		return
	}
	h.reply(w)(h.svc.Pick(r.Context(), id, p.Subject, productID, body.Quantity))
}

// POST /api/fulfillment/orders/{orderId}/shorts  {"productId": "..."}
func (h *Handler) markShort(w http.ResponseWriter, r *http.Request) {
	id, p, ok := idAndPrincipal(w, r)
	if !ok {
		return
	}
	var body pickRequest
	if !decode(w, r, &body) {
		return
	}
	productID, err := uuid.Parse(body.ProductID)
	if err != nil {
		problem(w, http.StatusBadRequest, "Bad Request", "productId must be a UUID")
		return
	}
	h.reply(w)(h.svc.MarkShort(r.Context(), id, p.Subject, productID))
}

// POST /api/fulfillment/orders/{orderId}/finish-picking
func (h *Handler) finishPicking(w http.ResponseWriter, r *http.Request) {
	id, p, ok := idAndPrincipal(w, r)
	if ok {
		h.reply(w)(h.svc.FinishPicking(r.Context(), id, p.Subject))
	}
}

// POST /api/fulfillment/orders/{orderId}/pack
func (h *Handler) pack(w http.ResponseWriter, r *http.Request) {
	if id, ok := pathID(w, r, "orderId"); ok {
		h.reply(w)(h.svc.Pack(r.Context(), id))
	}
}

// POST /api/fulfillment/orders/{orderId}/hand-over
func (h *Handler) handOver(w http.ResponseWriter, r *http.Request) {
	id, p, ok := idAndPrincipal(w, r)
	if !ok {
		return
	}
	var body handOverRequest
	if r.ContentLength != 0 && !decode(w, r, &body) {
		return
	}
	courierID := body.CourierID
	if p.HasAny(roleCourier) && !p.HasAny(rolePicker, roleAdmin) {
		courierID = p.Subject // couriers can only take bags for themselves
	}
	h.reply(w)(h.svc.HandOver(r.Context(), id, courierID))
}

func (h *Handler) health(w http.ResponseWriter, _ *http.Request) {
	writeJSON(w, http.StatusOK, map[string]string{"status": "UP"})
}

// --- helpers -------------------------------------------------------------------------------

// reply writes the order (200) or the error, for every "change" endpoint.
func (h *Handler) reply(w http.ResponseWriter) func(*domain.Order, error) {
	return func(o *domain.Order, err error) {
		if err != nil {
			h.fail(w, err)
			return
		}
		writeJSON(w, http.StatusOK, toResponse(o))
	}
}

// fail maps errors to status codes, with the same RFC 9457 body as the other services.
func (h *Handler) fail(w http.ResponseWriter, err error) {
	switch {
	case errors.Is(err, app.ErrBadQueueFilter):
		problem(w, http.StatusBadRequest, "Bad Request", err.Error())

	// the request itself is wrong
	case errors.Is(err, domain.ErrInvalidOrder), errors.Is(err, domain.ErrInvalidQuantity),
		errors.Is(err, domain.ErrDuplicateProduct), errors.Is(err, domain.ErrUnknownProduct),
		errors.Is(err, domain.ErrMissingCancelCause), errors.Is(err, domain.ErrMissingCourier),
		errors.Is(err, domain.ErrMissingPicker), errors.Is(err, app.ErrNotSold):
		problem(w, http.StatusUnprocessableEntity, "Business rule violated", err.Error())

	// someone else is picking this order
	case errors.Is(err, domain.ErrWrongPicker):
		problem(w, http.StatusForbidden, "Forbidden", err.Error())

	// the order is not in a state that allows this, or the world changed meanwhile
	case errors.Is(err, domain.ErrInvalidTransition), errors.Is(err, domain.ErrNotPicking),
		errors.Is(err, domain.ErrOverPick), errors.Is(err, domain.ErrLineClosed),
		errors.Is(err, domain.ErrPickingIncomplete), errors.Is(err, domain.ErrNothingPicked),
		errors.Is(err, app.ErrConflict), errors.Is(err, app.ErrOutOfStock),
		errors.Is(err, app.ErrReservationLost):
		problem(w, http.StatusConflict, "Conflict", err.Error())

	case errors.Is(err, app.ErrNotFound):
		problem(w, http.StatusNotFound, "Not found", "order not found")

	// inventory is down: tell the client it is temporary and when to try again
	case errors.Is(err, app.ErrStockUnavailable):
		w.Header().Set("Retry-After", "2")
		problem(w, http.StatusServiceUnavailable, "Service Unavailable", "inventory is not available, try again")

	case errors.Is(err, app.ErrPricesUnavailable):
		w.Header().Set("Retry-After", "2")
		problem(w, http.StatusServiceUnavailable, "Service Unavailable", "catalog is not available, try again")

	default:
		h.log.Error("internal error", "err", err)
		problem(w, http.StatusInternalServerError, "Internal Server Error", "internal error")
	}
}

func principal(w http.ResponseWriter, r *http.Request) (requestctx.Principal, bool) {
	p, ok := requestctx.PrincipalFrom(r.Context())
	if !ok || p.Subject == "" {
		problem(w, http.StatusUnauthorized, "Unauthorized", "missing caller")
		return requestctx.Principal{}, false
	}
	return p, true
}

func idAndPrincipal(w http.ResponseWriter, r *http.Request) (uuid.UUID, requestctx.Principal, bool) {
	p, ok := principal(w, r)
	if !ok {
		return uuid.Nil, p, false
	}
	id, ok := pathID(w, r, "orderId")
	return id, p, ok
}

func pathID(w http.ResponseWriter, r *http.Request, name string) (uuid.UUID, bool) {
	id, err := uuid.Parse(r.PathValue(name))
	if err != nil {
		problem(w, http.StatusBadRequest, "Bad Request", name+" must be a UUID")
		return uuid.Nil, false
	}
	return id, true
}

func decode(w http.ResponseWriter, r *http.Request, v any) bool {
	r.Body = http.MaxBytesReader(w, r.Body, 64<<10) // a cart is small; refuse huge bodies
	if err := json.NewDecoder(r.Body).Decode(v); err != nil {
		problem(w, http.StatusBadRequest, "Bad Request", "body must be valid JSON")
		return false
	}
	return true
}

func toResponse(o *domain.Order) orderResponse {
	out := orderResponse{
		ID: o.ID.String(), StoreID: o.StoreID.String(), CustomerID: o.CustomerID.String(),
		Status: string(o.Status), PickerID: o.PickerID, CourierID: o.CourierID, CancelReason: o.CancelReason,
		Version: o.Version, CreatedAt: o.CreatedAt, UpdatedAt: o.UpdatedAt, Lines: []lineResponse{},
		SubtotalCents: o.SubtotalCents(), ChargedCents: o.ChargedCents(),
	}
	for _, l := range o.Lines {
		out.Lines = append(out.Lines, lineResponse{l.ProductID.String(), l.Location, l.Ordered, l.Picked, l.Short,
			l.Name, l.UnitPriceCents})
	}
	return out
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
