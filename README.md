# Collab

Collab runs coding Worker tasks on an **Agent Node** host (`collab-node`, Go) for the native Android **Collab** app. The Node was simplified to a file-only storage/protocol design: no SQLite, no SQL, no control socket, no WebSocket, and no global event stream.

> **Node and Android are both current.** The Android app implements this latest-only file-based contract: read-only Node discovery, QR pairing/rescan, foreground summary polling, and local Room v7 chat/Director state. Older clients are not compatible.

## Agent Node

- Single Go binary `collab-node` with explicit commands only: `serve [-dataDir DIR]`, `qr [-dataDir DIR]`, `-version`/`--version`, help. No implicit serve and no `-listen`/`-publicOrigin` flags.
- Desktop-authored `<dataDir>/config.json` is the only Node configuration source: `nodeId`, `nodeName`, `listen`, `projects` (`id`, canonical `root`; display name derived), and plaintext `providerKeys` (empty/missing means unconfigured). Node never rewrites it; stop Node, edit, restart. Android cannot mutate Node config.
- First startup (truly fresh dataDir only) generates a stable random `nodeId`, hostname, `listen: 0.0.0.0:7443`, empty `providerKeys`, and tries to create one narrow default Workspace `~/Collab` (`0700`; rejected/empty on unsafe path). Project roots must be canonical and disjoint from `dataDir`.
- Persistence: `config.json`, atomic `devices.json` (nodeId-bound, SHA-256 token hashes only), ephemeral locked `pairing.json`, per-Worker `tasks/<workerId>.jsonl` (snapshot + delta batches with checksums and per-task sequence), daily `logs/YYYY-MM-DD.jsonl`, and persistent `node.lock` flock. No SQLite, SQL, credential sidecars, events file, or global journal.
- Fixed built-ins (not user config): Models `deepseek-v4.1-flash` (OpenCode Go, DeepSeek V4.1 Flash) and `k3.1-pro` (Kimi Code, Kimi K3.1 Pro), both effort `max`; Agents `task` and `designer`; safe internal default limits. Worker creation requires explicit `projectId`/`profileId` and prechecks the selected provider key.
- Pairing: `collab-node qr` works with Node running or stopped, derives the LAN origin from `listen` (specific host+port, or exactly one suitable wildcard LAN IPv4; no guessing/persisted origin), writes a hashed five-minute one-time code to `pairing.json` under flock, and prints QR payload `{v:1,nodeId,origin,code,name}` only after fsync. `POST /v1/pair` consumes under the same lock, writes `used=true` before atomically committing `devices.json`; crash after consume fails closed.
- HTTP `/v1` (latest-only): `GET /healthz`, `POST /v1/pair`, `GET /v1/node`, `GET /v1/projects`, `POST /v1/projects/read`, `GET /v1/agents`, `GET /v1/providers`, `GET/POST /v1/workers`, `GET /v1/workers/{id}`, `POST /v1/workers/{id}/steer`, `POST /v1/workers/{id}/abort`. No config writes, models/profiles CRUD, devices/logs API, events, or WebSocket.
- `WorkerSummary` is the only public Worker DTO (list/detail/create/steer/abort): frozen identity/names, status/timings/elapsed/turn, active-only activity, bounded redacted error, real measured usage/speed/context/cache metrics with unavailable values `null`, and real counts `{changedFiles, testEvidence}` only. `requests` counts every successful provider round, including rounds without a usage block; token/cache/context/speed fields stay `null` until at least one round reports usage. Results, brief, messages/context, reasoning, tool output, paths/evidence arrays, and internal roots stay Node-only in task JSONL.
- Native Workers run in-process with fixed tools `read`, `list`, `glob`, `grep`, `edit`, `write`, `bash`; Go `os.Root` contained file tools and unsandboxed bash. Per-task recovery resumes queued/running work, reuses completed tool results, retries read-only tools safely, and interrupts unknown/uncommitted mutating tools without replay.
- Diagnostics: one shared redacted file per UTC date under `logs/`, 7-day retention, no task/model/tool content or paths; no `/v1/logs` API. Logs never drive recovery or mobile sync.

## Android

- **Settings:** `Agents` shows local Chat/Director settings plus read-only child agents from the paired Node's `/v1/agents`; `Models` is phone-local Director provider accounts only; `Agent Node` is read-only connection/status/pairing help (node name/origin/version/device ID, Sync now, rescan/re-pair, local unpair). There are no mobile editors for Node config, Provider keys, projects, devices, or logs.
- **Identity and pairing:** the phone stores `nodeId + deviceId` as pairing/cache identity and `origin` only as its last-working connection address. Rescanning a QR for the same `nodeId` verifies the existing token at the scanned origin and updates the origin without creating a device or consuming the code; 401/403 falls back to fresh `POST /v1/pair`. Local unpair clears only the phone, never Node `devices.json` or config.
- **Polling and history:** foreground-only polling reads paginated `WorkerSummary` stats (about 2s while work is active, 15s idle) and WorkerSummary detail for an open Worker; no events/WS or background push. Resume, route entry, pairing changes, and Sync now reconcile fully. History and detail show stats only; active Workers also expose currentActivity and steer/abort. Summaries live in memory; old remote Worker cache rows are cleared/ignored, Room v7 and local Chat are preserved. Only active Worker IDs (bound to `nodeId`+`deviceId`) are persisted for completion detection after app restart; the deduped completion trigger stores only the stats-only WorkerSummary, never historical output.

## Requirements and verification

- Go 1.26+ for Node; Android uses the existing Gradle project under `app/`.
- Never make live billable provider calls in tests/checks; deterministic fakes only.

```bash
make build        # -> bin/collab-node
make test         # gofmt, vet, go test ./...
make smoke        # fake-provider CLI/QR/smoke/restart tests
cd node && go test ./... && go vet ./...
```

## Running

```bash
./bin/collab-node serve                 # uses default dataDir
# ./bin/collab-node serve -dataDir ~/.local/share/collab
./bin/collab-node qr -dataDir ~/.local/share/collab
./bin/collab-node -version
```

Edit `config.json` offline to set `nodeName`, `listen`, Workspaces, and `providerKeys`. Example (fake keys):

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

If `listen` is wildcard, `qr` requires exactly one current suitable non-loopback/non-link-local LAN IPv4; otherwise set a specific listen IP. QR origin is not persisted.

## Security

**Trusted private LAN only.** Node HTTP is plaintext HTTP with bearer tokens and one-time pairing; never expose it publicly. Provider keys are stored **plaintext** in `config.json` under `dataDir 0700` / file `0600`; this is trusted same-user host storage, not a sandbox. Backups of `config.json`, `devices.json`, and `tasks/` are sensitive (task JSONL contains prompts/context/tool output/results); rotate exposed keys. Keys are redacted from errors/logs and excluded from bash child environments. Existing SQLite/encrypted credential artifacts are detected and startup refuses; back up the old dataDir and start fresh (no migration).

Android never receives or stores Node provider keys; its local Director provider accounts are separate phone-only credentials. Node provider keys live only in desktop `config.json`.

File tools use Go `os.Root` name-resolution containment (not inode isolation; no inter-Worker lock). **Bash is unsandboxed** as the Node OS user and can access absolute paths, network, and any host data that user can access; detached sessions may outlive abort/timeout. `/v1/projects/read` rejects Project roots overlapping `dataDir` and symlink escapes, including symlinks pointing at Node runtime files.

## Documentation

- [docs/node-api.md](docs/node-api.md) — exact file config, CLI, pairing, `/v1` API, WorkerSummary, recovery.
- [docs/architecture.md](docs/architecture.md) — components, persistence/crash model, Worker lifecycle, security boundaries.
- [AGENTS.md](AGENTS.md) — contributor/agent rules and verification.
