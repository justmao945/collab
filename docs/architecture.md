# Collab Architecture

## Components and boundaries

```
Android native Super Agent (Director + device UI)
        │  HTTPS / WSS, TLS pinned by QR SPKI, Bearer device token
        ▼
collab-server (single Go binary, embedded React admin, SQLite)
        │  JSON-lines RPC over stdin/stdout (one process per active Worker)
        ▼
host `omp --mode rpc --no-ui` process (cwd = project root)
        │  provider API calls using host omp config/env credentials
        ▼
host model providers
```

Context boundaries:

- **The Director lives on the phone.** The server stores no Director chat/model context and does not proxy the phone's Kimi (or any other provider) API key. No provider credentials are accepted by device or admin APIs.
- **Worker model credentials remain on the server host.** `collab-server` never reads, stores, or returns omp credentials; it stores only the non-secret model catalog (`alias/name/provider/modelId/efforts/defaultEffort/maxToolPolicy`). Each spawned host `omp` process resolves its provider auth from the host's existing omp configuration/environment. Missing auth for the selected provider/model is a visible Worker failure; the server never silently falls back to a different model.
- **Workers are server-owned.** A Worker's omp process, logical session ID, event journal, and final state live on the server. Phone disconnects do not cancel running Workers. Workers continue while no device is connected; results and events replay later subject to retention.
- **Worker conversation state is isolated in omp session files** under `dataDir/sessions/<workerID>/`, opened with a stable lowercase UUID via verified `--session-id` + `--session-dir` flags. Profile prompt snapshots are written to a server-controlled file in that directory and passed with `--append-system-prompt=<file>` (an omp-supported system prompt mechanism), not embedded as a fake UI message.
- **Profile snapshots:** Worker records copy profile prompt, model provider/modelId/alias/name, effort, tool policy, and revision at creation. Editing or archiving a Profile only affects new Workers.

## Persistence (SQLite, pure Go)

`dataDir/collab.db` (WAL, 0600, data directory 0700) and `dataDir/tls/` hold:

- `meta`: event `epoch` and `head_seq`.
- `devices`: id, name, SHA-256 token hash, timestamps, revocation time. Plaintext device tokens are returned once at pairing and never stored.
- `profiles`: mutable, versioned (`revision`) definitions with slug uniqueness and archive flag.
- `workers`: public Worker snapshot plus server-only snapshot fields (profile prompt, session id/dir, provider, modelId). Array fields are stored as JSON arrays.
- `events`: durable ordered journal (`seq`, `epoch`, `type`, `worker_id`, `occurred_at`, JSON `data`) with retention pruning.
- `idempotency`: durable request ledger (`request_id` primary key, action, payload hash, status, stored response, completion time).
- `worker_steers`: accepted/applied native steer audit (`accepted_at`, `applied_at`).
- `logs`: bounded redacted admin log ring.

All store operations are serialized through one SQLite connection/mutex. Worker state updates and their `worker.updated` event are committed in one transaction, then published to live subscribers after commit, so event order matches durable state order.

## Worker lifecycle

```
create ──► queued ──(omp ready + prompt admitted)──► running
              │                                         │
              │ abort                                   ├─ prompt_result completed + session_settled ──► idle (process parked)
              ▼                                         ├─ prompt_result error / startup/provider failure ──► failed
          cancelled                                     ├─ abort / abort wait grace exceeded ──► cancelled
                                                        ├─ unexpected omp process exit ──► dead
                                                        └─ server shutdown ──► interrupted
```

- **Create:** validated against config/project/profile/model/policy and active-worker limits. Persisted as `queued` with an idempotent response; omp starts asynchronously.
- **Start:** spawns `omp --mode rpc --no-ui` in its own process group with `--cwd=<project root>`, per-worker `--session-dir`, `--session-id`, `--model=<provider>/<modelId>`, optional `--thinking=<effort>`, profile prompt file, real tool allowlist (`--no-tools --tools=...`), extension/skill/LSP/PTY/title disabled, and `--auto-approve` only for `read_write`. It waits for the `ready` frame, negotiates RPC protocol v2 when advertised (including `rpc_chunk` reassembly), and sends a `prompt` command with a server-chosen correlation ID registered before the call.
- **Running:** stdout is read continuously. Command responses are correlated by ID. Progress events update `currentActivity`, `turn`, `changedPaths` (observed edit/write/ast_edit tool paths), and the final assistant result; each change is persisted and emitted as `worker.updated`.
- **Completion:** `prompt_result` (correlated to the current generation) and `session_settled` determine the terminal state. If `prompt_result.sessionSettled` is false the Worker stays running until `session_settled` arrives. Late or stale completions that do not match the active generation's correlation ID are ignored, so no duplicate terminal event is emitted.
- **Native steer:** sends `{type:"steer",message}` to omp without aborting and without automatic retry. Success means omp accepted/queued it and emits `worker.steer_accepted`; `worker.steer_applied` is emitted only when omp's steering user-message event is observed. The admin UI shows accepted-but-not-applied honestly.
- **Abort:** sends native `abort`, waits for the active generation to settle up to the grace period, then kills the omp process group (`SIGTERM` then `SIGKILL`) if stuck. Queued workers are cancelled without starting.
- **Idle parking:** when a run completes and settles, the Worker becomes idle and its omp process is stopped gracefully (stdin EOF, then process-group escalation). Session files stay on disk.
- **Shutdown/restart reconciliation:** on graceful shutdown queued/running Workers are marked `interrupted` and their process groups stopped. On any startup (including after a crash), the server starts a new event epoch, clears the event journal, marks any queued/running Workers `interrupted` with an error, and never auto-replays side-effecting turns. Idle sessions remain idle. Clients detect the epoch change and resync from a snapshot.
- **Path-scope honesty:** no path-scope sandbox or inter-worker locking is implemented. `read_only`/`read_write` are real omp tool allowlists. `bash` in `read_write` can do anything the server user can do; `/v1/projects/read` enforces project root containment independently.

## Events, replay, and WebSocket hub

- Each server start allocates a new random `epoch` and resets `seq`/journal. State that must survive restarts is in SQLite.
- Each state mutation appends an event in the same transaction, increments `head_seq`, and prunes events older than `limits.eventRetention`.
- `GET /v1/events` and `WSS /v1/ws` accept `after`/`epoch`. A cursor is valid only if the epoch matches, `after <= headSeq`, and `after >= oldestRetained-1`; otherwise the server sends a full snapshot (`reset:true`) built from current projects/catalog/profiles/workers plus `epoch`/`headSeq`. Valid cursors get ordered replay (and live events on WS) with client-side seq dedupe.
- Live subscribers are registered before reading the snapshot/journal so no event is missed; buffered events with `seq <= snapshot/head` are skipped. Each subscriber has a bounded 256-event buffer; overflow closes that WebSocket (client reconnects and replays/snapshots) so slow phones never block DB/event writers. Device disconnect/revoke also closes its live sockets.

## Security boundaries

- **TLS/pinning:** TLS-only listener; self-signed persistent certificate with SANs covering origin/listen/loopback/hostname, or an operator-supplied cert. QR publishes only origin, one-time code, server name, and SPKI pin. Android validates hostname and exact SPKI.
- **Auth separation:** device bearer tokens are random, hashed in SQLite, revocable, and separate from admin auth. Admin API defaults to loopback-only and requires a custom header; non-loopback operation requires explicit token mode; token mode uses a constant-time compare and signed HttpOnly/Secure/SameSite cookie or Bearer token. No CORS is enabled.
- **Input boundaries:** configuration comes only from the server JSON file; clients cannot choose arbitrary roots, endpoints, commands, models, or tool policies. Project reads enforce relative paths, symlink-escape checks, text validation, and byte/line/file/entry caps. Request bodies, briefs, messages, prompts, pairing codes, and devices are bounded.
- **No secret exposure:** admin/device responses never include model credentials, admin tokens, device tokens after pairing, or token hashes. Logs redact common credential shapes and never intentionally include secrets; omp stderr is captured redacted and bounded.
- **Tool policy enforcement:** `read_only` workers receive only `read,grep,glob`; `read_write` workers receive `read,grep,glob,edit,write,bash` and require `project.allowWrite`. `task`, `eval`, MCP, extensions, skills, LSP, and other tools are disabled to prevent nested delegation and extra execution surfaces. This is a tool allowlist, not a filesystem/kernel sandbox.

## Repository layout

- `server/`: Go module and single binary.
  - `cmd/collab-server/`: config load, SQLite open, TLS material, startup reconciliation, TLS listener, graceful shutdown.
  - `internal/config/`: strict JSON config, validation, defaults, SAN derivation.
  - `internal/tlsutil/`: persistent self-signed cert/configured cert loading and SPKI pin computation.
  - `internal/store/`: SQLite schema and durable state/event/idempotency/steer/log methods.
  - `internal/omp/`: RPC frame assembly (v1/v2 chunks), subprocess transport, process-group supervision, runner state machine, event parsing, steer/abort.
  - `internal/api/`: device/admin HTTP APIs, pairing, QR generation, project read safety, event hub/WebSocket, idempotency, admin SPA serving.
  - `internal/webassets/`: embedded built React admin (`dist`).
  - `testdata/fakeomp/`: deterministic fake omp used by tests and the single-binary smoke test.
- `web/`: React + TypeScript + Vite admin source; production build writes `server/internal/webassets/dist` and is embedded in the Go binary (no CDN).
- `docs/`: exact API contract (`server-api.md`) and this architecture document.
- `Makefile`: reproducible web build, Go build/tests, and smoke test entrypoints.
