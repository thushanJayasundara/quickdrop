// Package requestctx carries request-scoped values (the caller's bearer token) through
// context.Context, from the inbound adapters (REST, F4) to the outbound ones (gRPC client).
// It sits outside both so neither adapter depends on the other.
package requestctx

import "context"

type tokenKey struct{}

// WithBearerToken returns a context that carries the caller's JWT.
func WithBearerToken(ctx context.Context, token string) context.Context {
	return context.WithValue(ctx, tokenKey{}, token)
}

// BearerToken returns the caller's JWT, or "" if there is none.
func BearerToken(ctx context.Context) string {
	t, _ := ctx.Value(tokenKey{}).(string)
	return t
}
