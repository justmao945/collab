SHELL := /bin/bash
BIN := bin/collab-server

.PHONY: build server web test test-web test-server vet gofmt smoke clean

build: web server

web:
	cd web && npm ci --no-audit --no-fund && npm test && npm run build

server:
	mkdir -p bin
	cd server && go build -o ../$(BIN) ./cmd/collab-server

test: test-web test-server

test-web:
	cd web && npm ci --no-audit --no-fund && npm test && npm run build

vet:
	cd server && go vet ./...

gofmt:
	cd server && test -z "$$(gofmt -l .)" || { echo "gofmt needed:"; gofmt -l .; exit 1; }

test-server: gofmt vet
	cd server && go test ./...

smoke:
	cd server && go test ./cmd/collab-server -run TestSingleBinarySmokeWithFakeProvider -v

clean:
	rm -rf bin
