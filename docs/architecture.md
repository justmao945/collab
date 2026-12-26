# Collab Architecture

Collab connects one native Android Super Agent to a single-node Go server that runs persistent native Workers in managed project roots.

```text
Android Super Agent app (one timeline, fixed Kimi K3.1 Pro)
  ├─ Kimi Code API: direct fixed online endpoints; API key stored encrypted on device
  ├─ Local state: encrypted Room database, Director context, documents, todos
  └─ Server client: QR pairing, Bearer token, plaintext HTTP + WebSocket on trusted LAN
                    │
                    ▼
collab-server (single Go binary + embedded React Admin UI)
  ├─ Device listener: http://0.0.0.0:7443  -> /healthz, /v1/pair, /v1/*, /v1/ws
  ├─ Admin listener: http://127.0.0.1:8080 -> /healthz, /admin/api/*, Admin SPA
  ├─ SQLite: <dataDir>/collab.db (settings, projects, models, profiles, workers,
  │          steers, devices, events, idempotency, logs, meta)
  └─ Native Worker Supervisor (in-process, one goroutine per active Worker)
       ├─ provider: allowlisted HTTPS Chat Completions + SSE client
       ├─ tools: read/list/glob/grep/edit/write/bash in captured project root
       ├─ single-threaded model/tool loop with durable steer/abort/idempotency
       └─ public Worker snapshot/event updates committed in SQLite
```

## Components

### Android app (`app/`)

- Native Kotlin/Jetpack Compose application with **one Super Agent** and one timeline. There is no conversation list/management UI and no WebView.
- The Super Agent uses Kimi K3.1 Pro against fixed Kimi Code endpoints directly from the phone. The Kimi Code API key is stored encrypted on the device and is never sent to the Collab server.
- Local chat context, documents, todos, settings, and caches are stored in encrypted local storage (SQLCipher-backed Room with Android Keystore-derived protection). Room schema versions and exported schemas under `app/schemas/` must be migrated non-destructively.
- Camera QR scanning pairs the device from the server's QR; the returned device token is stored on the device and sent as a bearer token for `/v1/*` and `/v1/ws`.
- The app creates Workers, sends native steers, aborts Workers, follows tasks, and replays events. Remote Workers continue when the phone disconnects.
- UI strings ship in English and `zh-rCN`.

### Admin UI (`web/`)

- React + TypeScript + Vite single-page app embedded into the Go binary from `server/internal/webassets/dist`.
- Served only on the loopback Admin listener; no login, password, session, or admin token. Admin API requests include `X-Collab-Admin: 1` for CSRF protection.
- Pages: Overview, Projects & Models (full CRUD), Pairing & Devices, Workers & Tasks (steer/abort), Profiles (create/edit/archive), Settings & Logs (editable limits and server origin).
- Profile prompts are displayed read-only in Admin forms and Admin saves omit `prompt`; the server preserves stored prompts. Programmatic/device API clients may still supply profile prompts.
- Pairing cards use a responsive grid card and wrapping fields so QR cards never overflow; table actions are rendered inside `.action-row` wrappers rather than flex-styled `<td>` cells so table borders stay aligned.
- Focused Vitest tests cover helpers/payloads and layout regressions; rebuild embedded assets after web changes.

### Server (`server/`)

- `cmd/collab-server`: CLI flags, data-directory and listener setup, SQLite open/migration, first-run settings bootstrap, built-in seeding, startup Worker reconciliation, provider/supervisor construction, both HTTP listeners, signal handling, and graceful shutdown.
- `cmd/collab-emulator-fixture`: test-only launcher for Android emulator integration tests. It builds the real server with the `collabtestprovider` tag (compile-time fake provider injection), creates a fixture Project, pairs a device, and never calls a real model provider.
- `internal/config`: defaults, listener/origin validation, limits, Project/Model/Settings validation, and built-in defaults.
- `internal/store`: SQLite persistence, preserving schema migrations, seeding, event journal, idempotency, Worker snapshots/history, devices, steers, and logs.
- `internal/model`: API-visible Project/catalog/Profile/Worker/event/device structs plus the server-only Worker record.
- `internal/provider`: code-owned allowlisted provider/model registry, craft-compatible Chat Completions wire conversion, bounded HTTPS/SSE client, cancellation, and server-only environment credentials.
- `internal/tools`: fixed native tool registry and bounded root-scoped file tools, grep/glob, atomic edit/write, and process-group bash.
- `internal/agent`: Worker Supervisor and single-threaded runtime, durable steer boundaries, abort, context repair/compaction, activity/result/evidence mapping.
- `internal/api`: device and Admin HTTP handlers, route isolation, pairing/QR generation, Worker lifecycle endpoints, WebSocket replay, and log redaction.
- `internal/webassets`: embedded Admin SPA/assets and tests.
- `internal/fakeprovider`: deterministic test-only `provider.Streamer`; excluded from production builds.

## Listeners and route isolation

- **Device listener**: plaintext HTTP, default `0.0.0.0:7443`. Serves only `GET /healthz`, `POST /v1/pair`, authenticated `/v1/*`, and WebSocket `/v1/ws`. Admin routes/assets return `404` on this listener.
- **Admin listener**: plaintext HTTP, default `127.0.0.1:8080`. Must be a numeric loopback address; wildcard/LAN/hostnames/`localhost` are rejected at startup and the bound address is checked to be loopback. Rejects requests from non-loopback remote IPs. Serves `GET /healthz`, `/admin/api/*`, and embedded Admin SPA/assets; `/v1` and `/v1/*` return `404`.
- Both listeners are started before serving; listener failures are visible and cause process exit with cleanup. Shutdown drains both servers and stops Workers.
- There is no transport encryption or certificate pinning anywhere in the server. The device listener, pairing QR, bearer tokens, and WebSocket run over plaintext HTTP/WS and must remain on a trusted LAN only.

## Persistence and data model

SQLite (`<dataDir>/collab.db`, WAL mode, single connection serialized by the store mutex) is the sole source of runtime configuration and durable state.

- `settings`: single row (`id = 1`) with `name`, `public_origin`, JSON `limits`, `revision`, `updated_at`.
- `projects`: `id`, `name` (case-insensitive unique), `root`, `max_workers`, `revision`, timestamps.
- `models`: `alias`, `name`, `provider`, `model_id`, `efforts` JSON, `default_effort`, `revision`, timestamps.
- `profiles`: `id`, `slug` unique, `name`, `intended_use`, `prompt`, `model_alias`, `effort`, `revision`, `archived`, timestamps.
- `workers`: public Worker snapshot fields plus server-only `profile_prompt`, `session_id`, `model_provider`, `model_id`, timestamps, result/error, `changed_paths`, `test_evidence`.
- `worker_steers`: accepted/admin steer records with request ID, message, `accepted_at`, and `applied_at`.
- `devices`: `id`, `name`, `token_hash` (SHA-256 hex only), timestamps, `revoked_at`.
- `events`: ordered event journal (`seq`, `epoch`, `type`, `worker_id`, `occurred_at`, `data`), bounded by `limits.eventRetention`.
- `idempotency`: completed/pending mutating device requests keyed by `requestId`. On startup before serving, unfinished `status_code=0` rows are deleted because no request can still be in flight after restart; completed responses are preserved. Pending create/steer rows correspond to no committed mutation, and an abort retry reaches the persisted terminal Worker snapshot.
- `logs`: redacted server logs, bounded by `limits.logRetention`.
- `meta`: event `epoch`, `head_seq`, and the `builtin_defaults_v1` seed marker.

### Schema migration and built-in seeding

- Startup creates missing tables/indexes and drops obsolete columns from earlier schema revisions in place using `ALTER TABLE ... DROP COLUMN` guarded by `PRAGMA table_info`. Historical Workers, Profiles, Projects, and Models rows are preserved; no reset or data loss occurs. Obsolete `settings.omp_path` and `workers.session_dir` are dropped by this migration.
- On first startup the store seeds built-in Models (`deepseek-v4.1-flash`, `k3.1-pro`) and Profiles (`task`, `designer`) unless matching rows already exist, then records `builtin_defaults_v1` in `meta`. Subsequent starts never overwrite user edits/archives and never recreate deleted or archived built-ins.

### Ordering and referential rules

- Projects, Models, Profiles, and Workers are listed in stable creation order (`created_at` plus deterministic tie-break).
- Profiles are archived rather than deleted; archived Profiles remain readable and preserved for history but cannot be used to create Workers.
- A Project referenced by any Worker (active or historical) cannot be deleted (`project_in_use`).
- A Model referenced by any Profile or Worker cannot be deleted (`model_in_use`).
- Revisions provide optimistic concurrency for Settings, Projects, Models, and Profiles; stale revision updates return `revision_conflict`.

## Worker lifecycle

1. **Creation**: a paired device or Admin calls `POST /v1/workers` (Admin uses steer/abort only) with explicit `projectId` and `profileId`, a required idempotent `requestId`, `brief`, and optional model/effort overrides. The server validates Project/Profile/model/effort and per-project plus global active Worker limits. Worker creation, its `worker.created` event, and the completed idempotency response commit in one SQLite transaction.
2. **Snapshot**: the new Worker copies the Profile's prompt, model alias/name/provider/modelId, effort, and Profile revision, plus a stable session UUID. Later Profile edits do not alter existing Workers. Model/provider/effort and Profile prompt are immutable snapshots for execution.
3. **Runtime**: the Supervisor starts one goroutine for a queued Worker. Registration is serialized with queued abort, and the durable `queued`→`running` update is conditional on the row still being `queued`; a stale runtime that loses the transition never streams or writes `running`. It resolves the Project root once at run start and captures it; later root edits affect only newly started Workers. Provider/catalog support and Project root failures transition the Worker visibly to `failed`.
4. **Provider**: allowlisted Kimi Code and OpenCode Go HTTPS Chat Completions requests use `COLLAB_KIMI_CODE_API_KEY` and `COLLAB_OPENCODE_GO_API_KEY` from the server process environment. Requests use the exact craft-compatible payload, reasoning replay, tool-call schema, provider-specific `tool_choice`, and stable OpenCode session header. Redirects are refused; response bodies are bounded. No production base-URL override exists.
5. **Loop**: one streaming model request per round; streamed reasoning/tool fragments and late usage are accumulated. Visible output or reasoning changes activity to `Responding`. Tool calls execute sequentially in returned order; every call gets a bounded tool result before the next request. There is no fixed round cap. Provider failures, malformed streams, truncated responses, or unsupported catalog entries fail the Worker visibly; there is no silent model substitution.
6. **Tools**: `read`, `list`, `glob`, `grep`, `edit`, `write`, `bash`. File tools use Go `os.Root` containment inside the captured root, text/size/time/output limits, and atomic replace for edits/writes. Bash runs as the server OS user in a new process group with bounded output/time and SIGTERM→SIGKILL cancellation. `exec.Cmd.WaitDelay` bounds pipe waiting after the shell exits so a detached descendant holding stdout/stderr cannot hang the tool, but a process that creates a new session/process group (`setsid`) is not reliably killed and may outlive abort/timeout. Bash is not sandboxed; see security below.
7. **Steer**: native steer is accepted only while `running`. Acceptance commits the steer row, `worker.steer_accepted`, and the HTTP idempotency response atomically. At the next safe boundary—after all results of the current tool batch, or before a final no-tool response becomes `idle`—the runtime injects pending steers as user messages, marks them applied with `worker.steer_applied`, then starts another round. Active tools and streams are never killed for steer.
8. **Abort**: cancels the provider request and tool contexts, terminates the bash process group with grace, skips remaining tool calls, discards unapplied steers, and finalizes `cancelled` with empty result/error. Terminal Workers are unchanged. A queued abort is conditionally persisted and races safely with start, so cancellation cannot be overwritten by `running`.
9. **Context and recovery**: normalize/repaired tool-call pairs before requests; report prompt usage and compact older context with a deterministic local digest near 50% of the model window without splitting tool-call batches. Provider context overflow or a `length` finish triggers one compaction retry; truncated tool calls never execute.
10. **Shutdown and restart**: graceful shutdown interrupts active Workers (`server shutting down`); startup reconciliation marks leftover `queued`/`running` Workers `interrupted` (`server restarted while worker was active`). Interrupted Workers are never automatically replayed. Crash during a tool can leave partial external filesystem effects; there is no rollback.

### Events and WebSocket replay

- State mutations and events commit in the same SQLite transaction; events receive monotonically increasing `seq` within the current epoch and are published to subscribers only after commit.
- On startup a fresh epoch is generated and retained events are cleared while state snapshots persist. `GET /v1/events` and `/v1/ws` return a full snapshot when `after`/`epoch` is missing, stale, beyond head, or older than the retained window.
- WebSocket subscribers get a 256-event buffer. Slow subscribers are disconnected instead of blocking state writers; reconnect + snapshot recovery is the recovery path.
- Worker execution is independent of phone connectivity; the phone can disconnect and replay later.

## Security and trust boundaries

- **Trusted LAN only**: server traffic is plaintext HTTP/WS. Bearer tokens and payloads can be observed on the network; there is no transport encryption or pinning. Do not expose the device listener publicly or use untrusted networks.
- **Admin boundary**: loopback-only listener + loopback remote check + required `X-Collab-Admin: 1` header. No login/session/admin token exists. No CORS is enabled. Admin assets and APIs are unreachable on the device listener.
- **Device boundary**: each device has a random bearer token stored only as a SHA-256 hash; revocation takes effect immediately and closes live WebSocket subscribers. Pairing codes are one-time, short-lived, in memory, and contain no credentials.
- **Server-only provider credentials**: read from process environment only; never stored in SQLite, Admin/device APIs, QR codes, events, or logs. Raw credential values are removed from surfaced provider errors, and bash child processes receive a filtered environment. This is not a credential sandbox: other processes as the same OS user may read accessible files/memory.
- **No client-controlled roots or commands**: Project roots and the model catalog are configured in SQLite through the loopback Admin API/UI. Device clients only reference configured IDs/catalog entries and create Workers/steers with bounded payloads.
- **Tool containment vs sandbox**: file-tool operations (`read`, `list`, `glob`, `grep`, `edit`, `write`) enforce the captured Project root with Go `os.Root` and bounded inputs/outputs. This is name-resolution containment, not inode isolation; hard links and concurrent host changes are not prevented, and there is no inter-Worker lock. `bash` is deliberately unsandboxed and can leave the root, use the network, and access anything permitted to the server OS user. Process-group timeout/abort does not reliably terminate descendants that create a new session or process group (`setsid`); they may keep running after the tool returns, though pipe waits are bounded. `/v1/projects/read` separately confines API reads to Project roots.
- **No Director context on server**: phone chat history, Director model context, and the phone's Kimi Code API key stay on the phone. The server stores only Worker briefs, prompts, public state, and events.

## Configuration precedence and startup validation

1. Parse flags and validate listener addresses; reject Admin non-loopback and listener conflicts.
2. Open SQLite and run preserving migrations.
3. Load the settings row. If absent, create it from host defaults, `-publicOrigin` or derived LAN IPv4 origin, and default limits. If present, validate stored settings and ignore a differing `-publicOrigin` with a log note. Old stored limits gain new defaults for missing fields.
4. Apply limits, seed built-ins once, start a fresh event epoch, reconcile active Workers to `interrupted`.
5. Construct the native provider/Supervisor; bind both listeners (checking the Admin bound address is loopback), log startup information, and serve until signal or fatal listener error.
6. On exit, gracefully shut down both HTTP servers and all native Workers, then close SQLite.

## Verification strategy

- Go tests cover config/origin/listener validation, SQLite migrations preserving old rows, seeding/idempotency/startup recovery/events, project read containment, native provider wire/SSE compatibility, truncation rejection and cancellation, root-contained tools and bash cancellation including escaped-pipe wait bounds, Worker loop/steer/abort/queued-start race/context recovery, full API integration (pairing, devices, profiles, Workers, replay/reset, limits), route isolation, and single-binary smoke/restart behavior using the compile-time fake provider.
- Web Vitest tests cover form validation/payload builders and layout regressions; `npm run build` regenerates embedded assets.
- No automated test makes real provider/model calls or requires live credentials. Real-provider P0 probes are manual and opt-in.
