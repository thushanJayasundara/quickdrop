package auth_test

import (
	"crypto/rand"
	"crypto/rsa"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	"github.com/golang-jwt/jwt/v5"

	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/adapters/in/auth"
	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/requestctx"
)

const issuer = "http://localhost:8081/realms/quickdrop"

var (
	key, _   = rsa.GenerateKey(rand.Reader, 2048)
	other, _ = rsa.GenerateKey(rand.Reader, 2048)
	verifier = auth.NewVerifier(func(*jwt.Token) (any, error) { return &key.PublicKey, nil }, issuer)
)

func token(t *testing.T, signer *rsa.PrivateKey, iss string, exp time.Time, roles ...string) string {
	t.Helper()
	list := make([]any, len(roles))
	for i, r := range roles {
		list[i] = r
	}
	s, err := jwt.NewWithClaims(jwt.SigningMethodRS256, jwt.MapClaims{
		"sub": "kc-user-1", "name": "Aino Courier", "iss": iss, "exp": exp.Unix(), "iat": time.Now().Unix(),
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
		{"valid", valid(t, "PICKER"), true},
		{"expired", token(t, key, issuer, time.Now().Add(-5*time.Minute), "PICKER"), false},
		{"other issuer", token(t, key, "http://evil.example/realms/quickdrop", time.Now().Add(time.Minute)), false},
		{"unknown key", token(t, other, issuer, time.Now().Add(time.Minute)), false},
		{"garbage", "not.a.token", false},
	}
	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			p, err := verifier.Verify(tc.token)
			if (err == nil) != tc.ok {
				t.Fatalf("err = %v, want ok=%v", err, tc.ok)
			}
			if tc.ok && (p.Subject != "kc-user-1" || p.Name != "Aino Courier" || !p.HasAny("PICKER")) {
				t.Fatalf("principal = %+v", p)
			}
		})
	}
}

func TestRequireRoles(t *testing.T) {
	var seenToken, seenSubject string
	next := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		seenToken = requestctx.BearerToken(r.Context())
		p, _ := requestctx.PrincipalFrom(r.Context())
		seenSubject = p.Subject
		w.WriteHeader(http.StatusNoContent)
	})
	h := verifier.RequireRoles("PICKER", "ADMIN")(next)
	picker := valid(t, "PICKER")

	tests := []struct {
		name   string
		header string
		want   int
	}{
		{"no token", "", http.StatusUnauthorized},
		{"not bearer", "Basic abc", http.StatusUnauthorized},
		{"bad token", "Bearer nope", http.StatusUnauthorized},
		{"wrong role", "Bearer " + valid(t, "CUSTOMER"), http.StatusForbidden},
		{"right role", "Bearer " + picker, http.StatusNoContent},
	}
	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			req := httptest.NewRequest(http.MethodGet, "/", nil)
			if tc.header != "" {
				req.Header.Set("Authorization", tc.header)
			}
			rec := httptest.NewRecorder()
			h.ServeHTTP(rec, req)
			if rec.Code != tc.want {
				t.Fatalf("status = %d, want %d", rec.Code, tc.want)
			}
		})
	}
	if seenToken != picker || seenSubject != "kc-user-1" {
		t.Fatalf("handler must get the token and the caller, got %q %q", seenToken, seenSubject)
	}
}
