package httpapi_test

import (
	"bytes"
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/google/uuid"

	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/adapters/in/httpapi"
	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/adapters/out/memory"
	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/app"
	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/requestctx"
)

// fakeStock plays inventory-service.
type fakeStock struct {
	mu  sync.Mutex
	err error
}

func (f *fakeStock) Reserve(context.Context, uuid.UUID, uuid.UUID, []app.StockLine) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.err
}
func (f *fakeStock) Commit(context.Context, uuid.UUID, []app.StockLine) error { return nil }
func (f *fakeStock) Release(context.Context, uuid.UUID) error                 { return nil }

// The test guard reads the caller from two headers instead of a real JWT, and enforces the
// route's roles like the real middleware. The JWT itself is tested in the auth package.
func testGuard(roles ...string) func(http.Handler) http.Handler {
	return func(next http.Handler) http.Handler {
		return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			p := requestctx.Principal{Subject: r.Header.Get("X-Test-Sub"), Roles: strings.Split(r.Header.Get("X-Test-Roles"), ",")}
			if !p.HasAny(roles...) {
				w.WriteHeader(http.StatusForbidden)
				return
			}
			next.ServeHTTP(w, r.WithContext(requestctx.WithPrincipal(r.Context(), p)))
		})
	}
}

var (
	store = uuid.MustParse("11111111-1111-1111-1111-111111111111")
	milk  = uuid.MustParse("22222222-2222-2222-2222-222222222222")
	bread = uuid.MustParse("33333333-3333-3333-3333-333333333333")
	alice = uuid.NewString() // a customer
	bob   = uuid.NewString() // another customer
)

type caller struct{ sub, roles string }

var (
	customerAlice = caller{alice, "CUSTOMER"}
	customerBob   = caller{bob, "CUSTOMER"}
	picker1       = caller{"picker-1", "PICKER"}
	picker2       = caller{"picker-2", "PICKER"}
	courier       = caller{"courier-7", "COURIER"}
)

type api struct {
	t       *testing.T
	h       http.Handler
	stock   *fakeStock
	catalog *memory.Catalog
}

func newAPI(t *testing.T) *api {
	repo := memory.New()
	repo.SetLocation(store, milk, "A-02-1")
	repo.SetLocation(store, bread, "B-05-2")
	stock := &fakeStock{}
	catalog := memory.NewCatalog()
	catalog.SetPrice(milk, "Milk 1 l", 249)
	catalog.SetPrice(bread, "Rye bread", 300)
	svc := app.NewService(repo, stock, catalog, time.Now, nil)
	return &api{t: t, h: httpapi.New(svc, nil, testGuard), stock: stock, catalog: catalog}
}

func (a *api) do(c caller, method, path string, body any) (int, map[string]any, http.Header) {
	a.t.Helper()
	var buf bytes.Buffer
	if body != nil {
		_ = json.NewEncoder(&buf).Encode(body)
	}
	req := httptest.NewRequest(method, path, &buf)
	req.Header.Set("X-Test-Sub", c.sub)
	req.Header.Set("X-Test-Roles", c.roles)
	rec := httptest.NewRecorder()
	a.h.ServeHTTP(rec, req)
	var out map[string]any
	_ = json.Unmarshal(rec.Body.Bytes(), &out)
	return rec.Code, out, rec.Header()
}

func (a *api) place(c caller) string {
	a.t.Helper()
	code, out, _ := a.do(c, "POST", "/api/fulfillment/orders", map[string]any{
		"storeId": store.String(),
		"lines": []map[string]any{
			{"productId": milk.String(), "quantity": 3},
			{"productId": bread.String(), "quantity": 1},
		},
	})
	if code != http.StatusCreated {
		a.t.Fatalf("place order: %d %v", code, out)
	}
	return out["id"].(string)
}

func orderPath(id, action string) string {
	if action == "" {
		return "/api/fulfillment/orders/" + id
	}
	return "/api/fulfillment/orders/" + id + "/" + action
}

func TestPlaceOrderUsesTheCallerAsCustomer(t *testing.T) {
	a := newAPI(t)
	code, out, hdr := a.do(customerAlice, "POST", "/api/fulfillment/orders", map[string]any{
		"storeId": store.String(),
		"lines":   []map[string]any{{"productId": milk.String(), "quantity": 1}},
	})
	if code != http.StatusCreated || out["customerId"] != alice || out["status"] != "PLACED" {
		t.Fatalf("%d %v", code, out)
	}
	if hdr.Get("Location") != orderPath(out["id"].(string), "") {
		t.Fatalf("Location = %q", hdr.Get("Location"))
	}
}

func TestPickersCannotPlaceOrders(t *testing.T) {
	a := newAPI(t)
	if code, _, _ := a.do(picker1, "POST", "/api/fulfillment/orders", map[string]any{}); code != http.StatusForbidden {
		t.Fatalf("status = %d", code)
	}
}

func TestOutOfStockIs409(t *testing.T) {
	a := newAPI(t)
	a.stock.err = app.ErrOutOfStock
	code, out, _ := a.do(customerAlice, "POST", "/api/fulfillment/orders", map[string]any{
		"storeId": store.String(), "lines": []map[string]any{{"productId": milk.String(), "quantity": 99}},
	})
	if code != http.StatusConflict || out["title"] != "Conflict" {
		t.Fatalf("%d %v", code, out)
	}
}

func TestInventoryDownIs503WithRetryAfter(t *testing.T) {
	a := newAPI(t)
	a.stock.err = app.ErrStockUnavailable
	code, _, hdr := a.do(customerAlice, "POST", "/api/fulfillment/orders", map[string]any{
		"storeId": store.String(), "lines": []map[string]any{{"productId": milk.String(), "quantity": 1}},
	})
	if code != http.StatusServiceUnavailable || hdr.Get("Retry-After") == "" {
		t.Fatalf("status = %d, Retry-After = %q", code, hdr.Get("Retry-After"))
	}
}

func TestBadInput(t *testing.T) {
	a := newAPI(t)
	tests := []struct {
		name string
		body any
		want int
	}{
		{"not json", "{", http.StatusBadRequest},
		{"bad store id", map[string]any{"storeId": "x"}, http.StatusBadRequest},
		{"empty cart", map[string]any{"storeId": store.String()}, http.StatusUnprocessableEntity},
		{"zero quantity", map[string]any{"storeId": store.String(),
			"lines": []map[string]any{{"productId": milk.String(), "quantity": 0}}}, http.StatusUnprocessableEntity},
	}
	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			if code, out, _ := a.do(customerAlice, "POST", "/api/fulfillment/orders", tc.body); code != tc.want {
				t.Fatalf("status = %d, want %d (%v)", code, tc.want, out)
			}
		})
	}
}

func TestCustomersSeeOnlyTheirOwnOrders(t *testing.T) {
	a := newAPI(t)
	id := a.place(customerAlice)

	if code, _, _ := a.do(customerAlice, "GET", orderPath(id, ""), nil); code != http.StatusOK {
		t.Fatalf("owner: %d", code)
	}
	if code, _, _ := a.do(customerBob, "GET", orderPath(id, ""), nil); code != http.StatusNotFound {
		t.Fatalf("other customer must get 404, got %d", code)
	}
	if code, _, _ := a.do(customerBob, "POST", orderPath(id, "cancel"), map[string]any{"reason": "x"}); code != http.StatusNotFound {
		t.Fatalf("other customer cannot cancel, got %d", code)
	}
	if code, _, _ := a.do(picker1, "GET", orderPath(id, ""), nil); code != http.StatusOK {
		t.Fatalf("staff: %d", code)
	}
}

func TestPickerFlowWithShortPick(t *testing.T) {
	a := newAPI(t)
	id := a.place(customerAlice)

	code, out, _ := a.do(picker1, "GET", "/api/fulfillment/stores/"+store.String()+"/queue", nil)
	if code != http.StatusOK {
		t.Fatalf("queue: %d %v", code, out)
	}
	if code, _, _ := a.do(picker1, "GET", "/api/fulfillment/stores/"+store.String()+"/queue?status=picked,PACKED", nil); code != http.StatusOK {
		t.Fatalf("queue of bags at the door: %d", code)
	}
	if code, _, _ := a.do(picker1, "GET", "/api/fulfillment/stores/"+store.String()+"/queue?status=CANCELLED", nil); code != http.StatusBadRequest {
		t.Fatalf("closed statuses must be 400, got %d", code)
	}

	steps := []struct {
		who    caller
		action string
		body   any
		want   int
	}{
		{picker1, "start-picking", nil, http.StatusOK},
		{picker2, "start-picking", nil, http.StatusConflict}, // already taken
		{picker2, "picks", map[string]any{"productId": milk.String(), "quantity": 1}, http.StatusForbidden},
		{picker1, "picks", map[string]any{"productId": milk.String(), "quantity": 2}, http.StatusOK},
		{picker1, "picks", map[string]any{"productId": milk.String(), "quantity": 5}, http.StatusConflict}, // over-pick
		{picker1, "finish-picking", nil, http.StatusConflict},                                              // lines still open
		{picker1, "shorts", map[string]any{"productId": milk.String()}, http.StatusOK},
		{picker1, "picks", map[string]any{"productId": bread.String(), "quantity": 1}, http.StatusOK},
		{picker1, "finish-picking", nil, http.StatusOK},
		{customerAlice, "pack", nil, http.StatusForbidden}, // customers cannot pack
		{picker1, "pack", nil, http.StatusOK},
		{customerAlice, "cancel", map[string]any{"reason": "too late"}, http.StatusConflict},
		{courier, "hand-over", nil, http.StatusOK},
	}
	for i, s := range steps {
		code, out, _ := a.do(s.who, "POST", orderPath(id, s.action), s.body)
		if code != s.want {
			t.Fatalf("step %d %s by %s: status %d, want %d (%v)", i, s.action, s.who.sub, code, s.want, out)
		}
	}

	_, out, _ = a.do(customerAlice, "GET", orderPath(id, ""), nil)
	if out["status"] != "HANDED_OVER" || out["courierId"] != "courier-7" || out["pickerId"] != "picker-1" {
		t.Fatalf("final order = %v", out)
	}
}

func TestPickListIsInWalkingOrder(t *testing.T) {
	a := newAPI(t)
	id := a.place(customerAlice)
	req := httptest.NewRequest("GET", orderPath(id, "pick-list"), nil)
	req.Header.Set("X-Test-Sub", picker1.sub)
	req.Header.Set("X-Test-Roles", picker1.roles)
	rec := httptest.NewRecorder()
	a.h.ServeHTTP(rec, req)

	var tasks []map[string]any
	_ = json.Unmarshal(rec.Body.Bytes(), &tasks)
	if rec.Code != http.StatusOK || len(tasks) != 2 || tasks[0]["location"] != "A-02-1" || tasks[1]["location"] != "B-05-2" {
		t.Fatalf("%d %v", rec.Code, tasks)
	}
}

func TestUnknownOrderIs404(t *testing.T) {
	a := newAPI(t)
	if code, _, _ := a.do(picker1, "POST", orderPath(uuid.NewString(), "pack"), nil); code != http.StatusNotFound {
		t.Fatalf("status = %d", code)
	}
}

func TestCheckoutShowsPricesAndRefusesUnsoldProducts(t *testing.T) {
	a := newAPI(t)
	code, out, _ := a.do(customerAlice, "GET", orderPath(a.place(customerAlice), ""), nil)
	if code != http.StatusOK || out["subtotalCents"] != float64(3*249+300) {
		t.Fatalf("%d %v", code, out)
	}
	line := out["lines"].([]any)[0].(map[string]any)
	if line["name"] == "" || line["unitPriceCents"] == float64(0) {
		t.Fatalf("line without name or price: %v", line)
	}

	unknown := map[string]any{"storeId": store.String(),
		"lines": []map[string]any{{"productId": uuid.New().String(), "quantity": 1}}}
	if code, out, _ := a.do(customerAlice, "POST", "/api/fulfillment/orders", unknown); code != http.StatusUnprocessableEntity {
		t.Fatalf("not sold: %d %v", code, out)
	}

	a.catalog.Fail(app.ErrPricesUnavailable)
	milkOnly := map[string]any{"storeId": store.String(),
		"lines": []map[string]any{{"productId": milk.String(), "quantity": 1}}}
	code, out, hdr := a.do(customerAlice, "POST", "/api/fulfillment/orders", milkOnly)
	if code != http.StatusServiceUnavailable || hdr.Get("Retry-After") == "" {
		t.Fatalf("catalog down: %d %v", code, out)
	}
}
