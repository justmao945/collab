# Collab Node API

Latest-only file-based contract for `collab-node`; the current Android app implements it. No SQL/SQLite, control socket, events/WebSocket, or config-write API. Older clients are incompatible.

## Files and config

```text
<dataDir>/                       0700
  node.lock                      0600 persistent exclusive flock
  config.json                    0600 desktop-authored, read-only to Node
  devices.json                   0600 Node-managed atomic device snapshot
  pairing.json                   0600 ephemeral pairing state + flock target
  tasks/<workerId>.jsonl         0600 per-Worker authoritative journal
  logs/YYYY-MM-DD.jsonl          0600 shared daily redacted diagnostics
```

`config.json` exact fields:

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

- `projects[].name` is the canonical root basename. Roots must be existing canonical absolute directories, unique, and disjoint from `dataDir` (never equal, ancestor, or child); `dataDir/tasks` and `dataDir/logs` must be real child directories, not symlinks.
- `providerKeys` accepts only `opencode-go` and `kimi-code`, with plaintext values loaded once at startup. Empty/whitespace values mean unconfigured and are omitted from the effective map; non-empty values are at most 8192 bytes with no control characters. Config edits require restart.
- `devices.json` is strictly decoded at startup (unknown fields, trailing data, duplicate IDs/token hashes, invalid entries fail closed); revocation/editing is offline desktop work plus restart, with no devices API. No `publicOrigin`, limits, models, profiles, or runtime state belongs in config; `dataDir` is the CLI/default locator and `listen` is the only listener config.
- First run in a truly fresh dataDir generates `nodeId`, hostname, `listen: 0.0.0.0:7443`, empty keys, and tries to create one narrow `~/Collab` project (`0700`, current-user real directory, never `$HOME` or `/`); unsafe/unavailable defaults leave `projects: []`. Existing config is strictly validated and never rewritten; missing config with existing `devices.json`/task JSONL fails startup. Legacy `collab.db*`, `credentials.key`, or `provider_credentials.json` cause startup refusal with fresh-dataDir instructions; nothing is migrated or deleted.

## CLI

```text
collab-node serve [-dataDir DIR]
collab-node qr [-dataDir DIR]
collab-node -version | --version | help | -h | --help
```

- No implicit serve, `-listen`/`-publicOrigin`, or legacy aliases; `-dataDir` defaults to `$XDG_DATA_HOME/collab` or `~/.local/share/collab`. `serve` acquires `node.lock`, validates config/devices/tasks (active/queued Workers need their configured project and frozen root), runs recovery planning, registers recovery, then binds `listen`; SIGINT/SIGTERM preserves resumable queued/running state and releases the lock.
- `qr` needs no running Node. It derives `origin` from `listen` (specific host verbatim, IPv6 bracketed, or wildcard requiring exactly one current non-loopback/non-link-local LAN IPv4), writes a hashed 5-minute one-time code to `pairing.json` under flock+fsync, then prints the QR. Plaintext code is never persisted or logged; fresh `qr` invalidates earlier codes.

## Pairing

- `pairing.json` is the persistent flock target and is never renamed/deleted. `qr` and `POST /v1/pair` open it with `O_NOFOLLOW`, verify regular/current-user/`0600`, and lock with a bounded flock. Pair validates unused/unexpired code hash, nodeId, and device limit, writes `used=true`+fsync, then atomically commits `devices.json` before responding. Crash after consume fails closed; corrupt/torn/trailing-garbage files are rejected and repaired only by the next `qr`.
- QR payload: `{"v":1,"nodeId":"...","origin":"http://HOST:PORT","code":"...","name":"..."}` — origin is a reachability hint only; no persisted publicOrigin or provider/device token appears in QR or `pairing.json`. `POST /v1/pair` (unauthenticated) body `{nodeId,code,deviceName}` (strict fields; deviceName 1–100 chars): wrong `nodeId` is rejected without consuming; success `200` returns `{nodeId,nodeName,deviceId,deviceToken}` with only a SHA-256 token hash stored in nodeId-bound `devices.json`; errors are `400 invalid_request`, `401 invalid_pairing_code`, `409 device_limit_reached`, `500 internal_error`.

## Routes and auth

Only `GET /healthz` (`{status:"ok",version}`) and `POST /v1/pair` are unauthenticated. All other `/v1/*` require `Authorization: Bearer <deviceToken>`. Unknown paths return 404; known paths with wrong methods return 405. Removed routes (`/v1/events`, `/v1/ws`, `/v1/logs`, `/v1/devices*`, `/v1/models*`, `/v1/profiles*`, `/v1/providers/{id}/key`, project writes, `PUT /v1/node`, `/v1/tasks`) have no aliases.

| Method/path | Request / response |
| --- | --- |
| `GET /v1/node` | `{nodeId,nodeName,version,startedAt}` |
| `GET /v1/projects` | `{projects:[{id,name,root,activeWorkers}]}` read-only |
| `POST /v1/projects/read` | `{projectId,path,offset,limit}` confined file/directory read |
| `GET /v1/agents` | `{agents:[{id,name,description,provider,modelAlias,modelName,modelId,effort,revision}]}` lightweight static list (only `task`; no Prompt/tools/threshold) |
| `GET /v1/agents/{id}` | `{id,name,description,provider,modelAlias,modelName,modelId,effort,revision,contextWindow,contextThresholdPercent,prompt,tools:[{name,description}]}` static built-in detail; `contextThresholdPercent` is the fixed `config.ContextCompactionPercent` (50); unknown/removed ID 404, wrong method 405 |
| `GET /v1/providers` | `{providers:[{id,name,configured}]}` only; empty/missing key = `false` |
| `GET /v1/workers` | `{workers:[WorkerSummary],nextCursor}`; `limit` 1–200 (default 100), `active=true|false`, `after=<id>` |
| `POST /v1/workers` | body exactly `{requestId,projectId,profileId,brief}` → `WorkerSummary` |
| `GET /v1/workers/{id}` | `WorkerSummary` |
| `POST /v1/workers/{id}/steer` | `{requestId,message}` → `WorkerSummary` (running only) |
| `POST /v1/workers/{id}/abort` | `{requestId}` → `WorkerSummary` |

Unknown request fields are rejected (`400 invalid_request`); requests/fields use fixed internal limits. Providers are `opencode-go` (OpenCode Go) and `kimi-code` (Kimi Code), with the fixed Kimi model definition retained internally. The only built-in Agent is `task` = OpenCode Go / DeepSeek V4.1 Flash, effort `max`; `designer` is removed and has no alias. Detail returns only the fixed public built-in instruction, tool names/descriptions, and the fixed `contextThresholdPercent` (`config.ContextCompactionPercent` = 50, shared with Worker proactive compaction), never Worker prompts/messages, roots, provider keys, or runtime secrets; unknown/removed Agent detail and new Worker creation with `profileId` `designer` return 404. Historical frozen `designer` task JSONL/summaries remain readable.

## WorkerSummary and idempotency

`WorkerSummary` is the only public Worker DTO (list, detail, create, steer, abort). Fields: `id`, `name`, `projectId`, `projectName`, `profileId`, `profileName`, `profileRevision`, `modelAlias`, `modelName`, `effort`, `status`, `createdAt`, `updatedAt`, `startedAt?`, `finishedAt?`, `elapsedMs`, `turn`, `currentActivity?` (only queued/running), `error` (bounded redacted), `usage`, `counts`.

- `usage`: `{contextTokens,contextWindow,inputTokens,outputTokens,cachedInputTokens,requests,outputTokensPerSecond}`. `requests` counts every successful provider round, including rounds without a usage block; token/cache/context/speed values remain `null` until at least one round reports usage. Failed provider calls are not counted.
- `counts`: `{changedFiles,testEvidence}` real internal list counts only; no pass/fail inference. Never exposed: result text, full brief, prompt, reasoning, messages/context, tool output, changed-path/evidence arrays, internal root, session/provider/model IDs, or raw errors. `projectName`/`profileName`/`modelName` are frozen snapshots; historical summaries survive workspace removal from config.
- Creation requires explicit project/profile, prechecks the selected provider key (`409 provider_not_configured`), and enforces the fixed active-worker cap. `requestId` is idempotent per action/body and replays stored HTTP status/response after restart; conflicts return `409 request_id_conflict`, in-flight duplicates `409 request_in_progress`.
- Statuses: `queued`, `running`, `idle`, `failed`, `interrupted`, `cancelled`; `idle`/`failed`/`interrupted`/`cancelled` are terminal.
- **Projects read:** `POST /v1/projects/read` reads only beneath a canonical project root disjoint from `dataDir`. Absolute paths, `..`, and symlink escapes are rejected, including symlinks resolving to `config.json`, `devices.json`, `tasks/`, `logs/`, or any path overlapping `dataDir`; failures return `403 path_outside_root` before content is read. Results/caps follow fixed defaults; this API is read-only and separate from Worker tools.

## Per-task persistence and recovery

Each Worker has one `tasks/<workerId>.jsonl` (paths are never client-supplied): a complete leading snapshot plus newline-terminated batches with strict per-task `seq`, timestamp, SHA-256 over exact payload bytes, and all-or-nothing state/context/tool-ledger/steer/diagnostics/idempotency ops. There is no shared context journal or global sequence.

- Append full batch line → fsync → update memory/ack. New tasks use temp+fsync+rename+dir fsync; compaction rewrites a leading snapshot via temp+rename+dir fsync (at fixed thresholds and after terminal cleanup).
- Only a final unterminated torn append may be truncated+fsynced on startup. Newline-terminated invalid/checksum/sequence/schema/state corruption or duplicate `requestId` across tasks fails startup closed. Completed idempotency responses live in the owning task JSONL and are replayed after restart; pending reservations are memory-only.
- Recovery: queued starts; `awaiting_model=1` resumes the provider request (replay may duplicate billing); pending and read-only running tools may continue; completed results are reused; running mutating `edit`/`write`/`bash` or unknown tools become `interrupted` with `UnknownToolError` and never replay; post-mutation commit failure interrupts with unknown side effects; a final persisted no-tool assistant finishes `idle` without another provider call; terminals never revive; applied steers survive; missing/corrupt context interrupts without synthesis. Read-only `read`/`list`/`glob`/`grep` segments run at most 4 concurrently per Worker with one ordered result batch checkpoint and hard barriers around every `edit`/`write`/`bash`/unknown call; no next provider request starts before results commit.
- **Project instructions:** during a new Worker's queued→running setup, before `StartWorker` commits, Node reads fixed root-relative `<frozenRoot>/AGENTS.md` then `<frozenRoot>/.agents/AGENTS.md` with `os.OpenRoot` (no client paths, `..`, absolute paths, or symlink escapes). Each must be a regular UTF-8 text file without NUL, at most 256 KiB per file and 512 KiB combined including labels; missing files are normal and blank/empty files are omitted. Present unreadable, oversized, non-regular, invalid-text, or escaping files fail the Worker with a bounded redacted error and no provider call. Source-labeled sections join the initial system context after the fixed Worker prompt and before the user brief, and persist atomically with the initial messages in `StartWorker`. Recovery, resume, and later rounds reuse persisted messages and never reload changed files; only a fresh pre-commit queued start may read again. Old task JSONL without instructions, including historical `designer` snapshots, remains valid; no config, API route, or `WorkerSummary` field is added.
- Graceful shutdown cancels provider/tool work but preserves resumable queued/running state. Active context is capped at 16 MiB and active Workers at 16. Terminal cleanup removes context/messages/completed ledger and compacts, retaining bounded unknown diagnostics; task JSONL keeps full brief/result/internal state Node-only.

## Logs and Android client

- `logs/YYYY-MM-DD.jsonl`: one shared redacted diagnostic file per UTC date, lazy rollover at next write, today + previous 6 UTC dates retained, strict filename cleanup; it contains no secrets, prompts, context, model/tool output, results, or paths and is never used for recovery or sync. No `/v1/logs` API.
- No global events, epoch/headSeq, snapshot reset, or `/v1/ws`. Android polls foreground-only with paginated `GET /v1/workers` summaries (about 2s while active, 15s idle) plus detail for the open Worker; foreground/resume, relevant route entry, pairing changes, and internal refresh triggers reconcile fully (there is no user-facing Sync now action). `task_wait` polls requested worker IDs directly for the duration of the tool call only; it does not restore foreground push. Node continues while the phone is offline or backgrounded.
- Android pairing/cache identity is `nodeId + deviceId`; `origin` is only the last-working address. Rescanning a QR with the same `nodeId` verifies the existing token via authenticated `GET /v1/node` at the scanned origin and updates origin/name without consuming the QR or creating a device (401/403 falls back to fresh `POST /v1/pair`; transport/5xx/mismatch leaves pairing unchanged). Different or legacy no-nodeId pairing clears remote caches and re-pairs; local unpair clears only phone state.
- Android keeps summaries in memory only, clears/ignores legacy remote Worker cache rows, caches projects/agents read-only, and never caches historical output. History/detail expose stats only; active Workers support steer/abort. Only active Worker IDs (bound to `nodeId`+`deviceId`) are persisted in settings for completion detection after restart; completion triggers are summary-only/deduped, never output. Settings → Agents has local Chat + read-only child agent catalog/detail (`/v1/agents` list and `/v1/agents/{id}` detail); Models is phone-local Director provider accounts only; Capabilities is read-only Node status with Add child agent pairing, rescan/re-pair, and local unpair; no Sync now action or Node config/provider/project/device/log editors exist.

## Worker execution/security

- Provider keys load once from plaintext desktop config; errors/logs redact keys and bash child environments use an allowlist excluding them. Fixed tools are `read,list,glob,grep,edit,write,bash`; read-only tools have a bounded per-call timeout derived from the existing tool timeout limit (capped at 30s) and context-aware chunked I/O, while edit/write/bash are sequential barriers. File tools use Go `os.Root` containment (not inode isolation), while bash is unsandboxed Node-user execution with absolute-path/network/detached-descendant access. Plaintext keys and task JSONL are trusted same-user host storage, not a sandbox; backups are sensitive. Android never receives Node provider keys; Director keys/context stay Android-local.
