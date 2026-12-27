# Collab

Collab runs coding Worker tasks on an **Agent Node** host from a native Android **Collab** app.

- **Android app (`app/`)** — native Kotlin/Jetpack Compose, one Collab and one timeline, plus Node Config for paired nodes. The Director uses Kimi K3.1 Pro (`kimi-code/k3.1-pro`) through Kimi Code or DeepSeek V4.1 Flash (`opencode-go/deepseek-v4.1-flash`) through OpenCode Go over HTTPS; provider keys stay encrypted on the phone.
- **Agent Node (`node/`)** — single Go binary `collab-node` with SQLite persistence, authenticated `/v1` API, WebSocket replay, and native in-process coding Workers. No browser console; Node Config lives in the Android app.

## Features

- One timeline with a composer whose Apps panel opens above the input. Thinking/replying/tool status appears in the current assistant reply body; live text uses frame-paced reveal.
- **Tasks**: summary card, read-only Director plan, Active (queued/running) and Completed sections (5/page) in creation order, and compact Worker cards. Detail pages show hero/agent cards, real metrics (Context used/window+percent, Elapsed, measured output tok/s, Tokens in/out, Cache hit, Requests; Web and Cost stay unavailable, never fabricated), expandable results, changed paths, test evidence, steer only while running, and abort for active Workers.
- **Settings**: Craft-style hierarchy with **Agents** (Director detail with auto-saved model/effort/context threshold, prompt/tools disclosures, separate model picker; Child agents), **Models** (provider list → provider detail with save/remove, copy/clear/reveal, test connection, console link, and real rolling/weekly/monthly usage limits with reset/limited states instead of fixed endpoint/service info), and **Agent Node** (Projects, Models, Profiles, Provider keys, Node Settings; read-only Devices and Logs). Child-agent Profiles, Node Models, and Projects are remote data synced from the paired Agent Node; local Chat/Director settings and keys remain separate on Android, with explicit unpaired/sync-unavailable states.
- Director tool calls in one message run concurrently and persist results in call order; `web_search`/`fetch` use the selected provider backend. Bounded retries occur only before visible content.
- Remote caches are owned by the paired origin+deviceId; switching Nodes or unpairing clears stale cached Projects/Models/Profiles/Workers. Worker detail matches the frozen snapshot's IDs/names/effort first against synced remote caches, falling back to raw IDs and never substituting a local Director model/provider.
- Native Workers run in-process with fixed tools `read`, `list`, `glob`, `grep`, `edit`, `write`, `bash`, immutable Profile prompt/model/effort snapshots, durable steer at safe boundaries, abort, durable context/restart recovery, and durable event replay.
- Built-ins seeded once: Models `deepseek-v4.1-flash` and `k3.1-pro` (effort `max`); Profiles `task` (DeepSeek V4.1 Flash) and `designer` (Kimi K3.1 Pro), effort `max`.
- All runtime config and state live in SQLite (`<dataDir>/collab.db`); provider keys are AES-GCM ciphertext keyed by `<dataDir>/credentials.key` (mode `0600`), while Worker context/message/tool-ledger recovery state is plaintext in the DB/WAL under the `0700` dataDir trust boundary. Android Room is v7 (`fallbackToDestructiveMigration` still recreates older local DBs, losing local chat, legacy documents, and pairing); Node SQLite schema marker is `user_version = 3` and older schemas (including v2) are rejected without deleting or migrating the DB. Older Node schemas require a fresh dataDir, re-pairing, and re-configuration; there are no migrations, legacy routes/flags/config files, or compatibility fallbacks. Back up `collab.db` and `credentials.key` before upgrading; backups include plaintext Worker context/tool output.
- Documents have no app destination, UI route, or Director tool; legacy local document entities/data remain only to avoid destructive cleanup.

## Requirements

- Go 1.26+ for the Agent Node (`node/go.mod`).
- JDK 17 and the Android SDK for the app (`app/build.gradle.kts`, Gradle wrapper included).

Only the two allowlisted provider/model pairs above execute. There is no host agent binary, production base-URL override, or browser UI.

## Build and test

```bash
make build        # -> bin/collab-node
make test         # gofmt, vet, and Go tests
make smoke        # deterministic fake-provider smoke test
cd node && go test ./... && go vet ./...

./gradlew :app:testDebugUnitTest
./gradlew :app:assembleDebug   # adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Tests use the deterministic fake provider and fake transports; never run live billable provider calls. Release signing reads external properties from `$COLLAB_SIGNING_PROPERTIES` or `~/.local/share/collab/signing.properties`; never commit signing files or secrets.

## Run the Agent Node

```bash
./bin/collab-node serve
# optional: -dataDir ~/.local/share/collab -listen 0.0.0.0:7443
# first run only: -publicOrigin http://192.168.1.20:7443

./bin/collab-node qr   # separate one-shot command; prints a fresh QR and exits
./bin/collab-node -version
```

- `serve` defaults: `-dataDir` = `$XDG_DATA_HOME/collab` or `~/.local/share/collab`; `-listen` = `0.0.0.0:7443`. It runs as a foreground service, binds a current-user-only Unix control socket at `<dataDir>/control.sock` (mode `0600`, data dir `0700`), and never prints a QR or waits for a TTY/Enter.
- `qr` asks the running Node over that socket for a fresh one-time pairing code, prints the compact Unicode QR, expiry, and instructions, then exits. Each request invalidates the previous code; closing the QR terminal never affects the Node or Workers. Scan the QR in Android to pair and open **Settings → Agent Node**.
- `-publicOrigin` only bootstraps first-run settings. Stored SQLite settings win later; changing public origin does not rebind listeners. Restarting Node reconciles durable Worker context: queued Workers start normally, resumable running Workers continue from persisted context without duplicating completed tool effects, and uncommitted mutating-tool outcomes become `interrupted` with an explicit unknown-side-effects error instead of being replayed.
- Systemd: name the unit `collab-node.service` and set `ExecStart=/path/to/bin/collab-node serve ...` directly (no shell/terminal wrapper, no `qr`). Run `collab-node qr -dataDir ...` separately when a QR is needed.

## Security

**Trusted private LAN only.** Pairing, Node Config, API, QR origin, and WebSocket traffic use plaintext HTTP/WS with no TLS or certificate pinning; anyone on the LAN can read traffic and bearer tokens. Never expose the listener publicly. The local control socket exposes only fresh pairing data and stays private to the current OS user.

File tools are contained to the Worker's captured Project root via Go `os.Root` (name-resolution containment, not inode isolation; no inter-Worker lock). **Bash is not sandboxed**: it runs as the Node OS user and can access absolute paths, the network, and anything that user can read or modify. Process-group timeout/abort does not reliably kill descendants that create a new session/process group (`setsid`), though pipe waits are bounded. Provider keys are write-only and redacted from errors/logs; backup needs `credentials.key`. Same-user host access is trusted, not a credential sandbox.

## Documentation

- [docs/node-api.md](docs/node-api.md) — exact Node HTTP/WebSocket and local control contract.
- [docs/architecture.md](docs/architecture.md) — components, persistence, Worker lifecycle, and security boundaries.
- [AGENTS.md](AGENTS.md) — contributor/agent invariants and commands.
