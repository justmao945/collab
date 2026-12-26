# AGENTS.md

## Project layout

- `app/` — native Kotlin/Jetpack Compose Android app (one Super Agent; camera QR scan; encrypted Room/SQLCipher storage; fixed Kimi Code client).
- `server/` — Go server, SQLite store, `omp` RPC runners, embedded Admin web assets, and deterministic test fake `omp`.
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

- Never run live billable model/provider calls in tests or checks; use `server/testdata/fakeomp` and mocks.
- Do not commit, push, or restart a live service unless the user explicitly asks.

## Product invariants

- The Android app is **one native Super Agent** with one timeline: no conversation list/chat-management UI, no WebView, and no alternate agent modes.
- The Super Agent talks directly to fixed Kimi Code endpoints over HTTPS using Kimi K3.1 Pro; the API key is stored encrypted at rest on the device and is never sent to the Collab server. The server stores no Director chat context or provider key.
- The server executes delegated work with host `omp` Workers. The phone keeps the Director context; Workers receive only their explicit brief and snapshotted Profile prompt.
- Android resources ship English and `zh-rCN`; UI copy must cover both. Docs and code comments are English.

## Server and Admin invariants

- **Plaintext trusted-LAN HTTP only.** The device listener defaults to `0.0.0.0:7443` and serves only `/healthz` and `/v1/*`; the Admin listener defaults to `127.0.0.1:8080`, requires a numeric loopback address, has **no login/password/admin token/session/cookie**, and serves `/healthz`, `/admin/api/*`, and the SPA. Route groups are isolated (404 across listeners). No TLS/HTTPS listeners, certificate generation, or SPKI pinning.
- Admin API calls require `X-Collab-Admin: 1`; device API calls use a per-device `Authorization: Bearer <token>` whose SHA-256 hash is stored. Pairing codes are one-time and in memory.
- **SQLite is the sole runtime configuration source** (`dataDir/collab.db`): settings, Projects, Models, Profiles. No `server.json` or other runtime config files. `-publicOrigin` only bootstraps first-run settings; stored settings win later. Listener flags stay startup-only.
- Admin UI/API provide full CRUD for Projects, Models, Profiles (create/edit/archive), and Settings, plus pairing/devices, Workers, and logs. Admin profile forms show the stored prompt **read-only** and must omit `prompt` when saving; server updates preserve the stored prompt when `prompt` is omitted, while API clients may still set it.
- Projects have only id/name/root/maxWorkers/revision. Models have only alias/name/provider/modelId/efforts/defaultEffort/revision. Profiles have only id/slug/name/intendedUse/prompt/modelAlias/effort/revision/archived. Do not add tool-policy, write-permission, or default-project/profile routing fields (`toolPolicy`, `read_only`, `read_write`, `allowWrite`, `maxToolPolicy`, `defaultProfileId`, `defaultProjectId`).
- Built-ins are seeded once (`meta` key `builtin_defaults_v1`): `deepseek-v4.1-flash` and `k3.1-pro` models; `task` (DeepSeek V4.1 Flash) and `designer` (Kimi K3.1 Pro, effort `high`) Profiles. Never overwrite later user edits or recreate deleted/archived built-ins.
- Worker creation requires explicit `projectId` and `profileId`. Workers use host `omp`'s normal full tools via `--auto-approve`; do not add `--no-tools`, `--tools=`, `--no-extensions`, `--no-skills`, `--no-lsp`, or `--no-pty` restrictions.
- A Worker snapshots its Profile prompt, model, effort, and Profile revision; later Profile edits affect only new Workers. Keep stable creation ordering and refuse Project deletion when Workers reference it; refuse Model deletion while Profiles/Workers reference it.
- `steer` is native omp steer: HTTP acceptance means accepted/queued, and “applied” requires the steering message event. `abort` is separate; no automatic retry. On server restart, active Workers become `interrupted` and are never replayed. Events are durably ordered with epoch/gap snapshot resets.
- The `/v1/projects/read` endpoint confines reads to Project roots (no absolute/traversal/symlink escape; UTF-8 text only; capped/paginated). This is not a sandbox for omp tools, and there is no inter-Worker file locking.

## Storage and UI checks

- Android Room changes need exported schemas under `app/schemas/` and non-destructive encrypted migrations; never use destructive fallback or drop encrypted storage.
- Keep Admin web regressions in `web/src/lib.test.ts`; Pairing cards must remain responsive without horizontal overflow, and table action buttons stay inside `.action-row` wrappers (not flex-styled `<td>` cells). Run `cd web && npm test && npm run build` after web changes so embedded assets stay current.
- Keep secrets, signing files, runtime databases, and local provider credentials out of the repository. Keep README, docs, API contracts, and comments consistent with the code.
