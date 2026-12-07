// Package requestctx carries request-scoped values through context.Context: who the caller is
// and their bearer token. The auth middleware puts them in; the REST handlers read them.
// It has no dependencies, so every adapter can use it without depending on another adapter.
package requestctx

import (
	"context"
	"slices"
)

// Principal is the caller, taken from a verified token.
type Principal struct {
	Subject string   // Keycloak user id ("sub"); for a courier also the courier id
	Name    string   // display name from the token
	Roles   []string // realm roles, e.g. CUSTOMER, PICKER, COURIER, ADMIN
}

// HasAny reports whether the caller has at least one of the roles. No roles given = any caller.
func (p Principal) HasAny(roles ...string) bool {
	if len(roles) == 0 {
		return true
	}
	for _, r := range roles {
		if slices.Contains(p.Roles, r) {
			return true
		}
	}
	return false
}

type principalKey struct{}
type tokenKey struct{}

// WithPrincipal stores the caller in the context.
func WithPrincipal(ctx context.Context, p Principal) context.Context {
	return context.WithValue(ctx, principalKey{}, p)
}

// PrincipalFrom returns the caller stored by the auth middleware.
func PrincipalFrom(ctx context.Context) (Principal, bool) {
	p, ok := ctx.Value(principalKey{}).(Principal)
	return p, ok
}

// WithBearerToken returns a context that carries the caller's JWT.
func WithBearerToken(ctx context.Context, token string) context.Context {
	return context.WithValue(ctx, tokenKey{}, token)
}

// BearerToken returns the caller's JWT, or "" if there is none.
func BearerToken(ctx context.Context) string {
	t, _ := ctx.Value(tokenKey{}).(string)
	return t
}
