package auth

import (
	"encoding/json"
	"net/http"
	"strings"

	"github.com/thushanJayasundara/quickdrop/services/fulfillment-service/internal/requestctx"
)

// RequireRoles returns HTTP middleware: 401 without a valid token, 403 without one of the roles.
// It stores the caller (for the handlers) and the raw token (for the gRPC call to inventory,
// which checks the same token again) in the request context.
func (v *Verifier) RequireRoles(roles ...string) func(http.Handler) http.Handler {
	return func(next http.Handler) http.Handler {
		return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			raw, ok := bearer(r.Header.Get("Authorization"))
			if !ok {
				deny(w, http.StatusUnauthorized, "Unauthorized", "missing bearer token")
				return
			}
			p, err := v.Verify(raw)
			if err != nil {
				deny(w, http.StatusUnauthorized, "Unauthorized", "invalid or expired token")
				return
			}
			if !p.HasAny(roles...) {
				deny(w, http.StatusForbidden, "Forbidden", "needs one of the roles: "+strings.Join(roles, ", "))
				return
			}
			ctx := requestctx.WithBearerToken(requestctx.WithPrincipal(r.Context(), p), raw)
			next.ServeHTTP(w, r.WithContext(ctx))
		})
	}
}

func deny(w http.ResponseWriter, code int, title, detail string) {
	if code == http.StatusUnauthorized {
		w.Header().Set("WWW-Authenticate", `Bearer realm="quickdrop"`)
	}
	w.Header().Set("Content-Type", "application/problem+json")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(map[string]any{"title": title, "status": code, "detail": detail})
}
