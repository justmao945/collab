# Collab

A native Android app for running coding agents on your own computer, with durable background tasks, project-aware context, and multi-node LAN or relay pairing. The Go Node runs native Workers with frozen skills, optional MCP servers, todo/vision/web tools, atomic multi-file edits, and bounded provider retries; the app's Director adds phone-local memory, scheduled tasks, and an approval gate.

Prerequisites: Go 1.26+ and the existing Android Gradle project in `app/`; never make live billable provider calls in tests/checks (use deterministic fakes).

```bash
make build        # -> bin/collab-node and bin/collab-relay
make test         # gofmt, vet, go test ./...
make smoke        # fake-provider CLI/QR/smoke/restart tests
cd node && go test ./... && go vet ./...
```

## Quickstart

1. Start Node once: `./bin/collab-node serve` (default dataDir is `$XDG_DATA_HOME/collab` or `~/.local/share/collab`; pass `-dataDir DIR` consistently to override).
2. Stop Node, edit `<dataDir>/config.json` offline, then restart. Minimal example (replace keys; empty/missing means unconfigured; optional `"omp"`, `"agents"`, `"mcp"`, `"web"`, and `"relay"` blocks configure omp Workers, per-tier native/omp model and effort/thinking overrides, MCP servers/tier allowlists, optional web fetch/search, and a public relay):

   ```json
   {
     "version": 1,
     "nodeId": "stable-uuid",
     "nodeName": "studio-linux",
     "listen": "0.0.0.0:7443",
     "projects": [{"id": "default", "root": "/home/alice/Collab"}],
     "providerKeys": {"opencode-go": "fake-key-a", "kimi-code": "fake-key-b"}
   }
   ```

3. Run `./bin/collab-node qr` to print a fresh one-time v2 QR with its LAN and/or relay endpoints (works while Node is running or stopped; pass the same `-dataDir DIR` if used).
4. Scan the QR for each Node in the Android app on the same LAN or through the configured relay; the app lists paired Nodes in Capabilities and lets you pick a node when a task matches several. Then create and monitor Workers from Chat. Android never edits Node config or keys.

**Relay:** `./bin/collab-relay -listen ADDR -secret-file PATH` is the optional content-blind public relay for connecting when the phone is off the Node LAN; see [docs/channel-relay.md](docs/channel-relay.md).

**Security:** transport is an end-to-end AES-256-GCM sealed WebSocket channel (no TLS) over the private LAN or an operator-run content-blind relay; plaintext `/v1` HTTP is gone. Keep the LAN listener private; if exposing the relay, publish exactly one inbound TCP port (default 7444), and Nodes only connect outbound. Provider keys, `channel.json`, `relay.secret`, task JSONL, device hashes, `omp-sessions/`, and backups are sensitive; keys are redacted from errors/logs and excluded from bash and omp child environments, and Android never receives Node keys. File tools use Go `os.Root` containment; **bash is unsandboxed** as the Node OS user, and omp Workers inherit desktop omp approval config (default `yolo`, unsandboxed desktop-user execution; `--no-ui` refuses unanswered approvals).

## Docs

- [docs/node-api.md](docs/node-api.md) — exact config/CLI, pairing, sealed channel, routes, WorkerSummary, recovery.
- [docs/channel-relay.md](docs/channel-relay.md) — sealed channel/relay protocol, QR v2, limits, close codes.
- [docs/omp-executor.md](docs/omp-executor.md) — omp Worker launch, RPC event mapping, recovery, security.
- [docs/architecture.md](docs/architecture.md) — components, ownership, Android boundary, security limits.
- [docs/node-agent-loop.md](docs/node-agent-loop.md) — Node Worker lifecycle, skills/MCP, todo/retry, context/compaction, JSONL recovery, known limits.
- [docs/node-agent-tools.md](docs/node-agent-tools.md) — native tools, provider retries/failure classes, web config, compaction budget, stats/prices, vision catalog.
- [docs/director-agent-context.md](docs/director-agent-context.md) — Android Director prompt, context store, compaction, recovery, known limits.
- [AGENTS.md](AGENTS.md) — contributor rules and commands.
