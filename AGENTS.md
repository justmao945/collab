# AGENTS.md

## Project layout

- `app/` — native Kotlin/Jetpack Compose Android app (one Collab; Android Node Config; camera QR scan; encrypted Room/SQLCipher storage; fixed allowlisted provider/model Chat Completions client).
- `node/` — Go Agent Node (`cmd/collab-node`), SQLite store, native in-process Worker runtime (`internal/provider`, `internal/tools`, `internal/agent`), authenticated `/v1` API, and deterministic test fake provider.
- `docs/` — `node-api.md` (exact Node HTTP/WebSocket contract) and `architecture.md` (components and boundaries).
- `Makefile` — canonical build, test, format, vet, and smoke targets for the Agent Node.
- There is no browser console or separate UI build project.

## Quick commands

```bash
# Agent Node binary -> bin/collab-node
make build

# Go format/vet and tests
make test
make smoke
make vet
make gofmt
cd node && go test ./... && go vet ./...

# Android checks/build
./gradlew :app:testDebugUnitTest
./gradlew :app:assembleDebug
```

- Never run live billable model/provider calls in tests or checks; use the injected deterministic fake provider (`internal/fakeprovider`) and fake transports.
- Do not commit, push, or restart a live service unless the user explicitly asks.

## Product invariants

- The Android app is **one native Collab** with one timeline: no conversation list/chat-management UI, no WebView, and no alternate agent modes.
- Collab talks directly to fixed allowlisted provider Chat Completions endpoints over HTTPS using Kimi K3.1 Pro (`kimi-code/k3.1-pro`) or DeepSeek V4.1 Flash (`opencode-go/deepseek-v4.1-flash`), selected in Settings. Each provider's Android Director API key is stored encrypted at rest on the device and is never sent to the Agent Node. `web_search` and `fetch` use the selected provider's backend (Kimi Code web services, or the keyless public web stack for OpenCode Go). The Agent Node stores no Director chat context and no Android Director provider keys.
- Director tool calls within one assistant message run concurrently in a batch; their results persist in original call order before the next model round. Reasoning and tool fragments stay attempt-local and never trigger tools before a completed round.
- The Director composer has no stop action: a non-blank draft remains sendable while active, and a new prompt cancels/joins old Director work before it is inserted and enqueued. Pending/streaming/tool status belongs to the current assistant reply header, not a separate working slot. Keep this separate from remote Worker steer/abort in Tasks.
- Documents are not exposed through app navigation, UI, routes, or Director tools. Retain the legacy local document store/entities only to avoid destructive data cleanup or a schema migration.
- Transport retry is bounded and allowed only before visible content is emitted. Reasoning/tool fragments stay attempt-local; partial visible content and explicit cancellation never retry.
- The Agent Node executes delegated work with native in-process Workers. The phone keeps the Director context; Workers receive only their explicit brief and snapshotted Profile prompt.
- **Node Config lives only in the Android app.** There is no browser console or separate config listener. `collab-node serve` runs the Agent Node as an independent foreground service and never creates or prints a pairing QR on startup; `collab-node qr` is a separate one-shot CLI command that requests and prints a fresh compact Unicode pairing QR from the running Node over the local Unix control socket and exits. There is no TTY requirement and no Enter handler; closing the QR terminal or its window never affects the Node or its Workers. Scan the QR in Android to pair and configure the node (Node Config is under **Settings → Agent Node**). Mobile Node Config covers Projects, Models, Profiles, Provider keys, and Node Settings; Devices and Logs are read-only lists. Workers are managed in Tasks, not Node Config.
- Binary and systemd unit naming use `collab-node` and `collab-node.service`. The unit's `ExecStart` runs `collab-node serve ...` directly (no `foot`/shell wrapper and no `qr` command), and `collab-node qr -dataDir ...` is invoked separately when a fresh pairing QR is needed.
- Android resources ship English and `zh-rCN`; UI copy must cover both. Docs and code comments are English.

## Node and API invariants

- **Plaintext trusted-LAN HTTP only.** `collab-node serve` runs one LAN listener (`-listen`, default `0.0.0.0:7443`) serving `/healthz`, `POST /v1/pair`, authenticated `/v1/*`, and `/v1/ws`. There is no config listener, SPA, browser console, account/password, login/session/cookie, API-key header, or config token. Route auth is the one-time pairing code plus per-device bearer token. No TLS/HTTPS listeners, certificate generation, or SPKI pinning.
- `collab-node serve` also runs a private local Unix-domain control socket at `<dataDir>/control.sock` (data directory mode `0700`, socket mode `0600`, current OS user only). It serves only `POST /pairing` to create a fresh one-time pairing code and QR via `Node.CreatePairingCode`; it is not part of LAN `/v1` and must never expose device tokens or provider keys. Refuse to remove non-socket paths, never hijack a live Node's socket, safely replace only a stale socket after a crash, bound the `qr` client HTTP timeout, and remove the socket on graceful shutdown while stopping both listeners. Closing the `qr` process/terminal must never stop the Node or its Workers.
- All `/v1/*` routes except `POST /v1/pair` require `Authorization: Bearer <deviceToken>`; tokens are stored only as SHA-256 hashes. Pairing codes are one-time and in memory. Terminal QR payload is `{v,origin,code,name}`; each `collab-node qr` request creates a fresh code and invalidates the previous one without restarting the Node; `POST /v1/pair` returns `{deviceId,deviceToken,nodeName}`. The same paired token authenticates Android Node Config and device operations.
- **SQLite is the sole runtime configuration source** (`<dataDir>/collab.db`): settings, Projects, Models, Profiles, encrypted provider credentials, Workers, devices, events, logs, and meta. No JSON runtime config file. `-publicOrigin` only bootstraps first-run settings; stored settings win later. Listener flags stay startup-only.
- **Latest-only schema and protocol.** Do not add legacy routes, flags, config files, SQLite migrations, Room migrations, or exported historical schemas. CLI subcommands are explicitly `serve`, `qr`, and top-level `-version`/help; do not add an implicit serve mode or legacy flag aliases. Android Room v6 uses `fallbackToDestructiveMigration`, so an older app database is recreated on open and local chat, any legacy document data, and pairing are lost. The node rejects unsupported old SQLite schemas and never automatically deletes its database; back up `collab.db` and `credentials.key` before upgrades and re-pair if needed.
- Current API contract: `GET`/`PUT /v1/node`; CRUD `/v1/projects` and `/v1/models` (model catalog endpoint removed); `/v1/profiles`; `GET /v1/providers` and `PUT`/`DELETE /v1/providers/{id}/key`; `/v1/devices`; `/v1/logs`; plus existing `/v1/pair`, `/v1/projects/read`, `/v1/workers`, `/v1/events`, and `/v1/ws`.
- Node object fields are exactly `{nodeName,version,listen,publicOrigin,dataDir,startedAt,epoch,headSeq,revision,projects,models,limits}`. Project and Model sync uses the same full `ProjectDetail`/`NodeModel` shapes everywhere.
- Projects have only id/name/root/maxWorkers/revision. Models have only alias/name/provider/modelId/efforts/defaultEffort/revision. Profiles have only id/slug/name/intendedUse/prompt/modelAlias/effort/revision/archived. Do not add tool-policy, write-permission, or default-project/profile routing fields (`toolPolicy`, `read_only`, `read_write`, `allowWrite`, `maxToolPolicy`, `defaultProfileId`, `defaultProjectId`).
- Built-ins are seeded once (`meta` key `builtin_defaults_v1`): `deepseek-v4.1-flash` and `k3.1-pro` models (default effort `max`); `task` (DeepSeek V4.1 Flash) and `designer` (Kimi K3.1 Pro) Profiles, both with effort `max`. Never overwrite later user edits or recreate deleted/archived built-ins.
- Worker creation requires explicit `projectId` and `profileId`. The node executes only allowlisted native provider/model pairs (`opencode-go/deepseek-v4.1-flash`, `kimi-code/k3.1-pro`) using provider API keys configured only through Android Node Config `/v1/providers`; never add arbitrary production endpoints or silently substitute models. Production binaries must not include a base-URL override.
- Workers use the complete fixed native toolset (`read`, `list`, `glob`, `grep`, `edit`, `write`, `bash`). File tools use Go `os.Root` containment; bash is unsandboxed node-user execution and must be documented honestly. Do not add tool-policy, default-project/profile routing, or `allowWrite`/`read_only` fields.
- A Worker snapshots its Profile prompt, model, effort, and Profile revision; later Profile edits affect only new Workers. Keep stable creation ordering and refuse Project deletion when Workers reference it; refuse Model deletion while Profiles/Workers reference it.
- Native steer acceptance is durable only while running; messages are injected in order at safe model boundaries after complete tool batches, and `applied` events mark that boundary. Steer must never kill an active tool. Abort cancels the provider request/tools/process group and discards unapplied steers. Bash process-group cancellation is not reliable for detached/new-session descendants (`setsid`), and pipe waits must remain bounded; keep this limitation documented. On node restart, active Workers become `interrupted` and are never replayed. Events are durably ordered with epoch/gap snapshot resets.
- Provider API keys are configured only through Android Node Config (`GET /v1/providers`, `PUT`/`DELETE /v1/providers/{id}/key` with PUT body `{apiKey}`), and stored as AES-GCM ciphertext in SQLite with a random runtime key in `<dataDir>/credentials.key` (mode `0600`, not user configuration); there are no environment-variable or config-file provider credentials and no `source` field. Provider objects are only `{id,name,configured}`. A database backup needs `credentials.key` to restore saved credentials. Keys are write-only and never returned or placed in logs, QR codes, events, or API responses. Raw key values are removed from surfaced provider errors and are not inherited by bash child environments. Treat same-user host access as trusted; this is not a credential sandbox.
- The `/v1/projects/read` endpoint confines reads to Project roots (no absolute/traversal/symlink escape; UTF-8 text only; capped/paginated). Its containment is separate from Worker tools; file tools are root-contained but not inode-isolated, and bash is not confined at all. There is no inter-Worker file locking.

## Storage and UI checks

- Android local Room/SQLCipher storage and node SQLite are latest-only: no migration guarantee, no exported historical schemas, and no compatibility fallback. Room v6 uses `fallbackToDestructiveMigration`, recreating an older app database on open and losing local chat, any legacy document data, and pairing. The node fails unsupported old schemas and never automatically deletes its database; back up `collab.db` and `credentials.key` before upgrades.
- Node Config is Android UI only; keep API/QR/sync/UI regression coverage in Android tests (`app/src/test/...` including `NodeContractTest.kt`, `UiStateLogicTest.kt`, and `NodeConfigUiTest.kt`). Run `./gradlew :app:testDebugUnitTest` after app/Node Config changes. Never add browser console assets or UI build steps.
- Keep secrets, signing files, runtime databases, `credentials.key`, and local provider credentials out of the repository. Keep README, docs, API contracts, and comments consistent with the code.
