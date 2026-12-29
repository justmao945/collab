# AGENTS.md

## Layout and commands

- `node/` — Go `collab-node` Agent Node: file-only storage, in-process Workers, latest-only `/v1` API, deterministic fake provider.
- `app/` — current Android Collab app: read-only Node client, QR pairing/rescan, foreground summary polling, local Room v7 Chat/Director state.
- `docs/node-api.md` is the exact config/CLI/route/DTO/recovery contract; `docs/architecture.md` covers ownership and boundaries.

```bash
make build        # bin/collab-node
make test         # gofmt check, go vet, go test ./...
make smoke        # deterministic CLI/QR/smoke/restart tests
cd node && go test ./... && go vet ./...
```

- Never make live billable provider calls; use fakes/transports only.
- Do not commit, push, restart the live service, or edit Android unless explicitly assigned.
- Keep every source file ≤500 lines; split responsibilities.

## Rules and invariants

- **Latest-only, file-only Node:** no SQL/SQLite, control socket, events, WebSocket, or config-write API; no legacy routes/fields/aliases or migrations. Legacy `collab.db*`/`credentials.key`/`provider_credentials.json` are refused; require a fresh dataDir and re-pair.
- **Desktop config boundary:** `config.json` is the sole Node config and is never rewritten by Node; Android cannot edit Node config/projects/Provider keys/devices. Provider keys are plaintext in `config.json` (`0600` in `0700` dataDir) by design; redact from errors/logs and exclude from bash child environments. Android never receives Node keys; Director keys/context stay phone-local.
- **First run/config safety:** only a truly fresh dataDir bootstraps safe defaults; existing config is strictly validated and never rewritten, while missing config with existing devices/tasks fails startup. Do not edit live external config or restart the service unless the user explicitly asks.
- **Fixed built-ins:** only built-in Agent `task` (OpenCode Go / DeepSeek V4.1 Flash, effort `max`), fixed provider/model allowlist (Kimi model/provider retained internally), and fixed internal limits; no Models/Profiles CRUD. `GET /v1/agents` stays lightweight/prompt-free; `GET /v1/agents/{id}` exposes only the fixed built-in instruction and tool descriptions and 404s unknown/removed IDs (no `designer` alias). Historical frozen `designer` task JSONL/summaries remain readable. Worker creation requires explicit `requestId`/`projectId`/`profileId`/`brief`, rejects unknown/override fields, and prechecks the selected provider key.
- **Pairing:** file-based `pairing.json` flock flow with hashed one-time codes and offline/online `qr`; no control socket. `POST /v1/pair` consumes once before atomic `devices.json` token-hash commit; crash fails closed. See `docs/node-api.md`.
- **Worker durability:** `tasks/<workerId>.jsonl` is the sole Worker authority (checksummed snapshot+batches, fsync/compaction, fail-closed corruption). Active/queued Workers must match a configured project and frozen root on startup; malformed committed records/cross-task duplicate requestIds fail closed. Recovery may resume queued/awaiting-model/pending or read-only work, but never replays mutating or unknown tools; terminal Workers never revive; graceful shutdown preserves resumable state.
- **Project instructions:** initial queued→running setup for a new Worker reads frozen-root `AGENTS.md` then `.agents/AGENTS.md` via `os.Root` (regular UTF-8 text, ≤256 KiB each / 512 KiB combined; empty omitted; missing normal); invalid, unreadable, non-regular, or escaping files fail bounded/redacted. Labeled sections join initial system context before the user brief and persist in `StartWorker`; recovery/resume and later rounds never reload; old task JSONL stays valid; no config/Summary/API changes.
- **Idempotency:** completed `requestId` responses live in the owning task JSONL and replay after restart; pending reservations are memory-only; conflicts return 409.
- **Deployment trust:** trusted private LAN and same-user host only; Node HTTP is plaintext with bearer tokens and must never be exposed publicly. Backups of config keys, device hashes, and task JSONL are sensitive.
- **Public boundary:** read APIs and `WorkerSummary` are stats/status/frozen metadata only—never result text, brief, prompt, reasoning, messages/context, tool output, or path/evidence arrays. Logs are daily redacted non-authoritative files with no API.
- **Filesystem safety:** project roots/read must remain disjoint from `dataDir` and fail closed on symlink escapes. File tools use `os.Root` name containment (not inode isolation); bash is unsandboxed Node-user execution.
- **Android preservation:** keep Room v7 and local Chat/Director data intact; clear/ignore legacy remote Worker cache rows, keep live summaries in memory, and never cache historical output. Pairing identity is `nodeId+deviceId` with `origin` as last-working address only; rescanning the same nodeId verifies the existing token and updates origin without consuming the QR or creating a device; foreground polling is stats-only and read-only; local unpair/re-pair never edit Node config.
- **Android tracking/UI:** persist only active Worker IDs (bound to `nodeId+deviceId`) plus deduped summary-only completion triggers for restart completion detection, never output. Settings remain Agents (local Chat + read-only child agent catalog/detail), Models (local Director providers only), and Capabilities (read-only node status and pairing: Add child agent action when unpaired, rescan/re-pair and local unpair when paired; no child-agent catalog/count/detail, no Sync now action, and no Node config editors). Route/resume and other manual reconciliation remain internal; do not restore a Sync now button.

## Verification

- Node: `make test` and `make smoke` (or the `node/` Go commands above).
- Android uses the existing Gradle project under `app/`; keep deterministic/fake provider tests only.
- Android UI changes: verify on the emulator first (`emulator-5554`) whenever the change can be observed there — render the real Compose screen/path (Compose UI test or the installed debug build), read the screenshot, and check layout numbers — before installing on or reporting to the phone; only device-only behaviour (camera/QR scanning, OEM fonts, real pairing) goes to the phone unverified.
