// Package auth checks Keycloak JWTs for the inbound adapters (gRPC and HTTP).
//
// Same model as user-service: every service validates the token itself with Keycloak's public
// keys (JWKS), so there is no call to Keycloak per request and no service trusts another blindly.
package auth

import (
	"context"
	"errors"
	"fmt"
	"slices"
	"strings"
	"time"

	"github.com/MicahParks/keyfunc/v3"
	"github.com/golang-jwt/jwt/v5"
)

// ErrUnauthenticated means the token is missing or invalid (expired, wrong signature, wrong issuer).
var ErrUnauthenticated = errors.New("missing or invalid token")

// Principal is the caller, taken from a valid token.
type Principal struct {
	Subject string   // Keycloak user id ("sub"), the same id user-service and the audit columns use
	Roles   []string // realm roles, e.g. ADMIN, PICKER, CUSTOMER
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

// Verifier validates tokens: RS256 signature, expiry and issuer.
type Verifier struct {
	keys   jwt.Keyfunc
	issuer string
}

// NewVerifier builds a verifier from any key source. Tests pass a static test key.
func NewVerifier(keys jwt.Keyfunc, issuer string) *Verifier {
	return &Verifier{keys: keys, issuer: issuer}
}

// NewKeycloakVerifier downloads Keycloak's public keys from jwksURL and refreshes them in the
// background, so key rotation in Keycloak needs no restart here.
//
// jwksURL and issuer differ in Docker: keys come from http://keycloak:8080/..., but tokens say
// iss = http://localhost:8081/... because that is where the browser logged in.
func NewKeycloakVerifier(ctx context.Context, jwksURL, issuer string) (*Verifier, error) {
	jwks, err := keyfunc.NewDefaultCtx(ctx, []string{jwksURL})
	if err != nil {
		return nil, fmt.Errorf("load keycloak keys from %s: %w", jwksURL, err)
	}
	return NewVerifier(jwks.Keyfunc, issuer), nil
}

// Verify checks a raw token (without the "Bearer " prefix) and returns who it belongs to.
func (v *Verifier) Verify(raw string) (Principal, error) {
	claims := jwt.MapClaims{}
	_, err := jwt.ParseWithClaims(raw, claims, v.keys,
		jwt.WithValidMethods([]string{"RS256"}), // never accept "none" or HMAC tricks
		jwt.WithIssuer(v.issuer),
		jwt.WithExpirationRequired(),
		jwt.WithLeeway(30*time.Second), // small clock differences between machines
	)
	if err != nil {
		return Principal{}, fmt.Errorf("%w: %v", ErrUnauthenticated, err)
	}
	sub, _ := claims.GetSubject()
	return Principal{Subject: sub, Roles: realmRoles(claims)}, nil
}

// realmRoles reads Keycloak's {"realm_access": {"roles": [...]}}.
func realmRoles(claims jwt.MapClaims) []string {
	access, ok := claims["realm_access"].(map[string]any)
	if !ok {
		return nil
	}
	list, ok := access["roles"].([]any)
	if !ok {
		return nil
	}
	roles := make([]string, 0, len(list))
	for _, r := range list {
		if s, ok := r.(string); ok {
			roles = append(roles, s)
		}
	}
	return roles
}

// bearer extracts the token from an "Authorization: Bearer xxx" value.
func bearer(header string) (string, bool) {
	const prefix = "bearer "
	if len(header) <= len(prefix) || !strings.EqualFold(header[:len(prefix)], prefix) {
		return "", false
	}
	return strings.TrimSpace(header[len(prefix):]), true
}

type ctxKey struct{}

// WithPrincipal stores the caller in the request context.
func WithPrincipal(ctx context.Context, p Principal) context.Context {
	return context.WithValue(ctx, ctxKey{}, p)
}

// FromContext returns the caller stored by the middleware or interceptor.
func FromContext(ctx context.Context) (Principal, bool) {
	p, ok := ctx.Value(ctxKey{}).(Principal)
	return p, ok
}
