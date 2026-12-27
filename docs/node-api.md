# Collab Node API

Latest-only file-based contract for `collab-node`; the current Android app implements it. No SQL/SQLite, no control socket, no events/WebSocket, no config write API. Older clients are incompatible.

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

`config.json` schema (exact fields):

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

- `projects[].name` is derived from canonical root basename. Roots must be existing canonical absolute directories, unique, and disjoint from `dataDir` (root cannot equal, contain, or lie inside `dataDir`).
- `providerKeys` maps allowlisted provider IDs to plaintext values (trimmed; empty/whitespace values are accepted and mean unconfigured and are omitted from the effective map; non-empty values ≤8192 bytes with no control chars). Keys load once at startup; changes require restart.
- `devices.json` is strictly decoded at startup: unknown fields, duplicate IDs/token hashes, invalid entries, and trailing JSON/data fail closed. Desktop edits require restart.
- No `publicOrigin`, limits, models, profiles, or runtime state in config. `dataDir` is the CLI/default locator; `listen` is the only listener config.
- First run in truly fresh dataDir generates `nodeId`, hostname, `listen: 0.0.0.0:7443`, empty keys, and tries `~/Collab` (`0700`, current-user real directory, never `$HOME`/`/`, root disjoint from dataDir). Unsafe/unavailable default leaves `projects: []` for desktop editing. Existing config is validated strictly and never rewritten. Missing config with existing `devices.json`/task JSONL fails startup.
- Legacy `collab.db*`, `credentials.key`, or `provider_credentials.json` cause startup refusal with fresh-dataDir instructions; nothing is migrated/deleted. Old dataDir must be backed up and replaced.

## CLI

```text
collab-node serve [-dataDir DIR]
collab-node qr [-dataDir DIR]
collab-node -version | --version
collab-node help | -h | --help
```

No implicit serve, no `-listen`/`-publicOrigin`/legacy aliases. `-dataDir` defaults to `$XDG_DATA_HOME/collab` or `~/.local/share/collab`.

- `serve`: acquires `node.lock`, loads config/devices/tasks, fails on active/queued Worker workspace missing or frozen root mismatch, runs per-task recovery planning, registers recovery, then binds `listen`. Graceful SIGINT/SIGTERM preserves resumable queued/running task state and releases lock.
- `qr`: needs no running Node. Reads `config.json`, derives origin from `listen` (specific host used verbatim with IPv6 brackets; wildcard requires exactly one current suitable non-loopback/non-link-local LAN IPv4, else clear error asking for specific listen IP), writes `{version,nodeId,codeHash,expiresAt,used:false}` to `pairing.json` under flock with 5-minute TTL, fsyncs, then prints QR. Plaintext code is never persisted/logged. Fresh qr invalidates earlier codes; closing qr never affects Node.

## Pairing

- `pairing.json` is the persistent lock target; never renamed/deleted. `qr` and `POST /v1/pair` open `O_NOFOLLOW`, verify regular/current-user/0600 and lock with bounded flock. `qr` directly rewrites under lock; pair strictly reads one JSON object with no unknown fields or trailing data, validates unused/unexpired/hash/nodeId/device-limit, writes `used=true`+fsync, then atomically commits `devices.json` before responding. Crash after consume before device commit fails closed; rerun `qr`. Corrupt/torn/trailing-garbage file is rejected and repaired only by next `qr`.

QR payload: `{"v":1,"nodeId":"...","origin":"http://HOST:PORT","code":"...","name":"..."}`. No provider/device token in QR or pairing.json.

`POST /v1/pair` (unauthenticated) body `{nodeId,code,deviceName}` (strict fields; deviceName 1-100 chars):

- Wrong nodeId is rejected without consuming.
- `200`: `{nodeId,nodeName,deviceId,deviceToken}`. Token returned once; only SHA-256 hash stored in nodeId-bound `devices.json`.
- Errors: `400 invalid_request`, `401 invalid_pairing_code`, `409 device_limit_reached`, `500 internal_error`.

## Routes and auth

Only unauthenticated routes: `GET /healthz` (`{status:"ok",version}`) and `POST /v1/pair`. All other `/v1/*` require `Authorization: Bearer <deviceToken>`. Other paths return 404; known paths with wrong method return 405. Removed routes (`/v1/events`, `/v1/ws`, `/v1/logs`, `/v1/devices*`, `/v1/models*`, `/v1/profiles*`, `/v1/providers/{id}/key`, project writes, `PUT /v1/node`, `/v1/tasks`) have no aliases.

| Method/path | Behavior |
| --- | --- |
| `GET /v1/node` | `{nodeId,nodeName,version,startedAt}` only |
| `GET /v1/projects` | `{"projects":[{id,name,root,activeWorkers}]}` read-only |
| `POST /v1/projects/read` | confined project file/directory read |
| `GET /v1/agents` | `{"agents":[{id,name,description,provider,modelAlias,modelName,modelId,effort,revision}]}` static no Prompt |
| `GET /v1/providers` | `{"providers":[{id,name,configured}]}` only; empty/missing key = `false` |
| `GET /v1/workers` | `{"workers":[WorkerSummary],"nextCursor":""}`; `limit` 1-200 default 100, `active=true|false`, `after=<id>` cursor |
| `POST /v1/workers` | create; body exactly `{requestId,projectId,profileId,brief}` |
| `GET /v1/workers/{id}` | `WorkerSummary` |
| `POST /v1/workers/{id}/steer` | body `{requestId,message}` → `WorkerSummary` |
| `POST /v1/workers/{id}/abort` | body `{requestId}` → `WorkerSummary` |

Unknown fields on request bodies are rejected (`400 invalid_request`). Requests/fields are size-limited by fixed internal defaults. Providers: `opencode-go` (OpenCode Go), `kimi-code` (Kimi Code). Static Agents: `task` = OpenCode Go DeepSeek V4.1 Flash / `max`; `designer` = Kimi Code Kimi K3.1 Pro / `max`.

## WorkerSummary (only public Worker DTO)

Fields: `id`, `name`, `projectId`, `projectName`, `profileId`, `profileName`, `profileRevision`, `modelAlias`, `modelName`, `effort`, `status`, `createdAt`, `updatedAt`, `startedAt?`, `finishedAt?`, `elapsedMs`, `turn`, `currentActivity?` (present only for queued/running), `error` (bounded redacted), `usage`, `counts`.

- `usage`: `{contextTokens,contextWindow,inputTokens,outputTokens,cachedInputTokens,requests,outputTokensPerSecond}`. `requests` counts every successful provider round, including rounds without a usage block; token/cache/context/speed fields remain `null` until at least one round reports usage and are real measured values only. Failed provider calls are not counted.
- `counts`: `{changedFiles,testEvidence}` real internal list counts only. No pass/fail or fabricated statistics.
- Never exposed: result text, full brief, prompt, reasoning, messages/context, tool output, changed-path/evidence arrays, internal root, session/provider/model IDs, or raw errors.
- `projectName`/`profileName`/`modelName` are frozen snapshots; historical summaries work after a workspace is removed from desktop config. Frozen workspace root/name and task content remain Node-only in task JSONL.

Worker creation validates explicit project/profile, prechecks selected provider key (`409 provider_not_configured`), and enforces fixed default active-worker cap. `requestId` is idempotent per action/body; same request replays stored HTTP status/response after restart, conflicting use returns `409 request_id_conflict`, in-flight returns `409 request_in_progress`. Requests are persisted inside the owning task JSONL.

Statuses: `queued`, `running`, `idle`, `failed`, `interrupted`, `cancelled`; `idle`/`failed`/`interrupted`/`cancelled` are terminal.

## Projects read

`POST /v1/projects/read` body `{projectId,path,offset,limit}`. Project root is canonical and disjoint from `dataDir`; reads reject absolute paths, `..`, and symlink escapes, including symlinks inside a valid project pointing to `config.json`, `devices.json`, `tasks/`, `logs/`, or any path overlapping `dataDir`. Failure is `403 path_outside_root` before reading/leaking content. Normal file/directory results and caps follow fixed defaults; reads are read-only and separate from Worker tools.

## Per-task persistence and recovery

Each Worker gets one `tasks/<workerId>.jsonl` (client never submits paths). File contains a leading complete snapshot plus newline-terminated batch records with strict per-task `seq`, timestamp, SHA-256 over exact payload bytes, and all-or-nothing ops for Worker state, context header/messages, tool ledger, steers, diagnostics, and completed idempotency records. No shared context journal or global sequence.

- Append full batch line → fsync → update memory/ack. New task uses temp+fsync+rename+dir fsync. Compaction rewrites temp leading snapshot at latest seq+rename+dir fsync (thresholds: 64 batches or ~1 MiB relative size; forced on terminal cleanup).
- Only a final unterminated torn append may be truncated+fsynced on startup. Any newline-terminated invalid/checksum/sequence/schema/state corruption or cross-task duplicate requestId fails startup closed.
- In-memory indexes serve list/polls; global requestId index rebuilt by scanning every task file. Pending reservations are memory-only; completed responses survive restart.
- Recovery: queued starts; `awaiting_model=1` resumes same turn/provider request (provider replay may duplicate billing); `pending`/read-only `running` tools may continue; `done` results are reused; running mutating `edit`/`write`/`bash` or unknown becomes `unknown` + `interrupted` with `UnknownToolError` and never replays; post-mutation commit failure similarly interrupts with unknown side effects; final persisted no-tool assistant finalizes `idle` without provider call; terminal/cancelled never revive; applied steers survive. Missing/corrupt context interrupts without synthesis.
- Graceful shutdown cancels provider/tool work but preserves queued/running resumable state for restart recovery. Active context capped at 16 MiB, active Workers fixed default cap 16.
- Terminal cleanup removes context/messages/completed ledger and compacts; bounded unknown diagnostics retained. Task JSONL preserves full brief/result/internal state Node-only (not public summary).

## Logs and Android client

- One shared redacted `logs/YYYY-MM-DD.jsonl` per UTC date; lazy rollover; retain today + previous 6 UTC dates; strict filename cleanup ignores symlinks/unrelated names. Non-authoritative; no recovery/mobile-sync use; no `/v1/logs` API.
- No global events, epoch/headSeq, snapshots reset, or `/v1/ws`. Android performs foreground-only polling of paginated `GET /v1/workers` summaries (about 2s while active, 15s idle) plus detail for the open Worker; foreground/resume, route entry, pairing changes, and manual Sync now reconcile fully. Node continues while the phone is offline or backgrounded.
- Android pairing/cache identity is `nodeId + deviceId`; `origin` is only the last-working connection address. Rescanning a QR for the same `nodeId` verifies the existing token via authenticated `GET /v1/node` at the scanned origin and updates origin/name without consuming the QR or creating a device (401/403 falls back to fresh `POST /v1/pair`; transport/5xx/mismatch leaves pairing unchanged). Different or legacy no-nodeId pairing clears remote caches and re-pairs; local unpair clears only phone state, preserving Room v7 local Chat and Director keys.
- Android keeps summaries in memory only, clears/ignores old remote Worker cache rows, caches projects/agents read-only, and never caches historical output. History/detail expose stats only; active Workers support steer/abort. Only active Worker IDs (bound to `nodeId`+`deviceId`) are persisted for completion detection after app restart; completion triggers are summary-only/deduped, never output. Settings → Agents has local Chat + read-only child agents; Models is phone-local Director provider accounts only; Agent Node is read-only status/pairing help with no Node config/provider/project/device/log editors.

## Worker execution/security

Provider keys loaded once from plaintext desktop config; keys redacted from errors/logs and excluded from bash child environments (allowlisted env only). Fixed tools `read,list,glob,grep,edit,write,bash`; file tools use `os.Root` name-resolution containment (not inode isolation), bash is unsandboxed node-user execution (absolute paths/network/detached descendants possible). Plaintext config keys and task JSONL are trusted same-user host storage, not a sandbox; backups are sensitive.
