# AGENTS.md

## Project layout

- `app/` — native Kotlin/Jetpack Compose Android app (one Super Agent; camera QR scan; encrypted Room/SQLCipher storage; fixed Kimi Code client).
- `server/` — Go server, SQLite store, native in-process Worker runtime (`internal/provider`, `internal/tools`, `internal/agent`), embedded Admin web assets, and deterministic test fake provider.
- `web/` — React + TypeScript + Vite Admin UI source; the production build writes `server/internal/webassets/dist`.
- `docs/` — `server-api.md` (exact HTTP/WebSocket contract) and `architecture.md` (components and boundaries).
- `Makefile` — canonical build, test, format, vet, and smoke targets.

## Quick commands

```bash
# Server + Admin assets
make build
make test
make smoke

# Individual server/web checks
make web
make test-web
make server
make test-server
make gofmt
make vet
cd server && go test ./... && go vet ./...

# Android checks/build
./gradlew :app:testDebugUnitTest
./gradlew :app:assembleDebug
```

- Never run live billable model/provider calls in tests or checks; use the injected deterministic fake provider (`internal/fakeprovider`) and fake transports.
- Do not commit, push, or restart a live service unless the user explicitly asks.

## Product invariants

- The Android app is **one native Super Agent** with one timeline: no conversation list/chat-management UI, no WebView, and no alternate agent modes.
- The Super Agent talks directly to fixed Kimi Code endpoints over HTTPS using Kimi K3.1 Pro; the API key is stored encrypted at rest on the device and is never sent to the Collab server. The server stores no Director chat context or provider key.
- The server executes delegated work with native in-process Workers. The phone keeps the Director context; Workers receive only their explicit brief and snapshotted Profile prompt.
- Android resources ship English and `zh-rCN`; UI copy must cover both. Docs and code comments are English.

## Server and Admin invariants

- **Plaintext trusted-LAN HTTP only.** The device listener defaults to `0.0.0.0:7443` and serves only `/healthz` and `/v1/*`; the Admin listener defaults to `127.0.0.1:8080`, requires a numeric loopback address, has **no login/password/admin token/session/cookie**, and serves `/healthz`, `/admin/api/*`, and the SPA. Route groups are isolated (404 across listeners). No TLS/HTTPS listeners, certificate generation, or SPKI pinning.
- Admin API calls require `X-Collab-Admin: 1`; device API calls use a per-device `Authorization: Bearer <token>` whose SHA-256 hash is stored. Pairing codes are one-time and in memory.
- **SQLite is the sole runtime configuration source** (`dataDir/collab.db`): settings, Projects, Models, Profiles. No `server.json` or other runtime config files. `-publicOrigin` only bootstraps first-run settings; stored settings win later. Listener flags stay startup-only.
- Admin UI/API provide full CRUD for Projects, Models, Profiles (create/edit/archive), and Settings, plus pairing/devices, Workers, and logs. Admin profile forms show the stored prompt **read-only** and must omit `prompt` when saving; server updates preserve the stored prompt when `prompt` is omitted, while API clients may still set it.
- Projects have only id/name/root/maxWorkers/revision. Models have only alias/name/provider/modelId/efforts/defaultEffort/revision. Profiles have only id/slug/name/intendedUse/prompt/modelAlias/effort/revision/archived. Do not add tool-policy, write-permission, or default-project/profile routing fields (`toolPolicy`, `read_only`, `read_write`, `allowWrite`, `maxToolPolicy`, `defaultProfileId`, `defaultProjectId`).
- Built-ins are seeded once (`meta` key `builtin_defaults_v1`): `deepseek-v4.1-flash` and `k3.1-pro` models; `task` (DeepSeek V4.1 Flash) and `designer` (Kimi K3.1 Pro, effort `high`) Profiles. Never overwrite later user edits or recreate deleted/archived built-ins.
- Worker creation requires explicit `projectId` and `profileId`. The server executes only allowlisted native provider/model pairs (`opencode-go/deepseek-v4.1-flash`, `kimi-code/k3.1-pro`) using server-only environment credentials `COLLAB_OPENCODE_GO_API_KEY` and `COLLAB_KIMI_CODE_API_KEY`; never store or return keys, add arbitrary production endpoints, or silently substitute models. Production binaries must not include a base-URL override.
- Workers use the complete fixed native toolset (`read`, `list`, `glob`, `grep`, `edit`, `write`, `bash`). File tools use Go `os.Root` containment; bash is unsandboxed server-user execution and must be documented honestly. Do not add tool-policy, default-project/profile routing, or `allowWrite`/`read_only` fields.
- A Worker snapshots its Profile prompt, model, effort, and Profile revision; later Profile edits affect only new Workers. Keep stable creation ordering and refuse Project deletion when Workers reference it; refuse Model deletion while Profiles/Workers reference it.
- Native steer acceptance is durable only while running; messages are injected in order at safe model boundaries after complete tool batches, and `applied` events mark that boundary. Steer must never kill an active tool. Abort cancels the provider request/tools/process group and discards unapplied steers. Bash process-group cancellation is not reliable for detached/new-session descendants (`setsid`), and pipe waits must remain bounded; keep this limitation documented. On server restart, active Workers become `interrupted` and are never replayed. Events are durably ordered with epoch/gap snapshot resets.
- Provider credentials never enter SQLite, Admin/device APIs, QR codes, events, logs, or bash child environments. Raw key values are removed from surfaced provider errors. Treat environment and same-user host access as trusted; this is not a credential sandbox.
- The `/v1/projects/read` endpoint confines reads to Project roots (no absolute/traversal/symlink escape; UTF-8 text only; capped/paginated). Its containment is separate from Worker tools; file tools are root-contained but not inode-isolated, and bash is not confined at all. There is no inter-Worker file locking.

## Storage and UI checks

- Android Room changes need exported schemas under `app/schemas/` and non-destructive encrypted migrations; never use destructive fallback or drop encrypted storage.
- Keep Admin web regressions in `web/src/lib.test.ts`; Pairing cards must remain responsive without horizontal overflow, and table action buttons stay inside `.action-row` wrappers (not flex-styled `<td>` cells). Run `cd web && npm test && npm run build` after web changes so embedded assets stay current.
- Keep secrets, signing files, runtime databases, and local provider credentials out of the repository. Keep README, docs, API contracts, and comments consistent with the code.
