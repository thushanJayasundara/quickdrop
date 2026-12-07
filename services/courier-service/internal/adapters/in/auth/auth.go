// Package auth checks Keycloak JWTs for the inbound REST adapter.
//
// Copied from fulfillment-service (no shared libraries). Every service validates the token itself
// with Keycloak's public keys (JWKS). No call to Keycloak per request, no blind trust.
package auth

import (
	"context"
	"errors"
	"fmt"
	"strings"
	"time"

	"github.com/MicahParks/keyfunc/v3"
	"github.com/golang-jwt/jwt/v5"

	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/requestctx"
)

// ErrUnauthenticated means the token is missing or invalid (expired, wrong signature, wrong issuer).
var ErrUnauthenticated = errors.New("missing or invalid token")

// Principal is the caller; defined in requestctx so handlers need not import this package.
type Principal = requestctx.Principal

// Verifier validates tokens: RS256 signature, expiry and issuer.
type Verifier struct {
	keys   jwt.Keyfunc
	issuer string
}

// NewVerifier builds a verifier from any key source. Tests pass a static test key.
func NewVerifier(keys jwt.Keyfunc, issuer string) *Verifier {
	return &Verifier{keys: keys, issuer: issuer}
}

// NewKeycloakVerifier downloads Keycloak's public keys and refreshes them in the background.
// jwksURL and issuer differ in Docker: keys come from http://keycloak:8080/..., but tokens
// say iss = http://localhost:8081/... because that is where the browser logged in.
func NewKeycloakVerifier(ctx context.Context, jwksURL, issuer string) (*Verifier, error) {
	jwks, err := keyfunc.NewDefaultCtx(ctx, []string{jwksURL})
	if err != nil {
		return nil, fmt.Errorf("load keycloak keys from %s: %w", jwksURL, err)
	}
	return NewVerifier(jwks.Keyfunc, issuer), nil
}

// Verify checks a raw token (without "Bearer ") and returns who it belongs to.
func (v *Verifier) Verify(raw string) (Principal, error) {
	claims := jwt.MapClaims{}
	_, err := jwt.ParseWithClaims(raw, claims, v.keys,
		jwt.WithValidMethods([]string{"RS256"}), // never accept "none" or HMAC tricks
		jwt.WithIssuer(v.issuer),
		jwt.WithExpirationRequired(),
		jwt.WithLeeway(30*time.Second),
	)
	if err != nil {
		return Principal{}, fmt.Errorf("%w: %v", ErrUnauthenticated, err)
	}
	sub, _ := claims.GetSubject()
	return Principal{Subject: sub, Name: displayName(claims), Roles: realmRoles(claims)}, nil
}

// displayName is what the ops map shows for a courier: "name", else "preferred_username".
func displayName(claims jwt.MapClaims) string {
	for _, k := range []string{"name", "preferred_username"} {
		if s, ok := claims[k].(string); ok && s != "" {
			return s
		}
	}
	return ""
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
