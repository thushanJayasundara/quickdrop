.PHONY: test it lint

## test: unit tests with the race detector (no Docker)
test:
	go test -race ./...

## it: unit + integration tests (Docker needed)
it:
	go test -race -tags=integration ./...

## lint: formatting and vet
lint:
	gofmt -l . && go vet ./...
