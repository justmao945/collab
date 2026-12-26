# Collab Server API Contract

This document is the exact contract between the Go `collab-server` and the Android native Super Agent worker/admin clients. It is also implemented by the server integration tests.

## Transport, TLS, and pairing QR

- The server listens **TLS only** (TLS 1.2+). There is no cleartext HTTP listener.
- With no `tls.certFile`/`tls.keyFile`, the server generates and persists a self-signed ECDSA P-256 certificate in `dataDir/tls/{cert,key}.pem`. SANs include the `publicOrigin` host/IP, the listen host, `localhost`, `127.0.0.1`, `::1`, and the OS hostname. The certificate is reused until it expires soon or required SANs change.
- A configured certificate pair is used as-is; the server computes its pin from the leaf and never regenerates it.
- The SPKI pin is **standard base64 of SHA-256 over the leaf certificate's DER-encoded SubjectPublicKeyInfo** (`SHA256(SubjectPublicKeyInfo)`). Android must validate the certificate hostname against SANs **and** compare this exact pin.
- The pairing QR payload is compact JSON with fields in this order:

```json
{"v":1,"origin":"https://host:port","code":"one-time-code","spki":"base64-sha256-spki","name":"Server Name"}
```

  - `origin` is `https://` + host + optional port, no path/query/userinfo.
  - `code` is a random single-use pairing code; it contains no device or model credentials.
  - `spki` is the pin described above; `name` is the server name.

## Authentication and errors

### Device authentication

All `/v1/*` endpoints **except** `POST /v1/pair` require:

```http
Authorization: Bearer <deviceToken>
```

- Tokens are random 32-byte base64url values returned once by `POST /v1/pair`.
- The server stores only `SHA-256(token)` (hex) in SQLite. Revoked or unknown tokens get `401 unauthorized`.
- A device token never authenticates browser-admin APIs.

### Admin authentication (separate from device tokens)

Browser/admin APIs are under `/admin/api/*` on the same TLS listener.

- Admin API requests must include `X-Collab-Admin: 1` (a custom header, preventing simple cross-site form CSRF; no CORS is enabled).
- `admin.mode` defaults to `"loopback"`. In loopback mode, the admin API accepts only requests whose remote IP is loopback; server startup rejects `"loopback"` with a non-loopback `listen` address.
- For non-loopback listening, set `admin.mode: "token"` and a token of at least 16 characters in `admin.token` (or `COLLAB_ADMIN_TOKEN`). Token mode accepts either:
  - `Authorization: Bearer <adminToken>`, or
  - a logged-in session cookie (`collab_admin`, HttpOnly, Secure, SameSite=Strict) created by `POST /admin/api/session`.
- `POST /admin/api/session/logout` clears the cookie. The admin token is never returned by any API or written to logs.

### Error body

All JSON API errors have status `4xx`/`5xx` and:

```json
{"error":{"code":"machine_code","message":"human readable message"}}
```

Frequent codes: `invalid_request`, `invalid_model`, `invalid_effort`, `invalid_tool_policy`, `tool_policy_not_allowed`, `write_not_allowed`, `unauthorized`, `forbidden`, `invalid_pairing_code`, `invalid_admin_token`, `not_found`, `project_not_found`, `project_read` errors (`path_outside_root`, `not_found`, `file_too_large`, `not_text`, `unsupported_file_type`, `permission_denied`, `invalid_request`), `profile_not_found`, `profile_archived`, `revision_conflict`, `slug_conflict`, `profile_limit_reached`, `worker_not_found`, `worker_not_running`, `worker_limit_reached`, `request_id_conflict`, `request_in_progress`, `steer_failed`, `omp_failed`, `request_too_large`, `device_limit_reached`.

Request bodies are JSON; unknown fields are ignored on device/admin endpoints (server config parsing is strict). Timestamps are RFC3339 UTC strings with fractional seconds (`2026-12-26T12:00:00.123456789Z`). Array fields are always present (`[]`, never `null`).

## Pairing

### `POST /v1/pair`

No Authorization header. Request:

```json
{"code":"one-time-code","deviceName":"Pixel"}
```

- Code must be active and unused; it is consumed atomically. Unknown, expired, or used codes return `401 invalid_pairing_code`.
- `deviceName` must be 1-100 characters after trimming.
- Success `200`:

```json
{"deviceId":"uuid","deviceToken":"<secret returned once>","serverName":"Server Name"}
```

- The token is stored only hashed. Admin can later revoke or disconnect the device.

Admin pairing endpoints:

- `GET /admin/api/pairing` → `{"serverName":...,"origin":...,"spki":...,"codes":[PairingView...]}`.
- `POST /admin/api/pairing` → `201` with one `PairingView`:

```json
{
  "code":"...",
  "expiresAt":"RFC3339",
  "payload":{"v":1,"origin":"https://host:port","code":"...","spki":"...","name":"..."},
  "qrPayload":"<exact compact JSON string encoded in the QR>",
  "qrPngDataUrl":"data:image/png;base64,..."
}
```

- `POST /admin/api/pairing/{code}/revoke` or `DELETE /admin/api/pairing/{code}` → `200 {"revoked":true}`.
- Pairing codes live in server memory only, are single-use, and expire after `limits.pairingCodeTTLSeconds` (default 300 seconds). Restarting the server invalidates outstanding codes.

## Device API

### `GET /v1/projects`

`200`:

```json
{"projects":[{"id":"demo","name":"Demo","allowWrite":false}]}
```

Host roots are never exposed to devices.

### `POST /v1/projects/read`

Request:

```json
{"projectId":"demo","path":"src/main.go","offset":0,"limit":2000}
```

- `path` is relative to the configured project root. Absolute paths, `..` traversal, NUL characters, and symlink resolutions outside the root return `403 path_outside_root`. Symlinks that resolve inside the root are allowed; broken symlinks return `403 path_outside_root`. Paths outside the root are never read.
- Directories return:

```json
{"kind":"directory","entries":[{"name":"src","directory":true},{"name":"go.mod","directory":false}]}
```

  - Entries are sorted ascending by `name`. Symlink entries report `directory:false` (`DirEntry`/Lstat semantics); following them is checked when read.
  - `offset` skips entries; `limit` is the maximum entries returned (default and cap: `limits.maxDirectoryEntries`, default 1000). Negative values are `400 invalid_request`. There is no `truncated` field; page with `offset`.

- Regular files return:

```json
{"kind":"file","content":"...","truncated":false}
```

  - `offset` is a zero-based **line** offset (default 0); `limit` is the maximum **lines** returned (default and cap: `limits.maxReadLines`, default 2000). `offset` past EOF returns `{"kind":"file","content":"","truncated":false}`.
  - `content` preserves original line endings. It is capped at `limits.maxReadBytes` (default 262144 bytes); a cut in a multi-byte UTF-8 rune backs up to a rune boundary.
  - `truncated` is `true` if output stopped because of the line or byte limit or more lines remain, otherwise `false`.
  - Files larger than `limits.maxReadFileBytes` (default 4 MiB) return `413 file_too_large`. Files containing NUL bytes or invalid UTF-8 return `415 not_text`. Non-regular files return `400 unsupported_file_type`. Missing paths return `404 not_found`.
  - `offset`/`limit` do not grant any filesystem access beyond the project root; the server runs as its host user and permission errors return `403 permission_denied`.

### `GET /v1/catalog`

`200` exposing only non-secret fields:

```json
{"models":[{"alias":"m1","name":"Model One","provider":"acme","modelId":"model-1","efforts":["low","high"],"defaultEffort":"low"}]}
```

`maxToolPolicy` is intentionally **not** part of the device catalog; profile validation uses it server-side. `efforts` is always an array (`[]` when the model default is the only option). Provider API keys/credentials are never part of the catalog and never leave the server host.

### Profiles

Profile object:

```json
{
  "id":"uuid",
  "slug":"code-reviewer",
  "name":"Code reviewer",
  "intendedUse":"Reviews changes",
  "prompt":"...system prompt...",
  "modelAlias":"m1",
  "effort":"low",
  "toolPolicy":"read_only",
  "defaultProjectId":"demo",
  "revision":1,
  "archived":false
}
```

- `toolPolicy`: `"read_only"` (default) or `"read_write"`.
- `effort`: `""` means use the model default; otherwise must be one of the selected model's `efforts`.
- `defaultProjectId`: `""` or a configured project ID.
- `revision` starts at 1 and increments on every update/archive.
- `archived` profiles are retained and returned by `GET`; they cannot be used for new workers or edited.

Endpoints:

- `GET /v1/profiles` → `200 {"profiles":[Profile...]}` (all profiles, including archived).
- `POST /v1/profiles` body: `{slug?, name, intendedUse?, prompt?, modelAlias, effort?, toolPolicy?, defaultProjectId?}` → `201 Profile`.
  - `slug` is optional; generated from `name` when empty. Must match `^[a-z0-9][a-z0-9-]{0,63}$`; duplicate slug → `409 slug_conflict`.
  - Validates model, effort, tool policy against catalog `maxToolPolicy`, and project ID. Invalid values → `400` with codes above.
- `PUT /v1/profiles/{id}` body: all writable fields plus required `revision` (`>=1`); full replacement semantics (omitted `toolPolicy` defaults to `read_only`, omitted `effort` is `""`; omitted `slug` keeps the existing slug). → `200 Profile` with `revision+1`.
  - Stale revision → `409 revision_conflict`; archived profile → `409 profile_archived`; missing → `404 profile_not_found`.
- `DELETE /v1/profiles/{id}` archives the profile (`archived:true`, `revision+1`) and returns `200 Profile`. Optional optimistic revision may be supplied as `?revision=N` or JSON body `{"revision":N}`; a stale supplied revision → `409 revision_conflict`. Profiles referenced by workers/projects are archived rather than hard-deleted (workers keep their snapshots). Archiving an already archived profile with matching/no revision is idempotent.

**Snapshot semantics:** creating a Worker copies the Profile's prompt, model alias/name, provider/modelId, effort, tool policy, and `profileRevision` into the Worker record. Later Profile edits/archives never mutate existing Workers; they affect only newly created Workers.

### Workers

Worker object (all fields always present):

```json
{
  "id":"uuid",
  "projectId":"demo",
  "profileId":"uuid",
  "profileRevision":1,
  "name":"First line of brief (max 80 chars)",
  "modelAlias":"m1",
  "modelName":"Model One",
  "effort":"low",
  "toolPolicy":"read_only",
  "brief":"...",
  "status":"queued",
  "currentActivity":"",
  "turn":0,
  "createdAt":"RFC3339",
  "updatedAt":"RFC3339",
  "result":"",
  "error":"",
  "changedPaths":[],
  "testEvidence":[]
}
```

- `status` values: `queued`, `running`, `idle`, `failed`, `interrupted`, `cancelled`, `dead`.
  - `queued`: persisted, omp process starting or waiting for admission.
  - `running`: omp prompt admitted; steers/abort are valid.
  - `idle`: prompt completed and session settled; the omp process is parked and session files remain on disk.
  - `failed`: startup/prompt/provider failure (for example missing host omp auth); `error` is populated.
  - `interrupted`: server shutdown/restart interrupted a queued/running worker; it is **never** auto-replayed.
  - `cancelled`: explicit abort.
  - `dead`: the omp process exited unexpectedly during a running turn.
- `name` is derived from the first non-empty line of `brief` (truncated to 80 bytes), falling back to the profile name.
- `turn` counts observed omp `turn_start` events cumulatively for the worker.
- `currentActivity`: `""` when none; otherwise observed activity such as `"Thinking"`, `"Responding"`, `"Running write"`. Not invented.
- `result`: final assistant text after a completed/settled run; `""` otherwise.
- `error`: visible failure/cancellation detail; `""` when none.
- `changedPaths`: paths observed from real `edit`/`write`/`ast_edit` tool calls (`path` or `file_path` argument), normalized relative to the project root when inside it; deduplicated. `bash`-made changes are not detected; this is not a path sandbox.
- `testEvidence`: reserved string array; omp RPC 19.8.14 does not expose a structured test-evidence field, so the server leaves this `[]` rather than inventing claims.

Endpoints:

- `GET /v1/workers` → `200 {"workers":[Worker...]}` in immutable creation order (`created_at ASC, id ASC`). Status updates never reorder the list. The admin worker list uses the same order.
- `GET /v1/workers/{id}` → `200 Worker` or `404 worker_not_found`.
- `POST /v1/workers` request:

```json
{"requestId":"client-uuid","projectId":"demo","profileId":"uuid","modelAlias":"optional","effort":"optional","brief":"task"}
```

  - Required: `requestId` (1-200 chars), `projectId`, `profileId`, non-empty `brief` (≤ `limits.maxBriefBytes`, default 64 KiB).
  - `modelAlias`/`effort` optionally override the profile snapshot; validate against the catalog (effort empty = model default; effort must be in model `efforts`).
  - Project must exist, profile must exist and not be archived. `toolPolicy` is the profile's policy; it must be allowed by model `maxToolPolicy`; `read_write` additionally requires `project.allowWrite == true` (`403 write_not_allowed`).
  - Active limit: queued+running workers per project must stay below `project.maxWorkers` (default 2), and globally below `limits.maxActiveWorkers` (default 16); otherwise `409 worker_limit_reached`.
  - Returns `201 Worker` (status `queued`) immediately; omp starts asynchronously. Idempotent replay returns the stored response (status 201) with the same bytes. Reusing a `requestId` with different action/payload returns `409 request_id_conflict`.
- `POST /v1/workers/{id}/steer` request `{"requestId":"...","message":"..."}` → `200 Worker`.
  - Valid only while `status == "running"`; otherwise `409 worker_not_running`.
  - Sends native omp `{type:"steer",message}` without aborting and without automatic retry. HTTP `200` means omp **accepted/queued** the steer. It is **not** reported as applied here.
  - `worker.steer_accepted` is emitted when omp accepts; `worker.steer_applied` is emitted only when the corresponding steering user-message event (`role:"user"`, `steering:true`) is observed from omp. The admin worker detail exposes `acceptedAt`/`appliedAt` (`appliedAt` stays `""` until applied).
  - If omp rejects/fails the native command, the server returns `502 steer_failed` and performs no retry.
- `POST /v1/workers/{id}/abort` request `{"requestId":"..."}` → `200 Worker`.
  - For `queued`: cancels before/while starting → `cancelled`.
  - For `running`: sends native `abort`, waits for terminal settlement up to `limits.abortGraceSeconds` (default 8), then kills the omp process group if stuck; returns the snapshot (`cancelled`, `result:""`, `error:""`).
  - For `idle` or terminal workers: no-op returning the current Worker unchanged (`200`).
- **Idempotency:** every worker mutation (`create`, `steer`, `abort`) is durable-idempotent keyed by `requestId` in SQLite. A repeated identical requestId+action+payload replays the stored HTTP status and body (including cached errors after side effects were attempted). Reusing a requestId with a different action, target worker, or payload returns `409 request_id_conflict`. A concurrently pending identical request returns `409 request_in_progress`; a server crash leaving a pending record also returns `request_in_progress` rather than repeating a side effect. Create validation failures that occur before any record is written are not cached.

### Events, replay, epoch, and WebSocket

Event object:

```json
{"epoch":"random-id","seq":42,"type":"worker.updated","workerId":"uuid","occurredAt":"RFC3339","data":{...}}
```

Event types emitted by the server:

- `worker.created` — `data` is the full Worker object.
- `worker.updated` — `data` is the full Worker object (status, activity, turn, result, error, changedPaths, testEvidence).
- `worker.steer_accepted` — `data` is `{"requestId":"...","message":"..."}`.
- `worker.steer_applied` — `data` is `{"requestId":"...","message":"..."}`.

Ordering/retention:

- `seq` is a monotonically increasing integer per epoch assigned in the same SQLite transaction as the state change, so ordering is durable. `headSeq` is the highest assigned seq.
- The server retains at most `limits.eventRetention` events (default 5000), pruning oldest events. `oldestSeq` is the oldest retained sequence (or `headSeq+1` when empty).
- Every server start creates a new random `epoch`, clears retained events, and resets `headSeq` to 0. Durable snapshot state (devices, profiles, workers) persists across restarts. Clients must treat an epoch mismatch as a reset and replace state from a snapshot.
- A cursor `(epoch, after)` is contiguous if `epoch` matches, `0 <= after <= headSeq`, and either no events exist or `after >= oldestSeq-1`. Otherwise the server returns a **reset snapshot** instead of a partial replay. Snapshot state already includes all effects through `snapshot.headSeq`.
- Clients should dedupe any event with `seq <= lastAppliedSeq`.

#### `GET /v1/events?after=<seq>&epoch=<epoch>&limit=<n>` (fallback)

`limit` defaults to 200 and is clamped to `limits.eventReplayLimit` (default 1000). Response `200`:

```json
{
  "epoch":"current-epoch",
  "headSeq":120,
  "reset":false,
  "snapshot":null,
  "events":[Event...]
}
```

- On reset (missing `after`/`epoch`, epoch mismatch, `after > headSeq`, or gap `after < oldestSeq-1`): `reset:true`, `snapshot` is populated, `events` is `[]`:

```json
{
  "reset": true,
  "snapshot": {
    "projects":[{"id":"demo","name":"Demo","allowWrite":false}],
    "models":[CatalogModel...],
    "profiles":[Profile...],
    "workers":[Worker...],
    "epoch":"current-epoch",
    "headSeq":120
  },
  "events": []
}
```

- On valid cursor: `reset:false`, `snapshot:null`, `events` contains events with `seq > after` in ascending order, up to `limit`. Poll again using the last received `seq` (while `lastSeq < headSeq`). Negative/non-integer `after` or invalid `limit` → `400 invalid_request`.

#### `WSS /v1/ws?after=<seq>&epoch=<epoch>`

- Same TLS listener and Bearer authentication as the device API. Missing/invalid token fails the HTTP upgrade with `401` JSON error; invalid query values fail with `400` JSON error.
- The server sends JSON text messages:
  - Reset/initial connection: first message is

    ```json
    {"type":"snapshot","epoch":"...","headSeq":120,"reset":true,"snapshot":{...}}
    ```

    followed by live `{"type":"event","event":Event}` messages for `seq > snapshot.headSeq`.
  - Valid cursor: first message is

    ```json
    {"type":"ready","epoch":"...","headSeq":120,"reset":false}
    ```

    followed by replayed events with `seq > after` in ascending order (deduplicated against `ready.headSeq`/live delivery), then live events.
- The server sends WebSocket pings every 30 seconds; clients need not send application messages. Pings are answered automatically by standard WebSocket clients.
- Live delivery is bounded per connection (256 events). A slow/overflowed subscriber is disconnected (close code 1013) rather than blocking server state writes; reconnect with the last applied `seq` to replay or receive a gap snapshot.
- Workers are server-owned and continue while no device is connected or the phone disconnects. Events remain replayable subject to retention.

## Admin API summary

All `/admin/api/*` routes require `X-Collab-Admin: 1`; all except `/admin/api/session` (and logout) require admin auth as described above.

- `GET /admin/api/session` → `{mode, authenticated, serverName, version}` (returns `200` with `authenticated:false` so the SPA can show a token form).
- `POST /admin/api/session` `{token}` → sets cookie; `401 invalid_admin_token` on mismatch. `/admin/api/session/logout` clears it.
- `GET /admin/api/overview` → counts (`projects`, `models`, `profiles`, `archivedProfiles`, `workers`, `workersByStatus`, `devices`, `activeDevices`, `connectedDevices`), `epoch`, `headSeq`, `oldestSeq`, `eventRetention`, `startedAt`, `serverName`, `version`.
- `GET /admin/api/projects` → `{projects:[{id,name,root,allowWrite,maxWorkers,defaultProfileId,activeWorkers}]}` (admin-only view includes host roots).
- `GET /admin/api/models` → `{models:[CatalogModel + maxToolPolicy]}` (non-secret).
- Pairing endpoints described above.
- `GET /admin/api/devices` → `{devices:[{id,name,createdAt,lastSeenAt,revokedAt,connected}]}` (never exposes token hashes).
  - `POST /admin/api/devices/{id}/revoke` → revokes token immediately, disconnects live WS, returns device.
  - `POST /admin/api/devices/{id}/disconnect` → closes live WebSockets without revoking, returns `{device, disconnected}`.
- `GET /admin/api/workers` → `{workers:[Worker...]}`.
- `GET /admin/api/workers/{id}` → `{worker: Worker, steers: [{requestId,workerId,message,acceptedAt,appliedAt}]}`.
- `POST /admin/api/workers/{id}/steer` `{message}` → Worker (`200` accepted/queued; emits the same accepted/applied events; uses a server-generated request id).
- `POST /admin/api/workers/{id}/abort` → Worker.
- `GET/POST /admin/api/profiles`, `PUT/DELETE /admin/api/profiles/{id}` — same validation/optimistic revision/archive semantics as the device profile endpoints.
- `GET /admin/api/settings` → redacted configuration: server name/version, listen, publicOrigin, dataDir, ompPath, admin `{mode, tokenConfigured}` (never token), TLS pin/fingerprint/SANs/validity, projects, models, limits, epoch/head. No model credentials exist in server config/APIs.
- `GET /admin/api/logs?limit=200` → `{logs:[{id,ts,level,source,message}]}` ascending, newest last; messages are redacted for common credential shapes. Logs never include admin tokens, device tokens, or provider credentials.

## Configuration limits defaults

| Limit | Default | Meaning |
|---|---|---|
| `maxActiveWorkers` | 16 | Global queued+running worker cap |
| `maxRequestBytes` | 1048576 | HTTP request body cap |
| `maxBriefBytes` | 65536 | Worker brief cap |
| `maxMessageBytes` | 16384 | Steer message cap |
| `maxPromptBytes` | 65536 | Profile prompt cap |
| `maxReadBytes` | 262144 | `/v1/projects/read` file content cap |
| `maxReadLines` | 2000 | File line limit cap |
| `maxReadFileBytes` | 4194304 | Maximum file size accepted for reading |
| `maxDirectoryEntries` | 1000 | Directory entries page cap |
| `eventRetention` | 5000 | Retained events per epoch |
| `eventReplayLimit` | 1000 | HTTP `/v1/events` limit cap |
| `pairingCodeTTLSeconds` | 300 | Pairing code lifetime |
| `startTimeoutSeconds` | 90 | omp startup/readiness timeout |
| `commandTimeoutSeconds` | 30 | RPC command wait timeout |
| `abortGraceSeconds` | 8 | Abort wait before process-group kill |
| `parkGraceSeconds` | 3 | Idle park/shutdown grace |
| `logRetention` | 2000 | Stored admin log lines |
| `maxDevices` | 200 | Active (non-revoked) device cap |
| `maxProfiles` | 200 | Total profile cap |

## Verified omp integration notes

- Verified against installed `omp 19.8.14` CLI help/source and live RPC handshake (`--mode rpc --no-ui`, `get_state`, `negotiate_protocol` v2).
- Worker processes run one per active Worker with `--cwd=<project root>`, `--session-dir=<dataDir/sessions/<workerId>>`, `--session-id=<stable lowercase UUID>`, `--model=<provider>/<modelId>`, optional `--thinking=<effort>`, `--append-system-prompt=<server-written prompt file>` (only when the snapshotted profile prompt is non-empty), `--no-tools --tools=<allowlist>`, `--no-extensions`, `--no-skills`, `--no-lsp`, `--no-pty`, `--no-title`, and `--auto-approve` only for `read_write`.
- Read-only tool allowlist: `read,grep,glob`. Read-write allowlist: `read,grep,glob,edit,write,bash`. `task`, `eval`, `ask`, `todo`, and other/default/MCP/extension/LSP tools are excluded, preventing nested task/delegation and extra execution surfaces.
- Tool policy is a real omp tool restriction, not an OS sandbox: `read`/`grep`/`glob` can access files the server user can read, and `read_write` `bash` can run commands as the server user. Project path containment is enforced only by `/v1/projects/read` (and omp launch cwd). The server does not implement path-scope locking between workers.
- Model credentials are resolved only by the host `omp` process from its config/environment. The server never reads, stores, logs, or returns provider API keys. Missing auth for the host omp provider/model fails the worker visibly (`failed` with omp error) and never substitutes another model.
