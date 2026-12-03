package auth

import (
	"context"
	"encoding/json"
	"net/http"
	"strings"

	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/metadata"
	"google.golang.org/grpc/status"
)

// RequireRoles returns HTTP middleware: 401 without a valid token, 403 without one of the roles.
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
			next.ServeHTTP(w, r.WithContext(WithPrincipal(r.Context(), p)))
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

// MethodRoles says which roles may call a gRPC method. Methods not listed need only a valid token.
type MethodRoles map[string][]string

// UnaryServerInterceptor checks the token on every gRPC call, the gRPC version of middleware.
// Health checks and reflection stay open, so Docker/Kubernetes and grpcurl's "list" still work.
func (v *Verifier) UnaryServerInterceptor(rules MethodRoles) grpc.UnaryServerInterceptor {
	return func(ctx context.Context, req any, info *grpc.UnaryServerInfo, handler grpc.UnaryHandler) (any, error) {
		if isPublic(info.FullMethod) {
			return handler(ctx, req)
		}
		md, _ := metadata.FromIncomingContext(ctx)
		values := md.Get("authorization") // gRPC metadata keys are lower-case
		if len(values) == 0 {
			return nil, status.Error(codes.Unauthenticated, "missing bearer token")
		}
		raw, ok := bearer(values[0])
		if !ok {
			return nil, status.Error(codes.Unauthenticated, "authorization must be 'Bearer <token>'")
		}
		p, err := v.Verify(raw)
		if err != nil {
			return nil, status.Error(codes.Unauthenticated, "invalid or expired token")
		}
		if roles := rules[info.FullMethod]; !p.HasAny(roles...) {
			return nil, status.Errorf(codes.PermissionDenied, "needs one of the roles: %s", strings.Join(roles, ", "))
		}
		return handler(WithPrincipal(ctx, p), req)
	}
}

func isPublic(method string) bool {
	return strings.HasPrefix(method, "/grpc.health.v1.Health/") ||
		strings.HasPrefix(method, "/grpc.reflection.")
}
