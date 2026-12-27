# AGENTS.md

## Layout and commands

- `node/` — Go `collab-node` Agent Node with file-only storage, in-process Workers, latest-only `/v1` API, deterministic fake provider. Node redesign is complete.
- `app/` — Android Collab app, current with the file-based Node contract: read-only Node discovery, QR pairing/rescan, foreground polling of stats-only WorkerSummary, and local Room v7 chat/Director state.
- `docs/node-api.md`, `docs/architecture.md` describe the current Node and Android boundary. `Makefile` runs Node Go build/tests/smoke; Android uses the existing Gradle project under `app/`.

```bash
make build        # bin/collab-node
make test         # gofmt check, go vet, go test ./...
make smoke        # deterministic CLI/QR/smoke/restart tests
cd node && go test ./... && go vet ./...
```

- Never make live billable provider calls; fake providers/transports only.
- Do not commit, push, restart live service, or edit Android unless explicitly assigned.
- Keep every source file ≤500 lines; split responsibilities.

## Node invariants

- **No SQL/SQLite, no control socket, no events/WebSocket.** Reject legacy `collab.db*`/`credentials.key`/`provider_credentials.json`; never migrate/delete. Latest-only routes/fields/CLI.
- **Files:** `dataDir` `0700`; `node.lock` exclusive flock; desktop-authored `config.json` (`0600`, never rewritten by Node); `devices.json` atomic nodeId-bound SHA-256 token hashes; `pairing.json` persistent flock target; `tasks/<workerId>.jsonl` per-Worker authority; `logs/YYYY-MM-DD.jsonl` daily shared redacted diagnostics (7 UTC dates). No provider credential sidecars.
- **CLI:** only `serve [-dataDir]`, `qr [-dataDir]`, `-version`/`--version`, help. No `-listen`/`-publicOrigin`; configuration only `config.json`. First run in fresh dataDir creates safe defaults and tries narrow `~/Collab`; existing config read-only/validated; missing config + authoritative state fails.
- **Config roots:** canonical unique project roots disjoint from canonical `dataDir`; `/v1/projects/read` rejects root overlap and symlink-to-dataDir/task/config escapes fail closed without leaking content. No project config HTTP writes.
- **Provider keys:** plaintext `providerKeys` in `config.json` loaded at startup; empty/missing values mean unconfigured (normalized out of the effective map); configured-status API only; redacted from errors/logs, excluded from bash child env allowlist; trusted same-user host storage, not a sandbox. Backups sensitive.
- **Pairing:** QR works offline/online; `qr` derives origin from listen (specific host or exactly one wildcard LAN IPv4; no persisted publicOrigin/guessing), writes hashed 5-minute one-time code under pairing file flock+fsync then prints QR `{v,nodeId,origin,code,name}`. `POST /v1/pair` request `{nodeId,code,deviceName}` rejects wrong nodeId without consuming, marks `used=true`+fsync then commits devices.json; crash fails closed. Pairing file inode never renamed/deleted.
- **Fixed built-ins:** Models `deepseek-v4.1-flash` (`opencode-go`, DeepSeek V4.1 Flash) and `k3.1-pro` (`kimi-code`, Kimi K3.1 Pro), effort `max`; Agents `task` and `designer`, fixed prompts; safe fixed limits. Worker create exact body `{requestId,projectId,profileId,brief}`; reject unknown fields incl `modelAlias`/`effort`; precheck selected provider key before queueing.
- **Task JSONL:** leading snapshot + batches with per-task strictly increasing `seq`, timestamp, SHA-256 over exact payload; atomic ops; append line+fsync then memory/ack; create temp+fsync+rename+dir fsync; per-task compaction temp snapshot+rename+dir fsync. Only final unterminated torn tail may truncate+fsync; any newline-terminated invalid/checksum/sequence/state corruption or cross-task duplicate requestId fails startup closed. No shared context journal.
- **Idempotency:** completed request responses stored in owning task file (create/steer/abort); global requestId index rebuilt scanning all tasks; pending memory-only; replay after restart; conflicts 409.
- **Recovery:** PlanWorkerRecovery before listener; RecoverWorkers before serving. Queued starts; awaiting_model resumes same turn (provider replay may duplicate billing); pending/read-only running continue; done reused; mutating running/unknown interrupted `UnknownToolError` never replay; post-mutation commit failure interrupts unknown; final persisted assistant finalizes without provider call; terminal/cancelled never revive; applied steers survive; graceful shutdown preserves resumable state. Missing/corrupt context fails closed interrupt.
- **Public protocol:** only `GET /healthz`, `POST /v1/pair`, `GET /v1/node` (`nodeId,nodeName,version,startedAt`), `GET /v1/projects` (read-only derived), `POST /v1/projects/read`, `GET /v1/agents` (static metadata incl description/provider/modelId/revision, no Prompt), `GET /v1/providers` (id/name/configured only), `/v1/workers` list/create/get/steer/abort. No config writes, models/profiles CRUD, devices/logs API, events, ws, sync epoch/snapshots. Old routes 404/405.
- **WorkerSummary only public Worker DTO:** id/name, frozen project/profile/model IDs+names, profileRevision/effort, status/timestamps/elapsed/turn, active-only currentActivity, bounded redacted error, measured usage block with null unavailable values, counts `{changedFiles,testEvidence}`. `requests` counts every successful provider round, including rounds without a usage block; tokens/cache/context/speed stay null until at least one round reports usage. Never expose brief/result/prompt/reasoning/messages/context/tool output/path/evidence arrays/internal root. No fabricated pass/fail.
- **Logs:** one shared redacted daily file per UTC date; lazy rollover; 7-day cleanup; no secrets/prompts/context/model or tool output/results/paths; non-authoritative; no `/v1/logs`.
- **Android identity/pairing:** `nodeId + deviceId` is pairing/cache identity; `origin` is last-working connection state only. Rescanning a QR with the same `nodeId` verifies the existing token at the scanned origin via authenticated `GET /v1/node` and updates origin/name without consuming the QR or adding a device; 401/403 falls back to fresh `POST /v1/pair`; transport/5xx/mismatch never overwrites. Different or legacy no-nodeId pairing clears remote caches and re-pairs; local unpair clears only phone state.
- **Android UI:** Settings → Agents shows local Chat/Director settings plus read-only child agents from `/v1/agents`; Settings → Models is phone-local Director provider accounts only; Agent Node is read-only connection/status/pairing help (Sync now, rescan/re-pair, local unpair). No mobile Node config/provider-key/project/device/log editors. Node provider keys exist only in desktop config.json.
- **Android polling:** foreground-only `NodeSyncController` (~2s active / ~15s idle) reads paginated WorkerSummary list + detail for open Worker; resume, route entry, pairing changes, and Sync now reconcile fully; no events/WS/background push. `WorkerSummaryStore` is memory-only; clear/ignore legacy remote Worker rows, keep Room v7 schema and local Chat. History is stats-only; active Workers support steer/abort. Persist only active worker IDs bound to `nodeId`+`deviceId` for completion detection after restart; completion triggers are summary-only/deduped, never output.

## Security

Trusted private LAN HTTP and same-user host only. File tools use Go `os.Root` containment (not inode isolation; no inter-Worker lock). Bash is unsandboxed node-user execution. Plaintext config keys and task JSONL are sensitive backups; `/v1/projects/read` must stay disjoint from dataDir and fail closed on symlink escapes.
