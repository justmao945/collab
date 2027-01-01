# omp Executor

Collab Node can execute a Worker through a local `omp --mode rpc` subprocess instead of the native model/tool loop. The native tiers `small`, `good`, and `slow` run through the in-process provider loop as built-in agent IDs `small`, `good`, and `slow`. The omp executor serves the same three tiers as agent IDs `omp-small`, `omp-good`, and `omp-slow` (shown as "omp Small", "omp Good", "omp Slow"), mapping them to omp model roles `smol`, `task`, and `slow` (`@smol`, `@task`, `@slow`).

## Configuration

`config.json` accepts optional strict blocks:

```json
{
  "omp": {"path": "omp", "model": "", "thinking": ""},
  "agents": {
    "omp": {
      "small": {"model": "", "thinking": ""},
      "good":  {"model": "", "thinking": ""},
      "slow":  {"model": "", "thinking": ""}
    }
  }
}
```

- All fields are optional; an absent `omp` block behaves as `{"path":"omp","model":"","thinking":""}` and both blocks are omitted from a fresh-dataDir bootstrap config.
- `path` defaults to `omp` and is resolved with PATH lookup (or checked directly when it contains a path separator). The binary must be resolvable at Worker creation (`409 provider_not_configured`) and is reported by `GET /v1/providers` as provider `{id:"omp", name:"omp", configured}`.
- `thinking` is empty or one of `off`, `minimal`, `low`, `medium`, `high`, `xhigh`, `max`, `persistent`, `auto`.
- `agents.omp.<tier>.model` non-empty passes an explicit `--model`; empty uses the legacy global `omp.model` fallback, then the tier's omp role default. `agents.omp.<tier>.thinking` is empty or one of the omp thinking levels; empty uses the legacy global `omp.thinking` fallback, then the role/model default. Effective omp model/thinking precedence is tier override > legacy global `omp.model`/`omp.thinking` > role default/none.
- Values are trimmed, have no control characters, and are at most 1024 bytes each. Unknown fields at every level are rejected by the strict config decoder.
- Node-native skills (`internal/skills`, `skill://` read/list) and the Node MCP client (`mcp` config block, `agents.builtin.<tier>.mcp` allowlists, `mcp__*` tools) are native-only. omp Workers are unchanged: Node passes no skill or MCP configuration to omp, does not start Node MCP servers for them, and they continue to inherit the desktop omp configuration, tools, skills, and MCP exactly as before (`--tools`/`--no-tools` are still never passed).
- When the omp binary resolves, `GET /v1/agents` and `GET /v1/agents/{id}` display the effective omp configuration by running one headless, ephemeral `omp --mode rpc --no-ui --no-session --no-title --model <selector> get_state` query per unique selector (roles `@smol`/`@task`/`@slow`, or an explicit configured model), never a prompt; the result is cached 60 s, refreshed lazily on `GET /v1/agents`, bounded to a 5 s timeout, and used by Worker creation too. omp reports the model's provider id, model id, display name, context window, and default thinking level. `modelId` is the explicit model else the resolved role model id else `""`; `modelName` is the explicit model's reported display name (else explicit id) or the resolved model's display name else `"omp default"`; `provider` is the resolved model's provider id else `"omp"`; `effort` is the tier/global thinking override else the resolved role/model default thinking else `""`; detail adds `contextWindow` when known and never `contextThresholdPercent`. Any resolution error/timeout fails soft to those fallback values and logs one redacted line.

Creating a Worker with `profileId` `omp-small`, `omp-good`, or `omp-slow` skips the native provider-key precheck (no Node provider key is used), but requires a resolvable omp binary and enforces a fixed cap of 4 queued+running omp Workers (`409 worker_limit_reached`), in addition to the global active Worker cap. The Worker freezes `executor:"omp"`, `provider:"omp"`, `modelId` = explicit configured model or resolved role model id or `""`, `modelAlias:"omp"`, `modelName` = explicit display name or resolved display name or `"omp default"`, `effort` = effective thinking (override or resolved default) or `""`, `profileId` = the `omp-<tier>` id, `profileName`/`profilePrompt` from the resolved tier, and an unknown `contextWindow` (0, so the public usage `contextWindow` stays null until reported). Role-resolved model ids are display/frozen metadata only; launch still passes `--model @<role>` unless a model was explicitly configured.

## Launch and transport

One omp process is launched per Worker:

```text
omp --mode rpc --no-ui --cwd <frozen ProjectRoot> \
    --session-id <lowercase WorkerRecord.SessionID> \
    --session-dir <dataDir>/omp-sessions \
    [--model <frozen modelId> | --model @<role>] [--thinking <frozen effort>] \
    --append-system-prompt <code-owned tier prompt>
```

`--model` passes the explicit configured model when present; otherwise the role comes from the profile's tier (`small`→`@smol`, `good`→`@task`, `slow`→`@slow`), even if a resolved role model id is frozen on the record for display. The `@` prefix is always used so omp resolves a configured role instead of fuzzy-matching a model name; omp's CLI reference documents `--model <id-or-role>` with role syntax `slow`/`@slow`, and built-in `modelRoles` include `default`, `smol`, `task`, and `slow` (`--model @smol`, `--model @task`, and `--model @slow` were verified to start `omp --mode rpc --no-ui` on the installed omp/19.9.1). `--thinking` is passed only when the frozen effort is non-empty. A legacy queued omp record whose `profileId` is none of the six tier IDs still launches without a `--model` role argument (omp default) and uses the good tier prompt fallback if its frozen prompt is empty.

`<dataDir>/omp-sessions` is created `0700`. `--tools`/`--no-tools` are never passed, so tools, skills, and MCP inherit the desktop omp configuration. The child environment is allowlisted to `HOME`, `USER`, `LOGNAME`, `PATH`, `SHELL`, `LANG`, `LC_*`, `TERM=dumb`, `TMPDIR`, `XDG_*`, `HTTP_PROXY`/`HTTPS_PROXY`/`NO_PROXY` (and lowercase variants); Node provider keys never enter the child environment. The process runs in its own process group (`Setpgid`). Abort, exit, and shutdown send `SIGTERM` to the group, wait `AbortGrace`, then send `SIGKILL` to `-pgid`.

`node/internal/omprpc` implements the JSONL client with no third-party dependency: it waits for the `ready` frame, negotiates protocol v2 (`negotiate_protocol`), reassembles `rpc_chunk` frames (physical frame cap 1 MiB, reassembled logical frame cap 64 MiB, strict chunk order/byteLength/UTF-8/JSON validation), and correlates command responses by `id`. It never sends a real prompt during Node startup or tests.

The installed omp version verified during implementation (`omp --version` `omp/19.9.1`) sends:

- `ready`: `type`, `protocolVersion`, `supportedProtocolVersions`, `maxFrameBytes`, `maxReassembledFrameBytes`, `supportsBashExcludeFromContext`.
- `response`: `id`, `type:"response"`, `command`, `success`, `data` or `error`.
- `get_state.data`: `model.{provider,id,name,contextWindow,thinking.defaultLevel}`, `thinkingLevel`, `contextUsage:{tokens,contextWindow,percent}`, `sessionId`, and session flags.
- `prompt_result`: `id`, `agentInvoked`, `status` (`completed`/`aborted`/`error`), optional object `error`, `sessionSettled`.

## Execution flow and event mapping

`store.StartWorker` performs the queued→running transition (activity `Thinking`; turn starts at 0 for omp because each `agent_start` counts one agent run). The initial persisted context is the fixed system prompt plus the brief as the single user message. Node then waits up to 60s for `ready`, negotiates v2, and sends `prompt` with the brief. The commands used are `prompt`, `steer`, `follow_up` (steer fallback), `abort`, `get_state`, `get_last_assistant_text`, and `extension_ui_response`.

| omp frame | Node effect |
| --- | --- |
| `agent_start` | `turn++` (durable) |
| `message_update` with `assistantMessageEvent.type == "text_delta"` | activity `Responding` |
| `message_end` with `message.role == "assistant"` | `UsageState.RecordRound(input, output, cacheRead, reported, generationMs)`; one request per assistant `message_end` |
| `tool_execution_start` | activity `Running <toolName>`; `edit`/`write` `args.path` appended to deduped `ChangedPaths`; `bash` `args.command` classified with the native test-evidence heuristic (`tools.CheckCommandEvidence`) and added to `TestEvidence` |
| `tool_execution_end` | activity `Thinking`; bash evidence entry updated with exit code/timeout/error from the result when available |
| `agent_end` | `get_state` query; `contextUsage.tokens`/`contextWindow` update `usage.contextTokens`/`contextWindow` when available |
| `auto_compaction_start` / `auto_compaction_end` | activity `Compacting` / `Thinking` |
| `extension_ui_request` | reply `extension_ui_response {id, cancelled:true}` (always deny); bounded redacted diagnostic log only |
| `notice` | bounded redacted diagnostic log only |
| `prompt_result` `completed` | `get_last_assistant_text` → 512 KiB-truncated result → terminal `idle`; any pending steer restarts a turn instead of finalizing |
| `prompt_result` `aborted` | terminal `cancelled` |
| `prompt_result` `error` | terminal `failed` with bounded redacted error |
| process exit before `prompt_result` | terminal `failed` `omp exited (code N)` |
| no `ready` within 60s | terminal `failed` |

All activity/status/usage/effect updates are persisted to the task JSONL through existing store operations. `WorkerSummary` remains stats/status-only; stderr (last 8 KiB captured, redacted) and extension/notice diagnostics are Node-side logs only and never enter public summaries.

Steers use the existing durable path (`SteerIdempotent`/`AcceptWorkerSteer`). The omp loop applies accepted steers immediately: an active omp run receives RPC `steer` (falling back to `follow_up` if refused); when omp is settled but the Worker is still running, a steer is sent as RPC `prompt` and starts a new turn. Abort sends RPC `abort`, waits up to `AbortGrace` for `prompt_result{status:"aborted"}`, then kills the process group and persists `cancelled`.

## Recovery semantics

- Startup recovery in `PlanWorkerRecovery` marks every `running` omp Worker `interrupted` with `"omp session interrupted by node restart; not resumed"` and deletes its context. An omp session is never resumed automatically (omp `--resume` would re-feed unrecorded tool calls); `runResume` is never entered for omp Workers.
- `queued` omp Workers start fresh on recovery.
- Graceful shutdown persists a running omp Worker as `interrupted` (`"node shutdown"`) and kills its process group; queued omp Workers stay queued to start fresh. Terminal Workers never revive.
- No API exposes the omp transcript, result text, stderr, or extension diagnostics.

## Security and limits

The omp subprocess inherits the desktop user's omp configuration. Its tool approval behavior is therefore whatever `tools.approvalMode` / approval policies the desktop config has; the omp default is `yolo`, which auto-approves read/write/exec tools and runs as the unsandboxed desktop user (shell, filesystem, network, MCP, skills, and extensions reachable by that user). `--no-ui` means extensions are headless and tool/extension dialogs that require approval have no interactive UI: unanswered prompts/dialogs are refused/cancelled unless the approval config (for example yolo) already allows the action. Node answers any `extension_ui_request` with `cancelled: true` and records only a bounded redacted diagnostic.

Fixed limits: 4 concurrent omp Workers (`config.MaxConcurrentOmpWorkers`), 16 global active Workers, 60s ready timeout, 1 MiB physical / 64 MiB reassembled RPC frames, 8 KiB stderr tail, 1,000-byte public error bound (redacted), and the existing 512 KiB result cap. omp manages its own context compaction; the native `agents.builtin.<tier>.contextThresholdPercent` setting does not apply to omp tiers (`agents.omp.*` rejects it as an unknown field), and `GET /v1/agents/omp-<tier>` reports `tools: []`, adds `contextWindow` when the resolved model's limit is known, and never reports `contextThresholdPercent`. Node provider keys are plaintext in `config.json` by design but are excluded from the omp child environment; task JSONL, omp session files under `<dataDir>/omp-sessions`, and logs remain trusted same-user host storage, not a sandbox.
