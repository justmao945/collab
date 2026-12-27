# Android Director Agent Context Management

This documents the local Android Director (the `app/` Chat/Director loop), not the Node child Worker loop in [`node-agent-loop.md`](node-agent-loop.md). Paths are under
`app/src/main/java/app/collab/` unless noted; tests are under `app/src/test/java/app/collab/`. It describes current behavior and changes with the code.

## Prompt, model, and trigger loop

- **Fixed prompt + wire-time tool manifest:** `model/Models.kt:DEFAULT_AGENT_PROMPT` holds fixed behavior and no literal tool names; `SettingsStore.toAgentSettings` always supplies
  it and ignores legacy `agent_prompt` rows. Every provider request rebuilds the prompt via `DirectorPrompt.systemPrompt(tools.specs())`: the fixed prompt plus `<available_tools
  total="N">` with one `- name: description` line per current tool from `director/DirectorToolSpecs.kt:directorToolSpecs` (11 tools: `todo`, `web_search`, `fetch`, `project_list`,
  `project_read`, `agent_list`, `task`, `task_status`, `task_wait`, `task_steer`, `task_cancel`). The manifest is never persisted; tool JSON schemas travel separately in the
  request `tools` field. The Director has no project root and never reads project `AGENTS.md` files.
- **Model settings:** `AgentSettings` stores provider/model/effort/context threshold (`model/Models.kt`). `ProviderCatalog`/`ModelCatalog` fix Kimi Code `k3.1-pro` (1,048,576
  context tokens; tool-only content `null`; replay reasoning) and OpenCode Go `deepseek-v4.1-flash` (1,000,000 tokens; tool-only content `"."`; replay reasoning). Efforts are
  `low/high/max`; default Kimi Code `k3.1-pro`, effort `max`. `contextThresholdPercent` defaults to 50, clamps to 10..95, and computes `thresholdTokens = model.contextWindowTokens
  * percent / 100` (`provider/ProviderCatalog.kt`, `model/Models.kt`, `data/SettingsStore.kt`).
- **Serialized triggers:** `director/DirectorEngine.kt` runs one consumer over an unlimited `Channel<DirectorTrigger>` (`Prompt`, `WorkerDone`), one trigger to completion before
  the next, sharing one active state with no idle gap. `interruptCurrent()` increments `triggerGeneration`, cancels+joins the active job, and discards queued stale-generation
  triggers (Prompt cancelled, WorkerDone consumed); `stopCurrent()` cancels only the active job; `stopConsumer()` cancels consumer+active; `resetContext()` cancels+joins and clears
  canonical context. `onWorkerCompletion` dedupes on `worker_done:${id}:${turn}:${status}` in `ChatStore.recordWorkerCompletion` and persists only a summary payload.
- **`task_wait`:** `director/DirectorTaskWait.kt:executeTaskWaitTool` (called by `DirectorTools.taskWaitTool`) accepts 1..20 unique trimmed IDs (max 128 chars) and optional
  strict integer `timeoutSeconds` 1..120 (default 30). IDs absent from memory are fetched once directly from `GET /v1/workers/{id}` (404 maps to `unknown_task`; other errors
  stay honest), merged into `WorkerSummaryStore`, Chat card and active tracking. While any requested task is active it polls only those IDs directly at a bounded 1000 ms call-local
  interval with `Semaphore(4)`-bounded in-flight HTTP calls (missing-ID resolution and each active poll batch) until terminal or timeout; it does not depend on the foreground sync loop or catch-up callback. It opens no stream and never steers/aborts
  workers; cancellation stops only the poll. Transient poll failures retry until the deadline and never fabricate final success. Output is `{timedOut, tasks:[...]}` in caller ID
  order deduped with only `WorkerSummary` status/stats fields plus per-task `timedOut`; invalid shapes return `invalid_arguments`
  (`director/DirectorTaskWait.kt`, `director/DirectorToolSpecs.kt`, `director/DirectorTaskWaitTest.kt`, `director/DirectorTaskWaitDirectTest.kt`).

## Canonical context storage and wire format

- **Encrypted Room state:** `data/ContextStore.kt` owns canonical Director context in the encrypted Room/SQLCipher v7 database (`db/CollabDatabase.kt`, opened via
  `DbPassphraseStore` + `AndroidKeystoreCipher` in `AppContainer.kt`). `context_checkpoint` is one row (`id=1`) with `messagesJson`, `digest`, `lastPromptTokens`, `updatedAt`;
  `context_events` has `seq`, nullable unique `localId`, `messageJson`, `createdAt` (`db/Entities.kt`, `db/Daos.kt`). Visible `timeline_messages` (`data/ChatStore.kt`) is a
  separate table: compaction/reset never delete visible rows, and visible assistant rows store content only, never reasoning.
- **Checkpoint + tail:** `ContextStore.mutex` serializes operations. `load()` decodes checkpoint messages plus ordered events, de-duplicating non-null `localId` against checkpoint
  then tail. `append(message)` checks the checkpoint for a matching `localId`, then inserts one event with `OnConflictStrategy.IGNORE`; the unique index prevents duplicate non-null
  `localId` events. `saveCheckpoint()` (Room transaction) replaces the checkpoint and deletes all events; `updatePromptTokens()` rewrites only `lastPromptTokens`; `clear()` writes
  an empty checkpoint and deletes events. `loadRepairedAndPersist()` runs `ContextRepair.repair` and, when changed, saves a repaired checkpoint (clearing tail).
- **Corruption handling:** a missing checkpoint is normal empty context. A present malformed checkpoint JSON/array/message or undecodable tail event throws a bounded
  `ContextCorruptionException` with a static message (no stored payload echoed) from `load()`, `loadRepairedAndPersist()`, and checkpoint checks in `append()`. Entries are never
  silently skipped, shrunk, or replaced with empty fallbacks (`data/ContextStore.kt`, `director/ContextStoreCorruptionTest.kt`).
- **Persistence boundaries:** `processPrompt`/`processWorkerDone` load repaired context once per trigger; `DirectorContextBuffer.appendIfAbsent`/`appendCanonical` update in-memory
  `WorkingContext` only after DB acceptance. An assistant message is appended after the provider stream completes; tool results append after the whole concurrent batch settles;
  `saveCheckpoint` runs after a no-tool final round and after each tool batch (`director/DirectorEngine.kt:runRoundSegment`). `maybeCompact` may save another checkpoint immediately
  after. Streaming content is coalesced in memory (`StreamBuffer`, 40 ms in `director/DirectorStreaming.kt`) and never written to the DB per token.
- **Wire format:** `director/ModelMessageCodec.kt:toWireMessages` prepends one `system` message containing `DirectorPrompt.systemPrompt(toolSpecs)` plus, when present,
  `\n\n[Deterministic local context digest]\n<digest>`; stored messages follow in order. Assistant tool-only turns get provider-specific empty placeholder content (`null` Kimi,
  `"."` OpenCode Go); `reasoning_content` is replayed for both providers (`ProviderCatalog.replayReasoning`); tool messages carry `role`, `tool_call_id`, `content`. Tool
  definitions go in the request `tools` field through `DirectorGateway.streamChat`; `SettingsStore.getOrCreateSessionId` supplies a stable session id.

## Director round, tools, and context compaction

- **Process trigger and final recovery:** `processPrompt` checks prompt status and provider/key (no key writes an `error_no_key` visible row and marks done), marks the prompt
  running, loads repaired context, and returns early when `findFinalAssistant` finds a matching final assistant (`localId` prefix `assistant:$promptId`). `findFinalAssistant`
  matches a no-tool assistant with nonblank `content` OR nonblank `reasoningContent`, matching runtime completion. `persistExistingFinal` writes a visible assistant row only for
  nonblank content; a reasoning-only final marks the prompt done/trigger consumed with no blank timeline row and no duplicate provider round (`director/DirectorContextBuffer.kt`,
  `director/DirectorEngineRecoveryTest.kt`). Otherwise the trigger appends its user/notice message (`prompt:$promptId` or generic `worker_done:$key`), computes `startRound` from
  persisted assistant local IDs, calls `maybeCompact`, and runs `runAgentLoop`. `processWorkerDone` uses prefix `assistant:worker:$key` and consumes the trigger after the run;
  `task_wait`/worker output is summary-only and `task_status` exposes details.
- **One provider round:** `runRoundSegment` builds wire messages, calls `streamDirectorRound`, normalizes tool-call IDs/names (`DirectorContextBuffer.normalizeToolCalls` trims
  names and makes blank/duplicate IDs unique as `call_<round>_<index>`), appends the assistant message (`localId="$prefix:$round"`; content/reasoning retained only when non-empty;
  all-empty completion throws), and updates `work.lastPromptTokens`, `ContextStore.updatePromptTokens`, and `DirectorState.lastPromptTokens` only when `TokenUsage.promptTokens` is
  present. Nonblank assistant content is immediately upserted to visible timeline. No tool calls: save checkpoint, `maybeCompact`, finish. Tool calls: `executeDirectorToolBatch`
  runs all calls concurrently in `supervisorScope`, preserves original result order, turns unexpected tool failures into JSON `tool_failed` results, appends tool events, saves
  checkpoint, compacts, continues. `runAgentLoop` runs segments of `DEFAULT_MAX_ROUNDS`, reloading persisted context between segments and enforcing the overall round guard
  (`director/DirectorEngine.kt`, `director/DirectorToolExecution.kt`).
- **Maybe-compact decision:** `DirectorContextBuffer.maybeCompact` computes `threshold = agentSettings.thresholdTokens`, estimates system prompt tokens with
  `ContextCompactor.estimateTextTokens` (char/4), sets `budget = max(1, threshold - systemTokens)`, and estimates context via `ContextCompactor.estimateTokens(messages, digest)`.
  It triggers when `estimated >= budget` or `work.lastPromptTokens >= threshold`. If compaction returns unchanged while real `lastPromptTokens >= threshold` and `estimated > 4`, it
  retries with `estimated * 3 / 4`. On a changed result it updates in-memory messages/digest, resets `work.lastPromptTokens = 0`, saves the checkpoint, and invokes `onCompacted`,
  immediately clearing exposed `DirectorState.lastPromptTokens` to `null` (unknown). There is no provider compaction request/response usage; the ring stops showing pre-compaction
  usage at once and repopulates only from the next real provider prompt usage report (`director/DirectorContextBuffer.kt`, `director/DirectorCompactionStateTest.kt`).
- **Compactor algorithm:** `director/ContextCompactor.kt` estimates a message as `4 + ceil(chars/4)` (content, reasoning, tool-call IDs/names/arguments) and a digest as
  `ceil(chars/4)`. `groupMessages` treats an assistant with non-empty tool calls plus immediately following tool messages as one atomic group; all other messages are singleton
  groups. If total exceeds threshold, it keeps a suffix of whole groups from the end while suffix tokens fit `threshold/2` (the last group is always in the suffix). Old groups
  first replace read-only tool results (`web_search`, `fetch`, `project_list`, `project_read`, `agent_list`, `task_status`, `task_wait`) with fixed `SHAKEN_TOOL_RESULT`; if still
  over budget, old groups become a deterministic local digest of role/content/tool excerpts capped at 16,000 chars plus up to 6,000 chars of previous digest. No LLM/summary request
  is made; the recent suffix is never split or dropped (`director/ContextCompactor.kt`, `director/ContextManagementTest.kt`).
- **Context usage ring:** `model/ContextUsage.kt` derives the send-button context ring percent as `round(lastPromptTokens / thresholdTokens * 100)` clamped 0..100
  (`ui/ChatComposerComponents.kt`, `ui/ProgressRing.kt`). `DirectorState.lastPromptTokens` loads from the checkpoint on `startRecovery` only when >0, updates from real provider
  `TokenUsage.promptTokens`, and becomes `null` on `resetContext` or any changed compaction. `null` hides the ring while idle and shows an indeterminate ring while the Director is
  active; there is no Director output-token/speed or cumulative usage panel (`model/ContextUsage.kt`, `model/ContextUsageTest.kt`).

## Recovery, cancellation, and failure behavior

- **Process/engine start:** `DirectorEngine.startRecovery` delegates to `director/DirectorRecovery.kt`. Healthy load restores `DirectorState.lastPromptTokens` when positive, resets
  `running` prompts to `pending` (`ChatStore.resetRunningPromptsToPending`), re-enqueues active non-cancelled prompts and unconsumed worker triggers; consumed triggers and
  done/cancelled prompts are not requeued. If context load surfaces corruption, recovery writes one latest-only visible error row (`id="error:context"`, bounded message, status
  error) and returns without resetting prompts, requeueing triggers, or calling a provider.
- **Prompt/worker load corruption:** if `processPrompt`/`processWorkerDone` hit `ContextCorruptionException`, `handleDirectorFailure` surfaces a bounded (600-char) visible error
  row, marks the prompt done/trigger consumed, makes no provider call, and leaves corrupt checkpoint/tail bytes untouched (no destructive reset, no fabricated context). Visible
  timeline rows remain intact (`director/DirectorFailureHandling.kt`, `director/ContextStoreCorruptionTest.kt`).
- **Cancellation:** `runTrigger` catches `CancellationException` and calls `handleDirectorCancellation` under `NonCancellable`: it saves nonblank in-memory streamed text as visible
  `stopped:$activePrefix:$activeRound` (status stopped), best-effort repairs context, and marks the active Prompt cancelled or WorkerDone consumed
  (`director/DirectorFailureHandling.kt`). Canonical assistant results append only after completion, so an interrupted stream/tool batch leaves already-persisted events; repair
  fills unanswered tool calls or drops orphan/duplicate tool messages.
- **Other failure and repair:** provider exceptions become visible errors; tool exceptions normally become JSON `tool_failed` results in context. `handleDirectorFailure` writes a
  truncated (600-char) error row, then marks the prompt done or trigger consumed; provider requests are not retried automatically. `director/ContextRepair.kt` drops tool messages
  not immediately following an assistant tool-call message, drops duplicate/unknown tool results, normalizes blank/duplicate tool-call IDs, inserts `CANCELLED_TOOL_RESULT` for
  every unanswered call in assistant order, drops empty assistant messages, and reports whether context changed; `loadRepairedAndPersist` saves only when repair changed
  successfully decoded context.
- **Reset:** `resetContext` cancels the active job, clears checkpoint/digest/tokens and event tail, and leaves visible timeline, todos, paired node/cache, and local settings intact
  (`director/DirectorEngine.kt`, `ContextStore.clear`). `clearLegacyRemoteCaches` is a separate startup cleanup for removed Node cache rows.

## Known limits / review

- **Approximate budgeting and no hard cap:** compaction uses `chars/4` estimates and accounts for the system prompt only by that estimate; real provider prompt tokens are known
  only after a request. Room context has no maximum byte/message count, and `maybeCompact` can return unchanged with no old groups, a single oversized group/message, or only the
  initial context; a retained suffix group can still exceed provider limits. Exceeding limits surfaces as a provider error after checkpoint/tail persistence. After changed
  compaction exposed prompt usage is unknown (`null`) until the next real provider report; compaction is local-only and has no response usage.
- **Corrupt context is surfaced, not auto-repaired:** malformed checkpoint/event bytes are never dropped, so one corrupt row blocks Director context loading until the user
  explicitly resets context or local app data. There is no partial salvage, migration, or backup fallback; visible timeline rows stay readable in their separate table.
- **Compaction is not deletion or redaction:** checkpoint and event tail store full canonical content, reasoning, tool calls, and tool outputs in local encrypted Room; the digest
  preserves text excerpts/reasoning/tool arguments/results and prior digest in the system prompt; visible timeline retains user/assistant content only. Local storage/backups and
  provider requests still receive sensitive context; there is no per-field redaction or hard retention TTL.
- **No exactly-once side effects:** tool calls in one assistant turn run concurrently and results persist only after the batch settles. Cancellation/crash between a side effect and
  result persistence repairs as synthetic cancelled output; a later model retry starts a new assistant round/localId and can repeat mutations. Only task/steer/cancel calls use
  deterministic request IDs via `NodeCacheStore.requestIdForKey` keyed by assistant local ID/call ID/target; `todo` mutations have no idempotency key. Provider requests have no
  idempotency, so a crash during a round can replay provider billing; partial streaming text is lost on process death (only cancellation saves stopped text).
