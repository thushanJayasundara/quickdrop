# 0004: Keycloak + BFF gateway + JWT validated in every service

**Status:** accepted

## Context
Options considered:
- **A. Own auth-service** issuing JWTs. Most code, and handwritten auth is where security bugs live.
- **B. Keycloak + backend-for-frontend (BFF).** Keycloak handles identity; a Spring Security gateway does the login and keeps tokens on the server.
- **C. Keycloak with tokens stored in the browser.** Simple, but tokens can be stolen by XSS.
- Opaque tokens with introspection or shared sessions were rejected: they turn the auth server or session store into a bottleneck for every request across services in three languages.

## Decision
Option B.
- Keycloak realm `quickdrop` owns users, passwords and roles (`CUSTOMER`, `VENUE`, `PICKER`, `COURIER`, `ADMIN`).
- `bff-gateway` (Spring Security OAuth2 Client, authorization code + PKCE) gives the browser only an HttpOnly session cookie and adds the access token to downstream requests.
- Every service validates the JWT itself using Keycloak's JWKS: Spring resource server (Java), `ktor-server-auth-jwt` (Kotlin), `golang-jwt` + `keyfunc` (Go).
- `user-service` stores profile data, linked by the JWT `sub` claim.

## Consequences
- Tokens never reach the browser.
- No per-request call to Keycloak; services stay independent.
- JWTs cannot be revoked instantly, so access tokens are short-lived (5 minutes).
- Next step for production: mTLS between services.
