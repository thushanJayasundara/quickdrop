# user-service

Profiles, delivery addresses and staff workplace links. Java 21, Spring Boot 3, hexagonal architecture.
Identity (login, passwords, roles) lives in Keycloak; this service is linked by the JWT `sub` claim.

## Layout

```
domain/                    UserProfile (aggregate root), Address, Role: all business rules, no framework code
application/port/in/       ManageProfileUseCase: what the service can do
application/port/out/      ProfileRepository: what it needs from storage
application/service/       ProfileService: use case flow + permission checks
adapter/in/web/            REST controller, DTOs, RFC 9457 error responses
adapter/out/persistence/   JPA entities, Flyway schema, auditing
config/                    Spring wiring, transactions, security, OpenAPI
```

## API

| Method | Path | Who | Success |
|---|---|---|---|
| GET | `/api/users/me` | any user | 200 (profile created on first call) |
| PUT | `/api/users/me` | any user | 200 |
| POST | `/api/users/me/addresses` | any user | 201 + `Location` |
| GET | `/api/users/me/addresses/{id}` | owner | 200 |
| PUT | `/api/users/me/addresses/{id}/default` | owner | 200 |
| DELETE | `/api/users/me/addresses/{id}` | owner | 204 |
| GET | `/api/users/{id}` | self or ADMIN | 200 |
| PUT | `/api/users/{id}/workplace` | ADMIN | 200 |

Errors: 400 invalid request shape · 401 missing/invalid token · 403 not allowed · 404 not found · 409 concurrent update · 422 business rule.

Swagger UI: http://localhost:8082/swagger-ui.html (use **Authorize** with a Keycloak token).

## Design notes

- **Aggregate versioning:** any change to the profile or its addresses bumps the profile's `version`, so parallel requests cannot break the "max 5 addresses" rule (409 instead).
- **Auditing:** `created_by` / `updated_by` / `updated_at` via Spring Data auditing; the value is the Keycloak user id, or `system` for background work.
- **Hard delete for addresses:** personal data (GDPR); orders keep their own snapshot of the delivery address.
- **Other users' addresses return 404, not 403**, so ids cannot be probed.

## Run and test

```bash
docker compose -f ../../infra/docker-compose.yml up -d   # Postgres + Keycloak
mvn spring-boot:run                                       # http://localhost:8082

mvn test     # unit + architecture tests, no Docker needed
mvn verify   # + integration tests with Testcontainers (Docker needed)
```
