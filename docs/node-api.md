# Collab Node API

Current HTTP/WebSocket contract for `collab-node` and Android Node Config, plus the local Unix control socket used by `collab-node qr`. Protocol and schema are latest-only: old SQLite schemas (including v2 without Worker context tables) fail without deleting or migrating the DB; the current Node schema marker is `user_version = 3`. Upgrading from v2 requires a fresh dataDir, re-pairing, and re-configuring settings/projects/models/profiles/provider keys. Android Room v7 uses `fallbackToDestructiveMigration` (older local DB recreated, losing local chat, legacy documents, and pairing). Back up `<dataDir>/collab.db` and `<dataDir>/credentials.key` before upgrading; backups include plaintext Worker context/tool output.

## Transport and listeners

| Listener | Default | Config | Serves |
| --- | --- | --- | --- |
| Node LAN listener | `0.0.0.0:7443` | `-listen` (`serve`) | `/healthz`, `POST /v1/pair`, authenticated `/v1/*`, `/v1/ws` |
| Control socket | `<dataDir>/control.sock` | fixed under `-dataDir`; dir `0700`, socket `0600` | `POST /pairing` only (fresh pairing code/QR; current OS user only) |

- No browser console, SPA, or separate config listener; Android Node Config uses the authenticated `/v1` API.
- LAN traffic is plaintext HTTP/WS only: no TLS, certificates, pinning, or encryption. Responses include `Cache-Control: no-store`, `X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY`, `Referrer-Policy: no-referrer`, and a self-only CSP.
- **Trusted LAN only.** Anyone observing the network can read tokens and payloads. Never expose the listener publicly.

## Configuration and startup

SQLite `<dataDir>/collab.db` is the sole runtime config/state source; there is no JSON config. Provider keys are stored AES-GCM encrypted in SQLite using random key file `<dataDir>/credentials.key` (`0600`, not user config); a backup needs that file. No env/config provider credentials and no `source` field. Durable Worker context/message/tool-ledger tables are plaintext in `collab.db` and its WAL under the `0700` dataDir trust boundary; backups and host copies expose prompts and tool output (only provider keys are encrypted).

### CLI

```text
collab-node serve [-dataDir DIR] [-listen HOST:PORT] [-publicOrigin URL]
collab-node qr [-dataDir DIR]
collab-node -version | --version
collab-node help | -h | --help
```

CLI commands are explicit: no implicit `serve` and no legacy flag aliases.

- `serve`: foreground service and systemd `ExecStart` target; never creates/prints a QR on startup and needs no TTY or Enter handler. `-dataDir` defaults to `$XDG_DATA_HOME/collab` or `~/.local/share/collab` (created/tightened to `0700`); `-listen` defaults to `0.0.0.0:7443`; `-publicOrigin` bootstraps the first-run SQLite node row only.
- `qr`: bounded-timeout client over `<dataDir>/control.sock`; prints compact Unicode QR, expiry, and pairing instructions, then exits. Each call creates a fresh one-time code invalidating the previous one without restarting the Node; it never starts/stops/restarts Node, requires no TTY, and closing its terminal/window never affects Node or Workers. Missing/stale sockets report the error and suggest starting `collab-node serve`.
- First startup creates settings with host name (or `collab-node`), default limits, and `publicOrigin` from `-publicOrigin` or auto-derived `http://<LAN IPv4>:<listen-port>`. Later startups use stored settings; a differing `-publicOrigin` is ignored with a log note. Listener flags remain startup-only.
- `serve` binds the control socket before opening/mutating SQLite: live socket → fail without touching DB; non-socket path → refuse without unlinking; stale socket → replace after bounded probe confirms connection refused. Graceful shutdown stops both listeners, removes only its own socket, and cancels in-flight provider/tool work while preserving durable resumable Worker state: queued Workers remain `queued` and running Workers remain `running` (with their persisted context/ledger) for recovery instead of blanket-marking them `interrupted`; a mutating tool interrupted mid-flight is resolved to explicit unknown-side-effects `interrupted` by the next startup recovery. Crash leaves a stale socket that next start replaces.
- Startup seeds built-ins once, generates a fresh event epoch (clearing retained events), runs `PlanWorkerRecovery` before the LAN listener starts, and `RecoverWorkers` registers queued/running Workers before serving so queued abort races stay conditional. Running Workers with `awaiting_model=1` resume the same turn/provider request (provider replay may duplicate billing); pending tools execute once, done tools reuse persisted results, read-only running tools retry safely, and uncommitted `edit`/`write`/`bash` or unknown-tool states are marked `unknown` + Worker `interrupted` with an explicit unknown-side-effects error and never replayed. Missing/corrupt context fails closed as `interrupted` without synthesis; a persisted final no-tool assistant finalizes `idle` without another provider call; pending steers at a final boundary start the next round. Queued Workers start normally; terminal/cancelled/failed/idle Workers never revive. Resumable Workers may show activity `Resuming`.

### Control socket endpoint

`POST /pairing` on `<dataDir>/control.sock` (no auth beyond current-user Unix permissions; no body required):

```json
{
  "code": "one-time-code",
  "expiresAt": "2026-01-01T00:05:00Z",
  "payload": "{\"v\":1,\"origin\":\"http://192.168.1.20:7443\",\"code\":\"one-time-code\",\"name\":\"Node Name\"}",
  "qr": "<compact Unicode QR>"
}
```

Errors use `{"error":{"code":"...","message":"..."}}`: `404 not_found`, `405 method_not_allowed`, `500 internal_error`. This endpoint never exists on LAN `/v1` and never returns tokens or credentials.

QR payload text is exactly `{"v":1,"origin":"http://192.168.1.20:7443","code":"one-time-code","name":"Node Name"}` (field order `v`, `origin`, `code`, `name`). `origin` is the node `publicOrigin` and base URL for `/v1` and `/v1/ws`; it must match a device-reachable listener. Changing it does not rebind listeners, and existing paired devices may need re-pairing. QR contains no token or provider key.

Pairing codes live in node memory only, are single-use, and expire after `limits.pairingCodeTTLSeconds` (default 300; TTL changes apply to new codes). New `qr` requests and Node restarts invalidate previous codes.

### Limits

`limits` is one JSON object in the SQLite settings row (17 keys). All are editable in Android Node Config; a supplied update must include all 17 keys, while omitted `limits` preserves stored values.

| Limit | Default | Meaning |
| --- | ---: | --- |
| `maxActiveWorkers` | 16 | Global queued + running Workers |
| `maxRequestBytes` | 1048576 | Max API request body bytes |
| `maxBriefBytes` | 65536 | Max Worker brief bytes |
| `maxMessageBytes` | 16384 | Max steer message bytes |
| `maxPromptBytes` | 65536 | Max Profile prompt bytes |
| `maxReadBytes` | 262144 | Max text bytes for `/v1/projects/read` and native `read` |
| `maxReadLines` | 2000 | Max lines for `/v1/projects/read` and native `read` |
| `maxReadFileBytes` | 4194304 | Max source file bytes for `/v1/projects/read`, native `read` and `grep` |
| `maxDirectoryEntries` | 1000 | Max directory entries for `/v1/projects/read` and native `list` |
| `eventRetention` | 5000 | Retained event rows (pruned on later event writes) |
| `eventReplayLimit` | 1000 | Max events replayed per request (omitted `limit` defaults to 200) |
| `pairingCodeTTLSeconds` | 300 | Lifetime for new pairing codes |
| `toolTimeoutSeconds` | 120 | Default/max bash timeout for new runs (1-600) |
| `abortGraceSeconds` | 5 | Bash group abort grace for new runs before SIGKILL (1-120) |
| `logRetention` | 2000 | Retained log rows (pruned on later log writes) |
| `maxDevices` | 200 | Non-revoked devices |
| `maxProfiles` | 200 | Stored Profiles |

Stored limits must match the current schema; no normalization/backfill exists.

### SQLite seeding

Tables: `settings`, `projects`, `models`, `profiles`, `provider_credentials`, `workers`, `worker_contexts`, `worker_messages`, `worker_tool_calls`, `worker_steers`, `devices`, `events`, `idempotency`, `logs`, `meta` (schema `user_version = 3`). Worker context/messages/ledger are internal plaintext recovery state (never exposed by `/v1` Workers, events, or logs); `worker_tool_calls` is the per-call tool ledger (`pending/running/done/unknown`, drained after complete rounds), and context checkpoints are bounded by compaction and a 16 MiB hard cap. Terminal Worker transitions clean context/messages and ledger rows except bounded `unknown` diagnostic rows for interrupted Workers. Unfinished (`status_code=0`) idempotency rows are deleted on startup before serving; completed responses persist.

Seed once using `meta` key `builtin_defaults_v1`:

| Model alias | Name | Provider | Model ID | Efforts | Default |
| --- | --- | --- | --- | --- | --- |
| `deepseek-v4.1-flash` | DeepSeek V4.1 Flash | `opencode-go` | `deepseek-v4.1-flash` | `low, high, max` | `max` |
| `k3.1-pro` | Kimi K3.1 Pro | `kimi-code` | `k3.1-pro` | `low, high, max` | `max` |

| Profile ID/slug | Name | Model alias | Effort | Intended use |
| --- | --- | --- | --- | --- |
| `task` | General Worker | `deepseek-v4.1-flash` | `max` | General coding, debugging, refactoring, tests, docs |
| `designer` | Designer | `k3.1-pro` | `max` | UI/UX, visual and interaction design/implementation |

Seeding skips existing aliases/IDs/slugs. Once marked, later edits, archives, deletions, and replacements are never overwritten or recreated.

## Authentication and common responses

- `POST /v1/pair` is unauthenticated and consumes a one-time pairing code. All other `/v1/*` routes require `Authorization: Bearer <deviceToken>`. Tokens are 32 random bytes encoded as unpadded base64url; only the SHA-256 hex hash is stored. Missing/invalid/revoked tokens return `401 unauthorized`. No account/password/login/session/cookie/API-key header exists.
- Request bodies are one JSON value; malformed or trailing JSON returns `400 invalid_request`; oversize bodies return `413 request_too_large`. Unknown JSON fields are ignored.
- Errors: `{"error":{"code":"<code>","message":"<message>"}}`.
- `GET /healthz` (unauthenticated) → `{"status":"ok","version":"0.1.0"}`.

### Pairing

`POST /v1/pair` with `{"code":"one-time-code","deviceName":"My Phone"}` (`deviceName` 1-100 chars)

- `200`: `{"deviceId":"...","deviceToken":"...","nodeName":"..."}`. Token is returned once.
- Errors: `400 invalid_request`, `401 invalid_pairing_code`, `409 device_limit_reached`.

### Node

`GET /v1/node` → `{nodeName, version, listen, publicOrigin, dataDir, startedAt, epoch, headSeq, revision, projects, models, limits}`. Project/Model sync always uses full `ProjectDetail`/`NodeModel` shapes.

`PUT /v1/node` with `{nodeName, publicOrigin, limits?, revision}`:

- `revision` required; stale → `409 revision_conflict`. `nodeName` 1-100 chars.
- `limits` optional; when present all 17 numeric keys are required.
- `publicOrigin` must be a LAN-reachable `http://host[:port]` with no userinfo/path/query/fragment; reject `localhost`, loopback, unspecified/wildcard IPs, and `https://`. Embedded in QR payloads; changing it does not rebind listeners.
- Every Project's `maxWorkers` must be ≤ candidate `limits.maxActiveWorkers`.
- `200` returns updated node with incremented revision. Effects vary: API request/body/count checks and `/v1/projects/read` limits apply immediately; native read/tool/bash limits apply to new Worker runs; pairing TTL to new codes; retention prunes on later writes; name/origin reflect in APIs.
- Errors: `400 invalid_request`, `409 revision_conflict`.

### Projects

`ProjectDetail` = `{id, name, root, maxWorkers, activeWorkers, revision}`.

- `GET /v1/projects` → `{"projects":[ProjectDetail]}` in creation order; `GET /v1/projects/{id}` → `ProjectDetail`.
- `POST /v1/projects` with `{id, name, root, maxWorkers?}` → `201 ProjectDetail` (`revision: 1`, `activeWorkers: 0`; `maxWorkers` defaults to 2). `id` matches `^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$`; `name` 1-100 chars, unique case-insensitively; `root` is an existing absolute directory and is canonicalized; `maxWorkers` is `1..limits.maxActiveWorkers`. Errors: `400 invalid_project`, `409 project_exists`, `409 project_name_conflict`.
- `PUT /v1/projects/{id}` with `{name, root, maxWorkers, revision}` (optional `id` must match) → `200 ProjectDetail`, revision incremented. Root edits affect later Workers and `/v1/projects/read`; a running Worker keeps its captured root. Errors: `400 invalid_request`/`invalid_project`, `404 project_not_found`, `409 revision_conflict`/`project_name_conflict`.
- `DELETE /v1/projects/{id}?revision=N` (or JSON `{"revision":N}`) → `{"deleted":true,"id":"..."}`. Refused `409 project_in_use` while any Worker (active or historical) references it; optional revision checked (`409 revision_conflict`).

`POST /v1/projects/read` with `{"projectId":"demo","path":"src/main.ts","offset":0,"limit":200}`:

- `path` is relative to the project root; absolute paths, `..`, and symlink escapes (including broken symlinks) → `403 path_outside_root`. Missing → `404 not_found`; permissions → `403 permission_denied`.
- Directory → `{"kind":"directory","entries":[{"name":"src","directory":true}]}` sorted by name; `offset` skips entries; `limit` defaults/caps at `maxDirectoryEntries`.
- Regular UTF-8 text → `{"kind":"file","content":"...","truncated":false}`. NUL/invalid UTF-8 → `415 not_text`; non-regular → `400 unsupported_file_type`; over `maxReadFileBytes` → `413 file_too_large`.
- File `offset` is a line index and `limit` a max line count, also capped by `maxReadBytes`/`maxReadLines`. Native `read` shares `maxReadBytes`/`maxReadLines`, `read`/`grep` share `maxReadFileBytes`, `list` shares `maxDirectoryEntries`. This endpoint is separate from Worker tools and does not sandbox bash.

### Models

`NodeModel` = `{alias, name, provider, modelId, efforts, defaultEffort, revision}`. No separate catalog endpoint.

- `GET /v1/models` → `{"models":[NodeModel]}` in creation order; `GET /v1/models/{alias}` → `NodeModel`.
- `POST /v1/models` with `{alias, name, provider, modelId, efforts?, defaultEffort?}` → `201 NodeModel` (`revision: 1`).
- `PUT /v1/models/{alias}` with the same fields plus required `revision` → `200 NodeModel`, revision incremented. Alias immutable; supplied alias must match path.
- `DELETE /v1/models/{alias}?revision=N` (or body revision) → `{"deleted":true,"alias":"..."}`. Refused `409 model_in_use` while referenced by any Profile or Worker.

Validation: alias/provider match `^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$`; name 1-100 chars; `modelId` non-empty, ≤200 chars, no whitespace/control chars, no leading `-`; `efforts` may be empty, unique values from `off, minimal, low, medium, high, xhigh, max, persistent, auto`; `defaultEffort` empty or one of `efforts`. Errors: `invalid_model`, `model_exists`, `model_not_found`, `revision_conflict`, `model_in_use`.

### Providers

Allowlisted: `kimi-code` (Kimi Code), `opencode-go` (OpenCode Go). Provider objects contain only `{id, name, configured}`.

- `GET /v1/providers` → `{"providers":[{"id":"...","name":"...","configured":true}]}`.
- `PUT /v1/providers/{id}/key` with `{apiKey}` → `{"id":"...","name":"...","configured":true}`.
- `DELETE /v1/providers/{id}/key` → `{"id":"...","name":"...","configured":false}`.

`apiKey` is trimmed, non-empty, ≤8192 bytes, and has no control characters. Keys are write-only, never returned/logged/QR/event exposed; raw values are stripped from surfaced provider errors. Errors: `400 invalid_request`, `404 provider_not_found`, `500 credentials_unavailable` (key file missing/invalid/mismatched), `500 internal_error`.

### Profiles

`Profile` = `{id, slug, name, intendedUse, prompt, modelAlias, effort, revision, archived}`.

- `GET /v1/profiles` → `{"profiles":[Profile]}` (including archived, creation order).
- `POST /v1/profiles` with `{slug?, name, intendedUse?, prompt?, modelAlias, effort?}` → `201 Profile` (`revision: 1`). Slug defaults to slugified name; omitted prompt `""`; omitted effort `""` (model default).
- `PUT /v1/profiles/{id}` with `{slug?, name, intendedUse?, prompt?, modelAlias, effort?, revision}` → `200 Profile`, revision +1. Required revision must match (`409 revision_conflict`). Omitted prompt preserves stored prompt; present (including `""`) replaces it. Omitted slug preserves slug; omitted effort means `""` (model default). Archived → `409 profile_archived`.
- `DELETE /v1/profiles/{id}?revision=N` (or body revision) → `200 Profile` with `archived: true` and revision incremented. Optional revision checked; archiving an already archived Profile returns it unchanged.

Validation: name 1-100 chars, intendedUse ≤500 chars, prompt ≤ `maxPromptBytes`, `modelAlias` exists, non-empty `effort` is listed by that Model, slug matches `[a-z0-9][a-z0-9-]{0,63}` lowercase. Errors: `invalid_request`, `invalid_model`, `invalid_effort`, `invalid_slug`, `prompt_too_large`, `slug_conflict`, `profile_limit_reached`, `profile_not_found`, `profile_archived`, `revision_conflict`.

### Devices and logs

- `GET /v1/devices` → `{"devices":[Device]}` newest-first, including revoked, with live `connected` from WebSocket subscribers. `Device` = `{id, name, createdAt, lastSeenAt, revokedAt, connected}`. Tokens/hashes never returned.
- `POST /v1/devices/{id}/revoke` → `200 Device`; revocation is permanent and closes that device's live sockets. `POST /v1/devices/{id}/disconnect` → `{"device":Device,"disconnected":<n>}`; closes sockets without revoking. Unknown → `404 device_not_found`.
- `GET /v1/logs?limit=200` → `{"logs":[LogEntry]}` newest-first; limit defaults to 200, caps at 1000. `LogEntry` = `{id, ts, level, source, message}`. Messages redact common token/API-key shapes; credentials are never intentionally logged.

### Workers

`Worker` = `{id, projectId, profileId, profileRevision, name, modelAlias, modelName, effort, brief, status, currentActivity, turn, createdAt, updatedAt, startedAt?, finishedAt?, contextWindow?, usage, result, error, changedPaths, testEvidence}`. `changedPaths`/`testEvidence` are always arrays. Statuses: `queued`, `running`, `idle` (completed turn, no runtime), `failed`, `interrupted`, `cancelled`; clients also treat `dead` as terminal.

`usage` = `{input, output, cache, cacheRate, requests, context?, outputRate?}`: cumulative provider-reported prompt/completion/cached tokens, cached share of input (`0` when input is `0`), reported-round count, latest reported prompt tokens as `context`, and measured output rate in tokens/second. `context` is omitted until a round reports usage; `outputRate` is omitted when no round has both positive completion tokens and a positive measured output interval. `contextWindow` is the allowlisted model's context window (omitted/0 if the model pair is not executable by this Node); `startedAt`/`finishedAt` are RFC3339 run timestamps, omitted before start or for a queued Worker that never ran.

- `GET /v1/workers` → `{"workers":[Worker]}` creation order; `GET /v1/workers/{id}` → `Worker`.
- `POST /v1/workers` with `{requestId, projectId, profileId, modelAlias?, effort?, brief}` → `201 Worker` first processing. `requestId` required (≤200 chars), idempotent per action/body; replay returns stored status/body; reused with different action/body → `409 request_id_conflict`; identical in-flight request → `409 request_in_progress`. `projectId`/`profileId` required and must exist (`404 project_not_found`/`profile_not_found`); archived profile → `409 profile_archived`. Worker snapshots Profile prompt/model/name/provider/modelId/effort/revision and the allowlisted model context window. Non-empty optional `modelAlias`/`effort` override for this Worker only after validation; empty/omitted effort falls back to Profile effort then Model `defaultEffort`. Active count (`queued`+`running`) is limited per Project (`maxWorkers`) and globally (`limits.maxActiveWorkers`), else `409 worker_limit_reached`. Worker name = first non-empty brief line (≤80 chars), else Profile name.
- `POST /v1/workers/{id}/steer` with `{requestId, message}` → `200 Worker` when accepted. Message non-empty, ≤ `maxMessageBytes`; requestId idempotent for action `worker.steer:<id>`. Durable only while `running` (acceptance commits steer row, `worker.steer_accepted`, and response atomically); never aborts active tools/model request. Pending steers inject as user turns in order at the next safe boundary after a complete tool batch (or before an otherwise-final response becomes `idle`), then emit `worker.steer_applied`. Idle/terminal → `409 worker_not_running`. Errors: `400 invalid_request`, `404 worker_not_found`, `409 worker_not_running`/`request_id_conflict`/`request_in_progress`, `413 message_too_large`, `500 internal_error`.
- `POST /v1/workers/{id}/abort` with `{requestId}` → `200 Worker` after abort handling; requestId idempotent for `worker.abort:<id>`. Cancels active provider request/tools, kills bash process group with grace, discards unapplied steers, finalizes `cancelled` with empty result/error; terminal Workers return unchanged. Errors include `409 worker_not_running`, `500 internal_error`.

### Events and WebSocket replay

`GET /v1/events?after=<seq>&epoch=<epoch>&limit=<n>`: `after` non-negative; `limit` positive, default 200, clamped to `limits.eventReplayLimit` (default 1000). Response `{epoch, headSeq, reset, snapshot, events}`.

- Snapshot reset (`reset: true`, `events: []`) when `after`/`epoch` absent, epoch differs, `after > headSeq`, or `after` is older than retained window. `snapshot` = `{projects, models, profiles, workers, epoch, headSeq}` with full shapes.
- Otherwise `events` are retained events with `seq > after` ascending, capped by `limit`. Each event: `{epoch, seq, type, workerId, occurredAt, data}`. Types: `worker.created`/`worker.updated` (data = full public Worker), `worker.steer_accepted`/`worker.steer_applied` (data = `{requestId, message}`). Events publish only after durable SQLite commit.

`GET /v1/ws?after=<seq>&epoch=<epoch>` upgrades after normal HTTP bearer auth; use `ws://<origin-host>:<port>/v1/ws`. Messages:

- Snapshot reset: `{"type":"snapshot","epoch":"...","headSeq":12,"reset":true,"snapshot":{...}}`.
- Otherwise `{"type":"ready","epoch":"...","headSeq":12,"reset":false}`, then `{"type":"event","event":{...}}` for replayed `seq > after` and live events.

Node sends WebSocket pings every 30 seconds. A slow subscriber whose 256-event buffer overflows is disconnected; reconnect with the last seq/epoch and recover via snapshot. Worker execution continues regardless of phone connectivity.

## Worker execution contract

- **Provider boundary:** only allowlisted `opencode-go/deepseek-v4.1-flash` and `kimi-code/k3.1-pro` execute, over HTTPS Chat Completions using keys from Android Node Config. Missing key, unsupported Model pair, provider rejection, malformed stream, truncation, or invalid tool-argument JSON fails the round/Worker visibly; no model/endpoint substitution. Clean EOF or `[DONE]` without a non-empty `finish_reason` is truncation. Raw credentials are removed from surfaced errors and excluded from bash child environments.
- **Model/tool loop:** each Worker snapshots provider, model id, effort, Profile prompt/revision; opens the captured Project root at run start; sends bounded Chat Completions rounds preserving reasoning/tool-call replay; executes tools sequentially in returned order. `StartWorker` atomically persists the initial system+Profile-prompt+brief context, `turn=1`, and `awaiting_model=1`; provider responses commit the assistant message, real usage/timing, pending tool ledger rows, and `awaiting_model=0` before any tool runs; each bounded tool result commits its tool message, ledger state/result, changed paths/test evidence/activity, and event before the next call. No fixed round cap. Durable context is validated fail-closed (no synthetic missing tool results); reported usage and deterministic local digest compaction near 50% of model window are persisted with one compaction retry for context overflow or `length`; truncated tool calls never execute; persisted context has a 16 MiB hard cap.
- **Native tools/security:** fixed toolset `read`, `list`, `glob`, `grep`, `edit`, `write`, `bash`. File tools resolve inside the captured root with Go `os.Root`, bounded sizes/results, Go RE2 `grep`, atomic edits/writes, explicit escape/symlink-write failures. Bash runs `/bin/sh -c` as the node OS user with bounded command/output/time and a process group; timeout/abort sends SIGTERM then SIGKILL after `abortGraceSeconds`; pipe waits are bounded. Bash is **not sandboxed** (absolute paths, network, detached processes, files outside Project). File containment is name-resolution, not inode isolation (hard links, concurrent host changes, overlapping roots); no inter-Worker lock. `/v1/projects/read` enforces its own read-only containment.
- **Usage/speed/context:** each successful round records only real provider values: prompt/completion tokens and cached tokens from the stream usage block, incremented `requests`, and latest prompt tokens as `context`. Output generation timing is measured from the first output fragment (content, reasoning, or non-empty tool-call field) to the last output fragment, excluding prefill and stream trailer/EOF; `outputRate = sum(completion tokens) / sum(generation ms / 1000)` across rounds that have both positive values. Rounds without a usage block or measurable interval leave values absent (no fabricated zero/estimate). Web requests and cost are not reported by the Node worker and stay unavailable in Android.
- **Durability/activity:** each state change persists the Worker snapshot (including usage accumulator, `contextWindow`, `startedAt`/`finishedAt`) and `worker.updated` in one SQLite transaction. `turn` increments once per model round (never on `awaiting_model=1` recovery replay); `currentActivity` is `Thinking`, `Responding`, `Running <tool>`, `Resuming`, or empty; the public `Worker` shape is unchanged and internal context/ledger is never included in API responses/events/logs. Only successful file-tool changes enter `changedPaths` (bash untracked). `testEvidence` records bounded completed bash checks with exit/timeout status, never assistant claims. `result` is final visible assistant text only; a persisted final no-tool assistant finalizes `idle` without another provider request.
- **Steer/abort/restart:** steers are durable rows applied atomically in acceptance order (applied timestamp, user context messages, and `worker.steer_applied` events in one transaction) only at safe boundaries (never killing active tools). Abort cancels provider/tools, kills bash group, discards unapplied steers, reports `cancelled`, and cleans context. Graceful shutdown preserves resumable queued/running state for restart recovery instead of blanket interruption. Recovery resumes the same turn/provider request (provider replay may duplicate billing but not tool execution), executes pending tools once, reuses completed results, retries read-only running tools, and interrupts `edit`/`write`/`bash` or unknown uncommitted mutations with an explicit unknown-side-effects error and no replay. Crash during a mutating tool can leave partial external files with no rollback.

## Error codes

Common: `invalid_request`, `request_too_large`, `not_found`, `method_not_allowed`, `internal_error`, `unauthorized`, `forbidden`.

- Pairing/devices: `invalid_pairing_code`, `device_limit_reached`, `device_not_found`.
- Projects/models: `project_exists`, `project_name_conflict`, `project_not_found`, `project_in_use`, `invalid_project`, `model_exists`, `model_not_found`, `model_in_use`, `invalid_model`, `path_outside_root`, `permission_denied`, `file_too_large`, `not_text`, `unsupported_file_type`.
- Profiles/providers: `invalid_slug`, `slug_conflict`, `profile_not_found`, `profile_archived`, `profile_limit_reached`, `invalid_effort`, `prompt_too_large`, `provider_not_found`, `credentials_unavailable`, `revision_conflict`.
- Workers/idempotency: `worker_not_found`, `worker_limit_reached`, `worker_not_running`, `brief_too_large`, `message_too_large`, `request_id_conflict`, `request_in_progress`.
