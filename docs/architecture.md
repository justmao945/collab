# Collab Architecture

```mermaid
flowchart TD
  Desktop["Desktop operator"] -->|"offline edit then restart"| Config["config.json (desktop-authored, read-only to Android; optional omp/agents/relay blocks)"]
  Config --> Node["collab-node serve (Go)"]
  QR["collab-node qr"] -->|"v2 one-time QR (channel key + lan/relay endpoints), file flock"| Phone["Android Chat / Director (multi-node), local Room v7"]
  Phone -->|"LAN: sealed WebSocket ws://.../n/{nodeId} (challenge/hello/welcome, AES-256-GCM envelopes)"| Channel["Sealed channel server"]
  Phone -->|"relay: sealed WebSocket"| Relay["collab-relay (optional, content-blind, one inbound port)"]
  Node -->|"outbound control WebSocket ws://.../node"| Relay
  Relay -->|"bridges sealed frames verbatim"| Channel
  Node -->|"LAN listener: GET /healthz + WS /n/{nodeId}"| Channel
  Channel --> API["Node API (/v1/* request/response envelopes)"]
  Node --> Store["dataDir: node.lock, config.json, channel.json, devices.json, pairing.json, tasks/*.jsonl, omp-sessions/, daily logs"]
  API --> Supervisor["Worker Supervisor"]
  Supervisor --> Worker["In-process native Worker (tiers small, good, slow)"]
  Supervisor --> OmpWorker["omp Worker subprocess (tiers small, good, slow; omp --mode rpc --no-ui --model @role)"]
  Worker --> Tools["Fixed native tools: os.Root file containment plus unsandboxed bash"]
  Worker --> Projects["Project roots and files"]
  OmpWorker --> Projects
  Worker -->|"Worker uses Node key from config.json"| NodeKey["Node model provider"]
  OmpWorker -->|"inherits desktop omp config, tools, MCP, credentials, approval"| OmpConfig["Desktop omp configuration"]
  Phone -->|"Director uses phone-local key"| PhoneKey["Phone provider key"]
  API -->|"WorkerSummary stats only, historical output stays on Node"| Phone
```

`docs/node-api.md` is the exact config/CLI/routes/DTO/recovery contract; [`docs/channel-relay.md`](channel-relay.md) defines the sealed channel and relay protocol; [`docs/omp-executor.md`](omp-executor.md) covers omp Workers. Node and Android are latest-only; older clients are incompatible. Implementation details: [`node-agent-loop.md`](node-agent-loop.md) and [`director-agent-context.md`](director-agent-context.md).

## Ownership and boundaries

- Desktop owns `config.json` (including optional `omp`, `agents`, and `relay` blocks); Node never rewrites it and Android cannot edit Node config, provider keys, projects, or devices.
- Node owns `channel.json` (strict channel-key lifecycle; never rewritten once present), `devices.json`, pairing state, per-Worker `tasks/<workerId>.jsonl`, `omp-sessions/`, and daily logs.
- Fixed code owns the built-in Agent tier matrix: tiers `small`, `good`, `slow`, each run by the native loop (`small`/`good`/`slow`) or omp (`omp-small`/`omp-good`/`omp-slow`, roles `@smol`/`@task`/`@slow`), all revision 2 with code-owned tier prompts. The allowlisted model catalog (`deepseek-v4.1-flash`, `k3.1-pro`, `k3.2-flash`) sits over providers `opencode-go`/`kimi-code`, and optional desktop-authored strict `agents` config resolves per-tier model/effort (native) or model/thinking (omp) with defaults; no Models/Profiles or config-write APIs. `GET /v1/agents` is lightweight/prompt-free and ordered small(native), small(omp), good(native), good(omp), slow(native), slow(omp); omp rows carry the resolved role provider/model/effort from cached non-billable role resolution (60 s TTL, 5 s timeout, fail-soft), and omp detail returns `tools:[]`, adds `contextWindow` when the resolved model limit is known, and never reports `contextThresholdPercent`.
- Each Worker journal is the sole Worker authority (frozen snapshot, context/messages, tool ledger, steers, result/usage, completed idempotency); no shared context journal, global events/push, or config-write API. The WebSocket is only the sealed request/response transport (plus the outbound relay control connection); there is no event/push channel.
- `collab-relay` owns no persisted state and never interprets sealed frames; it bridges App WebSocket connections to registered Node control sockets. The Node's optional outbound relay client owns only that control connection; LAN service continues when the relay is unreachable.

## Durability, recovery, and logs

- Startup rejects legacy SQLite/credential artifacts, acquires `node.lock`, validates strict config/devices/tasks (active/queued Workers must match a configured project and frozen root), creates/loads `channel.json` (missing with `devices.json`/tasks fails closed for re-pair), and fails closed on malformed committed records or cross-task duplicate `requestId`.
- Task batches append with fsync; only a final unterminated torn append is trimmed. Diagnostic logs are one shared redacted JSONL file per UTC day, lazily rolled over, fixed-retention, non-authoritative, and never drive recovery/polling; they contain no keys/secrets, tokens, sealed plaintext, prompts, bodies, results, or paths.
- Recovery: queued starts; native `awaiting_model` resumes the provider request (replay may duplicate billing); ordered read-only tool segments (max 4 concurrent) use atomic call-index-ordered checkpoints; pending/running reads may replay; running mutating/unknown tools interrupt without replay; terminals never revive, retain metadata/result but no context, and have no explicit resume API. Running omp Workers become `interrupted` (`"omp session interrupted by node restart; not resumed"`) with context deleted; queued omp Workers start fresh; omp sessions are never auto-resumed (`runResume` is never entered for omp Workers).
- Graceful shutdown preserves native resumable queued/running state, but running omp Workers are persisted `interrupted` (`"node shutdown"`) and their process groups are killed; queued Workers stay queued. Project instruction loading is native-only; omp Workers send the brief as the initial user message and do their own context-file discovery. See [`node-agent-loop.md`](node-agent-loop.md) and [`omp-executor.md`](omp-executor.md).

## Android boundary

- Room v7 schema and local Chat/Director state stay unchanged and phone-local, as do Director provider keys. Pairings live in settings-KV JSON as a node list (one record per node with identity `nodeId+deviceId` and ordered `lan`/`relay` endpoints); the per-identity tracked-active Worker map also lives in settings-KV JSON. Agents/projects are in-memory catalogs per node, remote Worker summaries are memory-only, and legacy `paired_node`/`project_cache`/`profile_cache` rows are cleared at startup; historical output is never cached.
- Rescanning the same `nodeId` verifies the existing token through the scanned endpoints, updates the name, and merges scanned endpoints LAN-first without consuming the QR or adding a device (401 or channel-auth failure falls back to fresh pairing with the scanned key/code; transport/5xx/mismatch leaves pairing unchanged). Different/legacy pairing re-pairs and clears remote caches; local unpair removes only the phone-side node record.
- Transport is the sealed WebSocket channel with the LAN-first `NodeRouter`: 3 s LAN open timeout, 60 s LAN cooldown after LAN transport failure, immediate relay fallback, and the last-good path shown in Capabilities. Per-node foreground-only polling fetches summaries/detail (about 2 s while active, 15 s idle) and reconciles on resume, relevant route entry, pairing changes, and refresh triggers; no Sync now button, background push, event replay, or epoch. `task_wait` performs bounded direct summary polls.
- Director `agent_list`/`project_list` aggregate all paired Nodes. Delegation targets `nodeId+projectId+tier`; the app maps every tier to the one executor the user selected for all tiers (phone-local preference, default `builtin`), `agent_list` returns one entry per node and tier for that executor, when several Nodes match the app asks the user to choose via `NodePickerDialog`, and workers carry their owning node ID/label through Tasks, WorkerDetail, and Chat. Settings → Agents shows the cross-node child agent list with node badges, one executor selection for all tiers, and read-only detail; Models is phone-local Director provider accounts; Capabilities is the node list with per-node status, last-good path, endpoints, rescan, and local unpair plus Add Agent Node. No mobile Node config/key/project/device/log editors.

## Trust limits

- The transport is a sealed end-to-end AES-256-GCM WebSocket channel with no TLS anywhere (`ws://`) over the private LAN or an operator-run public `collab-relay`; plaintext `/v1` HTTP is gone (the LAN listener serves only `GET /healthz` and the sealed WebSocket). The relay is content-blind: it sees client IPs and connection metadata, the App's `nodeId` path, the `hello` control object, the Node's `nodeId` and `accessKey` inside the relay registration seal, the `welcome` object, frame lengths/timing, and plaintext control frames (`ping`/`pong`, `open`/`open-ack`/`close`) — never the channel key or `connKey`, sealed request/response plaintext, HTTP paths/headers/bodies, device tokens, provider keys, or task data; it stores nothing on disk. The Node makes only outbound relay connections; expose exactly one inbound TCP port on the relay (default 7444), keep the LAN `listen` port on the private LAN, and treat `channel.json`, `relay.secret`, provider keys (`config.json` `0600` in `0700` dataDir), device hashes, task JSONL, and `omp-sessions/` as sensitive backups.
- Go `os.Root` containment is name-resolution only (not inode isolation; concurrent read-only tool calls rely on documented `os.Root` goroutine safety and no inter-Worker lock); bash and edit/write remain sequential barriers and bash is unsandboxed Node-user execution with host file/network access and detached descendants that may outlive abort/timeout. omp Workers run as `omp --mode rpc --no-ui` subprocesses in their own process group with stderr (last 8 KiB) redacted log-only and a child env allowlist excluding Node provider keys; omp inherits the desktop omp approval configuration, whose default is `yolo` (unsandboxed desktop-user execution, including shell/filesystem/network/MCP/skills), and under `--no-ui` unanswered approval/extension prompts are refused/cancelled unless already allowed. Project roots and `/v1/projects/read` are disjoint from `dataDir` and reject symlink escapes.
- Legacy SQLite/encrypted credential files are refused; a fresh dataDir, re-pair, and desktop reconfiguration are required. Android never receives or stores Node provider keys.
