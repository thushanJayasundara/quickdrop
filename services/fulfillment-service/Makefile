SHELL := /bin/bash
MODULE := github.com/thushanJayasundara/quickdrop/services/fulfillment-service
INVENTORY_PROTO := ../inventory-service/api/proto/inventory/v1/inventory.proto

.PHONY: proto proto-check test it run lint

## proto: copy inventory's contract and generate the Go client into gen/ (needs protoc + plugins)
proto:
	@mkdir -p api/proto/inventory/v1
	@{ echo "// COPY of services/inventory-service/api/proto/inventory/v1/inventory.proto (the owner)."; \
	   echo "// Do not edit here: change the original, then run \`make proto\` in this service."; \
	   echo "// Only go_package differs, so fulfillment generates its own client code."; \
	   sed 's#services/inventory-service/gen#services/fulfillment-service/gen#' $(INVENTORY_PROTO); \
	 } > api/proto/inventory/v1/inventory.proto
	protoc --proto_path=api/proto \
		--go_out=. --go_opt=module=$(MODULE) \
		--go-grpc_out=. --go-grpc_opt=module=$(MODULE) \
		api/proto/inventory/v1/inventory.proto

## proto-check: fail if the copy drifted from inventory's original (used in CI)
proto-check:
	@sed 's#services/inventory-service/gen#services/fulfillment-service/gen#' $(INVENTORY_PROTO) \
		| diff - <(tail -n +4 api/proto/inventory/v1/inventory.proto) \
		&& echo "inventory.proto copy is up to date"

## test: unit tests with the race detector (no Docker)
test:
	go test -race ./...

## it: unit + integration tests (Docker needed)
it:
	go test -race -tags=integration ./...

## run: start the service against the local docker-compose Postgres and inventory on :9088
run:
	go run ./cmd/fulfillment

## lint: formatting and vet
lint:
	gofmt -l . && go vet ./...
