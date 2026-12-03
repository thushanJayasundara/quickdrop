package grpcserver_test

import (
	"context"
	"io"
	"log/slog"
	"net"
	"testing"
	"time"

	"github.com/google/uuid"
	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/credentials/insecure"
	"google.golang.org/grpc/status"
	"google.golang.org/grpc/test/bufconn"

	inventoryv1 "github.com/thushanJayasundara/quickdrop/services/inventory-service/gen/inventory/v1"
	"github.com/thushanJayasundara/quickdrop/services/inventory-service/internal/adapters/in/grpcserver"
	"github.com/thushanJayasundara/quickdrop/services/inventory-service/internal/adapters/out/memory"
	"github.com/thushanJayasundara/quickdrop/services/inventory-service/internal/app"
)

const store = "11111111-1111-1111-1111-111111111111"

// newClient starts the real gRPC server on an in-memory listener and returns a real client:
// the full gRPC stack (serialisation, status codes) without opening a network port.
func newClient(t *testing.T) inventoryv1.InventoryServiceClient {
	t.Helper()
	lis := bufconn.Listen(1 << 20)
	svc := app.NewService(memory.New(), time.Now, 15*time.Minute)
	srv := grpc.NewServer()
	inventoryv1.RegisterInventoryServiceServer(srv, grpcserver.New(svc, slog.New(slog.NewTextHandler(io.Discard, nil))))
	go func() { _ = srv.Serve(lis) }()
	t.Cleanup(srv.Stop)

	conn, err := grpc.NewClient("passthrough:///bufnet",
		grpc.WithContextDialer(func(ctx context.Context, _ string) (net.Conn, error) { return lis.DialContext(ctx) }),
		grpc.WithTransportCredentials(insecure.NewCredentials()))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = conn.Close() })
	return inventoryv1.NewInventoryServiceClient(conn)
}

func receive(t *testing.T, c inventoryv1.InventoryServiceClient, product string, qty int32) {
	t.Helper()
	_, err := c.ReceiveStock(context.Background(), &inventoryv1.ReceiveStockRequest{
		StoreId: store, ProductId: product, Quantity: qty, ExpiresOn: "2026-12-20"})
	if err != nil {
		t.Fatalf("ReceiveStock: %v", err)
	}
}

func TestReserveCommitFlow(t *testing.T) {
	ctx := context.Background()
	c := newClient(t)
	milk := uuid.NewString()
	receive(t, c, milk, 10)
	orderID := uuid.NewString()

	res, err := c.ReserveStock(ctx, &inventoryv1.ReserveStockRequest{OrderId: orderID, StoreId: store,
		Lines: []*inventoryv1.ReservationLine{{ProductId: milk, Quantity: 3}}})
	if err != nil {
		t.Fatalf("ReserveStock: %v", err)
	}
	if res.GetReservation().GetStatus() != inventoryv1.ReservationStatus_RESERVATION_STATUS_PENDING {
		t.Errorf("status = %v, want PENDING", res.GetReservation().GetStatus())
	}

	if _, err := c.CommitReservation(ctx, &inventoryv1.CommitReservationRequest{OrderId: orderID}); err != nil {
		t.Fatalf("CommitReservation: %v", err)
	}

	levels, err := c.GetStockLevels(ctx, &inventoryv1.GetStockLevelsRequest{StoreId: store, ProductIds: []string{milk}})
	if err != nil {
		t.Fatalf("GetStockLevels: %v", err)
	}
	if l := levels.GetLevels()[0]; l.GetOnHand() != 7 || l.GetReserved() != 0 || l.GetAvailable() != 7 {
		t.Errorf("level = %+v, want on hand 7, reserved 0, available 7", l)
	}
}

// Callers react to codes, not messages, so the mapping is part of the contract.
func TestErrorsBecomeTheRightStatusCodes(t *testing.T) {
	ctx := context.Background()
	c := newClient(t)
	milk := uuid.NewString()
	receive(t, c, milk, 1)

	tests := []struct {
		name string
		call func() error
		want codes.Code
	}{
		{"not enough stock", func() error {
			_, err := c.ReserveStock(ctx, &inventoryv1.ReserveStockRequest{OrderId: uuid.NewString(), StoreId: store,
				Lines: []*inventoryv1.ReservationLine{{ProductId: milk, Quantity: 5}}})
			return err
		}, codes.FailedPrecondition},
		{"bad uuid", func() error {
			_, err := c.CommitReservation(ctx, &inventoryv1.CommitReservationRequest{OrderId: "not-a-uuid"})
			return err
		}, codes.InvalidArgument},
		{"no lines", func() error {
			_, err := c.ReserveStock(ctx, &inventoryv1.ReserveStockRequest{OrderId: uuid.NewString(), StoreId: store})
			return err
		}, codes.InvalidArgument},
		{"unknown order", func() error {
			_, err := c.CommitReservation(ctx, &inventoryv1.CommitReservationRequest{OrderId: uuid.NewString()})
			return err
		}, codes.NotFound},
		{"bad expiry date", func() error {
			_, err := c.ReceiveStock(ctx, &inventoryv1.ReceiveStockRequest{StoreId: store, ProductId: milk, Quantity: 1, ExpiresOn: "tomorrow"})
			return err
		}, codes.InvalidArgument},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			if got := status.Code(tt.call()); got != tt.want {
				t.Errorf("code = %v, want %v", got, tt.want)
			}
		})
	}
}
