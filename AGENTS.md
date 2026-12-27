# AGENTS.md

## Layout and commands

- `app/` native Kotlin/Compose Android app (one Collab, Node Config, camera QR scan, encrypted Room/SQLCipher, allowlisted Director client). `node/` Go Agent Node (`cmd/collab-node`, SQLite store, in-process Worker runtime, `/v1` API, fake provider). `docs/` `node-api.md` + `architecture.md`. `Makefile` canonical Go targets. No browser console or separate UI build.

```bash
make build        # bin/collab-node
make test         # gofmt, vet, Go tests
make smoke && make vet && make gofmt
cd node && go test ./... && go vet ./...

./gradlew :app:testDebugUnitTest
./gradlew :app:assembleDebug
```

- Never make live billable provider calls in tests/checks; use deterministic fake provider/transports.
- Do not commit, push, or restart a live service unless the user explicitly asks.
- Keep every source file at or below 500 lines; split by responsibility/concern when a file grows past 500 lines.

## Product invariants

- Android is **one native Collab** with one timeline: no conversation list/chat management, WebView, or alternate agent modes.
- Director uses only fixed HTTPS endpoints for Kimi K3.1 Pro (`kimi-code/k3.1-pro`) or DeepSeek V4.1 Flash (`opencode-go/deepseek-v4.1-flash`), selected in Settings; `web_search`/`fetch` use that provider backend. Director keys are encrypted only on the phone and never sent to Node; Node stores no Director context/keys.
- Director tool calls in one message run concurrently and persist results in call order before the next round. Reasoning/tool fragments are attempt-local and never execute tools before a completed round.
- Composer has no stop action: non-blank drafts stay sendable while active; a new prompt cancels/joins old work before insertion/enqueueing. The functions panel sits above the composer without covering it. Pending/streaming/tool status belongs in the current assistant reply body, not beside the header mark; live text uses frame-paced reveal. Keep remote Worker steer/abort separate in Tasks.
- Tasks show a summary card, read-only Director plan (no manual add/toggle/delete UI), Active (queued/running) and Completed (5/page) cards in creation order. Empty sections hide; detail shows hero/agent cards, real metrics (Context used/window+percent, Elapsed, measured output tok/s, Tokens in/out, Cache hit, Requests; Web and Cost stay unavailable, never fabricated), expandable result, changed paths/test evidence, steer only while running, and abort only for active Workers. Child agents live under Settings → Agents, not Tasks.
- Settings has three entries: **Agents** (Director detail auto-saves model/effort/threshold, read-only prompt/tools disclosures, separate model picker; Child agents), **Models** (provider list → provider detail with save/remove, copy/clear/reveal, test connection, console link, and real rolling/weekly/monthly usage limits with reset/limited states instead of fixed endpoint/service info), and **Agent Node**. Provider keys load for editing only on provider routes and clear when leaving them.
- Local vs remote: Chat/Director model, effort, threshold, and provider keys are Android-local; Child-agent Profiles, Node Models, Projects, and Workers sync from the paired remote Agent Node (origin+deviceId owns the cache; Node switch/unpair clears stale caches; unpaired/sync-unavailable states are explicit). Worker detail resolves frozen snapshot IDs/names/effort first against synced remote caches, falling back to raw IDs and never substituting a local Director model/provider.
- Documents have no navigation route or Director tool; retain legacy local document storage only to avoid destructive cleanup. Transport retry is bounded and only before visible content; partial visible content and cancellation never retry.
- **Node Config lives only in Android** (**Settings → Agent Node**): Projects, Models, Profiles, Provider keys, Node Settings; Devices/Logs read-only. Workers live in Tasks. No browser console, SPA, or config listener.
- `collab-node serve` is the foreground systemd `collab-node.service` target (`ExecStart` runs `collab-node serve ...` directly, no wrapper or `qr`). It never prints a QR on startup and needs no TTY/Enter. `collab-node qr [-dataDir ...]` is a separate one-shot CLI client over the local control socket; closing it never affects Node or Workers.
- UI resources ship English and `zh-rCN`; docs/comments are English.

## Node and API invariants

- **Plaintext trusted-LAN HTTP only**: one listener (`-listen`, default `0.0.0.0:7443`) serving `/healthz`, `POST /v1/pair`, authenticated `/v1/*`, `/v1/ws`. No TLS/certs/pinning, config listener, browser console, account/login/session, API-key header, or config token. Auth = one-time pairing code + per-device Bearer token.
- Local Unix socket `<dataDir>/control.sock` (dir `0700`, socket `0600`, current user only) serves only `POST /pairing` (fresh code/QR via `Node.CreatePairingCode`); never expose tokens/keys. Refuse non-socket paths, never hijack live sockets, replace only stale crash sockets, bound `qr` timeout, remove the owned socket on graceful shutdown while stopping both listeners.
- All `/v1/*` except `POST /v1/pair` require `Authorization: Bearer <deviceToken>`; store tokens only as SHA-256 hashes. Pairing codes are one-time/in-memory; QR payload `{v,origin,code,name}`; `POST /v1/pair` returns `{deviceId,deviceToken,nodeName}`. Same token authenticates Node Config and device operations.
- SQLite `<dataDir>/collab.db` is the sole runtime config source (settings, Projects, Models, Profiles, encrypted provider keys, Workers, devices, events, logs, meta); no JSON config. `-publicOrigin` bootstraps first-run settings only; stored settings win. Listener flags stay startup-only.
- **Latest-only schema/protocol**: no legacy routes/flags/config files, SQLite migrations, Room migrations, or exported historical schemas. CLI only `serve`, `qr`, top-level `-version`/help; no implicit serve/aliases. Android Room is v7 with `fallbackToDestructiveMigration` (older DBs recreated, losing chat, legacy documents, pairing). Node current schema is `user_version = 2`; old schemas are rejected without auto-deleting; back up `collab.db` + `credentials.key` and re-pair as needed.
- Remote Node caches (Projects/Models/Profiles/Workers) are owned by the paired origin+deviceId; switching Nodes or unpairing clears stale caches, snapshot/event writes are rejected unless the current pairing owns them, and epoch/gap resets clear and resync. Unpaired flows expose no remote cached data.
- API surface: `GET/PUT /v1/node`; CRUD `/v1/projects` and `/v1/models` (no catalog endpoint); `/v1/profiles`; `GET /v1/providers` + `PUT/DELETE /v1/providers/{id}/key`; `/v1/devices`; `/v1/logs`; `/v1/pair`, `/v1/projects/read`, `/v1/workers` (list/get/create/steer/abort), `/v1/events`, `/v1/ws`. Node fields exactly `{nodeName,version,listen,publicOrigin,dataDir,startedAt,epoch,headSeq,revision,projects,models,limits}`; Project/Model sync uses full `ProjectDetail`/`NodeModel` shapes.
- Shapes: Project `id,name,root,maxWorkers,revision`; Model `alias,name,provider,modelId,efforts,defaultEffort,revision`; Profile `id,slug,name,intendedUse,prompt,modelAlias,effort,revision,archived`. Do not add `toolPolicy`, `read_only`, `read_write`, `allowWrite`, `maxToolPolicy`, `defaultProfileId`, `defaultProjectId`, or similar routing/write-policy fields.
- Built-ins seeded once (`meta.builtin_defaults_v1`): Models `deepseek-v4.1-flash` and `k3.1-pro` (default effort `max`); Profiles `task` (DeepSeek V4.1 Flash) and `designer` (Kimi K3.1 Pro), effort `max`. Never overwrite later edits or recreate deleted/archived built-ins.
- Worker creation requires explicit `projectId`/`profileId`. Execute only allowlisted `opencode-go/deepseek-v4.1-flash` and `kimi-code/k3.1-pro` using keys from Android Node Config `/v1/providers`; no arbitrary production endpoints, silent model substitution, or production base-URL override.
- Fixed toolset `read,list,glob,grep,edit,write,bash`. File tools use Go `os.Root` containment; bash is unsandboxed node-user execution and must stay documented honestly. No tool-policy/routing/write-permission fields.
- Workers snapshot Profile prompt/model/name/provider/modelId/effort/revision and the allowlisted context window; later edits affect only new Workers. Keep creation order; refuse Project deletion while Workers reference it and Model deletion while Profiles/Workers reference it.
- Steer is durable only while running; inject in order at safe boundaries after complete tool batches, marked by `applied` events; never kills active tools. Abort cancels provider/tools/process group and discards unapplied steers. Bash group cancellation is unreliable for detached/`setsid` descendants; pipe waits stay bounded. Restart marks active Workers `interrupted` (never replayed). Events are durably ordered with epoch/gap snapshot resets.
- Provider keys only via Android Node Config (`PUT/DELETE /v1/providers/{id}/key`, PUT body `{apiKey}`), AES-GCM ciphertext in SQLite with random `<dataDir>/credentials.key` (`0600`, not config); no env/config credentials or `source` field. Provider object only `{id,name,configured}`. Backup needs `credentials.key`. Keys are write-only, never returned/logged/QR/events/API; raw values redacted from surfaced errors and excluded from bash env. Same-user host access is trusted; not a credential sandbox. Provider detail usage limits use only the Android-saved Director key against fixed allowlisted HTTPS usage endpoints; redirects are refused, errors sanitized, and usage values are never fabricated.
- `/v1/projects/read` confines reads to Project roots (no absolute/traversal/symlink escape, UTF-8 text only, capped/paginated), separate from Worker tools. File tools are root-contained but not inode-isolated; bash is unconfined; no inter-Worker file lock.

## Verification and hygiene

- Keep API/QR/sync/UI regression coverage in Android tests (`NodeContractTest`, `UiStateLogicTest`, `NodeConfigUiTest`, etc.) and run `./gradlew :app:testDebugUnitTest` after app/Node Config changes. Never add browser console assets/UI build.
- Keep secrets, signing files, runtime DBs, `credentials.key`, and local provider credentials out of the repo. Keep README/docs/contracts/comments consistent with code.
