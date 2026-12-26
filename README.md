# Collab — Native Super Agent + Go Server

Collab is a two-part system for running coding Worker tasks on a server host from an Android Super Agent app:

- **Android app (`app/`)**: native Kotlin/Jetpack Compose Super Agent UI. The phone keeps the Director chat/model context and its own provider credentials (for example its Kimi key). It pairs with a server by scanning a QR code, talks only HTTPS/WSS with certificate pinning, creates Worker tasks, steers/aborts them, and replays task events.
- **Server (`server/`)**: a single Go binary with embedded React + TypeScript admin UI and SQLite persistence. It manages projects, a non-secret model catalog, Pairing/Devices, Profiles, Workers/Tasks, events/WebSocket replay, TLS, and persistent `omp` RPC worker processes (long-lived while active and parked while idle). The server owns no Director chat/model context and never receives the phone's Kimi API key.

The server uses `omp` (`--mode rpc --no-ui`) on the server host to execute Worker turns. Worker model credentials remain solely in the server host's omp configuration/environment; the server stores only non-secret model aliases/metadata and never exposes provider keys to devices, admin APIs, or logs.

Pairing is QR-based; discovery uses the server's exact HTTPS origin and TLS SPKI pin from the QR code.

## Features

- **Go single binary** (`server/cmd/collab-server`) with:
  - strict JSON configuration (`listen`, `publicOrigin`, `dataDir`, `ompPath`, `projects`, non-secret model catalog, limits, admin auth mode, optional configured TLS certificate);
  - pure-Go SQLite persistence (profiles with optimistic revisions/archive, immutable profile snapshots on Workers, durable idempotency ledger, devices/token hashes, Workers, ordered event journal, redacted logs);
  - persistent self-signed TLS certificate with correct SANs (or configured cert), SPKI pin metadata, and one-time QR pairing codes;
  - device Bearer authentication separate from browser-admin authentication (loopback-only by default; explicit token mode for non-loopback listening);
  - multi-project configuration with path-contained project reads, read-only/read-write policies, per-project `maxWorkers` (default 2) and global active-worker limit;
  - persistent `omp` RPC Workers with protocol v2 negotiation/chunk handling, native `steer` and `abort`, durable task events and WebSocket replay/gap/epoch snapshots;
  - embedded production React admin UI (no CDN, no mock data).
- **Web admin** (`web/`): Overview, Projects & Models, Pairing & Devices (QR display/revoke/disconnect), Workers & Tasks (status/result/changed paths/steer/abort), Profiles (create/edit/archive with optimistic revision), Settings & redacted logs. Admin tokens, device tokens, and model credentials are never shown.

## Requirements

- **Go 1.26+** (module `collab/server`). Tested with Go 1.27.5 in this environment.
- **Node.js 20+ / npm** for the admin UI build (tested with Node 26.13.1, npm 12.2.3).
- **omp 19.8.14** on the server host for real Worker execution. The flags and RPC behavior used by the server were verified against the installed `omp 19.8.14` help/source and a live RPC handshake (`get_state`). Worker model calls additionally require the host omp to have valid provider auth (see [Live provider requirements](#live-provider-requirements)).
- **Android build toolchain** (JDK + Android SDK) for `app/`; the native app is built with the repository Gradle wrapper (`./gradlew assembleDebug`). See `app/build.gradle.kts` and `settings.gradle.kts` for exact SDK/dependency configuration.
- Dependencies are pinned in `server/go.mod`/`server/go.sum` and `web/package.json`/`web/package-lock.json`. Builds work with the configured Go module proxy (`go env GOPROXY`) and npm registry (`npm config get registry`).

## Build

The production admin UI is built into `server/internal/webassets/dist` and embedded in the Go binary. A built copy is present in the repository so plain `go build`/`go test` works; `make build` rebuilds it reproducibly from `web/`.

```bash
# Build web admin + single Go binary -> bin/collab-server
make build

# Run all checks: web unit tests, web production build, go test ./..., go vet ./...
make test

# Run the Go tests and single-binary smoke test against fake omp
make test-server

# Run only web tests/build
make test-web

# Build the binary without rebuilding web assets
make server
```

Direct equivalents:

```bash
cd web
npm ci                 # or: npm install
npm test
npm run build          # writes ../server/internal/webassets/dist
cd ../server
gofmt -l .
go test ./...
go vet ./...
go build -o ../bin/collab-server ./cmd/collab-server
```

`go test ./...` includes:

- config validation/defaults, project root/model catalog validation;
- project read path/symlink/traversal/size/line/text safety;
- TLS self-signed SAN persistence, configured cert loading, SPKI pin computation;
- SQLite profile revisions/archive, idempotency persistence/conflicts, event ordering/retention/gap/epoch, worker reconciliation, steer records, device limits;
- RPC v1/v2 chunk frame assembly and Worker runner argument/policy checks;
- full HTTP/TLS/WebSocket integration tests against the deterministic fake omp: pairing, device/admin auth separation, TLS SPKI pin, profiles, Workers, native steer accepted/applied, abort, failure visibility, idempotency, event replay/gap/epoch, project limits;
- a single-binary smoke test that builds and runs the real `collab-server` binary with fake omp, exercises embedded admin assets, pairing, Worker completion, redacted logs, and graceful shutdown.

## Run

1. Create a server configuration file, for example `server.json`:

```json
{
  "name": "collab work server",
  "listen": "0.0.0.0:7443",
  "publicOrigin": "https://192.168.1.20:7443",
  "dataDir": "/var/lib/collab",
  "ompPath": "omp",
  "admin": {
    "mode": "token",
    "token": "replace-with-a-long-random-admin-token-at-least-16-chars"
  },
  "projects": [
    {
      "id": "demo",
      "name": "Demo Project",
      "root": "/home/me/projects/demo",
      "allowWrite": false,
      "maxWorkers": 2,
      "defaultProfileId": ""
    }
  ],
  "models": [
    {
      "alias": "fast",
      "name": "Fast coding model",
      "provider": "opencode-go",
      "modelId": "gpt-5.6-luna",
      "efforts": ["low", "medium", "high"],
      "defaultEffort": "low",
      "maxToolPolicy": "read_only"
    }
  ],
  "limits": {
    "maxActiveWorkers": 16,
    "eventRetention": 5000,
    "pairingCodeTTLSeconds": 300,
    "startTimeoutSeconds": 90
  }
}
```

- `projects[].root` must be an absolute existing directory (canonicalized at startup). `allowWrite` defaults to `false`; `read_write` Workers are rejected on projects that do not allow writes.
- `models[]` is non-secret metadata only: `alias`, `name`, `provider`, `modelId`, `efforts`, `defaultEffort`, `maxToolPolicy` (`read_only` default, or `read_write`). `provider`/`modelId` must match a model known to the host `omp`. `--thinking` values are validated against verified omp levels (`off, minimal, low, medium, high, xhigh, max, persistent, auto`); an empty effort means model default.
- **Loopback default:** `listen` defaults to `127.0.0.1:7443` and `admin.mode` defaults to `"loopback"`. A wildcard/non-loopback `listen` requires explicit `publicOrigin` and `admin.mode: "token"` with a token of at least 16 characters (or `COLLAB_ADMIN_TOKEN` in the environment). Startup rejects insecure combinations.
- `dataDir` (relative paths resolve against the config file directory) stores `collab.db`, TLS material, and Worker omp session files under `sessions/<workerId>/`.
- `tls.certFile` and `tls.keyFile` may supply an operator certificate instead of the persistent self-signed one. They must be provided together. Android pins the leaf SPKI published in the pairing QR, so changing the certificate invalidates old QR pins.

2. Start the server:

```bash
./bin/collab-server -config server.json
# or: ./bin/collab-server -version
```

The process logs to stderr and to the admin logs view. It creates `dataDir`/`dataDir/tls` with restrictive permissions where needed. On first start with an empty profile table and a non-empty model catalog, it seeds a read-only profile with id/slug `general` using the first model (documented in admin logs). A project's `defaultProfileId` is validated at startup after seeding.

3. Open the web admin at the server's HTTPS origin (for a loopback-only default, `https://127.0.0.1:7443/`). The certificate is self-signed until configured otherwise; accept it in the browser for admin use only. In token mode sign in with the admin token (separate from device tokens).

4. In **Pairing & Devices**, generate a pairing code and show its QR code. The QR contains only:

```json
{"v":1,"origin":"https://host:port","code":"one-time-short-lived","spki":"base64-sha256-leaf-spki","name":"server name"}
```

Codes are one-time and expire (default 300 seconds). Admin can revoke pending codes, disconnect devices, or revoke a device permanently (revocation invalidates its token immediately and closes its live WebSocket).

5. In **Profiles**, create a profile selecting a model from the catalog, optional effort, tool policy (`read_only` default or `read_write`), optional default project, and the system prompt applied via omp `--append-system-prompt`. Profile edits only affect newly created Workers; existing Workers retain their snapshotted prompt/model/effort/tool policy.

6. Pair the Android app with the QR code. The app stores the returned device token (returned once by `/v1/pair`) and uses `Authorization: Bearer` on `/v1/*` and `/v1/ws`. It creates Workers, steers or aborts them, and consumes events. Remote Workers continue if the phone disconnects.

For loopback-only local operation (no phone on the network), omit `publicOrigin`, use `listen: "127.0.0.1:7443"` and leave `admin.mode` as `"loopback"`. For phone access, bind the server to a LAN interface/wildcard with `publicOrigin` set to the HTTPS host/IP the phone can reach and `admin.mode: "token"`.

## Live provider requirements

- The server validates catalog structure, project roots, and per-worker/model/effort/tool-policy compatibility at startup/request time, but it does **not** call model providers itself. Actual Worker turns require the host `omp` installation to be authenticated for `provider/modelId` (via host omp config/OAuth login or environment such as `OPENCODE_API_KEY`, `OPENAI_API_KEY`, etc., depending on the provider).
- The server inherits its own environment when spawning `omp`; it does not inject, copy, or log API keys.
- If host omp lacks auth or rejects the model during startup/prompt, the Worker transitions visibly to `failed` with an error derived from omp stderr/RPC (for example a missing-API-key message). The server never silently substitutes another model. Startup/readiness failures are covered by the integration tests using a failing fake omp; real provider model calls are intentionally **not** made by automated tests to avoid consuming credentials unexpectedly.
- Verified in this environment against `omp 19.8.14`: CLI flags used by the server (`--mode=rpc`, `--no-ui`, `--cwd`, `--session-dir`, `--session-id`, `--model=provider/model`, `--thinking`, `--append-system-prompt=<file>`, `--no-tools --tools=read,grep,glob`, `--no-extensions`, `--no-skills`, `--no-lsp`, `--no-pty`, `--no-title`, `--auto-approve`), RPC `ready`/`negotiate_protocol` v2, `get_state`, the profile prompt marker appearing in omp's system prompt, and the resulting tool list `["read","grep","glob"]`. Real model prompt execution was not run because it would consume the host's provider credentials; full prompt/steer/abort/restart behavior is exercised end-to-end with the test fake omp.

## Security model and boundaries

- **TLS only + SPKI pinning.** No cleartext listener. The persistent self-signed cert covers `publicOrigin`, listen host, `localhost`, loopback addresses, and hostname; or use your own cert. Android must validate hostname/SANs and pin the exact base64 SHA-256 leaf SPKI from QR. The QR contains no device token or model credentials.
- **Separate auth planes.** Device tokens are 32-byte random tokens stored only as SHA-256 hashes; admin auth uses a separate loopback restriction or admin token/cookie. Admin APIs require the `X-Collab-Admin: 1` header and no CORS is enabled. The admin token is never returned by APIs or logged.
- **No client-selected roots/endpoints/commands.** Projects, roots, model catalog, omp path, limits, and TLS are server-config-owned. Client-supplied model/effort/tool policy overrides are strictly validated against the catalog. Profiles/Workers can only reference configured projects and models.
- **Project reads.** `POST /v1/projects/read` confines reads to the project root: absolute paths, `..` traversal, and symlink escapes (including broken symlinks) are rejected; file reads validate UTF-8 text (NUL/invalid bytes rejected), cap bytes, lines, and file size, and directory listings are capped/paginated. This endpoint is not a general filesystem sandbox for omp tools.
- **Tool policy is real but not a sandbox.** `read_only` Workers get `read,grep,glob`; `read_write` Workers get `read,grep,glob,edit,write,bash`, require `project.allowWrite`, and run with `--auto-approve`. `task` (nested delegation), `eval`, `ask`, MCP, extensions, skills, LSP, and other tools are disabled with `--no-tools --tools=...`. These tools execute as the server OS user: `read`/`grep`/`glob` can read files that user can read, and `read_write` `bash` can run arbitrary commands as that user. There is no path-scope sandbox or inter-Worker file locking; concurrent Workers on the same project can conflict.
- **Process supervision.** One long-lived `omp --mode rpc --no-ui` process per active Worker with a persistent logical session UUID/directory. Workers are placed in their own process group; abort and shutdown escalate with grace to `SIGTERM`/`SIGKILL` of the group. Idle Workers park their process; session files stay on disk. Server restart/shutdown marks active Workers `interrupted` and never auto-replays side-effecting turns.
- **Steer semantics are honest.** Ordinary steer sends native `{type:"steer",message}` without aborting and without automatic retry. HTTP success means accepted/queued (`worker.steer_accepted`); it is reported/applied (`worker.steer_applied`) only when omp's steering user-message event appears. Stale completions that do not match the active generation are ignored.
- **Retention/backpressure.** Events are durably ordered per epoch, bounded by `limits.eventRetention`, and reconnect/gap/epoch resets return a full snapshot. Slow WebSocket clients (256-event subscriber buffer) are disconnected rather than blocking state writers. Workers continue without a connected phone.
- **Secrets.** Model provider credentials stay in host omp config/env. Server config, admin API, device API, QR, and logs contain no provider keys; admin logs are redacted for common credential shapes and never record admin/device tokens. The admin settings view exposes only redacted configuration (`tokenConfigured: true`).
- **No Director context on server.** The server stores no Director chat/model history and receives no phone Kimi credentials. Worker conversation state is stored in host omp session files under `dataDir/sessions/`; only derived task metadata/events are stored in `collab.db`.

See [docs/server-api.md](docs/server-api.md) for the exact device/admin API contract and [docs/architecture.md](docs/architecture.md) for lifecycle/data boundaries.

## Configuration reference

Top-level JSON fields (unknown fields are rejected):

- `name` (string, default hostname / `collab-server`)
- `listen` (`host:port`, default `127.0.0.1:7443`)
- `publicOrigin` (`https://host[:port]`, required when listen is wildcard/non-loopback; default derived for specific loopback/IP host)
- `dataDir` (required; relative resolves against the config file directory)
- `ompPath` (default `omp`; absolute path or PATH lookup verified at startup)
- `admin` `{mode: "loopback"|"token", token?}` (token also via `COLLAB_ADMIN_TOKEN`; ≥16 chars required for token mode)
- `tls` `{certFile?, keyFile?}` (both or neither)
- `projects[]` `{id, name, root, allowWrite, maxWorkers, defaultProfileId}` — unique ids/names, absolute existing root, `maxWorkers` default 2 (≤ `limits.maxActiveWorkers`), `allowWrite` default false
- `models[]` `{alias, name, provider, modelId, efforts, defaultEffort, maxToolPolicy}` — unique aliases, validated efforts/default, `maxToolPolicy` default `read_only`
- `limits` — see the table in [docs/server-api.md](docs/server-api.md) (defaults include `maxActiveWorkers: 16`, `maxBriefBytes: 65536`, `maxReadBytes: 262144`, `maxReadLines: 2000`, `maxReadFileBytes: 4194304`, `maxDirectoryEntries: 1000`, `eventRetention: 5000`, `eventReplayLimit: 1000`, `pairingCodeTTLSeconds: 300`, `startTimeoutSeconds: 90`, `commandTimeoutSeconds: 30`, `abortGraceSeconds: 8`, `parkGraceSeconds: 3`, `logRetention: 2000`, `maxDevices: 200`, `maxProfiles: 200`).

## Repository layout

- `server/` — Go server, tests, fake omp test helper (`server/testdata/fakeomp`, not compiled into the server binary).
- `web/` — React + TypeScript + Vite admin source.
- `app/` — native Android Super Agent app (Kotlin/Compose).
- `docs/server-api.md` — exact HTTP/WebSocket contract.
- `docs/architecture.md` — data, lifecycle, and context boundaries.
- `Makefile` — build/test entrypoints.
