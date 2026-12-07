package httpapi_test

import (
	"encoding/json"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/google/uuid"

	"github.com/thushanJayasundara/quickdrop/services/inventory-service/internal/adapters/in/httpapi"
	"github.com/thushanJayasundara/quickdrop/services/inventory-service/internal/adapters/out/memory"
	"github.com/thushanJayasundara/quickdrop/services/inventory-service/internal/app"
	"github.com/thushanJayasundara/quickdrop/services/inventory-service/internal/domain"
)

const store = "11111111-1111-1111-1111-111111111111"

func newAPI(t *testing.T) (http.Handler, *app.Service) {
	t.Helper()
	svc := app.NewService(memory.New(), time.Now, 15*time.Minute)
	return httpapi.New(svc, slog.New(slog.NewTextHandler(io.Discard, nil)), nil, nil), svc
}

// do sends a request straight into the handler: no server, no port (httptest).
func do(h http.Handler, method, path, body string) *httptest.ResponseRecorder {
	req := httptest.NewRequest(method, path, strings.NewReader(body))
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	return rec
}

func TestDeliveryThenStockLevels(t *testing.T) {
	h, _ := newAPI(t)
	milk := uuid.NewString()

	rec := do(h, http.MethodPost, "/api/inventory/stores/"+store+"/deliveries",
		`{"productId":"`+milk+`","quantity":6,"expiresOn":"2026-12-20"}`)
	if rec.Code != http.StatusNoContent {
		t.Fatalf("delivery: %d %s", rec.Code, rec.Body)
	}

	rec = do(h, http.MethodGet, "/api/inventory/stores/"+store+"/stock?productId="+milk, "")
	if rec.Code != http.StatusOK {
		t.Fatalf("stock: %d %s", rec.Code, rec.Body)
	}
	var levels []map[string]any
	_ = json.Unmarshal(rec.Body.Bytes(), &levels)
	if len(levels) != 1 || levels[0]["onHand"] != float64(6) || levels[0]["available"] != float64(6) {
		t.Errorf("levels = %v, want one product with 6 on hand and available", levels)
	}
}

func TestReservationEndpoint(t *testing.T) {
	h, svc := newAPI(t)
	milk := uuid.New()
	storeID := uuid.MustParse(store)
	_ = svc.Receive(t.Context(), app.ReceiveCommand{StoreID: storeID, ProductID: milk, Quantity: 5,
		ExpiresOn: time.Now().AddDate(0, 0, 5)})
	r, err := svc.Reserve(t.Context(), app.ReserveCommand{OrderID: uuid.New(), StoreID: storeID,
		Lines: []domain.ReservationLine{{ProductID: milk, Quantity: 2}}})
	if err != nil {
		t.Fatal(err)
	}

	rec := do(h, http.MethodGet, "/api/inventory/orders/"+r.OrderID.String()+"/reservation", "")

	if rec.Code != http.StatusOK || !strings.Contains(rec.Body.String(), `"status":"PENDING"`) {
		t.Errorf("got %d %s, want 200 with PENDING", rec.Code, rec.Body)
	}
}

func TestErrors(t *testing.T) {
	h, _ := newAPI(t)
	tests := []struct {
		name, method, path, body string
		want                     int
	}{
		{"health", "GET", "/healthz", "", 200},
		{"bad store id", "GET", "/api/inventory/stores/nope/stock?productId=" + uuid.NewString(), "", 400},
		{"no product ids", "GET", "/api/inventory/stores/" + store + "/stock", "", 400},
		{"bad json", "POST", "/api/inventory/stores/" + store + "/deliveries", "{", 400},
		{"bad date", "POST", "/api/inventory/stores/" + store + "/deliveries",
			`{"productId":"` + uuid.NewString() + `","quantity":1,"expiresOn":"soon"}`, 400},
		{"zero quantity is a business rule", "POST", "/api/inventory/stores/" + store + "/deliveries",
			`{"productId":"` + uuid.NewString() + `","quantity":0,"expiresOn":"2026-12-20"}`, 422},
		{"unknown order", "GET", "/api/inventory/orders/" + uuid.NewString() + "/reservation", "", 404},
		{"wrong method", "DELETE", "/api/inventory/stores/" + store + "/stock", "", 405},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			rec := do(h, tt.method, tt.path, tt.body)
			if rec.Code != tt.want {
				t.Errorf("got %d (%s), want %d", rec.Code, rec.Body, tt.want)
			}
			if rec.Code >= 400 && rec.Code != 405 && rec.Header().Get("Content-Type") != "application/problem+json" {
				t.Errorf("error body is not problem+json")
			}
		})
	}
}

// Each route must ask the guard for the right roles; health must stay public.
func TestRoutesAskForTheRightRoles(t *testing.T) {
	asked := map[string][]string{}
	denyAll := func(roles ...string) func(http.Handler) http.Handler {
		return func(http.Handler) http.Handler {
			return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				asked[r.Method+" "+r.Pattern] = roles
				w.WriteHeader(http.StatusForbidden)
			})
		}
	}
	svc := app.NewService(memory.New(), time.Now, 15*time.Minute)
	h := httpapi.New(svc, slog.New(slog.NewTextHandler(io.Discard, nil)), denyAll, nil)

	if rec := do(h, "GET", "/healthz", ""); rec.Code != http.StatusOK {
		t.Errorf("health = %d, want 200 without a token", rec.Code)
	}
	if rec := do(h, "POST", "/api/inventory/stores/"+store+"/deliveries", "{}"); rec.Code != http.StatusForbidden {
		t.Errorf("deliveries = %d, want the guard to block it", rec.Code)
	}
	if got := asked["POST POST /api/inventory/stores/{storeId}/deliveries"]; len(got) != 1 || got[0] != "ADMIN" {
		t.Errorf("deliveries asked for roles %v, want [ADMIN]", got)
	}
	do(h, "GET", "/api/inventory/stores/"+store+"/stock?productId="+uuid.NewString(), "")
	if got := asked["GET GET /api/inventory/stores/{storeId}/stock"]; len(got) != 2 {
		t.Errorf("stock asked for roles %v, want [ADMIN PICKER]", got)
	}
}

func TestExpiringLotsEndpoint(t *testing.T) {
	h, _ := newAPI(t)
	milk := uuid.NewString()
	soon := time.Now().UTC().AddDate(0, 0, 1).Format(time.DateOnly)
	later := time.Now().UTC().AddDate(0, 0, 30).Format(time.DateOnly)
	for _, d := range []string{soon, later} {
		rec := do(h, http.MethodPost, "/api/inventory/stores/"+store+"/deliveries",
			`{"productId":"`+milk+`","quantity":2,"expiresOn":"`+d+`"}`)
		if rec.Code != http.StatusNoContent {
			t.Fatalf("delivery: %d %s", rec.Code, rec.Body)
		}
	}

	rec := do(h, http.MethodGet, "/api/inventory/stores/"+store+"/lots", "") // default: 3 days
	var lots []map[string]any
	_ = json.Unmarshal(rec.Body.Bytes(), &lots)
	if rec.Code != http.StatusOK || len(lots) != 1 || lots[0]["expiresOn"] != soon || lots[0]["daysLeft"] != float64(1) {
		t.Fatalf("lots: %d %v", rec.Code, lots)
	}

	if rec := do(h, http.MethodGet, "/api/inventory/stores/"+store+"/lots?expiringWithinDays=99", ""); rec.Code != http.StatusBadRequest {
		t.Errorf("99 days: %d, want 400", rec.Code)
	}
	if rec := do(h, http.MethodGet, "/api/inventory/stores/"+store+"/lots?expiringWithinDays=soon", ""); rec.Code != http.StatusBadRequest {
		t.Errorf("not a number: %d, want 400", rec.Code)
	}
}
