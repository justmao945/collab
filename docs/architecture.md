# Collab Architecture

Collab connects one native Android Super Agent to a single-node Go server that runs persistent host `omp` Workers on managed project roots.

```text
Android Super Agent app (one timeline, fixed Kimi K3.1 Pro)
  ├─ Kimi Code API: direct fixed online endpoints; API key stored encrypted on device
  ├─ Local state: encrypted Room database, Director context, documents, todos
  └─ Server client: QR pairing, Bearer token, plaintext HTTP + WebSocket on trusted LAN
                    │
                    ▼
collab-server (single Go binary + embedded React Admin UI)
  ├─ Device listener: http://0.0.0.0:7443  -> /healthz, /v1/pair, /v1/*, /v1/ws
  ├─ Admin listener:  http://127.0.0.1:8080 -> /healthz, /admin/api/*, Admin SPA
  ├─ SQLite: <dataDir>/collab.db (settings, projects, models, profiles, workers,
  │          steers, devices, events, idempotency, logs, meta)
  └─ omp RPC runner per active Worker
       ├─ host omp provider auth from omp config/environment (never stored by collab-server)
       ├─ --cwd=<project root>, --session-dir=<dataDir>/sessions/<workerId>
       ├─ normal full host omp tools with --auto-approve
       └─ durable Worker state/events written back to SQLite
```

## Components

### Android app (`app/`)

- Native Kotlin/Jetpack Compose application with **one Super Agent** and one timeline. There is no conversation list/management UI and no WebView.
- The Super Agent uses Kimi K3.1 Pro against fixed Kimi Code endpoints directly from the phone. The Kimi Code API key is stored encrypted at rest on the device and is never sent to the Collab server.
- Local chat context, documents, todos, settings, and caches are stored in encrypted local storage (SQLCipher-backed Room with Android Keystore-derived protection). Room schema versions and exported schemas under `app/schemas/` must be migrated non-destructively.
- Camera QR scanning pairs the device from the server's QR; the returned device token is stored on the device and sent as a bearer token for `/v1/*` and `/v1/ws`.
- The app creates Workers, sends native steers, aborts Workers, follows tasks, and replays events. Remote Workers continue when the phone disconnects.
- UI strings ship in English and `zh-rCN`.

### Admin UI (`web/`)

- React + TypeScript + Vite single-page app embedded into the Go binary from `server/internal/webassets/dist`.
- Served only on the loopback Admin listener; no login, password, session, or admin token. Admin API requests include `X-Collab-Admin: 1` for CSRF protection.
- Pages: Overview, Projects & Models (full CRUD), Pairing & Devices, Workers & Tasks (steer/abort), Profiles (create/edit/archive), Settings & Logs (editable settings and limits).
- Profile prompts are displayed read-only in Admin forms and Admin saves omit `prompt`; the server preserves stored prompts. Programmatic/device API clients may still supply profile prompts.
- Pairing cards use a responsive grid card and wrapping fields so QR cards never overflow; table actions are rendered inside `.action-row` wrappers rather than flex-styled `<td>` cells so table borders stay aligned.
- Focused Vitest tests cover helpers/payloads and layout regressions; the production build must be rebuilt after web changes.

### Server (`server/`)

- `cmd/collab-server`: CLI flags, data-directory and listener setup, SQLite open/migration, first-run settings bootstrap, built-in seeding, startup Worker reconciliation, both HTTP listeners, signal handling, and graceful shutdown.
- `cmd/collab-emulator-fixture`: test-only launcher for Android emulator integration tests. It runs the real server with deterministic fake `omp`, a fixture Project, and the seeded `task` Profile; no real model provider is called.
- `internal/config`: defaults, listener/origin validation, limits, Project/Model/Settings validation, and built-in defaults.
- `internal/store`: SQLite persistence, schema migration, seeding, event journal, idempotency, Worker snapshots/history, devices, steers, and logs.
- `internal/model`: API-visible Project/catalog/Profile/Worker/event/device structs plus the server-only Worker record.
- `internal/api`: device and Admin HTTP handlers, route isolation, pairing/QR generation, Worker lifecycle endpoints, WebSocket replay, and log redaction.
- `internal/omp`: Worker RPC process supervision, frame/protocol handling, prompt/steer/abort operations, event emission, and failure handling.
- `internal/webassets`: embedded Admin SPA/assets and tests.
- `testdata/fakeomp`: deterministic fake `omp` used by Go and Android integration tests.

## Listeners and route isolation

- **Device listener**: plaintext HTTP, default `0.0.0.0:7443`. Serves only `GET /healthz`, `POST /v1/pair`, authenticated `/v1/*`, and WebSocket `/v1/ws`. Admin routes/assets return `404` on this listener.
- **Admin listener**: plaintext HTTP, default `127.0.0.1:8080`. Must be a numeric loopback address; wildcard/LAN/hostnames/`localhost` are rejected at startup and the bound address is checked to be loopback. Rejects requests from non-loopback remote IPs. Serves `GET /healthz`, `/admin/api/*`, and embedded Admin SPA/assets; `/v1` and `/v1/*` return `404`.
- Both listeners are started before serving; listener failures are visible and cause process exit with cleanup. Shutdown drains both servers and stops Workers.
- There is no transport encryption or certificate pinning anywhere in the server. The device listener, pairing QR, bearer tokens, and WebSocket run over plaintext HTTP/WS and must remain on a trusted LAN only.

## Persistence and data model

SQLite (`<dataDir>/collab.db`, WAL mode, single connection serialized by the store mutex) is the sole source of runtime configuration and durable state.

- `settings`: single row (`id = 1`) with `name`, `public_origin`, `omp_path`, JSON `limits`, `revision`, `updated_at`.
- `projects`: `id`, `name` (case-insensitive unique), `root`, `max_workers`, `revision`, timestamps.
- `models`: `alias`, `name`, `provider`, `model_id`, `efforts` JSON, `default_effort`, `revision`, timestamps.
- `profiles`: `id`, `slug` unique, `name`, `intended_use`, `prompt`, `model_alias`, `effort`, `revision`, `archived`, timestamps.
- `workers`: public Worker snapshot fields plus server-only `profile_prompt`, `session_id`, `session_dir`, `model_provider`, `model_id`, timestamps, result/error, `changed_paths`, `test_evidence`.
- `worker_steers`: accepted/admin steer records with request ID, message, `accepted_at`, and `applied_at`.
- `devices`: `id`, `name`, `token_hash` (SHA-256 hex only), timestamps, `revoked_at`.
- `events`: ordered event journal (`seq`, `epoch`, `type`, `worker_id`, `occurred_at`, `data`), bounded by `limits.eventRetention`.
- `idempotency`: completed/pending mutating device requests keyed by `requestId`.
- `logs`: redacted server logs, bounded by `limits.logRetention`.
- `meta`: event `epoch`, `head_seq`, and the `builtin_defaults_v1` seed marker.

### Schema migration and built-in seeding

- Startup creates missing tables/indexes and drops obsolete columns from earlier schema revisions in place using `ALTER TABLE ... DROP COLUMN` guarded by `PRAGMA table_info`. Historical Workers, Profiles, Projects, and Models rows are preserved; no reset or data loss occurs.
- On first startup the store seeds built-in Models (`deepseek-v4.1-flash`, `k3.1-pro`) and Profiles (`task`, `designer`) unless matching rows already exist, then records `builtin_defaults_v1` in `meta`. Subsequent starts never overwrite user edits/archives and never recreate deleted or archived built-ins.

### Ordering and referential rules

- Projects, Models, Profiles, and Workers are listed in stable creation order (`created_at` plus deterministic tie-break).
- Profiles are archived rather than deleted; archived Profiles remain readable and preserved for history but cannot be used to create Workers.
- A Project referenced by any Worker (active or historical) cannot be deleted (`project_in_use`).
- A Model referenced by any Profile or Worker cannot be deleted (`model_in_use`).
- Revisions provide optimistic concurrency for Settings, Projects, Models, and Profiles; stale revision updates return `revision_conflict`.

## Worker lifecycle

1. **Creation**: a paired device or Admin calls `POST /v1/workers` (Admin uses steer/abort only) with explicit `projectId` and `profileId`, a required idempotent `requestId`, `brief`, and optional model/effort overrides. The server validates Project/Profile/model/effort and per-project plus global active Worker limits.
2. **Snapshot**: the new Worker copies the Profile's prompt, model alias/name/provider/modelId, effort, and Profile revision, plus its own session UUID/session directory and Project reference. Later Profile edits do not alter existing Workers. Project root is resolved when the runner starts; later root edits do not change an already-created runner.
3. **Launch**: `omp.Runner` starts `omp --mode=rpc --no-ui --cwd=<project-root> --session-dir=<sessionDir> --session-id=<uuid> --model=<provider>/<modelId> --auto-approve --no-title`, adding `--thinking=<effort>` when non-empty and `--append-system-prompt=<sessionDir/profile-prompt.md>` when the snapshotted prompt is non-empty.
4. **Tools**: Workers receive host omp's normal full tools. The server does not disable tools/extensions/skills/LSP/PTY or pass tool allowlists. `--auto-approve` is required for headless RPC tool execution. This is not a sandbox.
5. **Execution**: the runner waits for `ready`, negotiates RPC protocol v2 when advertised (including chunk reassembly), sends the initial prompt, records Worker state/turn/activity/results/errors, and appends durable `worker.updated` events.
6. **Steer and abort**: native steer sends an omp steer message without aborting; HTTP acceptance emits `worker.steer_accepted`, and `worker.steer_applied` is emitted only when omp confirms the steering user-message event. Abort is a separate operation that stops the current generation with process-group termination escalation. No automatic retry occurs.
7. **Parking and shutdown**: idle Workers park their omp process while preserving session files under `<dataDir>/sessions/<workerId>/`. On server restart/shutdown, Workers still `queued`/`running` are marked `interrupted` and never auto-replayed. Historical Worker rows and snapshots remain.

### Events and WebSocket replay

- State mutations and events commit in the same SQLite transaction; events receive monotonically increasing `seq` within the current epoch and are published to subscribers only after commit.
- On startup a fresh epoch is generated and retained events are cleared while state snapshots persist. `GET /v1/events` and `/v1/ws` return a full snapshot when `after`/`epoch` are missing, stale, beyond head, or older than the retained window.
- WebSocket subscribers get a 256-event buffer. Slow subscribers are disconnected instead of blocking state writers; reconnect + snapshot recovery is the recovery path.
- Worker execution is independent of phone connectivity; the phone can disconnect and replay later.

## Security and trust boundaries

- **Trusted LAN only**: server traffic is plaintext HTTP/WS. Bearer tokens and payloads can be observed on the network; there is no transport encryption or pinning. Do not expose the device listener publicly or use untrusted networks.
- **Admin boundary**: loopback-only listener + loopback remote check + required `X-Collab-Admin: 1` header. No login/session/admin token exists. No CORS is enabled. Admin assets and APIs are unreachable on the device listener.
- **Device boundary**: each device has a random bearer token stored only as SHA-256 hash; revocation takes effect immediately and closes live WebSocket subscribers. Pairing codes are one-time, short-lived, in memory, and contain no credentials.
- **No provider secrets on the server**: only non-secret Model metadata is stored. `omp` resolves provider auth from its host config/environment. Admin APIs, device APIs, QR codes, and logs never expose provider keys; logs redact common credential shapes and never intentionally log device tokens.
- **No client-controlled roots or commands**: Project roots, model catalog, omp path, and limits are configured in SQLite through the loopback Admin API/UI. Device clients can only reference configured IDs/catalog entries and create Workers/steers with bounded payloads.
- **Project read containment**: `/v1/projects/read` rejects absolute paths, traversal, symlink escapes, invalid UTF-8/binary files, and caps bytes/lines/entries. This is an API helper, not a sandbox for Worker tools.
- **No Director context on server**: phone chat history, Director model context, and the phone's Kimi Code API key stay on the phone. The server stores only Worker briefs/results/events and host omp session files.

## Configuration precedence and startup validation

1. Parse flags and validate listener addresses; reject Admin non-loopback and listener conflicts.
2. Open SQLite and run migrations.
3. Load the settings row. If absent, create it from host defaults, `-publicOrigin` or derived LAN IPv4 origin, `omp` path, and default limits. If present, validate stored settings and ignore a differing `-publicOrigin` with a log note.
4. Apply limits, seed built-ins once, start a fresh event epoch, reconcile active Workers to `interrupted`.
5. Bind both listeners (checking the Admin bound address is loopback), log startup information, and serve until signal or fatal listener error. On exit, gracefully shut down both HTTP servers, stop Workers, and close SQLite.

## Verification strategy

- Go tests cover config/origin/listener validation, SQLite migrations (including preservation of old rows while obsolete columns are dropped), seeding/idempotency/events, project read containment, full-tool runner arguments, API integration (pairing, devices, profiles, Workers, native steer, abort, replay/reset, limits), route isolation, and single-binary smoke/restart behavior using deterministic `fake omp`.
- Web Vitest tests cover form validation/payload builders (including prompt omission) and layout regressions for pairing cards and table action rows; `npm run build` regenerates embedded assets.
- No automated test makes real provider/model calls or requires live credentials.
