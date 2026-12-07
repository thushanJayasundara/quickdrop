// Package inventoryclient is the outbound gRPC adapter: it implements app.Stock by calling
// inventory-service. All network concerns live here, so the use cases stay plain Go:
//
//   - a deadline on every attempt, so a slow inventory cannot hang a checkout
//   - retries with backoff on temporary failures only; safe because every inventory call is
//     idempotent per order id (a retried ReserveStock returns the existing reservation)
//   - gRPC status codes translated into the app's errors
//   - the caller's JWT passed on, so inventory still checks who is asking
package inventoryclient

import (
	"context"
	"errors"
	"fmt"
	"math/rand/v2"
	"time"

	"github.com/google/uuid"
	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/credentials/insecure"
	"google.golang.org/grpc/metadata"
	"google.golang.org/grpc/status"

	inventoryv1 "github.com/thushanJayasundara/quickdrop/services/fulfillment-service/gen/inventory/v1"
	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/app"
	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/requestctx"
)

// Config tunes the client. Zero values get sensible defaults.
type Config struct {
	Timeout  time.Duration // per attempt (default 2s)
	Attempts int           // including the first try (default 3)
	Backoff  time.Duration // wait before the 2nd attempt, doubled each time (default 100ms)
}

func (c Config) withDefaults() Config {
	if c.Timeout <= 0 {
		c.Timeout = 2 * time.Second
	}
	if c.Attempts <= 0 {
		c.Attempts = 3
	}
	if c.Backoff <= 0 {
		c.Backoff = 100 * time.Millisecond
	}
	return c
}

// Client implements app.Stock over gRPC.
type Client struct {
	api  inventoryv1.InventoryServiceClient
	conn *grpc.ClientConn
	cfg  Config
}

var _ app.Stock = (*Client)(nil)

// Dial creates a client for addr ("inventory-service:9088"). The connection is lazy:
// nothing is dialled until the first call, so fulfillment can start before inventory.
// Plain text inside the cluster for now; mTLS between services is the production step.
// extra options are for tests (an in-memory dialer).
func Dial(addr string, cfg Config, extra ...grpc.DialOption) (*Client, error) {
	opts := append([]grpc.DialOption{
		grpc.WithTransportCredentials(insecure.NewCredentials()),
		grpc.WithUnaryInterceptor(forwardToken),
	}, extra...)
	conn, err := grpc.NewClient(addr, opts...)
	if err != nil {
		return nil, fmt.Errorf("inventory client: %w", err)
	}
	return &Client{api: inventoryv1.NewInventoryServiceClient(conn), conn: conn, cfg: cfg.withDefaults()}, nil
}

// Close releases the connection.
func (c *Client) Close() error { return c.conn.Close() }

// Reserve holds every line or none.
func (c *Client) Reserve(ctx context.Context, orderID, storeID uuid.UUID, lines []app.StockLine) error {
	req := &inventoryv1.ReserveStockRequest{OrderId: orderID.String(), StoreId: storeID.String(), Lines: toProto(lines)}
	err := c.call(ctx, func(ctx context.Context) error {
		_, err := c.api.ReserveStock(ctx, req)
		return err
	})
	if status.Code(err) == codes.FailedPrecondition {
		return fmt.Errorf("%w: %s", app.ErrOutOfStock, status.Convert(err).Message())
	}
	return translate(err)
}

// Commit takes the picked items off the shelf; the short-picked rest goes back on sale.
func (c *Client) Commit(ctx context.Context, orderID uuid.UUID, picked []app.StockLine) error {
	req := &inventoryv1.CommitReservationRequest{OrderId: orderID.String(), Picked: toProto(picked)}
	err := c.call(ctx, func(ctx context.Context) error {
		_, err := c.api.CommitReservation(ctx, req)
		return err
	})
	switch status.Code(err) {
	case codes.FailedPrecondition, codes.NotFound:
		return fmt.Errorf("%w: %s", app.ErrReservationLost, status.Convert(err).Message())
	}
	return translate(err)
}

// Release gives the whole reservation back. A reservation that does not exist (the reserve
// never reached inventory) or has already expired counts as released.
func (c *Client) Release(ctx context.Context, orderID uuid.UUID) error {
	req := &inventoryv1.ReleaseReservationRequest{OrderId: orderID.String()}
	err := c.call(ctx, func(ctx context.Context) error {
		_, err := c.api.ReleaseReservation(ctx, req)
		return err
	})
	if status.Code(err) == codes.NotFound {
		return nil
	}
	return translate(err)
}

// call runs one RPC with a deadline per attempt and retries temporary failures.
func (c *Client) call(ctx context.Context, rpc func(context.Context) error) error {
	var err error
	for attempt := 1; ; attempt++ {
		attemptCtx, cancel := context.WithTimeout(ctx, c.cfg.Timeout)
		err = rpc(attemptCtx)
		cancel()
		if err == nil || !retryable(err) || attempt >= c.cfg.Attempts || ctx.Err() != nil {
			return err
		}
		// Exponential backoff with jitter: 100ms, 200ms ... each +-50%, so many fulfillment
		// instances do not all hit a recovering inventory at the same instant.
		wait := c.cfg.Backoff << (attempt - 1)
		wait = wait/2 + time.Duration(rand.Int64N(int64(wait)))
		select {
		case <-time.After(wait):
		case <-ctx.Done():
			return err
		}
	}
}

// retryable: only failures where trying again can help. FAILED_PRECONDITION (no stock) or
// INVALID_ARGUMENT would fail the same way every time.
func retryable(err error) bool {
	switch status.Code(err) {
	case codes.Unavailable, // inventory restarting or unreachable
		codes.DeadlineExceeded, // this attempt was too slow
		codes.Aborted,          // lost a race inside inventory; the retry sees the winner's result
		codes.ResourceExhausted:
		return true
	}
	return false
}

// translate turns what is left after the method-specific cases into app errors.
func translate(err error) error {
	if err == nil {
		return nil
	}
	switch status.Code(err) {
	case codes.Unavailable, codes.DeadlineExceeded, codes.Aborted, codes.ResourceExhausted:
		return fmt.Errorf("%w: %s", app.ErrStockUnavailable, status.Convert(err).Message())
	case codes.Canceled:
		return context.Canceled
	}
	return fmt.Errorf("inventory: %w", errors.New(status.Convert(err).Message()))
}

// forwardToken copies the caller's JWT into the outgoing gRPC metadata.
func forwardToken(ctx context.Context, method string, req, reply any, cc *grpc.ClientConn,
	invoker grpc.UnaryInvoker, opts ...grpc.CallOption) error {
	if token := requestctx.BearerToken(ctx); token != "" {
		ctx = metadata.AppendToOutgoingContext(ctx, "authorization", "Bearer "+token)
	}
	return invoker(ctx, method, req, reply, cc, opts...)
}

func toProto(lines []app.StockLine) []*inventoryv1.ReservationLine {
	out := make([]*inventoryv1.ReservationLine, 0, len(lines))
	for _, l := range lines {
		out = append(out, &inventoryv1.ReservationLine{ProductId: l.ProductID.String(), Quantity: int32(l.Quantity)})
	}
	return out
}
