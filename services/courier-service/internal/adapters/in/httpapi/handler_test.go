package httpapi_test

import (
	"bytes"
	"encoding/json"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/adapters/in/httpapi"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/adapters/out/memory"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/app"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/domain"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/ids"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/requestctx"
)

// The test guard reads the caller from two headers instead of a real JWT, and enforces the
// route's roles like the real middleware. The JWT itself is tested in the auth package.
func testGuard(roles ...string) func(http.Handler) http.Handler {
	return func(next http.Handler) http.Handler {
		return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			p := requestctx.Principal{Subject: r.Header.Get("X-Test-Sub"), Name: "Test",
				Roles: strings.Split(r.Header.Get("X-Test-Roles"), ",")}
			if !p.HasAny(roles...) {
				w.WriteHeader(http.StatusForbidden)
				return
			}
			next.ServeHTTP(w, r.WithContext(requestctx.WithPrincipal(r.Context(), p)))
		})
	}
}

const store = "11111111-1111-1111-1111-111111111111"

type caller struct{ sub, roles string }

var (
	aino   = caller{ids.New(), "COURIER"}
	bea    = caller{ids.New(), "COURIER"}
	picker = caller{ids.New(), "PICKER"}
	admin  = caller{ids.New(), "ADMIN"}
	buyer  = caller{ids.New(), "CUSTOMER"}
)

type api struct {
	t   *testing.T
	srv *httptest.Server
}

// newAPI runs in auto mode (assign at once); newOfferAPI in offer mode.
func newAPI(t *testing.T) *api {
	cfg := app.DefaultConfig()
	cfg.Mode = app.ModeAuto
	return newAPIWith(t, cfg)
}

func newOfferAPI(t *testing.T) *api { return newAPIWith(t, app.DefaultConfig()) }

func newAPIWith(t *testing.T, cfg app.Config) *api {
	log := slog.New(slog.NewTextHandler(io.Discard, nil))
	svc := app.NewService(memory.NewStore(domain.Pickup{ID: store, Name: "Vantaa-1", Point: domain.Point{Lat: 60.2925, Lng: 25.0440}}),
		memory.NewPositions(), app.NoLocationStream{}, app.NoObserver{}, cfg, time.Now, ids.New, log)
	srv := httptest.NewServer(httpapi.New(svc, log, testGuard))
	t.Cleanup(srv.Close)
	return &api{t: t, srv: srv}
}

// call sends a request and decodes the JSON answer into a map.
func (a *api) call(who caller, method, path string, body any) (int, map[string]any) {
	a.t.Helper()
	var in io.Reader
	if body != nil {
		b, _ := json.Marshal(body)
		in = bytes.NewReader(b)
	}
	req, _ := http.NewRequest(method, a.srv.URL+path, in)
	req.Header.Set("X-Test-Sub", who.sub)
	req.Header.Set("X-Test-Roles", who.roles)
	res, err := http.DefaultClient.Do(req)
	if err != nil {
		a.t.Fatal(err)
	}
	defer res.Body.Close()
	var out map[string]any
	raw, _ := io.ReadAll(res.Body)
	_ = json.Unmarshal(raw, &out)
	return res.StatusCode, out
}

func (a *api) online(who caller, lat, lng float64) {
	a.t.Helper()
	if code, body := a.call(who, "POST", "/api/couriers/me/online", map[string]any{"vehicle": "bike"}); code != 200 {
		a.t.Fatalf("online: %d %v", code, body)
	}
	if code, body := a.call(who, "PUT", "/api/couriers/me/location", map[string]any{"lat": lat, "lng": lng}); code != 204 {
		a.t.Fatalf("location: %d %v", code, body)
	}
}

func TestCourierShiftAndPosition(t *testing.T) {
	a := newAPI(t)
	if code, _ := a.call(aino, "GET", "/api/couriers/me", nil); code != 404 {
		t.Fatalf("before the first shift: %d, want 404", code)
	}
	a.online(aino, 60.2925, 25.0530)

	code, me := a.call(aino, "GET", "/api/couriers/me", nil)
	if code != 200 || me["status"] != "AVAILABLE" || me["vehicle"] != "BIKE" || me["id"] != aino.sub {
		t.Fatalf("me: %d %v", code, me)
	}
	if pos, _ := me["position"].(map[string]any); pos["lat"] != 60.2925 {
		t.Fatalf("position = %v", me["position"])
	}

	if code, _ := a.call(aino, "POST", "/api/couriers/me/offline", nil); code != 200 {
		t.Fatalf("offline: %d", code)
	}
	if code, body := a.call(aino, "PUT", "/api/couriers/me/location", map[string]any{"lat": 60.29, "lng": 25.05}); code != 409 {
		t.Fatalf("location while offline: %d %v, want 409", code, body)
	}
}

func TestBadInput(t *testing.T) {
	a := newAPI(t)
	a.online(aino, 60.2925, 25.0530)
	cases := []struct {
		name string
		code int
		got  func() int
	}{
		{"unknown vehicle", 422, func() int {
			c, _ := a.call(aino, "POST", "/api/couriers/me/online", map[string]any{"vehicle": "rocket"})
			return c
		}},
		{"latitude out of range", 422, func() int {
			c, _ := a.call(aino, "PUT", "/api/couriers/me/location", map[string]any{"lat": 95, "lng": 25})
			return c
		}},
		{"missing lng", 422, func() int {
			c, _ := a.call(aino, "PUT", "/api/couriers/me/location", map[string]any{"lat": 60})
			return c
		}},
		{"assignment id not a UUID", 400, func() int { c, _ := a.call(aino, "POST", "/api/couriers/me/assignments/x/arrived", nil); return c }},
		{"nearby without lat", 400, func() int { c, _ := a.call(picker, "GET", "/api/couriers/nearby?lng=25", nil); return c }},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			if got := tc.got(); got != tc.code {
				t.Fatalf("status %d, want %d", got, tc.code)
			}
		})
	}
}

func TestRoles(t *testing.T) {
	a := newAPI(t)
	for _, tc := range []struct {
		who          caller
		method, path string
	}{
		{buyer, "POST", "/api/couriers/me/online"},   // customers are not couriers
		{picker, "PUT", "/api/couriers/me/location"}, // nor are pickers
		{aino, "GET", "/api/couriers/nearby?lat=60.29&lng=25.04"},
		{picker, "POST", "/api/couriers/dispatch"}, // manual dispatch is for admins
		{aino, "GET", "/api/couriers/" + bea.sub},
	} {
		if code, _ := a.call(tc.who, tc.method, tc.path, nil); code != 403 {
			t.Errorf("%s %s as %s: %d, want 403", tc.method, tc.path, tc.who.roles, code)
		}
	}
}

func TestDeliveryThroughTheAPI(t *testing.T) {
	a := newAPI(t)
	order := ids.New()

	// no courier yet: 202, the retry job keeps looking
	code, waiting := a.call(admin, "POST", "/api/couriers/dispatch", map[string]any{"orderId": order, "orderType": "GROCERY", "pickupId": store})
	if code != 202 || waiting["status"] != "WAITING" {
		t.Fatalf("dispatch without couriers: %d %v", code, waiting)
	}

	a.online(aino, 60.2925, 25.0530)
	a.online(bea, 60.3025, 25.0440)
	order2 := ids.New()
	code, assigned := a.call(admin, "POST", "/api/couriers/dispatch", map[string]any{"orderId": order2, "orderType": "grocery", "pickupId": store})
	if code != 200 || assigned["courierId"] != aino.sub || assigned["etaSeconds"].(float64) <= 0 {
		t.Fatalf("dispatch: %d %v", code, assigned)
	}
	id := assigned["id"].(string)

	// the store screen sees who is coming
	if code, got := a.call(picker, "GET", "/api/couriers/orders/"+order2+"/assignment", nil); code != 200 || got["courierId"] != aino.sub {
		t.Fatalf("store view: %d %v", code, got)
	}
	// the courier app shows it
	if code, got := a.call(aino, "GET", "/api/couriers/me/assignment", nil); code != 200 || got["id"] != id {
		t.Fatalf("my assignment: %d %v", code, got)
	}
	// another courier cannot touch it
	if code, _ := a.call(bea, "POST", "/api/couriers/me/assignments/"+id+"/arrived", nil); code != 403 {
		t.Fatalf("bea arrives for aino: %d, want 403", code)
	}
	if code, got := a.call(aino, "POST", "/api/couriers/me/assignments/"+id+"/arrived", nil); code != 200 || got["status"] != "AT_PICKUP" {
		t.Fatalf("arrived: %d %v", code, got)
	}
	// delivered before the store handed over the bag: refused
	if code, _ := a.call(aino, "POST", "/api/couriers/me/assignments/"+id+"/delivered", nil); code != 409 {
		t.Fatalf("delivered before pickup: %d, want 409", code)
	}

	code, stats := a.call(picker, "GET", "/api/couriers/stats", nil)
	if code != 200 || stats["busy"] != 1.0 || stats["available"] != 1.0 || stats["waitingOrders"] != 1.0 {
		t.Fatalf("stats: %d %v", code, stats)
	}
}

func TestNearbyListsFreeCouriersNearestFirst(t *testing.T) {
	a := newAPI(t)
	a.online(bea, 60.3025, 25.0440)  // ~1.1 km
	a.online(aino, 60.2925, 25.0530) // ~500 m

	req, _ := http.NewRequest("GET", a.srv.URL+"/api/couriers/nearby?lat=60.2925&lng=25.044&radius=3000", nil)
	req.Header.Set("X-Test-Sub", picker.sub)
	req.Header.Set("X-Test-Roles", picker.roles)
	res, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer res.Body.Close()
	var list []map[string]any
	_ = json.NewDecoder(res.Body).Decode(&list)
	if res.StatusCode != 200 || len(list) != 2 || list[0]["courierId"] != aino.sub {
		t.Fatalf("nearby: %d %v", res.StatusCode, list)
	}
}

func TestMapListsOnlineCouriersForStoreStaffOnly(t *testing.T) {
	a := newAPI(t)
	a.online(bea, 60.3025, 25.0440)  // ~1.1 km
	a.online(aino, 60.2925, 25.0530) // ~500 m

	req, _ := http.NewRequest("GET", a.srv.URL+"/api/couriers/map?lat=60.2925&lng=25.044&radius=3000", nil)
	req.Header.Set("X-Test-Sub", picker.sub)
	req.Header.Set("X-Test-Roles", picker.roles)
	res, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer res.Body.Close()
	var list []map[string]any
	_ = json.NewDecoder(res.Body).Decode(&list)
	if res.StatusCode != 200 || len(list) != 2 || list[0]["courierId"] != aino.sub || list[0]["status"] != "AVAILABLE" {
		t.Fatalf("map: %d %v", res.StatusCode, list)
	}

	if code, _ := a.call(aino, "GET", "/api/couriers/map?lat=60.2925&lng=25.044", nil); code != 403 {
		t.Fatalf("a courier must not see the map: %d", code)
	}
	if code, _ := a.call(picker, "GET", "/api/couriers/map?lat=x&lng=25.044", nil); code != 400 {
		t.Fatalf("bad lat: %d", code)
	}
}

func TestOfferThroughTheAPI(t *testing.T) {
	a := newOfferAPI(t)
	a.online(aino, 60.2925, 25.0530) // ≈ 500 m from the store
	a.online(bea, 60.3025, 25.0440)  // ≈ 1.1 km

	if code, _ := a.call(aino, "GET", "/api/couriers/me/offer", nil); code != 204 {
		t.Fatalf("no offer yet: %d, want 204", code)
	}
	order := ids.New()
	code, d := a.call(admin, "POST", "/api/couriers/dispatch", map[string]any{"orderId": order, "orderType": "GROCERY", "pickupId": store})
	if code != 202 || d["status"] != "OFFERED" {
		t.Fatalf("dispatch: %d %v", code, d)
	}
	code, offer := a.call(aino, "GET", "/api/couriers/me/offer", nil)
	if code != 200 || offer["orderId"] != order || offer["pickupName"] != "Vantaa-1" || offer["currency"] != "EUR" {
		t.Fatalf("offer: %d %v", code, offer)
	}
	if offer["payCents"].(float64) < 300 || offer["toPickupMeters"].(float64) < 600 || offer["secondsLeft"].(float64) < 28 {
		t.Fatalf("pay, distance and countdown: %v", offer)
	}
	id := offer["assignmentId"].(string)

	// bea cannot answer aino's offer, and has none herself
	if code, _ := a.call(bea, "POST", "/api/couriers/me/offers/"+id+"/accept", nil); code != 403 {
		t.Fatalf("bea accepts aino's offer: %d, want 403", code)
	}
	if code, _ := a.call(bea, "GET", "/api/couriers/me/offer", nil); code != 204 {
		t.Fatalf("bea has no offer: %d", code)
	}

	// aino declines: bea gets it
	if code, _ := a.call(aino, "POST", "/api/couriers/me/offers/"+id+"/decline", nil); code != 204 {
		t.Fatalf("decline: %d", code)
	}
	if code, _ := a.call(aino, "POST", "/api/couriers/me/offers/"+id+"/accept", nil); code != 403 {
		t.Fatalf("accept after declining (now bea's offer): %d, want 403", code)
	}
	code, offer = a.call(bea, "GET", "/api/couriers/me/offer", nil)
	if code != 200 || offer["assignmentId"] != id {
		t.Fatalf("bea's offer: %d %v", code, offer)
	}
	code, got := a.call(bea, "POST", "/api/couriers/me/offers/"+id+"/accept", nil)
	if code != 200 || got["status"] != "ASSIGNED" || got["courierId"] != bea.sub || got["payCents"] != offer["payCents"] {
		t.Fatalf("accept: %d %v", code, got)
	}
	if code, got := a.call(bea, "GET", "/api/couriers/me/assignment", nil); code != 200 || got["id"] != id {
		t.Fatalf("bea's delivery: %d %v", code, got)
	}
	// only couriers have offers
	if code, _ := a.call(picker, "GET", "/api/couriers/me/offer", nil); code != 403 {
		t.Fatalf("picker: %d, want 403", code)
	}
	if code, _ := a.call(bea, "POST", "/api/couriers/me/offers/"+id+"/decline", nil); code != 410 {
		t.Fatalf("decline after accepting: %d, want 410 (no open offer)", code)
	}
	if code, _ := a.call(bea, "POST", "/api/couriers/me/offers/not-a-uuid/accept", nil); code != 400 {
		t.Fatalf("bad id: %d, want 400", code)
	}
}
