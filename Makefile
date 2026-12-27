# Go-only Agent Node build and tests. There is no web console build.
BIN := bin/collab-node

.PHONY: build test vet gofmt smoke clean

build:
	mkdir -p bin
	cd node && go build -o ../$(BIN) ./cmd/collab-node

test: gofmt vet
	cd node && go test ./...

vet:
	cd node && go vet ./...

gofmt:
	@unformatted="$$(cd node && gofmt -l .)"; \
	if [ -n "$$unformatted" ]; then \
		echo "gofmt needed:"; echo "$$unformatted"; exit 1; \
	fi

# Run the fake-provider single-binary smoke, CLI/QR, local control socket,
# restart, and pairing/CRUD tests.
smoke: build
	cd node && go test -count=1 ./cmd/collab-node -run 'Test(CLIUsageAndErrors|QRWithoutRunningNode|ServeAndQRProcessLifecycle|SingleBinarySmokeWithFakeProvider|SingleBinaryRestartResumesActiveWorkerWithoutToolReplay|TerminalPairingOutputPairAndDeviceCRUD)'

clean:
	rm -f $(BIN)
