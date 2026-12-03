MODULE := github.com/thushanJayasundara/quickdrop/services/inventory-service

.PHONY: proto test it run lint

## proto: generate Go code from api/proto into gen/ (needs protoc, protoc-gen-go, protoc-gen-go-grpc)
proto:
	protoc --proto_path=api/proto \
		--go_out=. --go_opt=module=$(MODULE) \
		--go-grpc_out=. --go-grpc_opt=module=$(MODULE) \
		api/proto/inventory/v1/inventory.proto

## test: unit tests with the race detector (no Docker)
test:
	go test -race ./...

## it: unit + integration tests (Docker needed)
it:
	go test -race -tags=integration ./...

## run: start the service against the local docker-compose Postgres
run:
	go run ./cmd/inventory

## lint: formatting and vet
lint:
	gofmt -l . && go vet ./...
