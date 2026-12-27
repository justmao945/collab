# Collab Architecture

## Overview

```text
Desktop operator: edit <dataDir>/config.json offline, restart collab-node serve
collab-node qr    -> fresh one-time pairing QR (file/flock, no control socket)

Android app (Room v7 local Chat/Director state)
  |  TCP LAN: plaintext HTTP + Bearer device token
  |  foreground polling for stats-only WorkerSummary (no events/WS)
  v
collab-node serve (Go, single process)
  |  LAN API (/healthz, /v1/*) + in-process Worker supervisor + provider client + fixed tools
  |  dataDir: config.json, devices.json, pairing.json, node.lock,
  |           tasks/<workerId>.jsonl, logs/YYYY-MM-DD.jsonl
  v
Node host filesystem / configured project roots / allowlisted provider HTTPS endpoints
```

`docs/node-api.md` is the precise contract for config fields, CLI, files, routes, DTOs, and recovery rules. Implementation architecture is in [`node-agent-loop.md`](node-agent-loop.md) (Node Worker loop/context/JSONL recovery) and [`director-agent-context.md`](director-agent-context.md) (Android Director prompt/context/compaction). Android cannot edit Node configuration or provider keys; Node and Android are latest-only and older clients are incompatible.

## Ownership

- **Desktop/Node:** `config.json` is the only persistent Node configuration (desktop-authored; Android cannot write it); `devices.json` and pairing state are Node-owned.
- **Static code:** built-in Agent catalog (`task`; fixed Kimi model/provider support retained internally), fixed provider/model allowlist, prompts, safe internal limits, and tool definitions; there are no Models/Profiles or config-write APIs.
- **Worker authority:** each Worker owns one `tasks/<workerId>.jsonl` journal containing its frozen snapshot, context/messages, tool ledger, steers, result/usage, and completed idempotency records. No shared context journal, global event stream, or WebSocket exists.
- **Android:** local Room v7 Chat/Director state and local Director provider accounts remain phone-owned. Node pairing stores `nodeId + deviceId` as cache identity and `origin` only as the last-working connection address; Node provider keys never reach the phone.

## Storage and recovery flow

- Node starts by rejecting legacy SQLite/credential artifacts (fresh dataDir required), acquiring `node.lock`, loading/validating strict JSON config/devices, and replaying task journals. Active/queued Workers must match a configured project and frozen root.
- Task journal writes commit checksummed snapshot/batch data durably and compact snapshots as needed; startup rejects malformed committed records and may trim only a final unterminated torn append.
- On restart, queued Workers start; pending model requests resume (provider replay may duplicate billing); pending/read-only tools may continue; completed results are reused; running mutating/unknown tools are interrupted with unknown-side-effect errors and never replayed; terminal Workers never revive. Graceful shutdown preserves resumable state.
- Diagnostic logs are one shared redacted JSONL file per UTC day, with lazy rollover and fixed retention; logs are non-authoritative and never drive recovery or polling.

## Android boundary

- **Pairing/rescan:** QR origin is only a reachability hint. Rescanning a QR for the same `nodeId` verifies the existing token at the scanned origin and updates origin/name without consuming the QR or creating a device (fallback/error details are in `docs/node-api.md`). Different or legacy no-nodeId pairing re-pairs and clears only remote caches; local unpair clears only phone state.
- **Polling/UI:** Android polls foreground-only, fetches summary detail for an open Worker, and reconciles fully on foreground/resume, relevant route entry, pairing changes, and internal refresh triggers. Poll cadence and API details are in `docs/node-api.md`; there is no background push, event replay, or epoch. `task_wait` performs its own bounded call-local direct poll of requested worker IDs; no Sync now button exists.
- **Summary-only history:** `WorkerSummary` exposes stats/status/frozen names only; result text, prompts, messages, tool output, paths/evidence, and internal fields stay in Node task JSONL. Android keeps summaries in memory only, clears/ignores legacy remote Worker cache rows, preserves Room v7 local Chat, and caches projects/agents read-only.
- **Restart completion tracking:** only active Worker IDs (bound to `nodeId`+`deviceId`) are persisted in settings so a completion that happened while the app was gone can be detected; completion triggers store only the deduped stats summary, never output.
- **Screens:** Settings → Agents has local Chat/Director settings plus read-only child agent catalog/detail (only built-in `task`); Models is local Director provider accounts only; Capabilities is read-only connection/status with Add child agent pairing, rescan/re-pair, and local unpair. There are no Sync now button or mobile Node config/provider-key/project/device/log editors.

## Trust and security limits

- **Trusted private LAN and same-user host only.** Node HTTP is plaintext; LAN observers can see bearer tokens/traffic. Provider keys are plaintext in desktop `config.json` (`0600` in `0700` dataDir) intentionally, so host access/backups expose them; keys never appear in APIs/logs/QR and are excluded from bash child environments.
- **Filesystem containment:** project roots and `/v1/projects/read` are disjoint from `dataDir` and fail closed on symlink escapes. Worker file tools use Go `os.Root` name containment (not inode isolation; no inter-Worker lock). Bash is unsandboxed as the Node OS user and can access host files/network; detached descendants may outlive abort/timeout.
- **No migration:** legacy SQLite/encrypted credential files are refused; a fresh dataDir, re-pair, and desktop reconfiguration are required. Android never receives or stores Node provider keys; its local Director keys/context remain phone-local.
