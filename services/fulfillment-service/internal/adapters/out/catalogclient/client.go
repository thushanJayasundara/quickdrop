// Package catalogclient is the outbound gRPC adapter that implements app.Catalog by calling
// catalog-service GetPrices. Same shape as inventoryclient:
//
//   - a deadline on every attempt, so a slow catalog cannot hang a checkout
//   - retries with backoff on temporary failures (GetPrices only reads, so retrying is always safe)
//   - gRPC status codes translated into the app's errors
//   - the caller's JWT passed on, so catalog still checks who is asking
//
// Copied rather than shared with inventoryclient: no shared libraries (golden rule 8), and the
// two clients may change for different reasons.
package catalogclient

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

	catalogv1 "github.com/thushanJayasundara/quickdrop/services/fulfillment-service/gen/catalog/v1"
	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/app"
	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/requestctx"
)

// Config tunes the client. Zero values get sensible defaults.
type Config struct {
	Timeout  time.Duration // per attempt (default 1s: a price lookup is one indexed read)
	Attempts int           // including the first try (default 3)
	Backoff  time.Duration // wait before the 2nd attempt, doubled each time (default 100ms)
}

func (c Config) withDefaults() Config {
	if c.Timeout <= 0 {
		c.Timeout = time.Second
	}
	if c.Attempts <= 0 {
		c.Attempts = 3
	}
	if c.Backoff <= 0 {
		c.Backoff = 100 * time.Millisecond
	}
	return c
}

// Client implements app.Catalog over gRPC.
type Client struct {
	api  catalogv1.CatalogServiceClient
	conn *grpc.ClientConn
	cfg  Config
}

var _ app.Catalog = (*Client)(nil)

// Dial creates a client for addr ("catalog-service:9086"). The connection is lazy, so
// fulfillment can start before catalog. extra options are for tests (an in-memory dialer).
func Dial(addr string, cfg Config, extra ...grpc.DialOption) (*Client, error) {
	opts := append([]grpc.DialOption{
		grpc.WithTransportCredentials(insecure.NewCredentials()),
		grpc.WithUnaryInterceptor(forwardToken),
	}, extra...)
	conn, err := grpc.NewClient(addr, opts...)
	if err != nil {
		return nil, fmt.Errorf("catalog client: %w", err)
	}
	return &Client{api: catalogv1.NewCatalogServiceClient(conn), conn: conn, cfg: cfg.withDefaults()}, nil
}

// Close releases the connection.
func (c *Client) Close() error { return c.conn.Close() }

// Prices asks catalog for the current prices. Products the store does not sell are left out.
func (c *Client) Prices(ctx context.Context, storeID uuid.UUID, productIDs []uuid.UUID) (map[uuid.UUID]app.Price, error) {
	out := make(map[uuid.UUID]app.Price, len(productIDs))
	if len(productIDs) == 0 {
		return out, nil // nothing to ask; the domain rejects an empty cart anyway
	}
	req := &catalogv1.GetPricesRequest{StoreId: storeID.String()}
	for _, id := range productIDs {
		req.ProductIds = append(req.ProductIds, id.String())
	}

	var resp *catalogv1.GetPricesResponse
	err := c.call(ctx, func(ctx context.Context) error {
		var err error
		resp, err = c.api.GetPrices(ctx, req)
		return err
	})
	if err != nil {
		return nil, translate(err)
	}
	for _, p := range resp.GetPrices() {
		id, err := uuid.Parse(p.GetProductId())
		if err != nil {
			return nil, fmt.Errorf("catalog sent a bad product id %q: %w", p.GetProductId(), err)
		}
		out[id] = app.Price{ProductID: id, Name: p.GetName(), UnitPriceCents: p.GetPriceCents()}
	}
	return out, nil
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
		// Exponential backoff with jitter (+-50 %), so many instances do not retry in step.
		wait := c.cfg.Backoff << (attempt - 1)
		wait = wait/2 + time.Duration(rand.Int64N(int64(wait)))
		select {
		case <-time.After(wait):
		case <-ctx.Done():
			return err
		}
	}
}

// retryable: only failures where trying again can help.
func retryable(err error) bool {
	switch status.Code(err) {
	case codes.Unavailable, codes.DeadlineExceeded, codes.Aborted, codes.ResourceExhausted:
		return true
	}
	return false
}

// translate turns gRPC errors into app errors.
func translate(err error) error {
	switch status.Code(err) {
	case codes.Unavailable, codes.DeadlineExceeded, codes.Aborted, codes.ResourceExhausted:
		return fmt.Errorf("%w: %s", app.ErrPricesUnavailable, status.Convert(err).Message())
	case codes.Canceled:
		return context.Canceled
	}
	return fmt.Errorf("catalog: %w", errors.New(status.Convert(err).Message()))
}

// forwardToken copies the caller's JWT into the outgoing gRPC metadata.
func forwardToken(ctx context.Context, method string, req, reply any, cc *grpc.ClientConn,
	invoker grpc.UnaryInvoker, opts ...grpc.CallOption) error {
	if token := requestctx.BearerToken(ctx); token != "" {
		ctx = metadata.AppendToOutgoingContext(ctx, "authorization", "Bearer "+token)
	}
	return invoker(ctx, method, req, reply, cc, opts...)
}
