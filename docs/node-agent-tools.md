# Node Native Agent Tools and Loop Contract

This document records the native Agent Node loop/tool enhancements. `docs/node-api.md` remains the authoritative route/DTO contract; this file covers the additions owned by the tools/provider/context work.

## Provider retries and failure classes

- `internal/provider/http.go` retries a single model round on HTTP 429, HTTP 5xx, network/connection errors, and a stream stall before the first output fragment.
- Fixed internal limits (not configurable): exponential backoff seeded at 2 s, ×2 per attempt, bounded jitter, at most 5 attempts, at most 90 s total, honoring `Retry-After` (seconds or HTTP date, capped at 60 s, zero honored as immediate).
- No retry occurs after any output fragment was emitted or once assistant content/tool calls have been persisted in the Worker checkpoint (`Request.DisableRetry`).
- Final provider errors carry a bounded failure class (`rate_limited`, `server_error`, `network`, plus `auth`, `invalid_request`, `redirect`, `protocol`) both in the error text (`[... ]`) and in the Worker `failureClass` stat.

## Native tools

Added/updated schemas (all returned by `tools.Definitions()`; workers receive web schemas only when configured):

- `todo({action:"read|write", items?:[{content,status}]})` — reads or replaces the Worker's todo list. `action` is required (`read`/`write`); `write` requires `items` (≤50) with status `pending`, `in_progress`, or `completed` and content ≤200 characters; `read` returns the current items plus counts (`pending`/`inProgress`/`completed`/`total`) and `current` (first in-progress else pending). The registry seeds its current list from the Worker record in `setupRuntime`/`runResume` and updates it on write; reads do not set `TodosWrite`. Persisted in the task JSONL as the tool result and on the Worker record as `todos`. It is a sequential barrier (not read-only) and an idempotent barrier: a running `todo` may be safely replayed after a crash (`model.IsIdempotentBarrierTool` is the single source of truth).
- `edit` — existing single edit (`old_string`/`new_string`/`replace_all`) OR `edits:[{oldText,newText}]`, applied all-or-nothing to one file; every `oldText` must match exactly once and writes remain atomic. Mixing both forms or empty edits is rejected.
- `rename({path,newPath})` — rename/move within `os.Root`; refuses `.git` paths, symlinks, existing destinations; parent directory fsync failure reports an unknown mutation.
- `delete({path})` — delete a file or empty directory within `os.Root`; refuses `.git` paths, non-empty directories, and escapes; fsync failure reports unknown mutation.
- `glob` / `grep` — honor `.gitignore` by default (root and nested files, `!` negation, trailing-slash directory patterns, anchored patterns with `/`, last-match-wins; `.git` always skipped). `respectGitignore:false` opts out. Output bounds are unchanged.
- `read` — image extensions `.png/.jpg/.jpeg/.webp/.gif` ≤5 MB are returned as image content when the model has `Vision` (downscaled to ≤1568 px longest side and re-encoded JPEG/PNG ≤1.5 MiB using `golang.org/x/image/draw`); otherwise a bounded text note is returned. Other binaries keep the existing failure behavior. Only a placeholder `{type:"image_ref",path,sha256}` is persisted in the task JSONL; base64 bytes are never persisted or logged. On subsequent/resumed requests the frozen root is re-read and verified by SHA-256, or replaced with a bounded `image unavailable on resume` note. A provider 4xx image rejection retries once without images and sets `imagesDropped`.
- `web_fetch({url,maxBytes?})` — https only (http loopback allowed), 15 s timeout, ≤256 KiB download, no redirects to non-https, script/style/comment stripping, extracted text ≤32 KiB, bounded errors.
- `web_search({query,maxResults?})` — ≤10 results, `{title,url,snippet≤300}`. Providers: Brave REST, Tavily REST, or SearXNG JSON. Missing search configuration exposes no `web_search` tool. Both web tools are read-only for scheduling and share a fixed per-Worker cap of 20 fetch/search calls.

## Web configuration (`config.json`)

Optional strict desktop-authored block; absent is valid, old configs remain valid, and bootstrap never writes it. Unknown fields are rejected.

```json
{
  "web": {
    "search": {
      "provider": "brave",
      "apiKey": "${BRAVE_API_KEY}",
      "endpoint": ""
    },
    "fetch": { "enabled": true }
  }
}
```

- `search.provider` must be `brave`, `tavily`, or `searxng`.
- `search.apiKey` is plaintext or `${VAR}` (resolved at Worker setup); Brave/Tavily require it. It is never logged or passed to bash/omp/MCP child environments.
- `search.endpoint` is the SearXNG base URL (required for `searxng`; optional override for Brave/Tavily in tests). It must be https, or http only for loopback.
- `fetch.enabled` enables `web_fetch`.

## Context and token budget

- `modelContext` calibrates chars/token from reported prompt usage after each provider response, clamped to `[2.0, 6.0]` (seed `3.0`).
- Compaction at the existing fixed threshold produces a structured `<context-digest>` preserving changed paths, todo state, key decisions, the last tool results' first 2 KiB, and carried-forward conversation.
- Before request insertion, tool results older than the last three assistant rounds that exceed 16 KiB are replaced by their first 2 KiB plus `[older result truncated]` (persisted at the model boundary).
- The existing one-shot context-overflow recovery remains.

## Worker stats and prices

`WorkerSummary` adds stats-only fields (never text/output):

- `toolLatencyMs: {p50,max}` from a bounded window (256) of measured tool call durations.
- `retries` (provider retries performed), `failureClass`, `imagesDropped`.
- `costUsd` computed from the code-owned USD-per-1M price table in `internal/provider/prices.go` (`input`, `output`, `cache` rates; 0 when the model is unknown).
- `todoCounts: {pending,inProgress,completed}` and `currentTodo` (first in-progress item, else first pending, ≤120 characters).

`GET /v1/agents/{id}` tool descriptions come from the updated tool schemas (including the new tools).

## Vision catalog evidence

- Kimi K3.1 Pro (`kimi-code/k3.1-pro`): `Vision: true` per the Kimi Code gateway model documentation that K3.1 Pro accepts image input parts.
- DeepSeek V4.1 Flash (`opencode-go/deepseek-v4.1-flash`): `Vision: false` — the provider model listing documents a text-only coding model with no image input.
- Kimi K3.2 Flash (`kimi-code/k3.2-flash`): `Vision: false` — image support is not documented for this model, so the catalog stays conservative.

## Design notes / deviations

- Image bytes are hydrated into `provider.Message.Images` at request time in `provider_round.go`; persisted context keeps only the placeholder so task JSONL stays bounded and resumable.
- `web.search.endpoint` is accepted as an optional base-URL override for Brave/Tavily too (empty default uses fixed provider endpoints) to keep the providers testable with local `httptest` servers.
- `GET /v1/agents/{id}` lists the full code-owned tool catalog; the runtime Worker request filters out unconfigured web tools.
