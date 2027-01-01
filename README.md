# Collab

A native Android app for running coding agents on your own computer, with durable background tasks, project-aware context, and multi-node LAN or relay pairing. The Go Node runs native Workers with frozen skills, optional MCP servers, todo/vision/web tools, atomic multi-file edits, and bounded provider retries; the app's Director adds phone-local memory (Room FTS), scheduled tasks, and a typed tool surface (todo/task/project/memory/schedule/agent/web).

## Features

- **Android app** — Director chat; child agents in `small`/`good`/`slow` tiers running on the builtin or omp executor; multi-node pairing with LAN-first routing and relay fallback; Tasks screen with Schedules; phone-local memory (Room FTS); context usage and provider quota.
- **Node** — native Workers and omp Workers; frozen skills; MCP servers; todo/vision/web tools; atomic multi-file edits; JSONL durability and recovery; sealed WebSocket channel.
- **Relay** — content-blind public relay for off-LAN phones; stores nothing and never interprets sealed frames.

## Build & test

```bash
make build        # -> bin/collab-node and bin/collab-relay
make test         # gofmt, vet, go test ./...
make smoke        # fake-provider CLI/QR/smoke/restart tests
cd node && go test ./... && go vet ./...
```

## Get started

1. Read [docs/readme.md](docs/readme.md) for install, configuration, pairing, Android setup, and security (Chinese).
2. Build and start the Node: `make build`, then `./bin/collab-node serve`; stop it and edit `<dataDir>/config.json` offline after the first run.
3. Pair the Android app by scanning the QR from `./bin/collab-node qr`; configure `collab-relay` when the phone is off the Node LAN.

## Docs

- [docs/readme.md](docs/readme.md) — install & configuration guide (Chinese): build, `config.json`, pairing, Android setup, security.
- [docs/node-api.md](docs/node-api.md) — exact config/CLI, pairing, sealed channel, routes, WorkerSummary, recovery.
- [docs/channel-relay.md](docs/channel-relay.md) — sealed channel/relay protocol, QR v2, limits, close codes.
- [docs/omp-executor.md](docs/omp-executor.md) — omp Worker launch, RPC event mapping, recovery, security.
- [docs/architecture.md](docs/architecture.md) — components, ownership, Android boundary, security limits.
- [docs/node-agent-loop.md](docs/node-agent-loop.md) — Node Worker lifecycle, skills/MCP, todo/retry, context/compaction, JSONL recovery, known limits.
- [docs/node-agent-tools.md](docs/node-agent-tools.md) — native tools, provider retries/failure classes, web config, compaction budget, stats/prices, vision catalog.
- [docs/director-agent-context.md](docs/director-agent-context.md) — Android Director prompt, context store, compaction, recovery, known limits.
- [AGENTS.md](AGENTS.md) — contributor rules and commands.
