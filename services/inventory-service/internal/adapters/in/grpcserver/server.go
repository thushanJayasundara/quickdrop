// Package grpcserver is the inbound gRPC adapter: protobuf in, use case call, protobuf out.
// No business logic lives here, only translation and error mapping.
package grpcserver

import (
	"context"
	"errors"
	"log/slog"
	"time"

	"github.com/google/uuid"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/status"
	"google.golang.org/protobuf/types/known/timestamppb"

	inventoryv1 "github.com/thushanJayasundara/quickdrop/services/inventory-service/gen/inventory/v1"
	"github.com/thushanJayasundara/quickdrop/services/inventory-service/internal/app"
	"github.com/thushanJayasundara/quickdrop/services/inventory-service/internal/domain"
	"github.com/thushanJayasundara/quickdrop/services/inventory-service/internal/telemetry"
)

// Server implements the generated inventoryv1.InventoryServiceServer interface.
type Server struct {
	// Embedding gives default "Unimplemented" answers for methods added to the .proto later,
	// so adding a new RPC never breaks the build of an older server.
	inventoryv1.UnimplementedInventoryServiceServer
	svc *app.Service
	log *slog.Logger
}

// New creates the adapter around the use cases.
func New(svc *app.Service, log *slog.Logger) *Server {
	return &Server{svc: svc, log: log}
}

func (s *Server) ReserveStock(ctx context.Context, req *inventoryv1.ReserveStockRequest) (*inventoryv1.ReserveStockResponse, error) {
	orderID, err := parseID("order_id", req.GetOrderId())
	if err != nil {
		return nil, err
	}
	storeID, err := parseID("store_id", req.GetStoreId())
	if err != nil {
		return nil, err
	}
	lines, err := parseLines(req.GetLines())
	if err != nil {
		return nil, err
	}

	r, err := s.svc.Reserve(ctx, app.ReserveCommand{OrderID: orderID, StoreID: storeID, Lines: lines})
	telemetry.Reservations.WithLabelValues(reservationResult(err)).Inc()
	if err != nil {
		return nil, s.toStatus(err)
	}
	return &inventoryv1.ReserveStockResponse{Reservation: toProto(r)}, nil
}

func (s *Server) CommitReservation(ctx context.Context, req *inventoryv1.CommitReservationRequest) (*inventoryv1.CommitReservationResponse, error) {
	orderID, err := parseID("order_id", req.GetOrderId())
	if err != nil {
		return nil, err
	}
	picked, err := parseLines(req.GetPicked())
	if err != nil {
		return nil, err
	}
	r, err := s.svc.Commit(ctx, orderID, picked)
	if err != nil {
		return nil, s.toStatus(err)
	}
	return &inventoryv1.CommitReservationResponse{Reservation: toProto(r)}, nil
}

func (s *Server) ReleaseReservation(ctx context.Context, req *inventoryv1.ReleaseReservationRequest) (*inventoryv1.ReleaseReservationResponse, error) {
	orderID, err := parseID("order_id", req.GetOrderId())
	if err != nil {
		return nil, err
	}
	r, err := s.svc.Release(ctx, orderID)
	if err != nil {
		return nil, s.toStatus(err)
	}
	return &inventoryv1.ReleaseReservationResponse{Reservation: toProto(r)}, nil
}

func (s *Server) GetStockLevels(ctx context.Context, req *inventoryv1.GetStockLevelsRequest) (*inventoryv1.GetStockLevelsResponse, error) {
	storeID, err := parseID("store_id", req.GetStoreId())
	if err != nil {
		return nil, err
	}
	productIDs := make([]uuid.UUID, 0, len(req.GetProductIds()))
	for _, p := range req.GetProductIds() {
		id, err := parseID("product_ids", p)
		if err != nil {
			return nil, err
		}
		productIDs = append(productIDs, id)
	}

	items, err := s.svc.StockLevels(ctx, storeID, productIDs)
	if err != nil {
		return nil, s.toStatus(err)
	}
	resp := &inventoryv1.GetStockLevelsResponse{}
	for _, it := range items {
		resp.Levels = append(resp.Levels, &inventoryv1.StockLevel{
			ProductId: it.ProductID.String(),
			OnHand:    int32(it.OnHand),
			Reserved:  int32(it.Reserved),
			Available: int32(it.Available()),
		})
	}
	return resp, nil
}

func (s *Server) ReceiveStock(ctx context.Context, req *inventoryv1.ReceiveStockRequest) (*inventoryv1.ReceiveStockResponse, error) {
	storeID, err := parseID("store_id", req.GetStoreId())
	if err != nil {
		return nil, err
	}
	productID, err := parseID("product_id", req.GetProductId())
	if err != nil {
		return nil, err
	}
	refID := uuid.Nil
	if req.GetPurchaseOrderId() != "" {
		if refID, err = parseID("purchase_order_id", req.GetPurchaseOrderId()); err != nil {
			return nil, err
		}
	}
	expiresOn, err := time.Parse(time.DateOnly, req.GetExpiresOn())
	if err != nil {
		return nil, status.Errorf(codes.InvalidArgument, "expires_on must be a date like 2026-12-10, got %q", req.GetExpiresOn())
	}

	err = s.svc.Receive(ctx, app.ReceiveCommand{
		StoreID: storeID, ProductID: productID, Quantity: int(req.GetQuantity()), ExpiresOn: expiresOn, RefID: refID,
	})
	if err != nil {
		return nil, s.toStatus(err)
	}
	return &inventoryv1.ReceiveStockResponse{}, nil
}

// toStatus maps domain and application errors to gRPC status codes, so callers can react
// without parsing messages: FAILED_PRECONDITION means "valid request, but the current state
// does not allow it" (e.g. not enough stock), ABORTED means "lost a race, retry".
func (s *Server) toStatus(err error) error {
	switch {
	case errors.Is(err, domain.ErrInsufficientStock),
		errors.Is(err, domain.ErrReservationExpired),
		errors.Is(err, domain.ErrReservationNotOpen):
		return status.Error(codes.FailedPrecondition, err.Error())
	case errors.Is(err, domain.ErrInvalidQuantity),
		errors.Is(err, domain.ErrEmptyReservation),
		errors.Is(err, domain.ErrDuplicateProduct),
		errors.Is(err, domain.ErrInvalidExpiry),
		errors.Is(err, domain.ErrNotReserved),
		errors.Is(err, domain.ErrPickedTooMany):
		return status.Error(codes.InvalidArgument, err.Error())
	case errors.Is(err, app.ErrNotFound), errors.Is(err, app.ErrUnknownStore):
		return status.Error(codes.NotFound, err.Error())
	case errors.Is(err, app.ErrConflict):
		return status.Error(codes.Aborted, err.Error())
	case errors.Is(err, context.Canceled):
		return status.Error(codes.Canceled, err.Error())
	case errors.Is(err, context.DeadlineExceeded):
		return status.Error(codes.DeadlineExceeded, err.Error())
	default:
		// Unexpected: log the details, but don't leak internals (SQL, stack) to the caller.
		s.log.Error("internal error", "err", err)
		return status.Error(codes.Internal, "internal error")
	}
}

// reservationResult labels a reservation attempt for the inventory_reservations_total metric.
func reservationResult(err error) string {
	switch {
	case err == nil:
		return "reserved"
	case errors.Is(err, domain.ErrInsufficientStock):
		return "insufficient_stock"
	case errors.Is(err, domain.ErrInvalidQuantity), errors.Is(err, domain.ErrEmptyReservation),
		errors.Is(err, domain.ErrDuplicateProduct), errors.Is(err, app.ErrUnknownStore):
		return "rejected"
	default:
		return "error"
	}
}

func parseLines(in []*inventoryv1.ReservationLine) ([]domain.ReservationLine, error) {
	lines := make([]domain.ReservationLine, 0, len(in))
	for _, l := range in {
		productID, err := parseID("product_id", l.GetProductId())
		if err != nil {
			return nil, err
		}
		lines = append(lines, domain.ReservationLine{ProductID: productID, Quantity: int(l.GetQuantity())})
	}
	return lines, nil
}

func parseID(field, value string) (uuid.UUID, error) {
	id, err := uuid.Parse(value)
	if err != nil {
		return uuid.Nil, status.Errorf(codes.InvalidArgument, "%s must be a UUID, got %q", field, value)
	}
	return id, nil
}

func toProto(r *domain.Reservation) *inventoryv1.Reservation {
	p := &inventoryv1.Reservation{
		ReservationId: r.ID.String(),
		OrderId:       r.OrderID.String(),
		StoreId:       r.StoreID.String(),
		Status:        statusToProto(r.Status),
		ExpiresAt:     timestamppb.New(r.ExpiresAt),
	}
	for _, l := range r.Lines {
		p.Lines = append(p.Lines, &inventoryv1.ReservationLine{ProductId: l.ProductID.String(), Quantity: int32(l.Quantity)})
	}
	return p
}

func statusToProto(s domain.ReservationStatus) inventoryv1.ReservationStatus {
	switch s {
	case domain.StatusPending:
		return inventoryv1.ReservationStatus_RESERVATION_STATUS_PENDING
	case domain.StatusCommitted:
		return inventoryv1.ReservationStatus_RESERVATION_STATUS_COMMITTED
	case domain.StatusReleased:
		return inventoryv1.ReservationStatus_RESERVATION_STATUS_RELEASED
	case domain.StatusExpired:
		return inventoryv1.ReservationStatus_RESERVATION_STATUS_EXPIRED
	}
	return inventoryv1.ReservationStatus_RESERVATION_STATUS_UNSPECIFIED
}
