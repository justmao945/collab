# Collab Architecture

## Overview

```text
Android app (one Collab + Node Config)
  ├─ Director: Kimi K3.1 Pro / DeepSeek V4.1 Flash, fixed provider endpoints; provider keys encrypted on device
  ├─ Node Config: Projects, Models, Profiles, Provider keys, Settings, read-only Devices/Logs
  ├─ Tasks: Workers, steer/abort, progress tracking
  └─ Node client: pairing QR from `collab-node qr`, Bearer token, plaintext HTTP + WebSocket on trusted LAN
        │
        ▼
collab-node serve (background Agent Node service; SQLite + runtime credentials.key)
  ├─ Node listener: http://0.0.0.0:7443 -> /healthz, /v1/*, /v1/ws
  ├─ Local Unix control socket: <dataDir>/control.sock (0600; dataDir 0700)
  │    -> POST /pairing only (fresh pairing QR data)
  ├─ SQLite: <dataDir>/collab.db (settings, projects, models, profiles,
  │          encrypted provider credentials, workers, devices, events, logs, meta)
  ├─ Native Worker runtime: supervisor + fixed tools + in-process model/tool loop
  ├─ provider: allowlisted HTTPS Chat Completions + SSE client
  └─ runtime key: <dataDir>/credentials.key (mode 0600, not user configuration)

collab-node qr (separate one-shot CLI client)
  └─ POST /pairing over <dataDir>/control.sock -> prints fresh QR and exits;
     its process/window lifetime is independent of the Node and its Workers
```

- `collab-node serve` runs the entire Agent Node as an independent foreground service suitable for systemd: one Go binary with the LAN route surface, SQLite persistence, native Worker runtime, and a private local control socket. It never creates or prints a pairing QR on startup. There is no browser console or separate config listener.
- `collab-node qr` is a separate one-shot CLI process that asks the running Node for a fresh pairing QR over `<dataDir>/control.sock`, prints it to the terminal, and exits. Closing the QR terminal or its window does not stop or restart the Node or its Workers.
- **Node Config** is part of the Android app and talks to the same authenticated `/v1` API as device operations. Scanning the QR printed by `collab-node qr` in Android pairs the phone and exposes Node Config.

## Components

### Android app (`app/`)

- Native Kotlin/Jetpack Compose application with **one Collab** and one timeline. There is no conversation list/management UI and no WebView.
- The Director supports **Kimi K3.1 Pro** (`kimi-code/k3.1-pro`) and **DeepSeek V4.1 Flash** (`opencode-go/deepseek-v4.1-flash`) against fixed provider Chat Completions endpoints directly from the phone. Each provider's key is stored encrypted on the device and is never sent to the Agent Node.
- The Android provider layer separates allowlisted provider specs (endpoint, headers, tool-choice/empty-tool-content compatibility, web backend) from model specs (wire model id, efforts, default effort, context window). `web_search` and `fetch` route through the active provider: Kimi Code's own search/fetch services or OpenCode Go's keyless public search/read stack.
- Director tool calls in one assistant message start concurrently in a batch; results are persisted in original call order before the next model round. Streamed reasoning and partial tool fragments remain attempt-local and never execute tools before a completed round.
- **Node Config** (**Settings → Agent Node**) manages the paired node: Projects, Models, Profiles, Provider keys, and Node Settings. Devices and Logs are read-only lists in Node Config; Workers are managed in Tasks, not Node Config. Node Config scans the terminal QR code (`{v,origin,code,name}`) and calls `POST /v1/pair`; the returned device token is stored on the device and sent as a Bearer token on every authenticated `/v1` request.
- Local chat context, todos, settings, and caches are stored in encrypted local storage (SQLCipher-backed Room with the database passphrase wrapped by a non-exportable Android Keystore key). Legacy document entities/store remain only to preserve existing local data and the latest-only schema; documents have no user-visible destination, route, or Director tool. Android Room v6 uses `fallbackToDestructiveMigration`: an older app database is recreated on open, so local chat, any legacy document data, and pairing are lost. The local app schema is latest-only with no exported historical schemas.
- The app creates Workers, sends native steers, aborts Workers, follows tasks, and replays events. Remote Workers continue when the phone disconnects or reconnects.
- The composer keeps the Apps action on the left and Send on the right, both with 48dp targets. Sending depends only on a non-blank draft, including while the Director is active. A new prompt serializes superseding older prompts, cancelling and joining the active Director job, finishing partial-response/context cleanup, inserting the new user row, and enqueueing the new prompt; monotonically increasing trigger generations close the queued-trigger registration race. This is separate from Tasks' remote Worker steer/abort protocol, which is unchanged.
- Director transport retries are bounded and limited to failures before any visible answer content was emitted. Reasoning/tool fragments stay attempt-local and only a completed round can enter Director context or execute tools. Incomplete SSE EOF is a transport failure; after visible content, the original failure is surfaced without retrying or duplicating output, while explicit coroutine cancellation never retries.
- Chat timeline rules: model thought/reasoning is never shown or persisted into the visible timeline (it stays in the encrypted Director context for replay). While Director activity (`running || pendingTriggers > 0`) is present, one pending/current assistant row exists even before text arrives. The Collab header of that `activeAssistantId` row owns the thinking animation and the real localized phase (`Thinking…`/`思考中…`, `Replying…`/`正在回复…`, or `Calling tools…`/`调用工具…`); empty pending, streamed text, and tool execution therefore follow the same reply rather than a global title or a fixed slot above the composer. The phase marker disappears on completion, error, or cancellation, and a subsequent model round uses its own canonical assistant id. Exactly one incremental streaming row is rendered until the final assistant row for the same text is persisted; one stick-to-bottom follow (last item index plus a pixel proximity threshold, latched off by a user scroll away and back on at the end) handles new rows, streaming growth and composer/IME inset changes; an accepted Worker completion adds one persisted, name-only `event` notice row (deduped by worker id + turn + terminal status) before the Director's summary; all visible chat text (Compose rows and the Markwon `TextView`) is selectable and copyable.

### Agent Node (`node/`)

- `cmd/collab-node`: explicit `serve` and `qr` subcommands plus top-level `-version`/help. `serve` handles flags, `0700` data-directory setup, private local control socket binding, current-schema SQLite open, first-run settings bootstrap, built-in seeding, startup Worker reconciliation, provider/supervisor construction, LAN HTTP listener, signal handling, and graceful shutdown of both listeners and Workers. `qr` is a bounded local-control client that prints a fresh QR and exits; neither path has a TTY requirement or Enter handler.
- `cmd/collab-node-fixture`: test-only in-process fake-provider launcher for Android emulator integration tests (`node/cmd/collab-node-fixture`). It runs the node handler and deterministic fake provider in-process rather than spawning a `collab-node` binary, creates a fixture Project and a one-time pairing QR payload, and never calls a real model provider. Its readiness descriptor contains `origin`, `listen`, `qrPayload`, `pairingExpiresAt`, `nodeName`, `projectId`, `projectRoot`, `profileId`, `modelAlias`, `dataDir`, `fakeProvider`, and `note`.
- `internal/config`: defaults, listener/origin validation, limits, Project/Model/Profile/Node validation, and built-in defaults.
- `internal/store`: SQLite persistence, current-only schema creation, seeding, event journal, idempotency, Worker snapshots/history, devices, steers, logs, and encrypted provider credentials.
- `internal/model`: API-visible Project/Model/Profile/Worker/event/device structs plus the node-only Worker record.
- `internal/provider`: code-owned allowlisted provider/model registry, craft-compatible Chat Completions wire conversion, bounded HTTPS/SSE client, cancellation, and credential lookup for the allowlisted providers.
- `internal/tools`: fixed native tool registry and bounded root-scoped file tools, grep/glob, atomic edit/write, and process-group bash.
- `internal/agent`: Worker Supervisor and single-threaded runtime, durable steer boundaries, abort, context repair/compaction, activity/result/evidence mapping.
- `internal/api`: authenticated `/v1` HTTP handlers (Node Config, device operations, Workers, Providers), pairing code creation/consumption, QR payload and terminal QR rendering, WebSocket replay, route handling, and log redaction.
- `internal/control`: private local Unix-domain control socket (`<dataDir>/control.sock`, mode `0600`) serving only `POST /pairing` via `Node.CreatePairingCode`, safe stale/live socket lifecycle, and the bounded-timeout `qr` HTTP client.
- `internal/fakeprovider`: deterministic test-only `provider.Streamer`; excluded from production builds.

## Listeners and route boundaries

- **Node LAN listener**: plaintext HTTP, default `0.0.0.0:7443` (`-listen`). Serves `GET /healthz`, `POST /v1/pair`, authenticated `/v1/*`, and WebSocket `/v1/ws`. There is no separate config listener and no static SPA.
- **Local control socket**: Unix-domain socket at `<dataDir>/control.sock`, created by `collab-node serve` with mode `0600` inside a `0700` data directory so only the current OS user can connect. It serves only `POST /pairing`, which calls `Node.CreatePairingCode` and returns fresh pairing data `{code,expiresAt,payload,qr}`. It is not part of `/v1`, is never exposed on the LAN, and exposes no device tokens, provider keys, Node Config, or other Node operations.
- `collab-node serve` binds the local control socket before opening or mutating SQLite: a live Node's socket makes a duplicate start fail without touching the database, non-socket paths are refused without unlinking, and a stale socket left by a crash is removed only after a bounded probe confirms no live listener (connection refused). Graceful shutdown stops both listeners, removes only the socket owned by this process, and preserves existing Worker interruption semantics; a crash leaves a stale socket that the next start safely replaces.
- `collab-node qr` connects to `<dataDir>/control.sock` with a bounded HTTP timeout, prints the compact Unicode QR, expiry, and pairing instructions, then exits. Its lifetime is independent of the Node: exiting or closing the QR terminal/window does not stop the Node or its Workers, and each request creates a fresh one-time code that invalidates the previous one.
- All LAN `/v1/*` routes except `POST /v1/pair` require `Authorization: Bearer <deviceToken>`. The same paired device token authenticates Android Node Config and device operations.
- There is no account, password, login, session, cookie, or API-key header. Access control on the LAN is the one-time pairing code plus per-device bearer token; local control relies on current-user Unix socket permissions. Pairing codes are in memory, single-use, and expire.
- There is no transport encryption or certificate pinning anywhere on the LAN. The node listener, pairing QR, bearer tokens, Node Config, and WebSocket run over plaintext HTTP/WS and must remain on a trusted LAN only.

## Persistence and data model

SQLite (`<dataDir>/collab.db`, WAL mode, single connection serialized by the store mutex) is the sole source of runtime configuration and durable state; provider API keys are stored AES-GCM encrypted in SQLite. The random encryption key is the separate runtime file `<dataDir>/credentials.key` (mode `0600`), not user configuration. There is no environment-variable or config-file provider credential input and no `source` field. A database backup needs `credentials.key` to restore saved credentials. The schema and protocol are latest-only: there is no legacy route/flag/config/DB migration logic, the node rejects unsupported old schemas and never automatically deletes its database, and older data may require fresh node data and re-pairing. Back up `collab.db` and `credentials.key` before upgrades.

- `settings`: single row (`id = 1`) with `name`, `public_origin`, JSON `limits`, `revision`, `updated_at`.
- `projects`: `id`, `name` (case-insensitive unique), `root`, `max_workers`, `revision`, timestamps.
- `models`: `alias`, `name`, `provider`, `model_id`, `efforts` JSON, `default_effort`, `revision`, timestamps. There is no separate catalog table/endpoint; Models are managed directly through `/v1/models` and sync with the same full shape.
- `profiles`: `id`, `slug` unique, `name`, `intended_use`, `prompt`, `model_alias`, `effort`, `revision`, `archived`, timestamps.
- `workers`: public Worker snapshot fields plus node-only `profile_prompt`, `session_id`, `model_provider`, `model_id`, timestamps, result/error, `changed_paths`, `test_evidence`.
- `worker_steers`: accepted steer records with request ID, message, `accepted_at`, and `applied_at`.
- `devices`: `id`, `name`, `token_hash` (SHA-256 hex only), timestamps, `revoked_at`.
- `events`: ordered event journal (`seq`, `epoch`, `type`, `worker_id`, `occurred_at`, `data`), bounded by `limits.eventRetention`.
- `idempotency`: completed/pending mutating requests keyed by `requestId`. On startup before serving, unfinished `status_code=0` rows are deleted because no request can still be in flight after restart; completed responses are preserved. Pending create/steer rows correspond to no committed mutation, and an abort retry reaches the persisted terminal Worker snapshot.
- `logs`: redacted node logs, bounded by `limits.logRetention`.
- `meta`: event `epoch`, `head_seq`, and the `builtin_defaults_v1` seed marker.
- Provider API keys are stored encrypted in SQLite (no `source` field); `<dataDir>/credentials.key` holds only the runtime encryption key. The key is created with mode `0600` when the first credential is saved, and saved keys are write-only and never returned by any API or placed in QR codes, events, or logs.

### Schema and built-in seeding

- Startup creates the current schema on a fresh data directory. There is no schema migration, compatibility layer, or historical-row preservation; unsupported older schemas fail startup without deleting the database. Use a fresh node data directory after backing up live data and re-pair.
- On first startup the store seeds built-in Models (`deepseek-v4.1-flash`, `k3.1-pro`, default effort `max`) and Profiles (`task`, `designer`, effort `max`) unless matching rows already exist, then records `builtin_defaults_v1` in `meta`. Subsequent starts never overwrite user edits/archives and never recreate deleted or archived built-ins.

### Ordering and referential rules

- Projects, Models, Profiles, and Workers are listed in stable creation order (`created_at` plus deterministic tie-break).
- Profiles are archived rather than deleted; archived Profiles remain readable and preserved for history but cannot be used to create Workers.
- A Project referenced by any Worker (active or historical) cannot be deleted (`project_in_use`).
- A Model referenced by any Profile or Worker cannot be deleted (`model_in_use`).
- Revisions provide optimistic concurrency for Node settings, Projects, Models, and Profiles; stale revision updates return `revision_conflict`.

## Worker lifecycle

1. **Creation**: a paired Android device calls `POST /v1/workers` with explicit `projectId` and `profileId`, a required idempotent `requestId`, `brief`, and optional model/effort overrides. The node validates Project/Profile/model/effort and per-project plus global active Worker limits. Worker creation, its `worker.created` event, and the completed idempotency response commit in one SQLite transaction.
2. **Snapshot**: the new Worker copies the Profile's prompt, model alias/name/provider/modelId, effort, and Profile revision, plus a stable session UUID. Later Profile edits do not alter existing Workers. Model/provider/effort and Profile prompt are immutable snapshots for execution.
3. **Runtime**: the Supervisor starts one goroutine for a queued Worker. Registration is serialized with queued abort, and the durable `queued`→`running` update is conditional on the row still being `queued`; a stale runtime that loses the transition never streams or writes `running`. It resolves the Project root once at run start and captures it; later root edits affect only newly started Workers. Provider/model support and Project root failures transition the Worker visibly to `failed`.
4. **Provider**: allowlisted Kimi Code and OpenCode Go HTTPS Chat Completions requests use provider keys configured only through Android Node Config `/v1/providers`. No environment variables or config files provide provider credentials. Requests use the exact craft-compatible payload, reasoning replay, tool-call schema, provider-specific `tool_choice`, and stable OpenCode session header. Redirects are refused; response bodies are bounded. No production base-URL override exists.
5. **Loop**: one streaming model request per round; streamed reasoning/tool fragments and late usage are accumulated. Visible output or reasoning changes activity to `Responding`. Tool calls execute sequentially in returned order; every call gets a bounded tool result before the next request. There is no fixed round cap. Provider failures, malformed streams, truncated responses, or unsupported Models fail the Worker visibly; there is no silent model substitution.
6. **Tools**: `read`, `list`, `glob`, `grep`, `edit`, `write`, `bash`. File tools use Go `os.Root` containment inside the captured root, text/size/time/output limits, and atomic replace for edits/writes. Bash runs as the node OS user in a new process group with bounded output/time and SIGTERM→SIGKILL cancellation. `exec.Cmd.WaitDelay` bounds pipe waiting after the shell exits so a detached descendant holding stdout/stderr cannot hang the tool, but a process that creates a new session/process group (`setsid`) is not reliably killed and may outlive abort/timeout. Bash is not sandboxed; see security below.
7. **Steer**: native steer is accepted only while `running`. Acceptance commits the steer row, `worker.steer_accepted`, and the HTTP idempotency response atomically. At the next safe boundary—after all results of the current tool batch, or before a final no-tool response becomes `idle`—the runtime injects pending steers as user messages, marks them applied with `worker.steer_applied`, then starts another round. Active tools and streams are never killed for steer.
8. **Abort**: cancels the provider request and tool contexts, terminates the bash process group with grace, skips remaining tool calls, discards unapplied steers, and finalizes `cancelled` with empty result/error. Terminal Workers are unchanged. A queued abort is conditionally persisted and races safely with start, so cancellation cannot be overwritten by `running`.
9. **Context and recovery**: normalize/repaired tool-call pairs before requests; report prompt usage and compact older context with a deterministic local digest near 50% of the model window without splitting tool-call batches. Provider context overflow or a `length` finish triggers one compaction retry; truncated tool calls never execute.
10. **Shutdown and restart**: graceful shutdown interrupts active Workers (`node shutting down`); startup reconciliation marks leftover `queued`/`running` Workers `interrupted` (`node restarted while worker was active`). Interrupted Workers are never automatically replayed. Crash during a tool can leave partial external filesystem effects; there is no rollback.

### Events and WebSocket replay

- State mutations and events commit in the same SQLite transaction; events receive monotonically increasing `seq` within the current epoch and are published to subscribers only after commit.
- On startup a fresh epoch is generated and retained events are cleared while state snapshots persist. `GET /v1/events` and `/v1/ws` return a full snapshot when `after`/`epoch` is missing, stale, beyond head, or older than the retained window; snapshots use the same full Project/Model shapes.
- WebSocket subscribers get a 256-event buffer. Slow subscribers are disconnected instead of blocking state writers; reconnect + snapshot recovery is the recovery path.
- Worker execution is independent of phone connectivity; the phone can disconnect and replay later.

## Security and trust boundaries

- **Trusted LAN only**: node traffic is plaintext HTTP/WS. Bearer tokens and payloads can be observed on the network; there is no transport encryption or pinning. Do not expose the node listener publicly or use untrusted networks.
- **Authentication boundary**: all LAN `/v1/*` routes except `POST /v1/pair` require the per-device bearer token. There is no account, password, browser console, or config listener. Node Config uses the same authenticated API as device operations. The local Unix control socket is a separate current-user-only boundary (`0700` data directory, `0600` socket) that exposes only fresh pairing code/QR data; it is not proxied to the LAN.
- **Device boundary**: each device has a random bearer token stored only as a SHA-256 hash; revocation takes effect immediately and closes live WebSocket subscribers. Pairing codes are one-time, short-lived, in memory, and contain no credentials.
- **Provider credentials**: configured only through Android Node Config `/v1/providers` and stored AES-GCM encrypted in SQLite with the random runtime key `<dataDir>/credentials.key` (mode `0600`, not user configuration). No environment variables or config files provide provider credentials, and there is no `source` field. Saved keys are write-only and never returned by any API or placed in QR codes, events, or logs. Back up `credentials.key` with `collab.db` to restore saved credentials. Raw credential values are removed from surfaced provider errors, and bash child processes receive a filtered environment. This is not a credential sandbox: other processes as the same OS user may read accessible files/memory.
- **No client-controlled roots or commands**: Project roots and Model definitions are configured through the authenticated `/v1` Node Config API. Device clients only reference configured IDs/models and create Workers/steers with bounded payloads.
- **Tool containment vs sandbox**: file-tool operations (`read`, `list`, `glob`, `grep`, `edit`, `write`) enforce the captured Project root with Go `os.Root` and bounded inputs/outputs. This is name-resolution containment, not inode isolation; hard links and concurrent host changes are not prevented, and there is no inter-Worker lock. `bash` is deliberately unsandboxed and can leave the root, use the network, and access anything permitted to the node OS user. Process-group timeout/abort does not reliably terminate descendants that create a new session or process group (`setsid`); they may keep running after the tool returns, though pipe waits are bounded. `/v1/projects/read` separately confines API reads to Project roots.
- **No Director context on node**: phone chat history, Director model context, and the phone's Director provider API keys stay on the phone and are not sent to the node.

## Configuration precedence and startup validation

1. Parse explicit `serve` flags and validate the node listener address and bootstrap origin; reject invalid values. There is no config listener. Prepare the data directory with mode `0700` and bind the private local control socket (`0600`) before opening SQLite; a live control socket fails startup without touching the database, non-socket paths are refused, and stale sockets are replaced safely.
2. Open SQLite at the current schema; unsupported older schemas fail startup without deleting the database, and there is no migration compatibility for older data. If existing data is incompatible, use a fresh data directory after backing up live data and re-pair.
3. Load the settings row. If absent, create it from host defaults, `-publicOrigin` or derived LAN IPv4 origin, and default limits. If present, validate stored settings and ignore a differing `-publicOrigin` with a log note. Stored limits must match the current schema; no normalization/backfill occurs.
4. Apply limits, seed built-ins once, start a fresh event epoch, reconcile active Workers to `interrupted`.
5. Construct the native provider/Supervisor; bind the node LAN listener, log startup information (including the local control socket path and `collab-node qr` hint), and serve the LAN and local control listeners until signal or fatal listener error. `serve` never creates or prints a pairing QR on startup.
6. On exit, gracefully shut down the local control listener (removing the owned socket), gracefully shut down the LAN HTTP listener, shut down all native Workers preserving existing interruption semantics, then close SQLite.

## Verification strategy

- Go tests cover config/origin/listener validation, current-schema store behavior, seeding/idempotency/startup recovery/events, project read containment, native provider wire/SSE compatibility, truncation rejection and cancellation, root-contained tools and bash cancellation including escaped-pipe wait bounds, Worker loop/steer/abort/queued-start race/context recovery, full authenticated `/v1` API integration (pairing, Node Config, devices, projects, models, profiles, providers, Workers, replay/reset, limits), local control socket permissions/live-vs-stale/non-socket/cleanup behavior, CLI subcommand and usage errors, fresh QR delivery from a separate client/process, QR-client exit leaving the Node and running Workers unaffected, and single-binary smoke/restart behavior using the compile-time fake provider.
- Android tests cover QR payload validation, Node Config API payloads, sync, encrypted local storage, and UI behavior; Room v6 uses `fallbackToDestructiveMigration`, so older app databases are recreated on open and local chat, any legacy document data, and pairing are lost. Director tests also cover pending/streaming/tool phases, prompt interruption races, document-tool rejection without writes, provider/model selection and per-provider key separation, OpenCode Go wire compatibility, and no-visible-content transport retry versus partial-content/cancellation handling.
- No automated test makes real provider/model calls or requires live credentials.
