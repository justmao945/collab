# Collab Server API

This document describes the current HTTP and WebSocket contract for `collab-server`.

## Transport and listeners

`collab-server` always runs **two plaintext HTTP listeners** with strict route isolation:

| Listener | Default | Configuration | Serves |
| --- | --- | --- | --- |
| Device LAN listener | `0.0.0.0:7443` | `-listen` / `-deviceListen` / `-device-listen` | `GET /healthz`, `POST /v1/pair`, authenticated `/v1/*`, and `GET /v1/ws` (WebSocket upgrade) |
| Admin loopback listener | `127.0.0.1:8080` | `-adminListen` / `-admin-listen` | `GET /healthz`, `/admin/api/*`, and the embedded Admin SPA/assets |

- Both listeners use plaintext HTTP. There is no transport encryption, certificate generation, certificate pinning, or HTTPS listener.
- The Admin listener must be a **numeric loopback address** (`127.x.x.x` or `::1`); startup rejects wildcard, LAN, hostname, and `localhost` values. It also rejects any request whose remote IP is not loopback (`403 forbidden`).
- The device listener serves only `/healthz` and `/v1/*`; Admin routes and static assets return `404` there. The Admin listener returns `404` for `/v1`, `/v1/*`, and unknown paths outside the SPA fallback.
- Admin static routes (`/`, `/assets/*`, SPA fallback) are served only on the Admin listener. The SPA is embedded in the binary from `server/internal/webassets/dist`.
- Common response headers include `Cache-Control: no-store`, `X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY`, `Referrer-Policy: no-referrer`, and a self-only Content Security Policy.

### Trusted-LAN warning

Device pairing, device API requests, bearer tokens, and WebSocket traffic are plaintext over the LAN. Anyone who can observe the network can read or reuse them. Use Collab only on a trusted private LAN; never expose the device listener to the public internet or untrusted networks.

## Configuration and startup

All mutable runtime configuration is stored in SQLite at `<dataDir>/collab.db`; there is no JSON runtime configuration file.

### CLI flags

- `-dataDir` / `-data-dir`: persistent data directory. Default is `$XDG_DATA_HOME/collab` or `~/.local/share/collab`.
- `-listen` / `-deviceListen` / `-device-listen`: device HTTP listen address (default `0.0.0.0:7443`).
- `-adminListen` / `-admin-listen`: loopback-only Admin HTTP listen address (default `127.0.0.1:8080`).
- `-publicOrigin` / `-public-origin`: bootstrap LAN `http://` public origin used only when creating the SQLite settings row on first startup.
- `-version`: print `collab-server <version>` and exit.

### First startup

On first startup `collab-server` creates the SQLite settings row with:

- server name = host name (or `collab-server`);
- default limits (table below);
- `publicOrigin` = `-publicOrigin` when supplied, otherwise an auto-derived `http://<LAN IPv4>:<listen-port>` origin.

Startup validates the settings and seeds built-in Models/Profiles once. Later startups use the stored SQLite settings. Listener flags remain process-level startup flags; a later `-publicOrigin` that differs from the stored value is ignored with a log note.

`publicOrigin` must be a plaintext `http://host[:port]` origin with no userinfo, path, query, or fragment. It must be LAN-reachable: `localhost`, loopback IPs, unspecified/wildcard IPs, and `https://` origins are rejected.

### SQLite storage and seeding

SQLite tables include `settings`, `projects`, `models`, `profiles`, `workers`, `worker_steers`, `devices`, `events`, `idempotency`, `logs`, and `meta`. Worker model context is in memory; public Worker state, steers, idempotency, and events are durable in SQLite. Native Workers spawn no host process. Older schema columns `settings.omp_path` and `workers.session_dir` are dropped in place by the preserving migration. On startup before serving, unfinished (`status_code=0`) idempotency rows are removed so a crash cannot leave a request ID permanently in progress; completed responses are preserved. Create/steer mutations commit atomically with their HTTP responses, while an abort retry reaches the persisted terminal Worker snapshot and completes its response.

Built-in defaults are seeded once using the `meta` key `builtin_defaults_v1`:

| Model alias | Name | Provider | Model ID | Efforts | Default effort |
| --- | --- | --- | --- | --- | --- |
| `deepseek-v4.1-flash` | DeepSeek V4.1 Flash | `opencode-go` | `deepseek-v4.1-flash` | `low, high, max` | empty (runtime resolves `high`) |
| `k3.1-pro` | Kimi K3.1 Pro | `kimi-code` | `k3.1-pro` | `low, high, max` | `high` |

| Profile ID/slug | Name | Model alias | Effort | Intended use |
| --- | --- | --- | --- | --- |
| `task` | General Worker | `deepseek-v4.1-flash` | empty | General coding, debugging, refactoring, tests, and docs |
| `designer` | Designer | `k3.1-pro` | `high` | UI/UX, visual and interaction design and implementation |

Seeding skips any model alias or profile ID/slug that already exists. Once the marker is set, later user edits, archives, deletions, and replacements are never overwritten or recreated.

### Limits

`limits` is stored as a single JSON object inside the SQLite settings row. Defaults:

| Limit | Default | Meaning |
| --- | ---: | --- |
| `maxActiveWorkers` | 16 | Global queued + running Workers |
| `maxRequestBytes` | 1048576 | Max API request body bytes |
| `maxBriefBytes` | 65536 | Max Worker brief bytes |
| `maxMessageBytes` | 16384 | Max steer message bytes |
| `maxPromptBytes` | 65536 | Max Profile prompt bytes |
| `maxReadBytes` | 262144 | Max project-read response text bytes |
| `maxReadLines` | 2000 | Max project-read lines |
| `maxReadFileBytes` | 4194304 | Max project-read source file bytes |
| `maxDirectoryEntries` | 1000 | Max directory entries returned |
| `eventRetention` | 5000 | Retained event rows |
| `eventReplayLimit` | 1000 | Max events replayed per request |
| `pairingCodeTTLSeconds` | 300 | Pairing code lifetime |
| `toolTimeoutSeconds` | 120 | Default and maximum bash tool timeout (1-600) |
| `abortGraceSeconds` | 5 | Bash/process-group abort grace before SIGKILL (1-120) |
| `logRetention` | 2000 | Retained log rows |
| `maxDevices` | 200 | Non-revoked devices |
| `maxProfiles` | 200 | Profiles stored |

## Authentication and common responses

- **Device routes** (`/v1/*` except `/v1/pair`) require `Authorization: Bearer <deviceToken>`. Tokens are 32 random bytes encoded as unpadded base64url. The server stores only the SHA-256 hex hash. Missing, invalid, or revoked tokens return `401 unauthorized`.
- **Pairing** (`POST /v1/pair`) is unauthenticated and consumes a one-time pairing code.
- **Admin API** (`/admin/api/*`) requires the header `X-Collab-Admin: 1` on every method. There is no login, session, cookie, or admin token; access control is the loopback listener plus loopback remote-IP check plus this CSRF header. The embedded Admin UI sends the header automatically.
- Request bodies are a single JSON value; malformed JSON or trailing JSON data returns `400 invalid_request`; oversize bodies return `413 request_too_large`. Unknown JSON fields are ignored.
- Error response shape: `{"error":{"code":"<code>","message":"<message>"}}`.

`GET /healthz` on either listener returns:

```json
{"status":"ok","version":"0.1.0"}
```

## Pairing QR

Admin `POST /admin/api/pairing` creates a pairing code and returns a view with a PNG data URL. The QR text (`qrPayload`) and `payload` object are exactly:

```json
{"v":1,"origin":"http://192.168.1.20:7443","code":"one-time-code","name":"Server Name"}
```

Field order is `v`, `origin`, `code`, `name`. `origin` is the SQLite `publicOrigin`. The QR contains no device token, model credentials, certificate data, or pin.

- Pairing codes live in server memory only, are single-use, and expire after `limits.pairingCodeTTLSeconds` (default 300 seconds). Restarting the server invalidates outstanding codes.
- Up to 16 active pairing codes may exist at once; exceeding this returns `409 pairing_limit_reached`.
- A pairing code is consumed by `POST /v1/pair`; reusing an expired or unknown code returns `401 invalid_pairing_code`.

## Device API (`/v1/*`)

All routes below except `/v1/pair` require the device bearer token.

### Pair

`POST /v1/pair`

```json
{"code":"one-time-code","deviceName":"My Phone"}
```

- `deviceName` is 1-100 characters; `code` is required.
- Success `200`: `{"deviceId":"...","deviceToken":"...","serverName":"..."}`. The token is returned only once; store it securely.
- Errors: `400 invalid_request`, `401 invalid_pairing_code`, `409 device_limit_reached`.

### Projects and file reads

`GET /v1/projects` returns managed projects without host paths:

```json
{"projects":[{"id":"demo","name":"Demo"}]}
```

`POST /v1/projects/read`

```json
{"projectId":"demo","path":"src/main.ts","offset":0,"limit":200}
```

- `path` is relative to the project root. Absolute paths, `..` traversal, and symlink escapes (including broken symlinks) return `403 path_outside_root`.
- Missing paths return `404 not_found`; permission problems return `403 permission_denied`.
- Directories return `{"kind":"directory","entries":[{"name":"src","directory":true}]}`. Directory entries are sorted by name; `offset` skips entries; `limit` defaults/caps at `maxDirectoryEntries`.
- Regular UTF-8 text files return `{"kind":"file","content":"...","truncated":false}`. Files containing NUL bytes or invalid UTF-8 return `415 not_text`; non-regular files return `400 unsupported_file_type`; files larger than `maxReadFileBytes` return `413 file_too_large`.
- File `offset` is a line index and `limit` is a max line count; output is also capped by `maxReadBytes` and `maxReadLines`. This endpoint's containment is separate from Worker tools; it is not a sandbox for bash.

### Model catalog

`GET /v1/catalog` returns non-secret catalog metadata:

```json
{"models":[{"alias":"deepseek-v4.1-flash","name":"DeepSeek V4.1 Flash","provider":"opencode-go","modelId":"deepseek-v4.1-flash","efforts":["low","high","max"],"defaultEffort":""}]}
```

Model provider credentials never appear in this API.

### Profiles

Profiles are shared by device and Admin APIs. A Profile shape is:

```json
{
  "id": "profile-uuid",
  "slug": "reviewer",
  "name": "Reviewer",
  "intendedUse": "Reviews changes",
  "prompt": "System prompt text",
  "modelAlias": "deepseek-v4.1-flash",
  "effort": "low",
  "revision": 1,
  "archived": false
}
```

Routes on the device listener:

- `GET /v1/profiles` -> `{"profiles":[Profile]}` (all profiles, including archived, in stable creation order).
- `POST /v1/profiles` with `{slug?, name, intendedUse?, prompt?, modelAlias, effort?}` -> `201 Profile`, `revision: 1`. Slug defaults to a slugified name. Omitted `prompt` defaults to `""`.
- `PUT /v1/profiles/{id}` with `{slug?, name, intendedUse?, prompt?, modelAlias, effort?, revision}` -> `200 Profile`, `revision + 1`.
  - `revision` is required and must match the current revision (`409 revision_conflict` otherwise).
  - **`prompt` is optional on update:** when the field is omitted, the stored prompt is preserved unchanged; when present (including `""`), it replaces the stored prompt. The Admin UI always omits `prompt`; programmatic/mobile clients may still provide it.
  - Omitting `slug` keeps the existing slug; omitting `effort` means `""` (model default). An archived profile cannot be updated (`409 profile_archived`).
- `DELETE /v1/profiles/{id}?revision=N` (or JSON body `{"revision":N}`) -> `200 Profile` with `archived: true` and revision incremented. Revision is optional but checked when supplied.

Validation: name 1-100 chars, intendedUse ≤ 500 chars, prompt ≤ `maxPromptBytes`, `modelAlias` must exist in the catalog, non-empty `effort` must be listed in that model's `efforts`, slug lowercase `[a-z0-9][a-z0-9-]{0,63}`. Errors include `invalid_request`, `invalid_model`, `invalid_effort`, `invalid_slug`, `prompt_too_large`, `slug_conflict`, `profile_limit_reached`, `profile_not_found`, `profile_archived`, `revision_conflict`.

### Workers

A Worker is the immutable task snapshot returned by APIs:

```json
{
  "id": "worker-uuid",
  "projectId": "demo",
  "profileId": "task",
  "profileRevision": 1,
  "name": "Fix the failing test",
  "modelAlias": "deepseek-v4.1-flash",
  "modelName": "DeepSeek V4.1 Flash",
  "effort": "",
  "brief": "Fix the failing test",
  "status": "queued",
  "currentActivity": "",
  "turn": 0,
  "createdAt": "2026-01-01T00:00:00Z",
  "updatedAt": "2026-01-01T00:00:00Z",
  "result": "",
  "error": "",
  "changedPaths": [],
  "testEvidence": []
}
```

Statuses: `queued`, `running`, `idle` (completed a turn; no runtime process remains), `failed`, `interrupted`, `cancelled`, `dead`. `changedPaths` and `testEvidence` are always arrays.

- `GET /v1/workers` -> `{"workers":[Worker]}` in stable creation order.
- `GET /v1/workers/{id}` -> `Worker`.
- `POST /v1/workers` with `{requestId, projectId, profileId, modelAlias?, effort?, brief}` -> `201 Worker` on first processing.
  - `requestId` is required (max 200 chars) and idempotent for this action and body. Replaying the same request returns the stored status/body; reusing a `requestId` with a different action/body returns `409 request_id_conflict`; an identical request still running returns `409 request_in_progress`.
  - `projectId` and `profileId` are required and must exist. Archived profiles return `409 profile_archived`; missing project/profile return `404 project_not_found` / `404 profile_not_found`.
  - The Worker snapshots the Profile prompt, model alias, model name/provider/modelId, effort, and Profile revision. Optional non-empty `modelAlias` and/or `effort` override the Profile selection for this new Worker only after catalog/effort validation.
  - Active Worker count (`queued` + `running`) is limited per project by the Project's `maxWorkers` and globally by `limits.maxActiveWorkers`; exceeding either returns `409 worker_limit_reached`.
  - Worker name is derived from the first non-empty brief line (max 80 chars), falling back to the Profile name.
- `POST /v1/workers/{id}/steer` with `{requestId, message}` -> `200 Worker` when accepted.
  - `message` must be non-empty and ≤ `maxMessageBytes`. `requestId` is idempotent for the `worker.steer:<id>` action.
  - Native steer does not abort the current tool or model request. Acceptance is durable while the Worker is `running` (`worker.steer_accepted`); pending messages are injected as user turns only at the next safe model boundary after the complete tool batch (or just before an otherwise-final response transitions to `idle`), and only then emit `worker.steer_applied`. Acceptance and its HTTP response are committed in one SQLite transaction. Idle/terminal Workers return `409 worker_not_running`.
  - Errors: `400 invalid_request`, `404 worker_not_found`, `409 worker_not_running`, `409 request_id_conflict`, `409 request_in_progress`, `413 message_too_large`, `500 internal_error`.
- `POST /v1/workers/{id}/abort` with `{requestId}` -> `200 Worker` after abort handling. `requestId` is idempotent for `worker.abort:<id>`. Abort cancels the active provider HTTP request, cancels filesystem tools, kills the bash process group with configured grace, discards unapplied steers, and transitions to `cancelled` with empty result/error. Already terminal Workers are returned unchanged. Errors include `409 worker_not_running`, `500 internal_error`.

### Events and replay

`GET /v1/events?after=<seq>&epoch=<epoch>&limit=<n>`

- `after` must be non-negative; `limit` is positive and clamped to `limits.eventReplayLimit` (default 200).
- A snapshot reset (`reset: true`) is returned when `after` or `epoch` is absent, the supplied epoch differs from the current server epoch, `after > headSeq`, or `after` is older than the retained event window.
- Response:

```json
{
  "epoch": "current-epoch",
  "headSeq": 12,
  "reset": false,
  "snapshot": null,
  "events": []
}
```

When `reset` is true, `events` is `[]` and `snapshot` contains `{projects, models, profiles, workers, epoch, headSeq}`. When false, `events` contains retained events with `seq > after` in ascending order, capped by `limit`.

Event types:

- `worker.updated`: `data` is the full public `Worker` snapshot.
- `worker.steer_accepted`: `data` is `{"requestId":"...","message":"..."}`.
- `worker.steer_applied`: `data` is `{"requestId":"...","message":"..."}`.

Each event has `{epoch, seq, type, workerId, occurredAt, data}`. Events are emitted only after durable SQLite commit, with monotonically increasing `seq`.

### WebSocket replay

`GET /v1/ws?after=<seq>&epoch=<epoch>` upgrades to a WebSocket on the device listener after normal HTTP bearer authentication. Use `ws://<origin-host>:<port>/v1/ws` (or the equivalent host/port from the QR origin). The server sends:

- `{"type":"snapshot","epoch":"...","headSeq":12,"reset":true,"snapshot":{...}}` when a reset/snapshot is required;
- otherwise `{"type":"ready","epoch":"...","headSeq":12,"reset":false}` followed by `{"type":"event","event":{...}}` messages for replayed `seq > after` events and then live events.

The server sends WebSocket pings every 30 seconds. A slow subscriber whose 256-event buffer overflows is disconnected; clients should reconnect with the last seen sequence or epoch and recover via reset/snapshot. Worker execution continues regardless of phone connectivity.

## Admin API (`/admin/api/*`)

All Admin API requests require `X-Collab-Admin: 1` and must arrive on the loopback Admin listener from a loopback remote address.

### Overview

`GET /admin/api/overview` returns:

```json
{
  "serverName": "server name",
  "version": "0.1.0",
  "startedAt": "2026-01-01T00:00:00Z",
  "projects": 2,
  "models": 2,
  "profiles": 2,
  "archivedProfiles": 0,
  "workers": 3,
  "workersByStatus": {"idle": 2, "running": 1},
  "devices": 1,
  "activeDevices": 1,
  "connectedDevices": 1,
  "epoch": "current-epoch",
  "headSeq": 12,
  "oldestSeq": 1,
  "eventRetention": 5000
}
```

### Projects

A `ProjectDetail` is `{id, name, root, maxWorkers, activeWorkers, revision}`.

- `GET /admin/api/projects` -> `{"projects":[ProjectDetail]}` in stable creation order.
- `POST /admin/api/projects` with `{id, name, root, maxWorkers?}` -> `201 ProjectDetail` (`revision: 1`, `activeWorkers: 0`; `maxWorkers` defaults to 2).
  - `id` must match `^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$`; `name` 1-100 chars and unique case-insensitively; `root` must be an existing absolute directory and is canonicalized; `maxWorkers` must be `1..limits.maxActiveWorkers`.
  - Errors: `400 invalid_project`, `409 project_exists`, `409 project_name_conflict`.
- `PUT /admin/api/projects/{id}` with `{name, root, maxWorkers, revision}` (optional `id` must match) -> `200 ProjectDetail` with revision incremented.
  - Errors: `400 invalid_request` / `invalid_project`, `404 project_not_found`, `409 revision_conflict`, `409 project_name_conflict`.
  - Editing a Project root affects Workers started later and subsequent `/v1/projects/read` calls; an active Worker retains the Project root captured at run start for its native file tools.
- `DELETE /admin/api/projects/{id}?revision=N` (or JSON body `{"revision":N}`) -> `{"deleted":true,"id":"..."}`.
  - Deletion is refused with `409 project_in_use` while any Worker (active or historical) references the Project. Revision is optional but checked when supplied (`409 revision_conflict`).

### Models

Admin model shape is the non-secret `CatalogModel` plus `revision`: `{alias, name, provider, modelId, efforts, defaultEffort, revision}`.

- `GET /admin/api/models` -> `{"models":[AdminModel]}` in stable creation order.
- `POST /admin/api/models` with `{alias, name, provider, modelId, efforts?, defaultEffort?}` -> `201 AdminModel` (`revision: 1`).
- `PUT /admin/api/models/{alias}` with the same fields plus required `revision` -> `200 AdminModel` with revision incremented. Alias is immutable; a supplied alias must match the path.
- `DELETE /admin/api/models/{alias}?revision=N` (or body revision) -> `{"deleted":true,"alias":"..."}`. Refused with `409 model_in_use` while referenced by any Profile or Worker.

Validation: alias/provider match `^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$`; name 1-100 chars; `modelId` non-empty, ≤ 200 chars, no whitespace/control chars and no leading `-`; `efforts` may be empty and must use unique values from `off, minimal, low, medium, high, xhigh, max, persistent, auto`; `defaultEffort` is either empty or one of `efforts`. Errors: `invalid_model`, `model_exists`, `model_not_found`, `revision_conflict`, `model_in_use`.

### Profiles

Admin routes use the same Profile shape and validation as `/v1/profiles`:

- `GET /admin/api/profiles` -> `{"profiles":[Profile]}`
- `POST /admin/api/profiles` -> `201 Profile`
- `PUT /admin/api/profiles/{id}` -> `200 Profile` with required `revision`
- `DELETE /admin/api/profiles/{id}?revision=N` -> `200 Profile` archived with revision incremented

Admin UI behavior: profile prompts are displayed read-only and every Admin create/update payload **omits `prompt`**, so Admin edits preserve the stored prompt. The server API still honors an explicitly supplied `prompt` from programmatic or device clients.

### Settings

`GET /admin/api/settings` returns:

```json
{
  "serverName": "server name",
  "version": "0.1.0",
  "listen": "0.0.0.0:7443",
  "adminListen": "127.0.0.1:8080",
  "publicOrigin": "http://192.168.1.20:7443",
  "dataDir": "/home/user/.local/share/collab",
  "startedAt": "2026-01-01T00:00:00Z",
  "epoch": "current-epoch",
  "headSeq": 12,
  "revision": 1,
  "projects": [ProjectDetail],
  "models": [AdminModel],
  "limits": {"maxActiveWorkers": 16, "...": 0}
}
```

`PUT /admin/api/settings` with `{serverName, publicOrigin, limits?, revision}`:

- `revision` is required; stale revisions return `409 revision_conflict`.
- `limits` is optional; when omitted the stored limits are preserved. When supplied, provide the complete numeric limits object; partial objects fail validation.
- `publicOrigin` must be a LAN-reachable `http://` origin as described above. `serverName` is 1-100 characters.
- Every Project's `maxWorkers` must be ≤ the candidate `limits.maxActiveWorkers`.
- Success `200` returns the updated settings payload (with revision incremented). The new limits apply immediately to request/Worker-count checks and to newly started Worker runs; pairing TTL changes apply to new codes; server name and public origin are reflected in QR codes and APIs.

Errors: `400 invalid_request`, `409 revision_conflict`.

### Pairing

- `GET /admin/api/pairing` -> `{"serverName":"...","origin":"http://...","codes":[PairingView]}`.
- `POST /admin/api/pairing` -> `201 PairingView`.
- `POST /admin/api/pairing/{code}/revoke` or `DELETE /admin/api/pairing/{code}` -> `{"revoked":true}`; unknown code returns `404 pairing_code_not_found`.

`PairingView` is:

```json
{
  "code": "one-time-code",
  "expiresAt": "2026-01-01T00:05:00Z",
  "payload": {"v":1,"origin":"http://192.168.1.20:7443","code":"one-time-code","name":"Server Name"},
  "qrPayload": "{\"v\":1,\"origin\":\"http://192.168.1.20:7443\",\"code\":\"one-time-code\",\"name\":\"Server Name\"}",
  "qrPngDataUrl": "data:image/png;base64,..."
}
```

### Devices

- `GET /admin/api/devices` -> `{"devices":[Device]}` including revoked devices, with live `connected` computed from WebSocket subscribers. Device tokens and hashes are never returned.
  - Device shape: `{id, name, createdAt, lastSeenAt, revokedAt, connected}`.
- `POST /admin/api/devices/{id}/revoke` -> `200 Device`. Revocation is permanent for that token and closes live sockets for the device.
- `POST /admin/api/devices/{id}/disconnect` -> `{"device":Device,"disconnected":<n>}`; closes live sockets without revoking the token.
- Unknown device -> `404 device_not_found`.

### Workers

- `GET /admin/api/workers` -> `{"workers":[Worker]}` (same public Worker shape as the device API; never includes prompts, tokens, or server-only record fields).
- `GET /admin/api/workers/{id}` -> `{"worker":Worker,"steers":[WorkerSteer]}`. A steer is `{requestId, workerId, message, acceptedAt, appliedAt}`; `appliedAt` is empty until a safe model boundary injects it.
- `POST /admin/api/workers/{id}/steer` with `{message}` -> `200 Worker` after native steer acceptance. Admin mutations generate a server request ID; accepted steers appear in the worker's steer history and events.
- `POST /admin/api/workers/{id}/abort` -> `200 Worker`.
- Errors: `400 invalid_request`, `404 worker_not_found`, `409 worker_not_running`, `413 message_too_large`, `500 internal_error`.

### Logs

`GET /admin/api/logs?limit=200` returns `{"logs":[LogEntry]}` newest first; limit defaults to 200 and caps at 1000. Each entry is `{id, ts, level, source, message}`. Log messages are redacted for common bearer/API-key/token shapes; device tokens, admin secrets, and provider credentials are never intentionally logged.

## Worker execution contract

The server runs native Workers in-process with a single-threaded model/tool loop; no host agent process is spawned.

- **Provider boundary:** allowlisted `opencode-go/deepseek-v4.1-flash` and `kimi-code/k3.1-pro` use HTTPS Chat Completions with server-side environment credentials `COLLAB_OPENCODE_GO_API_KEY` and `COLLAB_KIMI_CODE_API_KEY`. Keys are never stored in SQLite, returned by Admin/device APIs, placed in QR/events, or intentionally logged. A missing key, unsupported catalog pair, provider rejection, malformed stream, or truncation failure transitions the Worker visibly to `failed`; the server never substitutes another model or endpoint. Clean stream EOF or `[DONE]` without a non-empty `finish_reason` is rejected as truncation, and tool calls whose arguments are not a valid JSON object fail the round before any tool executes. Raw credential values are removed from surfaced provider errors and are not inherited by bash child processes; same-user processes may still inspect accessible host state, so this is not a credential sandbox.
- **Model/tool loop:** each Worker snapshots provider, model id, effort, Profile prompt, and Profile revision. It opens the Project root at run start, sends bounded Chat Completions rounds, preserves reasoning/tool-call replay, executes tool calls sequentially, and appends every tool result before the next request. There is no fixed model-round cap. Context uses reported usage and a deterministic local digest compaction near 50% of the model window; one recovery attempt is allowed for provider context overflow or `length`, and a truncated response never executes partial tool calls.
- **Native tools:** `read`, `list`, `glob`, `grep`, `edit`, `write`, and `bash` are the complete Worker toolset. File tools resolve paths inside the captured Project root with Go `os.Root` containment, bounded sizes/results, atomic replace for edit/write, and explicit failure for escapes or symlink write targets. `grep` uses Go RE2. Bash runs `/bin/sh -c` as the server OS user with bounded command/output/time and a per-command process group; timeout/abort sends SIGTERM to the group then SIGKILL after `abortGraceSeconds`, and pipe waiting is bounded after shell exit. Descendants that escape via a new session/process group (`setsid`) are not reliably killed.
- **Security boundary:** bash is **not sandboxed**. It can read/write absolute paths permitted to the server user, use the network, start detached processes, and alter files outside the Project. Timeout/abort does not reliably terminate detached descendants that create a new session/process group (`setsid`), though returned tool waits are bounded. File-tool containment is name-resolution containment, not inode isolation (hard links, concurrent host changes, and overlapping project roots are possible). There is no inter-Worker file lock. `/v1/projects/read` enforces its own read-only containment separately.
- **Durability and activity:** each public state change persists the Worker snapshot and `worker.updated` in one SQLite transaction. `turn` increments per model request round; `currentActivity` reports `Thinking`, `Responding`, `Running <tool>`, or empty. Only successful file-tool changes enter `changedPaths`; bash changes are untracked. `testEvidence` records only bounded completed bash commands recognized as checks with exit/timeout status, never assistant claims. `result` is the final visible assistant text only.
- **Steer/abort:** accepted steers are durable rows injected in acceptance order only at safe model boundaries; an active tool is never killed by steer. Abort cancels the current provider request and tools, terminates the bash group, discards unapplied steers, and reports `cancelled`. On graceful shutdown or server restart, `queued`/`running` Workers become `interrupted` (error `server shutting down` or `server restarted while worker was active`) and are never automatically replayed; a crash during a tool can leave partial external filesystem effects because there is no rollback.

## Error codes quick reference

Common: `invalid_request`, `request_too_large`, `not_found`, `method_not_allowed`, `internal_error`, `unauthorized`, `forbidden`.

Pairing/device: `invalid_pairing_code`, `pairing_limit_reached`, `pairing_code_not_found`, `device_limit_reached`, `device_not_found`.

Projects/models: `project_exists`, `project_name_conflict`, `project_not_found`, `project_in_use`, `invalid_project`, `model_exists`, `model_not_found`, `model_in_use`, `invalid_model`.

Profiles: `invalid_slug`, `slug_conflict`, `profile_not_found`, `profile_archived`, `profile_limit_reached`, `invalid_effort`, `prompt_too_large`, `revision_conflict`.

Workers/idempotency: `worker_not_found`, `worker_limit_reached`, `worker_not_running`, `invalid_model`, `invalid_effort`, `brief_too_large`, `message_too_large`, `request_id_conflict`, `request_in_progress`.

Project read: `path_outside_root`, `not_found`, `permission_denied`, `file_too_large`, `not_text`, `unsupported_file_type`.
