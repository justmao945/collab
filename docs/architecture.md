# Collab Architecture

## Overview

```text
Android app (app/, current; read-only Node client + local Room v7 chat)
  ├─ foreground poller for stats-only WorkerSummary (no events/WS)
  └─ nodeId+deviceId pairing, last-working origin, local Chat/Director keys
        ▼ plaintext HTTP LAN + Bearer device token
collab-node serve (Go, file-only persistence, in-process Workers)
  ├─ single LAN listener from config.json listen -> /healthz, /v1/* (no events/ws)
  ├─ native Worker supervisor + allowlisted provider client + fixed tools
  ├─ dataDir: config.json, devices.json, pairing.json, tasks/*.jsonl, logs/YYYY-MM-DD.jsonl, node.lock
  └─ desktop-authored config; plaintext provider keys; no SQLite/credentials.key/provider sidecars

collab-node qr -> one-shot file/flock pairing generator; works offline or while Node runs
```

`collab-node serve` is the systemd foreground target; it never prints a QR. Android cannot mutate Node configuration or provider keys; the desktop edits `config.json` while Node is stopped and restarts it. Both Node and Android implement this latest-only contract; older clients are incompatible.

## Storage model

- **`config.json`** (`0600` in `0700` dataDir) is desktop-authored and never rewritten by Node: `version:1`, stable random `nodeId`, `nodeName`, `listen`, `projects:[{id,root}]` (canonical unique roots, derived basename name), and plaintext `providerKeys` (empty/missing values mean unconfigured and normalize out of the effective map). Fixed in Go code: allowlisted Models (`deepseek-v4.1-flash` for `opencode-go`, `k3.1-pro` for `kimi-code`, effort `max`), built-in Agents `task`/`designer`, prompts, `max` effort, and safe limits.
- **First run**: only a truly fresh dataDir bootstraps defaults (nodeId, hostname, `listen: 0.0.0.0:7443`, empty keys, one narrow `~/Collab` workspace at `0700` if safe; unsafe/unavailable leaves projects empty). Existing config is strictly validated and never changed. Missing config with devices/tasks fails.
- **Root safety:** project roots and `dataDir` are canonicalized and must be disjoint (no equality, ancestor, or child in either direction). `/v1/projects/read` also rejects resolved targets overlapping `dataDir`, so symlinks inside a valid project cannot reach config keys, devices, tasks, or logs.
- **`devices.json`** is atomic (temp+fsync+rename+dir fsync), bound to `nodeId`, and stores only SHA-256 device token hashes, metadata, and revocation. Desktop edits require restart and are strictly decoded (unknown fields/trailing data fail closed). Device management/revocation is offline desktop editing + restart; no devices HTTP API. Startup rejects nodeId mismatch.
- **`pairing.json`** is the persistent `flock` lock target (never renamed/deleted; direct locked rewrite). `qr` writes hashed code/expiry/used under lock + fsync before printing QR; `POST /v1/pair` validates under lock, marks used+fsync, then atomically commits devices.json. Crash after consume fails closed. No control socket or in-memory pairing authority.
- **`tasks/<workerId>.jsonl`** is the only Worker authority: leading full snapshot + strictly sequential batch tail (`seq`, timestamp, SHA-256 of payload, all-or-nothing ops). `dataDir/tasks` and `dataDir/logs` must be real child directories (symlinks rejected before cleanup/read/write). Node-generated workerId only. Contains frozen project/profile/model/prompt/root, messages/context, tool ledger, steers, status/result/usage, internal changed paths/test evidence, completed idempotency responses, bounded unknown diagnostics. Full content is never public.
- **Append/fsync/torn tails:** full task batch line → fsync → memory/ack; new task via temp+fsync+rename+dir fsync. Only final unterminated bytes may be truncated+fsynced; newline-terminated corruption/checksum/sequence/schema failure fails startup closed. Exact requestId duplicates across task files fail startup. Per-task compaction rewrites temp snapshot+rename+dir fsync at 64-batch/byte thresholds and after terminal cleanup.
- **Request idempotency:** completed records live in owning task JSONL (create in initial snapshot; steer/abort in target task); global requestId index is rebuilt by scanning all task files; in-flight pending reservations are memory-only. Replays return stored response after restart.
- **Logs:** one shared redacted `logs/YYYY-MM-DD.jsonl` per UTC date, lazy rollover, 7 UTC dates retained, strict filename cleanup, non-authoritative, never recovery/sync input, no `/v1/logs` API. No secrets, prompts, context, model/tool output, results, or paths.
- **Startup:** reject legacy SQLite/credential artifacts; dataDir `0700`, files `0600`; create dataDir; acquire persistent `node.lock` exclusive flock; load/bootstrap config; load/validate devices and all task files; validate active/queued Workers still have matching frozen root (terminal history may use deleted workspace via frozen names); run per-task recovery transitions; clean stale task temps/log retention; register recovered Workers before binding listener.
- **Shutdown:** graceful shutdown cancels provider/tool work but preserves resumable queued/running journal state; abort remains terminal `cancelled`. `node.lock` releases on close; stale lock file remains harmless.

## Worker lifecycle and recovery

1. **Create:** authenticated `POST /v1/workers` body exactly `{requestId,projectId,profileId,brief}`; unknown fields (including `modelAlias`/`effort`) rejected. Validate project and fixed Agent, precheck selected provider key (`409 provider_not_configured`), enforce fixed active cap, reserve and commit task creation snapshot with frozen `projectName`/`profileName`/`modelName`/root/prompt/provider/model/effort/context window and creation idempotency.
2. **Start:** atomic batch transitions queued→running, turn=1, `awaiting_model=1`, initial system+profile+brief messages. Runtime opens frozen root with `os.Root`, provider/model from allowlist.
3. **Round:** provider response commits assistant message, real usage/timing, pending tool ledger, awaiting_model=0 before any tool runs. No display output is emitted from Node events (none exist).
4. **Tools:** fixed `read,list,glob,grep,edit,write,bash`. Mark running before execution; each result commits tool message + ledger done + changed/test effects + activity atomically. Invalid/mutating commit failure interrupts with unknown side effects and no replay.
5. **Steer/boundary:** accepted only while running, ordered durably; applied atomically with user messages at safe boundaries; `BeginNextRound` increments turn once and drains completed ledger.
6. **Abort/shutdown:** abort cancels provider/tools/process group with grace, discards unapplied steers, terminal cancelled. Graceful shutdown preserves durable resumable state.
7. **Recovery:** queued starts; awaiting_model resumes same turn (provider replay may duplicate billing); pending/read-only-running continue; done reused; running mutating/unknown becomes interrupted `UnknownToolError` and never replays; final persisted assistant finalizes without provider call; terminals never revive; missing/corrupt context fails closed as interrupted.
8. **Context:** validated fail-closed (no synthetic tool results); local compaction at model boundaries; 16 MiB cap; terminal cleanup removes context/messages/completed ledger and compacts, retaining bounded unknown diagnostics.

## HTTP protocol and Android boundary

- `/healthz` and `/v1/pair` are the only unauthenticated LAN routes. `/v1/node` is `{nodeId,nodeName,version,startedAt}`; `/v1/projects` read-only derived details; `/v1/projects/read` confined reads; `/v1/agents` static catalog (`id,name,description,provider,modelAlias,modelName,modelId,effort,revision`, no prompts); `/v1/providers` configured status only (empty/missing key = unconfigured); `/v1/workers` bounded summary list + detail/create/steer/abort returning `WorkerSummary` only. Statuses are `queued,running,idle,failed,interrupted,cancelled`.
- No `/v1/events`, `/v1/ws`, epoch/headSeq, sync snapshots, model/profile/provider/devices/logs/config write routes, or `/v1/tasks` rename. Old routes 404/405.
- **WorkerSummary boundary:** only statistics/status/frozen display metadata; includes real measured usage/context/cache/speed and counts `{changedFiles,testEvidence}`. `requests` counts every successful provider round, including rounds without a usage block; token/cache/context/speed fields remain `null` until at least one round reports usage. Excludes full brief/result/prompt/reasoning/messages/context/tool output/path arrays/evidence arrays/internal root. Historical Workers keep frozen project/profile/model names after workspace removal.
- **Android client:** pairing/cache identity is `nodeId + deviceId`; `origin` is the last-working connection address only. Scanning a QR with the same `nodeId` probes authenticated `GET /v1/node` using the existing token at the scanned origin and, on success, updates origin/name without consuming the QR or creating a device; 401/403 falls back to fresh `POST /v1/pair`; transport/5xx/mismatch never overwrites. A different or legacy no-nodeId pairing clears remote caches and re-pairs while local Chat stays; local unpair clears only phone state and never Node `devices.json`/config.
- **Android polling/UI:** foreground-only `NodeSyncController` polls paginated `GET /v1/workers` summaries (about 2s while active, 15s idle), fetches detail for an open Worker, and fully reconciles on foreground/resume, route entry, pairing changes, and manual sync; no events/WS/background push. `WorkerSummaryStore` is memory-only; old remote Worker cache rows are cleared/ignored, Room v7/local Chat stay intact, and projects/agents are read-only caches. History shows stats only; active Workers expose steer/abort. Only active Worker IDs (bound to `nodeId`+`deviceId`) are persisted in settings for completion detection after app restart; completion triggers are summary-only and deduped, never historical output.
- **Android Settings:** Agents = local Chat/Director settings + read-only child agents from `/v1/agents`; Models = phone-local Director provider accounts only; Agent Node = read-only status/pairing help (Sync now, rescan/re-pair, local unpair), with no Node config/provider-key/project/device/log editors. Node provider keys remain only in desktop `config.json`.

## Security and trust boundaries

- **Trusted same-user host / private LAN only.** Node HTTP is plaintext; anyone on LAN can observe bearer tokens/traffic. Provider keys are plaintext in `config.json` (`0600` in `0700` dataDir), intentionally not encrypted: same-user/root, backups, editors, and host copies can read them. Keys never appear in APIs/logs/QR and are excluded from bash child env allowlist; rotate if exposed. Backups include config keys, device hashes, and plaintext task content (prompts/messages/tool output/results).
- **Local-only files:** `node.lock`, config/devices/tasks/logs are Node files; `pairing.json` only holds a code hash during its 5-minute window. No control socket; no provider credential sidecars.
- **Filesystem/commands:** Project/read roots disjoint from dataDir; symlink escapes rejected for `/v1/projects/read`. Worker file tools use `os.Root` name containment (not inode isolation; no inter-Worker lock). Bash is unsandboxed node-user execution; `setsid` descendants may survive abort/timeout. Director keys/context stay Android-local; Android never receives or stores Node provider keys and keeps only pairing credentials, last-working origin, and read-only caches (Room v7 local Chat preserved).
- **No migration:** SQLite v3 or encrypted credential files are refused; fresh dataDir, re-pair, desktop re-enter keys, recreate workspaces. Latest-only CLI/routes/fields.

## Verification

Tests cover config validation/bootstrap/root disjointness/origin rules, node lock/legacy refusal, task framing/checksum/sequence/torn-tail recovery, compaction crash windows, task idempotency replay and cross-file conflicts, mutating-tool safe recovery, pairing flock/inode/expiry/concurrency/crash fail-closed, devices nodeId/hash atomic snapshot, daily log rotation/retention/redaction, static catalogs/provider precheck, route removal, WorkerSummary whitelist/stats/null metrics, projects-read symlink/dataDir containment, single-binary fake-provider smoke, and single-binary restart recovery/idempotent replay. Android tests cover QR pairing/rescan identity, foreground polling and active-only completion tracking, Settings/read-only child-agent UI, stats-only summaries/history, and Room v7/local-chat preservation. No tests call live providers.
