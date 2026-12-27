# Collab Architecture

## Overview

```text
Android app (one Collab + Node Config)
  ├─ Director: Kimi K3.1 Pro / DeepSeek V4.1 Flash over fixed HTTPS; keys encrypted on device
  ├─ Tasks: summary, Director plan, Active/paged Completed Workers, detail cards, steer/abort
  ├─ Settings: Agents (Director + Child agents), Models (providers), Agent Node
  └─ Node client: pairing QR, Bearer token, plaintext HTTP + WebSocket on trusted LAN
        ▼
collab-node serve (foreground service; SQLite + runtime credentials.key; in-process Workers)
  ├─ LAN listener http://0.0.0.0:7443 -> /healthz, /v1/*, /v1/ws
  ├─ Private Unix socket <dataDir>/control.sock (0600 in 0700 dir) -> POST /pairing only
  └─ native Worker supervisor + allowlisted provider client + fixed tools

collab-node qr -> one-shot client over control.sock; prints fresh QR and exits
```

`collab-node serve` is the systemd `MainPID`: it never prints a QR on startup and has no browser console or config listener. `collab-node qr` requests a fresh pairing QR over `control.sock`, prints it, and exits without affecting the Node or Workers. Android Node Config uses the same authenticated `/v1` API as device operations.

## Android app (`app/`)

- Native Kotlin/Compose with **one Collab** and one timeline; no conversation list or WebView.
- Director supports Kimi K3.1 Pro (`kimi-code/k3.1-pro`) and DeepSeek V4.1 Flash (`opencode-go/deepseek-v4.1-flash`) against fixed Chat Completions endpoints. Provider specs (endpoint, headers, tool-choice/empty-content rules, web backend) and model specs (wire id, efforts, default effort, context window) are allowlisted. `web_search`/`fetch` use the active provider backend: Kimi Code services or OpenCode Go's keyless public web stack.
- Director tool calls in one message run concurrently; results persist in call order before the next round. Reasoning/partial tool fragments stay attempt-local. Retry is bounded and only before visible content; incomplete SSE EOF, post-content failure, and cancellation never retry.
- Encrypted SQLCipher/Room storage (passphrase wrapped by non-exportable Keystore key) is latest-only schema v7 with `fallbackToDestructiveMigration`: opening an older DB loses chat, legacy documents, and pairing. Legacy document entities remain only to avoid destructive cleanup; documents have no UI route or Director tool. Cached Workers persist their real usage/timing metrics, context window, and run timestamps alongside the existing snapshot fields.
- Composer keeps Apps left and Send right (48dp targets). The functions panel anchors above the composer inside the timeline with a tappable scrim and system-back dismissal, never covering the input. A new prompt serializes superseding older prompts (cancel/join active job, clean partial response, insert user row, enqueue); trigger generations close the registration race.
- Timeline never shows/persists model reasoning; reasoning stays in encrypted Director context for replay. While active (`running || pendingTriggers > 0`), one assistant row exists even before text. Its header has a 24dp Collab mark and name; localized phase (`Thinking…`, `Replying…`, `Calling tools…`) appears in the body below live text. Live text uses frame-paced character reveal with clamped adaptive rate, switching to native Markwon on completion. Phase disappears on completion/error/cancellation; each round uses a fresh canonical assistant id. Auto-follow tracks the last row's pixel position and re-latches only at settled end. Visible chat text is selectable/copyable; accepted Worker completions add one deduped name-only event row before the Director summary.
- Tasks show a summary card, read-only Chat plan (no manual todo UI), Active (queued/running) and Completed (paged 5/page) Worker cards in creation order. Child agents live under Settings → Agents. Detail pages show hero/agent cards, Craft-style real usage metrics (Context `used / window · percent`, Elapsed, Speed, Tokens in/out, Cache hit %, Requests, plus unavailable Web requests/Cost), real turn/changed paths/project/profile/tests/updated metrics, expandable result, changed paths, test evidence, steer only while running, and abort only for active Workers. Missing provider values stay `—`; no estimated rate or cost is fabricated. Empty sections stay hidden; remote Workers survive disconnects and replay.
- Settings opens from the functions panel with three destinations: **Agents** (Director row plus Child agents; Director detail auto-saves model/effort/context threshold, shows read-only prompt/tool disclosures, and opens a separate provider-grouped model picker; sign-in opens provider detail), **Models** (provider list → provider detail with dirty-aware save/remove, copy/clear/reveal key, test connection, console link, and real provider usage/quota limits loaded with the saved key), and **Agent Node**. Provider detail no longer displays a fixed endpoint: it shows loading/ready/unavailable/error usage limits with refresh from fixed allowlisted HTTPS usage endpoints (Kimi Code `https://api.kimi.com/coding/v1/usages` and OpenCode Go `https://opencode.ai/inference/go/v1/usage`), never a user-overridable URL. Provider keys load for editing only on provider routes and clear when leaving them; key writes stay write-only via `/v1/providers`.

## Agent Node (`node/`)

- `cmd/collab-node`: explicit `serve`/`qr` plus top-level `-version`/help; no TTY/Enter path. `cmd/collab-node-fixture`: test-only in-process fake-provider launcher for Android integration; never calls real providers.
- `internal/config` validation/defaults; `internal/model` API and internal structs; `internal/store` current-schema SQLite, seeding, idempotency, events, snapshots, devices, steers, logs, encrypted credentials; `internal/provider` allowlisted registry, Chat Completions/SSE client, cancellation, credential lookup.
- `internal/tools` fixed root-scoped file tools and process-group bash; `internal/agent` supervisor/runtime, steer boundaries, abort, context repair/compaction, activity/results; `internal/api` authenticated handlers, pairing, QR rendering, WebSocket replay, redaction; `internal/control` control-socket server/client; `internal/fakeprovider` test fake excluded from production builds.

## Listeners and authentication

- **LAN listener**: plaintext HTTP `0.0.0.0:7443` (`-listen`): `/healthz`, `POST /v1/pair`, authenticated `/v1/*`, `/v1/ws`. No SPA/config listener.
- **Control socket**: `<dataDir>/control.sock` (`0600` in `0700` dir; current OS user only) serves only `POST /pairing` with fresh `{code,expiresAt,payload,qr}` from `Node.CreatePairingCode`; never LAN-exposed or given tokens/keys/config. `serve` binds it before touching SQLite: live sockets fail startup, non-socket paths are refused, stale sockets are replaced only after a bounded connection-refused probe. Graceful shutdown removes only its owned socket and stops both listeners.
- **Auth**: all `/v1/*` except `POST /v1/pair` require `Authorization: Bearer <deviceToken>`. Tokens are 32 random bytes (unpadded base64url), stored only as SHA-256 hashes, revocable immediately (closing live sockets). Pairing codes are in-memory, single-use, expiring, and replaced by each `qr` request. No accounts, passwords, cookies, sessions, API-key headers, TLS, or pinning.

## Persistence

SQLite `<dataDir>/collab.db` (WAL, single connection under mutex) is the sole config/state source. Provider keys are AES-GCM ciphertext in SQLite using random key file `<dataDir>/credentials.key` (`0600`, not user config); no env/config credentials or `source` field. Back up DB + key together; old schemas fail startup without deletion (use fresh data and re-pair).

Tables: `settings` (host name, public origin, JSON limits, revision), `projects`, `models` (no separate catalog), `profiles` (archived, never deleted), `provider_credentials`, `workers` (public snapshot + node-only prompt/session/model fields, result/error, changed paths, evidence), `worker_steers`, `devices`, `events`, `idempotency`, `logs`, `meta` (epoch, head_seq, seed marker). Startup removes unfinished `status_code=0` idempotency rows; completed responses persist. Mutations commit atomically with idempotency/events.

Seeding uses `meta.builtin_defaults_v1` once: Models `deepseek-v4.1-flash`, `k3.1-pro` (effort `max`); Profiles `task` (DeepSeek V4.1 Flash) and `designer` (Kimi K3.1 Pro), effort `max`. Later edits/archives/deletions are never overwritten or recreated.

Lists preserve creation order (`created_at` + deterministic tie-break). Archived Profiles stay readable but cannot create Workers. Project deletion needs no referenced Workers; Model deletion needs no referencing Profiles/Workers. Revisions are optimistic concurrency for settings, Projects, Models, Profiles (`409 revision_conflict`).

## Worker lifecycle

1. **Create**: authenticated `POST /v1/workers` with explicit `projectId`/`profileId`, idempotent `requestId`, `brief`, optional overrides. Validate selection/defaults/limits; Worker, `worker.created`, and idempotency result commit atomically.
2. **Snapshot**: copy Profile prompt/model/provider/modelId/effort/revision, the allowlisted model context window, and a stable session UUID; later edits affect only new Workers. Resolve and capture Project root at run start.
3. **Runtime**: one goroutine per queued Worker. Queued→running is conditional and serialized with queued abort, so stale runtimes never stream/write running. Unsupported provider/model or root failures become visible `failed`.
4. **Provider**: allowlisted Kimi Code/OpenCode Go HTTPS Chat Completions with keys from Android Node Config `/v1/providers`; craft-compatible payload, reasoning replay, tool-call schema, provider tool choice, stable OpenCode session header. Refuse redirects, bound bodies; no base-URL override or model substitution.
5. **Loop**: one streaming request per round; reasoning/tool fragments and late usage accumulate; output/reasoning sets activity `Responding`. Execute tool calls sequentially in returned order with bounded results before the next request; no fixed round cap. Missing key, rejection, malformed/truncated stream, unsupported pair, or invalid tool-argument JSON fails visibly. Clean EOF or `[DONE]` without non-empty `finish_reason` is truncation. Each successful round persists real provider usage: cumulative input/output/cache/requests, latest reported prompt tokens as Context, and measured Speed = sum(completion tokens) / sum(generation ms from first to last output fragment) over rounds with both values; rounds with omitted usage or no measurable interval do not fabricate values.
6. **Tools**: fixed `read`, `list`, `glob`, `grep`, `edit`, `write`, `bash`. File tools use Go `os.Root` inside the captured root with size/time/output limits, Go RE2 grep, atomic edits/writes, explicit escape/symlink-write failures. Bash runs `/bin/sh -c` as node user in a process group with bounded output/time and SIGTERM→SIGKILL after `abortGraceSeconds`; bounded pipe waits/`WaitDelay` handle detached stdout/stderr holders, but `setsid`/new-session descendants are not reliably killed.
7. **Steer**: accepted only while `running`; steer row, `worker.steer_accepted`, and idempotent response commit atomically. At the next safe boundary after a complete tool batch (or before an otherwise-final no-tool response becomes `idle`), pending steers inject as user messages, emit `worker.steer_applied`, and start another round. Active tools/streams never die.
8. **Abort**: cancel provider/tool contexts, kill bash group with grace, skip remaining calls, discard unapplied steers, finalize `cancelled` with empty result/error; terminal Workers stay unchanged. Queued abort races safely with start.
9. **Context**: normalize/repair tool-call pairs; use reported usage and deterministic local digest compaction near 50% of model window without splitting tool batches. One compaction retry for context overflow or `length`; truncated tool calls never execute.
10. **Shutdown/restart**: graceful shutdown and startup reconciliation mark queued/running Workers `interrupted` (`node shutting down` / `node restarted while worker was active`); interrupted Workers never replay. Crash during a tool can leave partial filesystem effects with no rollback.
11. **Activity/results**: each state change persists the Worker snapshot (including real usage/timing accumulator, `contextWindow`, `startedAt` when the run starts, and `finishedAt` when it terminates) and `worker.updated` in one transaction. `turn` increments per model round; `currentActivity` is `Thinking`, `Responding`, `Running <tool>`, or empty. Only successful file-tool changes enter `changedPaths` (bash untracked); `testEvidence` records bounded completed bash checks, never assistant claims; `result` is final visible assistant text only.

## Director vs Agent Node boundary and matching

- **Android-local Director data:** Chat settings, Director model/effort/context-threshold, and Director provider API keys live only in Android encrypted settings (`ProviderCatalog`/`ModelCatalog`). The Director uses them for fixed-endpoint Chat Completions and `web_search`/`fetch`; they are never sent to the Node and are not used to authorize, model, or run child Workers.
- **Remote Node data synced into Android caches:** Child Profiles, Projects, Node Models, Node provider credentials, and Workers belong to the currently paired Node and sync via `/v1` + `/v1/events` + `/v1/ws`. Child agents need Node provider credentials configured under Settings → Agent Node → Providers, not Director keys; Provider detail in Models is a separate Android-local account screen.
- **Snapshot authority:** a Worker freezes its Profile ID/revision and prompt, model alias/name, provider/model ID (Node-only runtime fields), effort, and context window at creation. Later Profile/Model edits affect only new Workers. Worker detail resolves project/profile display by the frozen remote IDs against synced Projects/Profiles (archived Profiles stay readable); if an entry is missing it falls back honestly to the raw ID. Model text honors snapshot `modelName`/`effort`, using the synced remote Node Model cache only for missing display fields, never substituting a Director model/provider.
- **One paired Node owns remote caches:** pairing to a different origin/device clears the previous Node's cached Projects/Models/Profiles/Workers and sync cursor in the same Room transaction; unpairing atomically removes the pairing and caches. Unpaired flows expose no remote cached data, and snapshot/event writes are rejected unless the current paired origin+device identity still owns them. Epoch changes, sequence gaps, or reset flags trigger a cache clear and fresh snapshot.

## Events and WebSocket

State changes and events commit together; events get increasing `seq` within an epoch and publish after commit. Startup generates a fresh epoch and clears retained events while preserving state. `/v1/events` and `/v1/ws` return a full snapshot reset when `after`/`epoch` is missing, stale, beyond head, or older than retained. WebSocket subscribers have a 256-event buffer; slow subscribers disconnect instead of blocking writers; reconnect with last seq/epoch recovers via snapshot. Worker execution is independent of phone connectivity.

## Security and trust boundaries

- **Trusted LAN only.** Node traffic, QR origin, tokens, Node Config, and WebSocket are plaintext HTTP/WS with no TLS/pinning; never expose publicly.
- **Auth boundary.** LAN routes use one-time pairing + per-device bearer token; no accounts/browser console/config listener. The local Unix socket (`0700` dir, `0600` socket) is a current-user-only boundary returning only fresh pairing data.
- **Provider keys.** Configured only via Android Node Config `/v1/providers`, AES-GCM encrypted in SQLite with `credentials.key` (`0600`). Write-only; never returned or logged/QR/event exposed; raw values removed from surfaced errors and bash child environments. Same-user host access is trusted, not a credential sandbox. Director keys stay Android-local; provider detail usage requests run through the injected `DirectorGateway` boundary (production fixed allowlisted HTTPS client, deterministic fakes in UI tests), use only the Android-saved Director key, and refuse redirects with sanitized errors.
- **Filesystem/commands.** Projects/Models are configured only via authenticated Node Config; clients reference IDs with bounded payloads. File tools are root-contained by name resolution, not inode-isolated (hard links, concurrent host changes, overlapping roots possible); no inter-Worker lock. Bash is deliberately unsandboxed (absolute paths, network, detached processes); `setsid` descendants may outlive abort/timeout. `/v1/projects/read` has separate read-only root confinement. Phone Director context and keys never reach Node.

## Startup and verification

Startup: validate explicit `serve` flags → prepare `0700` data dir and bind control socket → open current-schema SQLite → load or seed settings (stored wins; differing `-publicOrigin` logged/ignored) → apply limits, seed built-ins once, start fresh epoch, reconcile active Workers to `interrupted` → construct provider/supervisor, bind LAN listener, serve until signal/fatal error → shutdown both listeners, stop Workers, remove owned socket, close SQLite.

Tests use deterministic fakes for Go config/store/replay/tools/provider wire/security and full `/v1` + control-socket behavior, plus Android Node Config contracts, encrypted storage, timeline phases, retry rules, and provider separation; no automated test calls live providers.
