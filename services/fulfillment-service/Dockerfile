# Stage 1: compile a static Go binary (no C libraries needed at runtime)
FROM golang:1.26-alpine AS build
WORKDIR /src
COPY go.mod go.sum ./
RUN go mod download
COPY . .
RUN CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o /out/fulfillment ./cmd/fulfillment

# Stage 2: distroless = only the binary, no shell, no package manager. Tiny attack surface.
# Health checks are done by the platform via GET /healthz.
FROM gcr.io/distroless/static-debian12:nonroot
COPY --from=build /out/fulfillment /fulfillment
EXPOSE 8089
USER nonroot:nonroot
ENTRYPOINT ["/fulfillment"]
