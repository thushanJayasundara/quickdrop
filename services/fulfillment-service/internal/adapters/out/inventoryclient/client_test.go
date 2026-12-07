package inventoryclient_test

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

	inventoryv1 "github.com/thushanJayasundara/quickdrop/services/fulfillment-service/gen/inventory/v1"
	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/adapters/out/inventoryclient"
	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/app"
	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/requestctx"
)

// fakeInventory is a real gRPC server in memory. Each test scripts what it answers.
type fakeInventory struct {
	inventoryv1.UnimplementedInventoryServiceServer

	mu         sync.Mutex
	calls      int
	failFirst  int   // answer UNAVAILABLE this many times first
	answer     error // then answer this (nil = success)
	delay      time.Duration
	lastAuth   string
	lastPicked []*inventoryv1.ReservationLine
}

func (f *fakeInventory) next(ctx context.Context) error {
	f.mu.Lock()
	f.calls++
	n := f.calls
	if md, ok := metadata.FromIncomingContext(ctx); ok && len(md.Get("authorization")) > 0 {
		f.lastAuth = md.Get("authorization")[0]
	}
	delay, failFirst, answer := f.delay, f.failFirst, f.answer
	f.mu.Unlock()

	if delay > 0 {
		select {
		case <-time.After(delay):
		case <-ctx.Done():
			return ctx.Err()
		}
	}
	if n <= failFirst {
		return status.Error(codes.Unavailable, "inventory restarting")
	}
	return answer
}

// snapshot is a race-free copy of what the fake saw, for assertions.
type snapshot struct {
	calls      int
	lastAuth   string
	lastPicked []*inventoryv1.ReservationLine
}

func (f *fakeInventory) get() snapshot {
	f.mu.Lock()
	defer f.mu.Unlock()
	return snapshot{f.calls, f.lastAuth, f.lastPicked}
}

func (f *fakeInventory) ReserveStock(ctx context.Context, _ *inventoryv1.ReserveStockRequest) (*inventoryv1.ReserveStockResponse, error) {
	if err := f.next(ctx); err != nil {
		return nil, err
	}
	return &inventoryv1.ReserveStockResponse{}, nil
}

func (f *fakeInventory) CommitReservation(ctx context.Context, req *inventoryv1.CommitReservationRequest) (*inventoryv1.CommitReservationResponse, error) {
	f.mu.Lock()
	f.lastPicked = req.GetPicked()
	f.mu.Unlock()
	if err := f.next(ctx); err != nil {
		return nil, err
	}
	return &inventoryv1.CommitReservationResponse{}, nil
}

func (f *fakeInventory) ReleaseReservation(ctx context.Context, _ *inventoryv1.ReleaseReservationRequest) (*inventoryv1.ReleaseReservationResponse, error) {
	if err := f.next(ctx); err != nil {
		return nil, err
	}
	return &inventoryv1.ReleaseReservationResponse{}, nil
}

// start runs the fake on an in-memory listener and returns a real client connected to it.
func start(t *testing.T, fake *fakeInventory, cfg inventoryclient.Config) *inventoryclient.Client {
	t.Helper()
	lis := bufconn.Listen(1 << 20)
	srv := grpc.NewServer()
	inventoryv1.RegisterInventoryServiceServer(srv, fake)
	go func() { _ = srv.Serve(lis) }()
	t.Cleanup(srv.Stop)

	c, err := inventoryclient.Dial("passthrough:///bufnet", cfg,
		grpc.WithContextDialer(func(ctx context.Context, _ string) (net.Conn, error) { return lis.DialContext(ctx) }))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = c.Close() })
	return c
}

var (
	fast  = inventoryclient.Config{Timeout: 200 * time.Millisecond, Attempts: 3, Backoff: time.Millisecond}
	order = uuid.New()
	store = uuid.New()
	milk  = uuid.New()
	lines = []app.StockLine{{ProductID: milk, Quantity: 3}}
)

func TestReserveSucceeds(t *testing.T) {
	fake := &fakeInventory{}
	if err := start(t, fake, fast).Reserve(context.Background(), order, store, lines); err != nil {
		t.Fatal(err)
	}
	if fake.get().calls != 1 {
		t.Fatalf("calls = %d", fake.get().calls)
	}
}

func TestRetriesWhileInventoryRestarts(t *testing.T) {
	fake := &fakeInventory{failFirst: 2}
	if err := start(t, fake, fast).Reserve(context.Background(), order, store, lines); err != nil {
		t.Fatalf("should succeed on the 3rd attempt: %v", err)
	}
	if fake.get().calls != 3 {
		t.Fatalf("calls = %d, want 3", fake.get().calls)
	}
}

func TestGivesUpAfterAllAttempts(t *testing.T) {
	fake := &fakeInventory{failFirst: 99}
	err := start(t, fake, fast).Reserve(context.Background(), order, store, lines)
	if !errors.Is(err, app.ErrStockUnavailable) {
		t.Fatalf("got %v", err)
	}
	if fake.get().calls != 3 {
		t.Fatalf("calls = %d, want 3", fake.get().calls)
	}
}

func TestOutOfStockIsNotRetried(t *testing.T) {
	fake := &fakeInventory{answer: status.Error(codes.FailedPrecondition, "insufficient stock")}
	err := start(t, fake, fast).Reserve(context.Background(), order, store, lines)
	if !errors.Is(err, app.ErrOutOfStock) {
		t.Fatalf("got %v", err)
	}
	if fake.get().calls != 1 {
		t.Fatalf("calls = %d: retrying cannot create stock", fake.get().calls)
	}
}

func TestSlowInventoryHitsTheDeadline(t *testing.T) {
	fake := &fakeInventory{delay: time.Second}
	cfg := inventoryclient.Config{Timeout: 50 * time.Millisecond, Attempts: 2, Backoff: time.Millisecond}

	begin := time.Now()
	err := start(t, fake, cfg).Reserve(context.Background(), order, store, lines)
	if !errors.Is(err, app.ErrStockUnavailable) {
		t.Fatalf("got %v", err)
	}
	if took := time.Since(begin); took > 500*time.Millisecond {
		t.Fatalf("took %v: the deadline must stop a hanging call", took)
	}
}

func TestCommitSendsPickedLines(t *testing.T) {
	fake := &fakeInventory{}
	picked := []app.StockLine{{ProductID: milk, Quantity: 2}}
	if err := start(t, fake, fast).Commit(context.Background(), order, picked); err != nil {
		t.Fatal(err)
	}
	if len(fake.get().lastPicked) != 1 || fake.get().lastPicked[0].GetProductId() != milk.String() || fake.get().lastPicked[0].GetQuantity() != 2 {
		t.Fatalf("picked sent = %v", fake.get().lastPicked)
	}
}

func TestCommitOfExpiredReservation(t *testing.T) {
	fake := &fakeInventory{answer: status.Error(codes.FailedPrecondition, "reservation has expired")}
	err := start(t, fake, fast).Commit(context.Background(), order, nil)
	if !errors.Is(err, app.ErrReservationLost) {
		t.Fatalf("got %v", err)
	}
}

func TestReleaseOfUnknownReservationIsFine(t *testing.T) {
	fake := &fakeInventory{answer: status.Error(codes.NotFound, "not found")}
	if err := start(t, fake, fast).Release(context.Background(), order); err != nil {
		t.Fatalf("nothing to release is not an error: %v", err)
	}
}

func TestForwardsTheCallersToken(t *testing.T) {
	fake := &fakeInventory{}
	ctx := requestctx.WithBearerToken(context.Background(), "abc.def.ghi")
	if err := start(t, fake, fast).Release(ctx, order); err != nil {
		t.Fatal(err)
	}
	if fake.get().lastAuth != "Bearer abc.def.ghi" {
		t.Fatalf("authorization = %q", fake.get().lastAuth)
	}
}
