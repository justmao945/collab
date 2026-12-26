# Collab

Collab runs coding Worker tasks on an **Agent Node** host from a native Android **Super Agent** app.

- **Android app (`app/`)**: one native Kotlin/Jetpack Compose Super Agent with one timeline, plus **Node Config** for paired Agent Nodes. The Super Agent uses Kimi K3.1 Pro through fixed Kimi Code endpoints and keeps its Director Kimi Code key encrypted on the device. Scan the node's terminal QR code to pair, configure the node, create remote Workers, steer or abort them, and follow progress.
- **Agent Node (`node/`)**: the single Go binary `collab-node` with SQLite persistence. It owns managed Projects, Models, Profiles, provider API keys, pairing/devices, Workers, event/WebSocket replay, logs, and native in-process coding Workers. It prints a pairing QR code in the terminal on startup. There is no browser console; Node Config lives in the Android app. The phone's Super Agent chat context and Kimi Code key never leave the phone.

## Features

- One Super Agent and one timeline on Android; no WebView or conversation list.
- One-command startup: `./bin/collab-node` prints a compact Unicode pairing QR code in the terminal (in a TTY, Enter prints a fresh code without restarting Workers); scan it in Android to pair. Per-device bearer tokens and token invalidation.
- Android **Node Config**: manage Projects, Models, Profiles, Provider keys, and Node Settings over the authenticated `/v1` API; Devices and Logs are read-only lists. Workers are managed in Tasks.
- Native Workers run in the node process with a single-threaded model/tool loop and the fixed coding tools `read`, `list`, `glob`, `grep`, `edit`, `write`, and `bash` inside the selected Project root.
- Durable native steer at safe model boundaries, separate abort (cancels the provider request, tools, and bash process group), durable events and WebSocket replay, and visible failures.
- Immutable Worker snapshots of the Profile prompt, model, and effort; Profile edits apply only to new Workers.
- Built-in Profiles and Models seeded once: `task` (**General Worker**, DeepSeek V4.1 Flash, effort `max`) and `designer` (**Designer**, Kimi K3.1 Pro, effort `max`).
- Provider API keys for Kimi Code and opencode-go are configured only through Android Node Config (`/v1/providers`), saved write-only, and never returned or exposed. They are AES-GCM encrypted in SQLite with the random runtime key at `<dataDir>/credentials.key` (mode `0600`, not user configuration); there are no environment-variable or config-file provider credentials.
- All runtime configuration lives in SQLite (`<dataDir>/collab.db`): node settings, Projects, Models, Profiles, and encrypted provider credentials. No JSON runtime config file is required.
- Current-only protocol and schema: there are no legacy routes, flags, config files, or database migrations. The Agent Node rejects unsupported old SQLite schemas and never automatically deletes its database; back up `<dataDir>/collab.db` and `<dataDir>/credentials.key` before upgrading and re-pair if needed.

## Requirements

- **Go 1.26+** for the Agent Node (`node/go.mod`).
- **JDK 17 and Android SDK** for the Android app (`app/build.gradle.kts`, Gradle wrapper included).

The node executes only the two allowlisted native provider/model pairs. Unknown Models fail visibly; there is no host agent binary dependency or production endpoint override. The phone's Director Kimi key is separate and never sent to the node.

## Build and test

From the repository root:

```bash
# Build the single Agent Node binary -> bin/collab-node
make build

# Go format/vet and tests
make test

# Single-binary smoke test with the compile-time deterministic fake provider
make smoke
```

Direct equivalents:

```bash
cd node
gofmt -l .
go vet ./...
go test ./...
go build -o ../bin/collab-node ./cmd/collab-node
```

The smoke/fixture binaries use a test-only deterministic fake provider; production builds never include it. No automated test makes live provider/model calls.

## Run the Agent Node

```bash
make build
./bin/collab-node
```

Optional flags:

```bash
./bin/collab-node \
  -dataDir ~/.local/share/collab \
  -listen 0.0.0.0:7443
# Optional on the very first start:
#   -publicOrigin http://192.168.1.20:7443
```

- On startup `collab-node` prints a compact Unicode terminal QR code, its expiry, and pairing instructions to stdout. When stdin is a TTY, press Enter to print a fresh QR code (replacing the previous one-time code) without restarting Workers; non-interactive runs print the QR once. Scan it in the Android app to pair and open **Node Config**; the phone receives a device token once and the node stores only its SHA-256 hash. The QR payload is `{v,origin,code,name}` over a plaintext `http://` LAN origin and contains no device token or provider keys.
- Defaults: `-dataDir` is `$XDG_DATA_HOME/collab` or `~/.local/share/collab`, and `-listen` is `0.0.0.0:7443`. There is no separate config listener.
- First start creates SQLite node settings with the host name, default limits, a LAN-reachable `http://` public origin (auto-derived from the LAN IPv4 address and listen port, or taken from `-publicOrigin`), and the built-in Models/Profiles.
- Later starts use the stored SQLite settings. `-publicOrigin` only bootstraps first-run settings; if it differs from the stored value it is ignored with a log note. Listener flags remain startup flags.
- **Public origin** is embedded in pairing QR codes and must match a node listener the phone can reach. Changing it in Node Config does not rebind listeners, and existing paired devices may need to re-pair if the origin or address changed.
- Provider API keys are configured only in Android Node Config and AES-GCM encrypted in SQLite with the random runtime key at `<dataDir>/credentials.key` (mode `0600`, not user configuration). Back up that key file with `collab.db` or saved credentials cannot be restored; saved keys are write-only and never returned or exposed.
- Check the binary version with `./bin/collab-node -version`.
- If you run the Agent Node as a systemd unit, name it `collab-node.service`.

## Pairing and Android Node Config

1. Start `collab-node` with one command and scan the pairing QR code printed in the terminal using the Android app.
2. In **Node Config** (**Settings → Agent Node**), manage **Projects** (existing absolute directories; delete refused while referenced by Workers), **Models** (full CRUD; no separate catalog), **Profiles** (create/edit/archive), **Provider keys** (Kimi Code `kimi-code` and opencode-go `opencode-go`; write-only and encrypted), and **Node Settings** (node name, public origin, and limits; runtime details read-only). **Devices** and **Logs** are read-only lists; **Workers** are managed in **Tasks**, not Node Config.
3. Limit changes are not all immediate: API request/Worker-count checks use new limits immediately, native read/tool limits apply to new Worker runs, pairing TTL changes apply to new codes, and retention limits prune on later event/log writes.
4. In the Android app, also save your Director Kimi Code API key in Settings. That key stays on the phone; the Super Agent uses fixed Kimi Code endpoints and never sends it to the node.

The Node API is `/v1/*` on the node listener, and live events use WebSocket at `ws://<origin-host>:<port>/v1/ws`. All `/v1/*` routes except `POST /v1/pair` require the paired device bearer token; the same token authenticates Node Config and device operations. Remote Workers continue when the phone disconnects or reconnects.

## Android app

```bash
./gradlew :app:testDebugUnitTest
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

The Super Agent is fixed to Kimi K3.1 Pro; its Kimi Code API key is saved encrypted on the device. Android Room v6 uses `fallbackToDestructiveMigration`: an older app database is recreated on open, losing local chat, documents, and pairing. Release signing reads external properties from `$COLLAB_SIGNING_PROPERTIES` or `~/.local/share/collab/signing.properties`; never commit signing files or secrets.

## Trusted-LAN and execution security warning

**Collab is for a trusted private LAN only.** Pairing, Node Config, the device API, the QR payload, and WebSocket traffic are plaintext HTTP/WS with no transport encryption or certificate pinning. Anyone who can observe the LAN can read traffic, including device bearer tokens. Do not expose the node listener to the public internet, port-forward it, or use Collab on untrusted Wi-Fi.

File tools enforce the Worker's captured Project root with Go `os.Root`, bounded arguments/outputs, and atomic edits/writes. This is not an inode sandbox: hard links, concurrent host changes, and overlapping project roots are outside that containment, and there is no inter-Worker file lock. **Bash is not sandboxed**: it runs as the node OS user and can access absolute paths, the network, and anything that user can read or modify. Process-group timeout/abort kills normal children, but processes that create a new session or process group (for example via `setsid`) can survive and keep running after the tool returns; output waits are bounded so held pipes cannot hang the turn. Bash child environments are filtered so secrets are not inherited, but same-user processes may still inspect accessible host state. Only run Workers on trusted Projects for trusted users.

## Documentation

- [docs/node-api.md](docs/node-api.md) — exact Node HTTP/WebSocket API contract.
- [docs/architecture.md](docs/architecture.md) — components, storage, native Worker lifecycle, and security boundaries.
- [AGENTS.md](AGENTS.md) — concise contributor/agent invariants and commands.
