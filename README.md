# Collab

Collab runs coding Workers on an Agent Node (`collab-node`, Go) for the Android app; Node uses file-only storage and Android pairs over the LAN and polls stats.

Prerequisites: Go 1.26+ and the existing Android Gradle project in `app/`; never make live billable provider calls in tests/checks (use deterministic fakes).

```bash
make build        # -> bin/collab-node
make test         # gofmt, vet, go test ./...
make smoke        # fake-provider CLI/QR/smoke/restart tests
cd node && go test ./... && go vet ./...
```

## Quickstart

1. Start Node once: `./bin/collab-node serve` (default dataDir is `$XDG_DATA_HOME/collab` or `~/.local/share/collab`; pass `-dataDir DIR` consistently to override).
2. Stop Node, edit `<dataDir>/config.json` offline, then restart. Minimal example (replace keys; empty/missing means unconfigured):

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

3. Run `./bin/collab-node qr` to print a fresh one-time QR (works while Node is running or stopped; pass the same `-dataDir DIR` if used).
4. Scan the QR in the Android app on the same LAN, then create and monitor Workers from Chat. Android never edits Node config or keys.

**Security:** trusted private LAN and same-user host only; never expose plaintext HTTP with bearer tokens publicly. Provider keys are **plaintext** in `config.json` (`0600` in `0700` dataDir); backups are sensitive, keys are redacted from errors/logs and excluded from bash child environments, and Android never receives Node keys. File tools use Go `os.Root` containment; **bash is unsandboxed** as the Node OS user.

## Docs

- [docs/node-api.md](docs/node-api.md) — exact config/CLI, pairing, routes, WorkerSummary, recovery.
- [docs/architecture.md](docs/architecture.md) — components, ownership, Android boundary, security limits.
- [docs/node-agent-loop.md](docs/node-agent-loop.md) — Node Worker lifecycle, context/compaction, JSONL recovery, known limits.
- [docs/director-agent-context.md](docs/director-agent-context.md) — Android Director prompt, context store, compaction, recovery, known limits.
- [AGENTS.md](AGENTS.md) — contributor rules and commands.
