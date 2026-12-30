# Go-only Agent Node and relay build and tests. There is no web console build.
BIN := bin/collab-node
RELAY_BIN := bin/collab-relay

.PHONY: build test vet gofmt smoke clean

build:
	mkdir -p bin
	cd node && go build -o ../$(BIN) ./cmd/collab-node
	cd node && go build -o ../$(RELAY_BIN) ./cmd/collab-relay

test: gofmt vet
	cd node && go test ./...

vet:
	cd node && go vet ./...

gofmt:
	@unformatted="$$(cd node && gofmt -l .)"; \
	if [ -n "$$unformatted" ]; then \
		echo "gofmt needed:"; echo "$$unformatted"; exit 1; \
	fi

# Run the deterministic fake-provider CLI, QR/file-pairing, smoke, and restart tests.
smoke: build
	cd node && go test -count=1 ./cmd/collab-node -run 'Test(CLIUsageErrorsAndRemovedFlags|QROfflineRequiresConfigAndWritesFreshLockedPairing|QRIncludesRelayEndpointAndFailsClosedOnMissingChannel|SingleBinarySmokeWithFakeProvider|SingleBinaryRestartResumesActiveWorkerWithoutToolReplay)'

clean:
	rm -f $(BIN) $(RELAY_BIN)
