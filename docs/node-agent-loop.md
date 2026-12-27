# Node Agent Loop and Context Management

Current `node/` implementation; exact HTTP/config/recovery contract is [`node-api.md`](node-api.md). Android's separate Director loop is in [`director-agent-context.md`](director-agent-context.md).

```mermaid
flowchart TD
  Q["queued"] -->|"runFresh, read root AGENTS.md then .agents/AGENTS.md via os.Root"| Init["StartWorker atomic checkpoint: fixed prompt + project instructions + brief"]
  Init -->|"running, awaitingModel=true"| Round["Provider round"]
  Round -->|"overflow or length: one forced compact then retry"| Round
  Round -->|"assistant message + pending tool ledger + usage"| ACommit["CommitAssistantRound checkpoint"]
  ACommit -->|"tool calls"| Tools["Tool batch: done reused, pending marked running then executed"]
  ACommit -->|"no tool calls"| Final["Final assistant: idle + terminal cleanup"]
  Tools -->|"results committed in call order, ledger done"| Boundary["Boundary: apply steers, BeginNextRound"]
  Boundary -->|"next round"| Round
  Final --> Term["idle / failed / cancelled / interrupted"]
  Round -->|"abort or failure"| Term
  Restart["Restart: load task JSONL"] -->|"queued, no context"| Q
  Restart -->|"running: reuse persisted messages + awaitingModel"| Round
  Restart -->|"pending or read-only tools"| Tools
  Restart -->|"mutating or unknown edit/write/bash outcome"| Interrupted["interrupted: UnknownToolError, never replay"]
  Interrupted --> Term
```

## Lifecycle and checkpoints

- **Create/start:** `api/workers.go:handleCreateWorker` validates the strict request, then `store/workers.go:CreateWorkerIdempotent` freezes project/profile/model/session metadata as `status:"queued"`, `turn:0`; `Supervisor.Start` (`agent/supervisor.go`) registers one goroutine.
- `agent/worker_run.go:runFresh` calls `setupRuntime` (frozen root spec, fixed tools registry), reads instructions once, then `store/workers.go:StartWorker` atomically writes `running`, `turn:1`, `startedAt`, activity `Thinking`, `awaitingModel=true`, and initial messages only if still queued; abort either starts or cancels, never both.
- **Initial context:** `agent/context.go:newModelContext` builds two messages: `system` = fixed `baseSystemPrompt` + frozen `ProfilePrompt` (built-in `taskPrompt` in `config/builtins.go`) + optional project instructions; `user` = frozen brief (API trims outer request whitespace at create).
- `agent/instructions.go:loadProjectInstructions` reads `<root>/AGENTS.md` then `<root>/.agents/AGENTS.md` through `os.OpenRoot`; missing is normal, blank is omitted, files must be regular UTF-8 without NUL, max 256 KiB each / 512 KiB combined including labels, root-first `### Source: ...` sections. Invalid/unreadable/oversized/non-regular/escaping files fail bounded/redacted with no provider call.
- **Provider round:** `agent/provider_round.go:requestRound` runs proactive compaction, then streams a copy plus fixed schemas; `normalizeResultToolCalls` validates/canonicalizes arguments and call IDs. `CommitAssistantRound` atomically appends the assistant message, creates a `pending` ledger row per tool call (`assistantOrdinal`, `callIndex`, `callId`, `toolName`, `resultOrdinal:-1`), clears `awaitingModel`, and records usage. Provider errors/bad finish fail the Worker; context overflow (`provider_round.go:isContextOverflow`) or `finish_reason:"length"` triggers one forced compaction and retry, failing if compaction cannot shrink or the retry still overflows/length-stops.
- **Tools/boundary:** `agent/worker_run.go:runToolBatch` reuses `done` results; retries `running` read-only tools; marks `pending` rows `running` before execution; interrupts `running` mutating or `unknown` rows via `UnknownToolError` without replay. `CommitToolResult` atomically appends the tool message, completes the ledger row, merges/dedupes `changedPaths`/`testEvidence` (max 20), and updates activity.
- `boundary` applies steers and calls `BeginNextRound` (turn increments once, clears completed ledger, sets `awaitingModel=true`); a final no-tool assistant sets `idle`, stores a 512 KiB-capped result, removes context/completed ledger, and compacts.
- **Steer/abort/shutdown:** steers are accepted only for `running` Workers (`store/steers.go:AcceptWorkerSteerIdempotent`), persisted with idempotency responses, and applied in order at the next boundary (`ApplyWorkerSteersWithContext`); unapplied steers survive. Abort uses `CancelQueuedWorker` for queued Workers or cancels running work and waits `2*AbortGrace+5s` (default `AbortGrace` 5s, settings-bound) before force-persisting `cancelled` and closing the runtime. Graceful `Supervisor.Shutdown` cancels active provider/tools and preserves resumable queued/running records.

## JSONL, recovery, and context

- **Journal:** `tasks/<workerId>.jsonl` (`store/task_file.go`, `store/task_format.go`) is the sole Worker authority: leading snapshot plus newline-terminated batches with `v/kind/seq/timestamp/sha256/payload`. Validate/apply all-or-nothing, write one line, fsync, then update memory; line max 64 MiB.
- Only a final unterminated torn tail is truncated+fsynced; committed checksum/sequence/schema errors or cross-task duplicate `requestId` fail startup closed. New files use temp+fsync+rename+dir fsync; stale `.tmp-*` files are cleaned at startup.
- **Compaction/cleanup:** task files compact when forced or at 64 batches or ≥1 MiB and ≥2× snapshot estimate (`compactTaskLocked`), rewriting a fresh snapshot via temp+fsync+rename+dir fsync. Terminal cleanup removes context/messages/completed ledger, keeps bounded unknown diagnostics (max 32), and retains brief/result/error Node-only.
- **Idempotency and bounds:** completed idempotency responses append to the owning journal; in-flight reservations are memory-only and lost on crash (never replayed as completed); conflicts return 409 `request_id_conflict`/`request_in_progress`. Active context is capped at 16 MiB (`model.MaxPersistedWorkerContextBytes`); `ReplaceWorkerContext` only while `awaitingModel=true` and ledger empty.
- **Recovery (`store/workers.go:PlanWorkerRecovery`, then `Supervisor.Recover` before listener):** terminals never revive. `queued` without context starts fresh; `queued` with context, or `running` with missing/corrupt context or invalid ledger, interrupts with `WorkerContextInconsistentError` and cleans context.
- `awaitingModel=true` resumes the provider request (replay may duplicate billing); pending/read-only running tools continue and done results are reused; mutating running/unknown tools or post-mutation commit failure interrupt with `UnknownToolError`/unknown side effects and never replay; a persisted final no-tool assistant finalizes `idle` without a provider call (a trailing applied steer starts the next round).
- **Instruction snapshot/history:** initial messages persist in the same `StartWorker` batch as queued→running; `runResume` loads `GetWorkerContext` and never reloads instructions or rebuilds `newModelContext`, so later instruction edits cannot affect recovery. Old task JSONL without instructions stays valid; historical frozen `designer` snapshots remain readable because profile metadata is frozen; creation rejects removed/unknown profiles (`api/workers.go`).
- **Context/usage:** `provider.Spec.ContextWindow` is copied at create (`api/workers.go`): OpenCode Go DeepSeek V4.1 Flash 1,000,000; Kimi K3.1 Pro 1,048,576 (Kimi retained internally; only `task` uses OpenCode Go, effort `max`). `agent/context.go:MaybeCompact` triggers at 50% (`config.ContextCompactionPercent=50`, advertised as `GET /v1/agents/{id}.contextThresholdPercent`, no override) using char/3 estimates raised by last measured prompt tokens.
- `Compact(force)` keeps a ≥20,000-char suffix, never splits a tool-call batch, replaces earlier messages with a 12,000-char deterministic user digest (user/assistant + prior digest; system and suffix remain), and resets `LastPromptTokens=0`; proactive compaction requires ≥20,000 earlier chars, forced ignores that minimum, and no cut means no change.
- `CommitAssistantRound` records usage (`model.WorkerUsageState.RecordRound`); `requests` counts committed assistant rounds even without a usage block, failed calls do not count, unreported totals stay JSON `null` in `WorkerSummaryUsage` (`model/model.go`), `contextTokens` is latest prompt tokens, output speed uses reported completion time.

## Known limits

- **Plaintext/trusted input:** task JSONL and active context store briefs, context, project instructions, tool output, and results in same-user `0600` files (terminal cleanup does not remove brief/result/internal metadata); backups/host users can read them. Project instruction files are trusted repository content inserted into the system prompt; size/UTF-8 checks are not prompt-injection defense. Bash is unsandboxed Node-user execution with no per-project inter-Worker lock.
- **No exactly-once arbitrary tools:** `edit`, `write`, and `bash` have no operation-level idempotency; a crash after side effects before result commit is interrupted unknown and never replays. Provider requests have no idempotency key, so `awaitingModel=true` restarts may bill twice; `requests` counts only committed rounds. Bash can reach host files/network and leave detached descendants alive.
- **Heuristic limits:** char/3 estimates and the 20k-char suffix/50% trigger are not tokenizer-accurate; the digest omits tool calls/results/reasoning and can lose detail; two-message contexts or a cut at the system message cannot compact; overflow retry runs once; the 16 MiB persistence cap is not a token cap. No API exposes context contents.
