package auth_test

import (
	"context"
	"crypto/rand"
	"crypto/rsa"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	"github.com/golang-jwt/jwt/v5"
	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/metadata"
	"google.golang.org/grpc/status"

	"github.com/thushanJayasundara/quickdrop/services/inventory-service/internal/adapters/in/auth"
)

const issuer = "http://localhost:8081/realms/quickdrop"

var (
	key, _   = rsa.GenerateKey(rand.Reader, 2048)
	other, _ = rsa.GenerateKey(rand.Reader, 2048)
	verifier = auth.NewVerifier(func(*jwt.Token) (any, error) { return &key.PublicKey, nil }, issuer)
)

// token signs a Keycloak-shaped token with the test key, like user-service's TestJwts.
func token(t *testing.T, signer *rsa.PrivateKey, iss string, exp time.Time, roles ...string) string {
	t.Helper()
	list := make([]any, len(roles))
	for i, r := range roles {
		list[i] = r
	}
	s, err := jwt.NewWithClaims(jwt.SigningMethodRS256, jwt.MapClaims{
		"sub": "kc-user-1", "iss": iss, "exp": exp.Unix(), "iat": time.Now().Unix(),
		"realm_access": map[string]any{"roles": list},
	}).SignedString(signer)
	if err != nil {
		t.Fatal(err)
	}
	return s
}

func valid(t *testing.T, roles ...string) string {
	return token(t, key, issuer, time.Now().Add(5*time.Minute), roles...)
}

func TestVerify(t *testing.T) {
	tests := []struct {
		name  string
		token string
		ok    bool
	}{
		{"valid", valid(t, "ADMIN"), true},
		{"expired", token(t, key, issuer, time.Now().Add(-5*time.Minute), "ADMIN"), false},
		{"other issuer", token(t, key, "http://evil.example/realms/quickdrop", time.Now().Add(time.Minute), "ADMIN"), false},
		{"signed with an unknown key", token(t, other, issuer, time.Now().Add(time.Minute), "ADMIN"), false},
		{"garbage", "not.a.token", false},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			p, err := verifier.Verify(tt.token)
			if (err == nil) != tt.ok {
				t.Fatalf("err = %v, want ok=%v", err, tt.ok)
			}
			if tt.ok && (p.Subject != "kc-user-1" || !p.HasAny("ADMIN")) {
				t.Errorf("principal = %+v", p)
			}
		})
	}
}

func TestHTTPMiddleware(t *testing.T) {
	var seen auth.Principal
	protected := verifier.RequireRoles("ADMIN")(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		seen, _ = auth.FromContext(r.Context())
		w.WriteHeader(http.StatusNoContent)
	}))
	tests := []struct {
		name   string
		header string
		want   int
	}{
		{"no token", "", http.StatusUnauthorized},
		{"not bearer", "Basic abc", http.StatusUnauthorized},
		{"expired", "Bearer " + token(t, key, issuer, time.Now().Add(-time.Hour), "ADMIN"), http.StatusUnauthorized},
		{"wrong role", "Bearer " + valid(t, "CUSTOMER"), http.StatusForbidden},
		{"admin", "Bearer " + valid(t, "CUSTOMER", "ADMIN"), http.StatusNoContent},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			req := httptest.NewRequest(http.MethodPost, "/x", nil)
			if tt.header != "" {
				req.Header.Set("Authorization", tt.header)
			}
			rec := httptest.NewRecorder()
			protected.ServeHTTP(rec, req)
			if rec.Code != tt.want {
				t.Errorf("status = %d, want %d (%s)", rec.Code, tt.want, rec.Body)
			}
		})
	}
	if seen.Subject != "kc-user-1" {
		t.Errorf("handler did not get the principal in its context: %+v", seen)
	}
}

func TestGRPCInterceptor(t *testing.T) {
	icpt := verifier.UnaryServerInterceptor(auth.MethodRoles{"/inventory.v1.InventoryService/ReceiveStock": {"ADMIN"}})
	ok := func(context.Context, any) (any, error) { return "done", nil }
	call := func(method, tok string) codes.Code {
		ctx := context.Background()
		if tok != "" {
			ctx = metadata.NewIncomingContext(ctx, metadata.Pairs("authorization", "Bearer "+tok))
		}
		_, err := icpt(ctx, nil, &grpc.UnaryServerInfo{FullMethod: method}, ok)
		return status.Code(err)
	}

	tests := []struct {
		name, method, token string
		want                codes.Code
	}{
		{"health is public", "/grpc.health.v1.Health/Check", "", codes.OK},
		{"no token", "/inventory.v1.InventoryService/ReserveStock", "", codes.Unauthenticated},
		{"any valid user may reserve", "/inventory.v1.InventoryService/ReserveStock", valid(t, "CUSTOMER"), codes.OK},
		{"customer may not receive stock", "/inventory.v1.InventoryService/ReceiveStock", valid(t, "CUSTOMER"), codes.PermissionDenied},
		{"admin may receive stock", "/inventory.v1.InventoryService/ReceiveStock", valid(t, "ADMIN"), codes.OK},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			if got := call(tt.method, tt.token); got != tt.want {
				t.Errorf("code = %v, want %v", got, tt.want)
			}
		})
	}
}
