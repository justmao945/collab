# Collab Node API

This document describes the current HTTP/WebSocket contract for `collab-node` and the Android **Node Config** client, plus the local-only Unix control socket used by `collab-node qr`. The protocol and SQLite schema are latest-only: there are no legacy routes, flags, config files, or database migrations. The node rejects unsupported old SQLite schemas and never automatically deletes its database; Android Room v6 uses `fallbackToDestructiveMigration`, so an older app database is recreated on open and local chat, any legacy document data, and pairing are lost. Back up `<dataDir>/collab.db` and `<dataDir>/credentials.key` before upgrading; re-pairing may be required.

## Transport and listeners

`collab-node serve` runs one plaintext LAN HTTP listener with strict authentication and one private local Unix-domain control socket for fresh pairing QR requests:

| Listener | Default | Configuration | Serves |
| --- | --- | --- | --- |
| Node LAN listener | `0.0.0.0:7443` | `-listen` (`collab-node serve`) | `GET /healthz`, `POST /v1/pair`, authenticated `/v1/*`, and `GET /v1/ws` (WebSocket upgrade) |
| Local control socket | `<dataDir>/control.sock` | fixed under `-dataDir` (`serve` and `qr`), data directory mode `0700`, socket mode `0600` | `POST /pairing` only (fresh pairing code and QR data; current OS user only) |

- There is no browser console or separate config listener. **Node Config** runs in the Android app and uses the same authenticated `/v1` API.
- The local control socket is a Unix-domain socket, not a LAN listener. It is accessible only to the current OS user, is never exposed on the LAN, and is not part of `/v1`. It returns only fresh pairing data (`{code,expiresAt,payload,qr}`), never device tokens, provider keys, or Node Config data.
- All LAN traffic is plaintext HTTP/WS. There is no transport encryption, certificate generation, certificate pinning, or HTTPS listener.
- Common LAN API response headers include `Cache-Control: no-store`, `X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY`, `Referrer-Policy: no-referrer`, and a self-only Content Security Policy.

### Trusted-LAN warning

Node pairing, Node Config, device API requests, bearer tokens, and WebSocket traffic are plaintext over the LAN. Anyone who can observe the network can read or reuse them. Use Collab only on a trusted private LAN; never expose the node listener to the public internet or untrusted networks.

## Configuration and startup

All mutable runtime configuration is stored in SQLite at `<dataDir>/collab.db`; there is no JSON runtime configuration file. Provider API keys are configured only through the Android Node Config `/v1` API, stored AES-GCM encrypted in SQLite, and write-only. The random encryption key is the separate runtime file `<dataDir>/credentials.key` (mode `0600`, not user configuration); a database backup needs that file to restore saved credentials. There are no environment-variable or config-file provider credentials and no `source` field.

### CLI subcommands and flags

CLI commands are explicit: there is no implicit `serve` command and no legacy flag alias.

- `collab-node serve [-dataDir DIR] [-listen HOST:PORT] [-publicOrigin URL]` starts the foreground Node service inside that process; this is the systemd `ExecStart` target. It never creates or prints a pairing QR on startup and has no TTY requirement or Enter handler.
  - `-dataDir`: persistent data directory. Default is `$XDG_DATA_HOME/collab` or `~/.local/share/collab`. `serve` creates/tightens it to mode `0700`.
  - `-listen`: node HTTP listen address (default `0.0.0.0:7443`).
  - `-publicOrigin`: bootstrap LAN `http://` public origin used only when creating the SQLite node row on first startup.
- `collab-node qr [-dataDir DIR]` requests a fresh pairing code/QR from the already-running Node over `<dataDir>/control.sock` using a bounded HTTP timeout, prints the compact Unicode QR, expiry, and pairing instructions to stdout, then exits. `-dataDir` defaults to the same path as `serve`. It does not start, stop, or restart the Node, does not require a TTY, and closing its terminal/window does not affect the Node or its Workers. Errors when the Node is not running or the socket is stale identify the missing/stale control socket and suggest starting `collab-node serve`.
- `collab-node -version` (or `--version`): print `collab-node <version>` and exit.
- `collab-node help` / `-h` / `--help`: print concise usage and exit.

### Startup and QR pairing

Start the Node service with `collab-node serve`. It binds the LAN listener and the private local control socket, opens SQLite, seeds built-ins, and serves until a signal or fatal listener error; it does **not** create or print a pairing QR on startup.

To pair, run `collab-node qr` as a separate process/terminal while the Node is running. It prints a compact Unicode QR code, its expiry, and pairing instructions to stdout. Scan it in the Android app to pair and open **Node Config**; the phone receives a device token once and the node stores only its SHA-256 hash. Each `qr` request creates a fresh one-time code via `Node.CreatePairingCode` over the local control socket, replacing and invalidating any previous code without restarting Workers. `qr` exits immediately after printing; closing the QR terminal or its window never stops the Node or its Workers.

### Local control socket endpoint

`collab-node serve` serves only this endpoint on the Unix-domain control socket at `<dataDir>/control.sock` (socket mode `0600` inside a data directory mode `0700`):

`POST /pairing`

- No device bearer token is used; access control is the current-user-only Unix socket permissions. No request body is required.
- Success `200` returns the fresh pairing data from `Node.CreatePairingCode()`:

```json
{
  "code": "one-time-code",
  "expiresAt": "2026-01-01T00:05:00Z",
  "payload": "{\"v\":1,\"origin\":\"http://192.168.1.20:7443\",\"code\":\"one-time-code\",\"name\":\"Node Name\"}",
  "qr": "<compact Unicode QR>"
}
```

- Errors use the same `{"error":{"code":"...","message":"..."}}` shape: `404 not_found` for other paths, `405 method_not_allowed` for non-POST, and `500 internal_error` if pairing-code creation fails.
- Calling `POST /pairing` again creates a fresh code and invalidates the previous one; each `collab-node qr` command makes one such request and then exits. This endpoint is never available on LAN `/v1` and never returns device tokens or provider credentials.
- Socket lifecycle: `serve` binds the control socket before opening/mutating SQLite so a duplicate Node cannot touch a live Node's database. An existing non-socket path is refused and never unlinked. An existing socket is probed with a bounded dial: a live listener causes startup to fail without hijacking it; a stale socket (connection refused after a crash) is removed and replaced. Graceful shutdown stops both LAN and local control listeners, removes only the socket owned by this process, and permits service restart; a crash leaves a stale socket that the next start safely replaces.

The QR payload text is exactly:

```json
{"v":1,"origin":"http://192.168.1.20:7443","code":"one-time-code","name":"Node Name"}
```

Field order is `v`, `origin`, `code`, `name`. `origin` is the node `publicOrigin` and is also the base URL for `/v1` and `/v1/ws`. It must match a device listener the phone can reach; changing it does not rebind listeners, and existing paired devices may need to re-pair if the origin or address changed. The QR contains no device token or provider API keys.

- Pairing codes live in node memory only, are single-use, and expire after `limits.pairingCodeTTLSeconds` (default 300 seconds); TTL changes apply to new codes. Each `collab-node qr` request, printing a fresh QR, or restarting the node invalidates the previous code.
- On first `serve` startup the node creates the SQLite settings row with node name = host name (or `collab-node`), default limits, and `publicOrigin` = `-publicOrigin` when supplied, otherwise an auto-derived `http://<LAN IPv4>:<listen-port>` origin.
- `serve` validates settings and seeds built-in Models/Profiles once. Later startups use the stored SQLite settings; `-publicOrigin` only bootstraps first-run settings, and a differing later value is ignored with a log note. Listener flags remain startup flags.

### Limits

`limits` is stored as a single JSON object inside the SQLite node settings row. All 17 limits are editable in Android Node Config; untouched or collapsed groups are preserved on save. Defaults:

| Limit | Default | Meaning |
| --- | ---: | --- |
| `maxActiveWorkers` | 16 | Global queued + running Workers |
| `maxRequestBytes` | 1048576 | Max API request body bytes |
| `maxBriefBytes` | 65536 | Max Worker brief bytes |
| `maxMessageBytes` | 16384 | Max steer message bytes |
| `maxPromptBytes` | 65536 | Max Profile prompt bytes |
| `maxReadBytes` | 262144 | Max text bytes for `/v1/projects/read` and native `read` |
| `maxReadLines` | 2000 | Max lines for `/v1/projects/read` and native `read` |
| `maxReadFileBytes` | 4194304 | Max source file bytes for `/v1/projects/read`, native `read`, and native `grep` |
| `maxDirectoryEntries` | 1000 | Max directory entries for `/v1/projects/read` and native `list` |
| `eventRetention` | 5000 | Retained event rows (pruned on later event writes) |
| `eventReplayLimit` | 1000 | Max events replayed per request (omitted query `limit` defaults to 200) |
| `pairingCodeTTLSeconds` | 300 | Lifetime for new pairing codes |
| `toolTimeoutSeconds` | 120 | Default and maximum bash tool timeout for new Worker runs (1-600) |
| `abortGraceSeconds` | 5 | Bash/process-group abort grace for new Worker runs before SIGKILL (1-120) |
| `logRetention` | 2000 | Retained log rows (pruned on later log writes) |
| `maxDevices` | 200 | Non-revoked devices |
| `maxProfiles` | 200 | Profiles stored |

Stored limits must match the current schema; there is no backfill or migration for older or missing limit keys.

### SQLite storage and seeding

SQLite tables include `settings`, `projects`, `models`, `profiles`, `provider_credentials`, `workers`, `worker_steers`, `devices`, `events`, `idempotency`, `logs`, and `meta`; provider API keys are stored AES-GCM encrypted in `provider_credentials`. The encryption key is the separate runtime file `<dataDir>/credentials.key` (mode `0600`), not user configuration. Worker model context is in memory; public Worker state, steers, idempotency, and events are durable in SQLite. Native Workers spawn no host process. On startup before serving, unfinished (`status_code=0`) idempotency rows are removed so a crash cannot leave a request ID permanently in progress; completed responses are preserved. Create/steer mutations commit atomically with their HTTP responses, while an abort retry reaches the persisted terminal Worker snapshot and completes its response.

Built-in defaults are seeded once using the `meta` key `builtin_defaults_v1`:

| Model alias | Name | Provider | Model ID | Efforts | Default effort |
| --- | --- | --- | --- | --- | --- |
| `deepseek-v4.1-flash` | DeepSeek V4.1 Flash | `opencode-go` | `deepseek-v4.1-flash` | `low, high, max` | `max` |
| `k3.1-pro` | Kimi K3.1 Pro | `kimi-code` | `k3.1-pro` | `low, high, max` | `max` |

| Profile ID/slug | Name | Model alias | Effort | Intended use |
| --- | --- | --- | --- | --- |
| `task` | General Worker | `deepseek-v4.1-flash` | `max` | General coding, debugging, refactoring, tests, and docs |
| `designer` | Designer | `k3.1-pro` | `max` | UI/UX, visual and interaction design and implementation |

Seeding skips any model alias or profile ID/slug that already exists. Once the marker is set, later edits, archives, deletions, and replacements are never overwritten or recreated.

## Authentication and common responses

- **Pairing** (`POST /v1/pair`) is unauthenticated and consumes a one-time pairing code.
- **Authenticated `/v1/*`** routes require `Authorization: Bearer <deviceToken>`. Tokens are 32 random bytes encoded as unpadded base64url. The node stores only the SHA-256 hex hash. Missing, invalid, or revoked tokens return `401 unauthorized`. The same token authenticates device operations and Android Node Config; there is no account, password, login, session, cookie, or API-key header.
- Request bodies are a single JSON value; malformed JSON or trailing JSON data returns `400 invalid_request`; oversize bodies return `413 request_too_large`. Unknown JSON fields are ignored.
- Error response shape: `{"error":{"code":"<code>","message":"<message>"}}`.

`GET /healthz` returns:

```json
{"status":"ok","version":"0.1.0"}
```

## Pairing

`POST /v1/pair`

```json
{"code":"one-time-code","deviceName":"My Phone"}
```

- `deviceName` is 1-100 characters; `code` is required.
- Success `200`: `{"deviceId":"...","deviceToken":"...","nodeName":"..."}`. The token is returned only once; store it securely.
- Errors: `400 invalid_request`, `401 invalid_pairing_code`, `409 device_limit_reached`.

## Node

`GET /v1/node` returns the node settings and runtime summary:

```json
{
  "nodeName": "node name",
  "version": "0.1.0",
  "listen": "0.0.0.0:7443",
  "publicOrigin": "http://192.168.1.20:7443",
  "dataDir": "/home/user/.local/share/collab",
  "startedAt": "2026-01-01T00:00:00Z",
  "epoch": "current-epoch",
  "headSeq": 12,
  "revision": 1,
  "projects": [ProjectDetail],
  "models": [NodeModel],
  "limits": {"maxActiveWorkers": 16, "...": 0}
}
```

Project and Model sync uses these same full `ProjectDetail` and `NodeModel` shapes everywhere.

`PUT /v1/node` with `{nodeName, publicOrigin, limits?, revision}`:

- `revision` is required and internal form/API state; stale revisions return `409 revision_conflict`. `nodeName` is 1-100 characters.
- `limits` is optional; when omitted the stored limits are preserved. When supplied, provide the complete numeric limits object (all 17 keys); partial objects fail validation.
- `publicOrigin` must be a LAN-reachable `http://host[:port]` origin with no userinfo, path, query, or fragment; `localhost`, loopback IPs, unspecified/wildcard IPs, and `https://` origins are rejected. It is embedded in pairing QR payloads and must match a device listener the phone can reach; changing it does not rebind listeners, and existing paired devices may need to re-pair if the origin or address changed.
- Every Project's `maxWorkers` must be ≤ the candidate `limits.maxActiveWorkers`.
- Success `200` returns the updated node object with revision incremented. Changes are not universally immediate: API request/body/Worker-count checks use new limits immediately and `/v1/projects/read` reads current limits per request; native Worker read/tool and bash timeout/abort limits apply to new Worker runs; pairing TTL changes apply to new codes; retention limits prune on later event/log writes; node name and public origin are reflected in APIs.
- Errors: `400 invalid_request`, `409 revision_conflict`.

## Projects

A `ProjectDetail` is `{id, name, root, maxWorkers, activeWorkers, revision}`.

- `GET /v1/projects` -> `{"projects":[ProjectDetail]}` in stable creation order (full shape used by Node Config and sync).
- `GET /v1/projects/{id}` -> `ProjectDetail`.
- `POST /v1/projects` with `{id, name, root, maxWorkers?}` -> `201 ProjectDetail` (`revision: 1`, `activeWorkers: 0`; `maxWorkers` defaults to 2).
  - `id` must match `^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$`; `name` 1-100 chars and unique case-insensitively; `root` must be an existing absolute directory and is canonicalized; `maxWorkers` must be `1..limits.maxActiveWorkers`.
  - Errors: `400 invalid_project`, `409 project_exists`, `409 project_name_conflict`.
- `PUT /v1/projects/{id}` with `{name, root, maxWorkers, revision}` (optional `id` must match) -> `200 ProjectDetail` with revision incremented.
  - Errors: `400 invalid_request` / `invalid_project`, `404 project_not_found`, `409 revision_conflict`, `409 project_name_conflict`.
  - Editing a Project root affects Workers started later and subsequent `/v1/projects/read` calls; an active Worker retains the Project root captured at run start for its native file tools.
- `DELETE /v1/projects/{id}?revision=N` (or JSON body `{"revision":N}`) -> `{"deleted":true,"id":"..."}`.
  - Deletion is refused with `409 project_in_use` while any Worker (active or historical) references the Project. Revision is optional but checked when supplied (`409 revision_conflict`).

`POST /v1/projects/read`

```json
{"projectId":"demo","path":"src/main.ts","offset":0,"limit":200}
```

- `path` is relative to the project root. Absolute paths, `..` traversal, and symlink escapes (including broken symlinks) return `403 path_outside_root`.
- Missing paths return `404 not_found`; permission problems return `403 permission_denied`.
- Directories return `{"kind":"directory","entries":[{"name":"src","directory":true}]}`. Directory entries are sorted by name; `offset` skips entries; `limit` defaults/caps at `maxDirectoryEntries`.
- Regular UTF-8 text files return `{"kind":"file","content":"...","truncated":false}`. Files containing NUL bytes or invalid UTF-8 return `415 not_text`; non-regular files return `400 unsupported_file_type`; files larger than `maxReadFileBytes` return `413 file_too_large`.
- File `offset` is a line index and `limit` is a max line count; output is also capped by `maxReadBytes` and `maxReadLines`. The same read limits also bound native Worker tools: `maxReadBytes`/`maxReadLines` cap `read`, `maxReadFileBytes` caps `read` and `grep` source files, and `maxDirectoryEntries` caps `list` directories. This endpoint's containment is separate from Worker tools; it is not a sandbox for bash.

## Models

The separate model catalog endpoint is removed. Models are managed directly through `/v1/models`; sync uses the same full `NodeModel` shape:

`{alias, name, provider, modelId, efforts, defaultEffort, revision}`.

- `GET /v1/models` -> `{"models":[NodeModel]}` in stable creation order.
- `GET /v1/models/{alias}` -> `NodeModel`.
- `POST /v1/models` with `{alias, name, provider, modelId, efforts?, defaultEffort?}` -> `201 NodeModel` (`revision: 1`).
- `PUT /v1/models/{alias}` with the same fields plus required `revision` -> `200 NodeModel` with revision incremented. Alias is immutable; a supplied alias must match the path.
- `DELETE /v1/models/{alias}?revision=N` (or body revision) -> `{"deleted":true,"alias":"..."}`. Refused with `409 model_in_use` while referenced by any Profile or Worker.

Validation: alias/provider match `^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$`; name 1-100 chars; `modelId` non-empty, ≤ 200 chars, no whitespace/control chars and no leading `-`; `efforts` may be empty and must use unique values from `off, minimal, low, medium, high, xhigh, max, persistent, auto`; `defaultEffort` is either empty or one of `efforts`. Errors: `invalid_model`, `model_exists`, `model_not_found`, `revision_conflict`, `model_in_use`.

## Providers

Provider API keys are configured only through the Android Node Config `/v1` API and stored AES-GCM encrypted in SQLite with the random runtime key `<dataDir>/credentials.key` (mode `0600`, not user configuration). No environment variables or config files provide provider credentials, and there is no `source` field. A database backup needs `credentials.key` to restore saved credentials. Saved keys are write-only and are never returned by any API or placed in QR codes, events, or logs. The allowlisted providers are `kimi-code` (Kimi Code) and `opencode-go` (OpenCode Go).

Provider objects contain only `{id, name, configured}`:

- `GET /v1/providers` -> `{"providers":[{"id":"...","name":"...","configured":true}]}`.
- `PUT /v1/providers/{id}/key` with `{apiKey}` -> bare `{"id":"...","name":"...","configured":true}`.
- `DELETE /v1/providers/{id}/key` -> bare `{"id":"...","name":"...","configured":false}`.

`apiKey` is trimmed, must be non-empty, at most 8192 bytes, and contain no control characters. Errors: `400 invalid_request`, `404 provider_not_found`, `500 credentials_unavailable` (the runtime key file is missing, invalid, or mismatched), `500 internal_error`.

## Profiles

A Profile shape is `{id, slug, name, intendedUse, prompt, modelAlias, effort, revision, archived}`:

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

- `GET /v1/profiles` -> `{"profiles":[Profile]}` (all profiles, including archived, in stable creation order).
- `POST /v1/profiles` with `{slug?, name, intendedUse?, prompt?, modelAlias, effort?}` -> `201 Profile`, `revision: 1`. Slug defaults to a slugified name. Omitted `prompt` defaults to `""`; omitted `effort` defaults to `""` (model default).
- `PUT /v1/profiles/{id}` with `{slug?, name, intendedUse?, prompt?, modelAlias, effort?, revision}` -> `200 Profile`, `revision + 1`.
  - `revision` is required and must match the current revision (`409 revision_conflict` otherwise).
  - When `prompt` is omitted, the stored prompt is preserved unchanged; when present (including `""`), it replaces the stored prompt.
  - Omitting `slug` keeps the existing slug; omitting `effort` means `""` (model default). An archived profile cannot be updated (`409 profile_archived`).
- `DELETE /v1/profiles/{id}?revision=N` (or JSON body `{"revision":N}`) -> `200 Profile` with `archived: true` and revision incremented. Revision is optional but checked when supplied. Archiving an already archived Profile returns it unchanged.

Validation: name 1-100 chars, intendedUse ≤ 500 chars, prompt ≤ `maxPromptBytes`, `modelAlias` must reference an existing Model, non-empty `effort` must be listed in that model's `efforts`, slug lowercase `[a-z0-9][a-z0-9-]{0,63}`. Errors include `invalid_request`, `invalid_model`, `invalid_effort`, `invalid_slug`, `prompt_too_large`, `slug_conflict`, `profile_limit_reached`, `profile_not_found`, `profile_archived`, `revision_conflict`.

## Devices

- `GET /v1/devices` -> `{"devices":[Device]}` in newest-first order, including revoked devices, with live `connected` computed from WebSocket subscribers. Device tokens and hashes are never returned.
  - Device shape: `{id, name, createdAt, lastSeenAt, revokedAt, connected}`.
- `POST /v1/devices/{id}/revoke` -> `200 Device`. Revocation is permanent for that token and closes live sockets for the device.
- `POST /v1/devices/{id}/disconnect` -> `{"device":Device,"disconnected":<n>}`; closes live sockets without revoking the token.
- Unknown device -> `404 device_not_found`.

## Logs

`GET /v1/logs?limit=200` returns `{"logs":[LogEntry]}` newest first; limit defaults to 200 and caps at 1000. Each entry is `{id, ts, level, source, message}`. Log messages are redacted for common bearer/API-key/token shapes; device tokens and provider credentials are never intentionally logged.

## Workers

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

Statuses: `queued`, `running`, `idle` (completed a turn; no active Worker runtime remains), `failed`, `interrupted`, `cancelled`; clients also treat `dead` as terminal. `changedPaths` and `testEvidence` are always arrays.

- `GET /v1/workers` -> `{"workers":[Worker]}` in stable creation order.
- `GET /v1/workers/{id}` -> `Worker`.
- `POST /v1/workers` with `{requestId, projectId, profileId, modelAlias?, effort?, brief}` -> `201 Worker` on first processing.
  - `requestId` is required (max 200 chars) and idempotent for this action and body. Replaying the same request returns the stored status/body; reusing a `requestId` with a different action/body returns `409 request_id_conflict`; an identical request still running returns `409 request_in_progress`.
  - `projectId` and `profileId` are required and must exist. Archived profiles return `409 profile_archived`; missing project/profile return `404 project_not_found` / `404 profile_not_found`.
  - The Worker snapshots the Profile prompt, model alias, model name/provider/modelId, effort, and Profile revision. Optional non-empty `modelAlias` and/or `effort` override the Profile selection for this new Worker only after Model/effort validation; an omitted or empty `effort` falls back to the Profile effort, then the Model `defaultEffort`.
  - Active Worker count (`queued` + `running`) is limited per project by the Project's `maxWorkers` and globally by `limits.maxActiveWorkers`; exceeding either returns `409 worker_limit_reached`.
  - Worker name is derived from the first non-empty brief line (max 80 chars), falling back to the Profile name.
- `POST /v1/workers/{id}/steer` with `{requestId, message}` -> `200 Worker` when accepted.
  - `message` must be non-empty and ≤ `maxMessageBytes`. `requestId` is idempotent for the `worker.steer:<id>` action.
  - Native steer does not abort the current tool or model request. Acceptance is durable while the Worker is `running` (`worker.steer_accepted`); pending messages are injected as user turns only at the next safe model boundary after the complete tool batch (or just before an otherwise-final response transitions to `idle`), and only then emit `worker.steer_applied`. Acceptance and its HTTP response are committed in one SQLite transaction. Idle/terminal Workers return `409 worker_not_running`.
  - Errors: `400 invalid_request`, `404 worker_not_found`, `409 worker_not_running`, `409 request_id_conflict`, `409 request_in_progress`, `413 message_too_large`, `500 internal_error`.
- `POST /v1/workers/{id}/abort` with `{requestId}` -> `200 Worker` after abort handling. `requestId` is idempotent for `worker.abort:<id>`. Abort cancels the active provider HTTP request, cancels filesystem tools, kills the bash process group with configured grace, discards unapplied steers, and transitions to `cancelled` with empty result/error. Already terminal Workers are returned unchanged. Errors include `409 worker_not_running`, `500 internal_error`.

## Events and replay

`GET /v1/events?after=<seq>&epoch=<epoch>&limit=<n>`

- `after` must be non-negative; `limit` is positive, defaults to 200 when omitted, and is clamped to `limits.eventReplayLimit` (setting default 1000).
- A snapshot reset (`reset: true`) is returned when `after` or `epoch` is absent, the supplied epoch differs from the current node epoch, `after > headSeq`, or `after` is older than the retained event window.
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

When `reset` is true, `events` is `[]` and `snapshot` contains `{projects, models, profiles, workers, epoch, headSeq}` using the same full Project/Model shapes. When false, `events` contains retained events with `seq > after` in ascending order, capped by `limit`.

Event types:

- `worker.created`: `data` is the full public `Worker` snapshot.
- `worker.updated`: `data` is the full public `Worker` snapshot.
- `worker.steer_accepted`: `data` is `{"requestId":"...","message":"..."}`.
- `worker.steer_applied`: `data` is `{"requestId":"...","message":"..."}`.

Each event has `{epoch, seq, type, workerId, occurredAt, data}`. Events are emitted only after durable SQLite commit, with monotonically increasing `seq`.

## WebSocket replay

`GET /v1/ws?after=<seq>&epoch=<epoch>` upgrades to a WebSocket on the node listener after normal HTTP bearer authentication. Use `ws://<origin-host>:<port>/v1/ws` (or the equivalent host/port from the QR origin). The node sends:

- `{"type":"snapshot","epoch":"...","headSeq":12,"reset":true,"snapshot":{...}}` when a reset/snapshot is required;
- otherwise `{"type":"ready","epoch":"...","headSeq":12,"reset":false}` followed by `{"type":"event","event":{...}}` messages for replayed `seq > after` events and then live events.

The node sends WebSocket pings every 30 seconds. A slow subscriber whose 256-event buffer overflows is disconnected; clients should reconnect with the last seen sequence or epoch and recover via reset/snapshot. Worker execution continues regardless of phone connectivity.

## Worker execution contract

The node runs native Workers in-process with a single-threaded model/tool loop; no host agent process is spawned.

- **Provider boundary:** allowlisted `opencode-go/deepseek-v4.1-flash` and `kimi-code/k3.1-pro` use HTTPS Chat Completions with provider API keys configured only in Android Node Config. Saved keys are write-only and never returned by any API or placed in QR codes, events, or logs. A missing key, unsupported Model pair, provider rejection, malformed stream, or truncation failure transitions the Worker visibly to `failed`; the node never substitutes another model or endpoint. Clean stream EOF or `[DONE]` without a non-empty `finish_reason` is rejected as truncation, and tool calls whose arguments are not a valid JSON object fail the round before any tool executes. Raw credential values are removed from surfaced provider errors and are not inherited by bash child processes; same-user processes may still inspect accessible host state, so this is not a credential sandbox.
- **Model/tool loop:** each Worker snapshots provider, model id, effort, Profile prompt, and Profile revision. It opens the Project root at run start, sends bounded Chat Completions rounds, preserves reasoning/tool-call replay, executes tool calls sequentially, and appends every tool result before the next request. There is no fixed model-round cap. Context uses reported usage and a deterministic local digest compaction near 50% of the model window; one recovery attempt is allowed for provider context overflow or `length`, and a truncated response never executes partial tool calls.
- **Native tools:** `read`, `list`, `glob`, `grep`, `edit`, `write`, and `bash` are the complete Worker toolset. File tools resolve paths inside the captured Project root with Go `os.Root` containment, bounded sizes/results, atomic replace for edit/write, and explicit failure for escapes or symlink write targets. `grep` uses Go RE2. Bash runs `/bin/sh -c` as the node OS user with bounded command/output/time and a per-command process group; timeout/abort sends SIGTERM to the group then SIGKILL after `abortGraceSeconds`, and pipe waiting is bounded after shell exit. Descendants that escape via a new session/process group (`setsid`) are not reliably killed.
- **Security boundary:** bash is **not sandboxed**. It can read/write absolute paths permitted to the node user, use the network, start detached processes, and alter files outside the Project. Timeout/abort does not reliably terminate detached descendants that create a new session/process group (`setsid`), though returned tool waits are bounded. File-tool containment is name-resolution containment, not inode isolation (hard links, concurrent host changes, and overlapping project roots are possible). There is no inter-Worker file lock. `/v1/projects/read` enforces its own read-only containment separately.
- **Durability and activity:** each public state change persists the Worker snapshot and `worker.updated` in one SQLite transaction. `turn` increments per model request round; `currentActivity` reports `Thinking`, `Responding`, `Running <tool>`, or empty. Only successful file-tool changes enter `changedPaths`; bash changes are untracked. `testEvidence` records only bounded completed bash commands recognized as checks with exit/timeout status, never assistant claims. `result` is the final visible assistant text only.
- **Steer/abort:** accepted steers are durable rows injected in acceptance order only at safe model boundaries; an active tool is never killed by steer. Abort cancels the current provider request and tools, terminates the bash group, discards unapplied steers, and reports `cancelled`. On graceful shutdown or node restart, `queued`/`running` Workers become `interrupted` (error `node shutting down` or `node restarted while worker was active`) and are never automatically replayed; a crash during a tool can leave partial external filesystem effects because there is no rollback.

## Error codes quick reference

Common: `invalid_request`, `request_too_large`, `not_found`, `method_not_allowed`, `internal_error`, `unauthorized`, `forbidden`.

Pairing/devices: `invalid_pairing_code`, `device_limit_reached`, `device_not_found`.

Projects/models: `project_exists`, `project_name_conflict`, `project_not_found`, `project_in_use`, `invalid_project`, `model_exists`, `model_not_found`, `model_in_use`, `invalid_model`.

Profiles: `invalid_slug`, `slug_conflict`, `profile_not_found`, `profile_archived`, `profile_limit_reached`, `invalid_effort`, `prompt_too_large`, `revision_conflict`.

Workers/idempotency: `worker_not_found`, `worker_limit_reached`, `worker_not_running`, `invalid_model`, `invalid_effort`, `brief_too_large`, `message_too_large`, `request_id_conflict`, `request_in_progress`.

Providers: `provider_not_found`, `credentials_unavailable`.

Project read: `path_outside_root`, `not_found`, `permission_denied`, `file_too_large`, `not_text`, `unsupported_file_type`.
