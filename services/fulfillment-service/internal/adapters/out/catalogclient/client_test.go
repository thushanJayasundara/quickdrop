package catalogclient_test

import (
	"context"
	"errors"
	"net"
	"sync"
	"testing"
	"time"

	"github.com/google/uuid"
	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/metadata"
	"google.golang.org/grpc/status"
	"google.golang.org/grpc/test/bufconn"

	catalogv1 "github.com/thushanJayasundara/quickdrop/services/fulfillment-service/gen/catalog/v1"
	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/adapters/out/catalogclient"
	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/app"
	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/requestctx"
)

// fakeCatalog is a real gRPC server in memory: it prices milk only and can fail on purpose.
type fakeCatalog struct {
	catalogv1.UnimplementedCatalogServiceServer

	mu        sync.Mutex
	calls     int
	failFirst int   // answer UNAVAILABLE this many times first
	answer    error // then answer this (nil = success)
	lastAuth  string
}

func (f *fakeCatalog) GetPrices(ctx context.Context, req *catalogv1.GetPricesRequest) (*catalogv1.GetPricesResponse, error) {
	f.mu.Lock()
	f.calls++
	n, failFirst, answer := f.calls, f.failFirst, f.answer
	if md, ok := metadata.FromIncomingContext(ctx); ok && len(md.Get("authorization")) > 0 {
		f.lastAuth = md.Get("authorization")[0]
	}
	f.mu.Unlock()

	if n <= failFirst {
		return nil, status.Error(codes.Unavailable, "catalog restarting")
	}
	if answer != nil {
		return nil, answer
	}
	resp := &catalogv1.GetPricesResponse{}
	for _, id := range req.GetProductIds() {
		if id == milk.String() { // the store sells only milk
			resp.Prices = append(resp.Prices, &catalogv1.Price{ProductId: id, Name: "Milk 1 l", PriceCents: 174, BasePriceCents: 249})
		}
	}
	return resp, nil
}

func (f *fakeCatalog) get() (int, string) {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.calls, f.lastAuth
}

// start runs the fake on an in-memory listener and returns a real client connected to it.
func start(t *testing.T, fake *fakeCatalog) *catalogclient.Client {
	t.Helper()
	lis := bufconn.Listen(1 << 20)
	srv := grpc.NewServer()
	catalogv1.RegisterCatalogServiceServer(srv, fake)
	go func() { _ = srv.Serve(lis) }()
	t.Cleanup(srv.Stop)

	c, err := catalogclient.Dial("passthrough:///bufnet", fast,
		grpc.WithContextDialer(func(ctx context.Context, _ string) (net.Conn, error) { return lis.DialContext(ctx) }))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = c.Close() })
	return c
}

var (
	fast  = catalogclient.Config{Timeout: 200 * time.Millisecond, Attempts: 3, Backoff: time.Millisecond}
	store = uuid.New()
	milk  = uuid.New()
	bread = uuid.New()
)

func TestPricesKnownProductsAndLeavesOutTheRest(t *testing.T) {
	fake := &fakeCatalog{}
	ctx := requestctx.WithBearerToken(context.Background(), "abc.def.ghi")
	prices, err := start(t, fake).Prices(ctx, store, []uuid.UUID{milk, bread})
	if err != nil {
		t.Fatal(err)
	}
	if len(prices) != 1 || prices[milk].UnitPriceCents != 174 || prices[milk].Name != "Milk 1 l" {
		t.Fatalf("prices = %+v", prices)
	}
	if _, ok := prices[bread]; ok {
		t.Fatal("bread is not sold in this store, it must be missing")
	}
	if _, auth := fake.get(); auth != "Bearer abc.def.ghi" {
		t.Fatalf("token not forwarded: %q", auth)
	}
}

func TestRetriesWhileCatalogRestarts(t *testing.T) {
	fake := &fakeCatalog{failFirst: 2}
	if _, err := start(t, fake).Prices(context.Background(), store, []uuid.UUID{milk}); err != nil {
		t.Fatalf("should succeed on the 3rd attempt: %v", err)
	}
	if calls, _ := fake.get(); calls != 3 {
		t.Fatalf("calls = %d, want 3", calls)
	}
}

func TestCatalogDownIsPricesUnavailable(t *testing.T) {
	fake := &fakeCatalog{failFirst: 99}
	_, err := start(t, fake).Prices(context.Background(), store, []uuid.UUID{milk})
	if !errors.Is(err, app.ErrPricesUnavailable) {
		t.Fatalf("err = %v, want ErrPricesUnavailable", err)
	}
}

func TestOtherErrorsAreNotRetried(t *testing.T) {
	fake := &fakeCatalog{answer: status.Error(codes.InvalidArgument, "at most 200 products per call")}
	_, err := start(t, fake).Prices(context.Background(), store, []uuid.UUID{milk})
	if err == nil || errors.Is(err, app.ErrPricesUnavailable) {
		t.Fatalf("err = %v", err)
	}
	if calls, _ := fake.get(); calls != 1 {
		t.Fatalf("calls = %d, want 1 (no retry)", calls)
	}
}

func TestEmptyCartDoesNotCallCatalog(t *testing.T) {
	fake := &fakeCatalog{}
	prices, err := start(t, fake).Prices(context.Background(), store, nil)
	if err != nil || len(prices) != 0 {
		t.Fatalf("prices = %v, err = %v", prices, err)
	}
	if calls, _ := fake.get(); calls != 0 {
		t.Fatalf("calls = %d", calls)
	}
}
