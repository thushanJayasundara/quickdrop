# 0007: One monorepo with independent services

**Status:** accepted

## Context
Polyrepo (one repo per service) and monorepo are both common in industry. This project has eleven services, a frontend and shared infrastructure.

## Decision
One repository. Independence is kept by:
- Each service has its own build (Maven / Gradle / Go modules), Dockerfile, tests and version.
- No shared code between services.
- GitHub Actions workflows use path filters, so a change in one service only builds and tests that service.

## Consequences
- One clone, one `docker compose up`, one link for reviewers.
- Changing an event contract across services is one pull request.
- Any service could move to its own repository without code changes.
