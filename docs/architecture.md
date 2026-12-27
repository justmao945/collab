# Collab Architecture

```mermaid
flowchart TD
  Desktop["Desktop operator"] -->|"offline edit then restart"| Config["config.json (desktop-authored, read-only to Android)"]
  Config --> Node["collab-node serve (Go)"]
  QR["collab-node qr"] -->|"one-time pairing QR, file flock"| Phone["Android Chat / Director, local Room v7"]
  Phone -->|"trusted-LAN HTTP + bearer token, QR pairing, foreground polling"| API["Node API (/healthz, /v1/*)"]
  Phone -->|"Director uses phone-local key"| PhoneKey["Phone provider key"]
  Node --> API
  Node --> Store["dataDir: tasks/*.jsonl, config.json, devices.json, pairing.json, daily logs"]
  API --> Supervisor["Worker Supervisor"] --> Worker["In-process Worker"]
  Worker --> Tools["Fixed tools: os.Root file containment plus unsandboxed bash"]
  Tools --> Projects["Project roots and files"]
  Worker -->|"Worker uses Node key from config.json"| NodeKey["Node model provider"]
  API -->|"WorkerSummary stats only, historical output stays on Node"| Phone
```

`docs/node-api.md` is the exact config/CLI/routes/DTO/recovery contract. Node and Android are latest-only; older clients are incompatible. Implementation details: [`node-agent-loop.md`](node-agent-loop.md) and [`director-agent-context.md`](director-agent-context.md).

## Ownership and boundaries

- Desktop owns `config.json`; Node never rewrites it and Android cannot edit Node config, provider keys, projects, or devices.
- Node owns `devices.json`, pairing state, per-Worker `tasks/<workerId>.jsonl`, and daily logs.
- Fixed code owns the built-in Agent catalog (`task`; Kimi model/provider support retained internally), provider/model allowlist, prompts, limits, and tools; no Models/Profiles or config-write APIs.
- Each Worker journal is the sole Worker authority (frozen snapshot, context/messages, tool ledger, steers, result/usage, completed idempotency); no shared context journal, global events, or WebSocket.

## Durability, recovery, and logs

- Startup rejects legacy SQLite/credential artifacts, acquires `node.lock`, validates strict config/devices/tasks (active/queued Workers must match a configured project and frozen root), and fails closed on malformed committed records or cross-task duplicate `requestId`.
- Task batches append with fsync; only a final unterminated torn append is trimmed. Diagnostic logs are one shared redacted JSONL file per UTC day, lazily rolled over, fixed-retention, non-authoritative, and never drive recovery/polling.
- Recovery: queued starts; `awaiting_model` resumes the provider request (replay may duplicate billing); ordered read-only tool segments (max 4 concurrent) use atomic call-index-ordered checkpoints; pending/running reads may replay; running mutating/unknown tools interrupt without replay; terminals never revive, retain metadata/result but no context, and have no explicit resume API; graceful shutdown preserves resumable state. See [`node-agent-loop.md`](node-agent-loop.md).

## Android boundary

- Room v7 local Chat/Director state and Director provider keys stay phone-local.
- Pairing identity is `nodeId+deviceId`; `origin` is only the last-working address. Same-nodeId rescan verifies the token and updates origin/name without consuming the QR or adding a device (401/403 falls back to fresh pairing); different/legacy pairing re-pairs and clears remote caches; local unpair is phone-only.
- Foreground-only polling fetches summaries/detail and reconciles on resume, relevant route entry, pairing changes, and refresh triggers; no Sync now button, background push, event replay, or epoch. `task_wait` performs bounded direct summary polls.
- Summaries are memory-only; legacy remote Worker cache rows are cleared/ignored; projects/agents are read-only caches; historical output stays on Node. Only active Worker IDs (bound to `nodeId+deviceId`) persist for restart completion; triggers are summary-only and deduped.
- Settings: Agents has local Chat/Director settings plus read-only child catalog/detail (`task`); Models is phone-local Director provider accounts; Capabilities is read-only status with Add child agent pairing, rescan/re-pair, and local unpair. No mobile Node config/key/project/device/log editors.

## Trust limits

- Trusted private LAN and same-user host only: plaintext HTTP with bearer tokens; provider keys are plaintext in `config.json` (`0600` in `0700` dataDir), never exposed through APIs/logs/QR, and excluded from bash child environments; backups are sensitive.
- Go `os.Root` containment is name-resolution only (not inode isolation; concurrent read-only tool calls rely on documented `os.Root` goroutine safety and no inter-Worker lock); bash and edit/write remain sequential barriers and bash is unsandboxed Node-user execution with host file/network access and detached descendants that may outlive abort/timeout. Project roots and `/v1/projects/read` are disjoint from `dataDir` and reject symlink escapes.
- Legacy SQLite/encrypted credential files are refused; a fresh dataDir, re-pair, and desktop reconfiguration are required. Android never receives or stores Node provider keys.
