// Package httpapi is the inbound REST adapter for the store operations dashboard (React).
// Same use cases as the gRPC adapter, different protocol: this is the hexagon paying off.
package httpapi

import (
	"encoding/json"
	"errors"
	"log/slog"
	"net/http"
	"strconv"
	"time"

	"github.com/google/uuid"

	"github.com/thushanJayasundara/quickdrop/services/inventory-service/internal/app"
	"github.com/thushanJayasundara/quickdrop/services/inventory-service/internal/domain"
)

// Handler serves the REST API.
type Handler struct {
	svc *app.Service
	log *slog.Logger
	loc *time.Location // the store's time zone: decides what "today" is for expiry dates
}

// Guard returns middleware that lets a request through only for the given roles
// (auth.Verifier.RequireRoles in production). nil = no security, used by the adapter tests.
type Guard func(roles ...string) func(http.Handler) http.Handler

// New builds the router. Go 1.22+ routing understands methods and {path} variables,
// so no web framework is needed. Each route says which roles may use it.
func New(svc *app.Service, log *slog.Logger, guard Guard, loc *time.Location) http.Handler {
	if loc == nil {
		loc = time.UTC
	}
	h := &Handler{svc: svc, log: log, loc: loc}
	if guard == nil {
		guard = func(...string) func(http.Handler) http.Handler {
			return func(next http.Handler) http.Handler { return next }
		}
	}
	mux := http.NewServeMux()
	mux.HandleFunc("GET /healthz", h.health) // public: Docker and Kubernetes call it
	mux.Handle("GET /api/inventory/stores/{storeId}/stock",
		guard("ADMIN", "PICKER")(http.HandlerFunc(h.stockLevels)))
	mux.Handle("POST /api/inventory/stores/{storeId}/deliveries",
		guard("ADMIN")(http.HandlerFunc(h.receive)))
	mux.Handle("GET /api/inventory/stores/{storeId}/lots",
		guard("ADMIN", "PICKER")(http.HandlerFunc(h.expiringLots)))
	mux.Handle("GET /api/inventory/orders/{orderId}/reservation",
		guard("ADMIN", "PICKER")(http.HandlerFunc(h.reservation)))
	return mux
}

type stockLevel struct {
	ProductID string `json:"productId"`
	OnHand    int    `json:"onHand"`
	Reserved  int    `json:"reserved"`
	Available int    `json:"available"`
}

type expiringLot struct {
	LotID     string `json:"lotId"`
	ProductID string `json:"productId"`
	Quantity  int    `json:"quantity"`
	ExpiresOn string `json:"expiresOn"` // "2026-12-09"
	DaysLeft  int    `json:"daysLeft"`  // 0 = today, negative = already expired
}

type deliveryRequest struct {
	ProductID       string `json:"productId"`
	Quantity        int    `json:"quantity"`
	ExpiresOn       string `json:"expiresOn"` // "2026-12-10"
	PurchaseOrderID string `json:"purchaseOrderId,omitempty"`
}

type reservationLine struct {
	ProductID string `json:"productId"`
	Quantity  int    `json:"quantity"`
}

type reservation struct {
	ID        string            `json:"id"`
	OrderID   string            `json:"orderId"`
	StoreID   string            `json:"storeId"`
	Status    string            `json:"status"`
	ExpiresAt time.Time         `json:"expiresAt"`
	Lines     []reservationLine `json:"lines"`
}

func (h *Handler) health(w http.ResponseWriter, _ *http.Request) {
	writeJSON(w, http.StatusOK, map[string]string{"status": "UP"})
}

// GET /api/inventory/stores/{storeId}/stock?productId=...&productId=...
func (h *Handler) stockLevels(w http.ResponseWriter, r *http.Request) {
	storeID, ok := h.pathID(w, r, "storeId")
	if !ok {
		return
	}
	var productIDs []uuid.UUID
	for _, p := range r.URL.Query()["productId"] {
		id, err := uuid.Parse(p)
		if err != nil {
			problem(w, http.StatusBadRequest, "Bad Request", "productId must be a UUID")
			return
		}
		productIDs = append(productIDs, id)
	}
	if len(productIDs) == 0 {
		problem(w, http.StatusBadRequest, "Bad Request", "give at least one productId query parameter")
		return
	}

	items, err := h.svc.StockLevels(r.Context(), storeID, productIDs)
	if err != nil {
		h.fail(w, err)
		return
	}
	levels := make([]stockLevel, 0, len(items))
	for _, it := range items {
		levels = append(levels, stockLevel{it.ProductID.String(), it.OnHand, it.Reserved, it.Available()})
	}
	writeJSON(w, http.StatusOK, levels)
}

// GET /api/inventory/stores/{storeId}/lots?expiringWithinDays=3  (default 3, max 60)
func (h *Handler) expiringLots(w http.ResponseWriter, r *http.Request) {
	storeID, ok := h.pathID(w, r, "storeId")
	if !ok {
		return
	}
	days := 3
	if v := r.URL.Query().Get("expiringWithinDays"); v != "" {
		n, err := strconv.Atoi(v)
		if err != nil {
			problem(w, http.StatusBadRequest, "Bad Request", "expiringWithinDays must be a whole number")
			return
		}
		days = n
	}
	lots, err := h.svc.ExpiringLots(r.Context(), storeID, h.loc, days, 0)
	if err != nil {
		h.fail(w, err)
		return
	}
	out := make([]expiringLot, 0, len(lots))
	for _, l := range lots {
		out = append(out, expiringLot{l.LotID.String(), l.ProductID.String(), l.Quantity, l.ExpiresOn.Format(time.DateOnly), l.DaysLeft})
	}
	writeJSON(w, http.StatusOK, out)
}

// POST /api/inventory/stores/{storeId}/deliveries
func (h *Handler) receive(w http.ResponseWriter, r *http.Request) {
	storeID, ok := h.pathID(w, r, "storeId")
	if !ok {
		return
	}
	var body deliveryRequest
	if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
		problem(w, http.StatusBadRequest, "Bad Request", "body must be JSON")
		return
	}
	productID, err := uuid.Parse(body.ProductID)
	if err != nil {
		problem(w, http.StatusBadRequest, "Bad Request", "productId must be a UUID")
		return
	}
	expiresOn, err := time.Parse(time.DateOnly, body.ExpiresOn)
	if err != nil {
		problem(w, http.StatusBadRequest, "Bad Request", "expiresOn must be a date like 2026-12-10")
		return
	}
	refID := uuid.Nil
	if body.PurchaseOrderID != "" {
		if refID, err = uuid.Parse(body.PurchaseOrderID); err != nil {
			problem(w, http.StatusBadRequest, "Bad Request", "purchaseOrderId must be a UUID")
			return
		}
	}

	err = h.svc.Receive(r.Context(), app.ReceiveCommand{
		StoreID: storeID, ProductID: productID, Quantity: body.Quantity, ExpiresOn: expiresOn, RefID: refID,
	})
	if err != nil {
		h.fail(w, err)
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

// GET /api/inventory/orders/{orderId}/reservation
func (h *Handler) reservation(w http.ResponseWriter, r *http.Request) {
	orderID, ok := h.pathID(w, r, "orderId")
	if !ok {
		return
	}
	res, err := h.svc.Reservation(r.Context(), orderID)
	if err != nil {
		h.fail(w, err)
		return
	}
	out := reservation{ID: res.ID.String(), OrderID: res.OrderID.String(), StoreID: res.StoreID.String(),
		Status: string(res.Status), ExpiresAt: res.ExpiresAt, Lines: []reservationLine{}}
	for _, l := range res.Lines {
		out.Lines = append(out.Lines, reservationLine{l.ProductID.String(), l.Quantity})
	}
	writeJSON(w, http.StatusOK, out)
}

func (h *Handler) pathID(w http.ResponseWriter, r *http.Request, name string) (uuid.UUID, bool) {
	id, err := uuid.Parse(r.PathValue(name))
	if err != nil {
		problem(w, http.StatusBadRequest, "Bad Request", name+" must be a UUID")
		return uuid.Nil, false
	}
	return id, true
}

// fail maps errors to the same status codes and RFC 9457 body shape as user-service,
// so the React app handles errors from every service the same way.
func (h *Handler) fail(w http.ResponseWriter, err error) {
	switch {
	case errors.Is(err, app.ErrBadHorizon):
		problem(w, http.StatusBadRequest, "Bad Request", err.Error())
	case errors.Is(err, domain.ErrInvalidQuantity), errors.Is(err, domain.ErrInvalidExpiry):
		problem(w, http.StatusUnprocessableEntity, "Business rule violated", err.Error())
	case errors.Is(err, app.ErrNotFound), errors.Is(err, app.ErrUnknownStore):
		problem(w, http.StatusNotFound, "Not found", err.Error())
	default:
		h.log.Error("internal error", "err", err)
		problem(w, http.StatusInternalServerError, "Internal Server Error", "internal error")
	}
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
