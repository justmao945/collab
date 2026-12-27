# Collab

Collab runs coding Worker tasks on an **Agent Node** host from a native Android **Collab** app.

- **Android app (`app/`)**: one native Kotlin/Jetpack Compose Collab with one timeline, plus **Node Config** for paired Agent Nodes. Collab supports Kimi K3.1 Pro through Kimi Code and DeepSeek V4.1 Flash through OpenCode Go over their fixed Chat Completions endpoints, with per-provider Director keys encrypted on the device. Scan the node's terminal QR code to pair, configure the node, create remote Workers, steer or abort them, and follow progress.
- **Agent Node (`node/`)**: the single Go binary `collab-node` with SQLite persistence. It owns managed Projects, Models, Profiles, provider API keys, pairing/devices, Workers, event/WebSocket replay, logs, and native in-process coding Workers. `collab-node serve` runs it as an independent background service; a separate `collab-node qr` command requests and prints a fresh pairing QR from the running Node. There is no browser console; Node Config lives in the Android app. The phone's Collab chat context and provider keys never leave the phone.

## Features

- One Collab and one timeline on Android; no WebView or conversation list.
- The composer keeps Apps on the left and Send on the right. Sending a new message while Collab is active cancels and cleans up the old Director turn before starting the new one. Thinking/replying/tool status follows the current assistant reply instead of occupying a separate working slot. Tasks retain their separate remote Worker steer/abort controls.
- Director model selection in **Settings → Agent**: **Kimi K3.1 Pro** (`kimi-code/k3.1-pro`) or **DeepSeek V4.1 Flash** (`opencode-go/deepseek-v4.1-flash`). Each provider has its own API key encrypted on the device, and in **Settings → Large models** you manage the keys for both providers.
- Director `web_search` and `fetch` route through the selected provider: Kimi Code's search/fetch services for Kimi, or the keyless public search/read stack for OpenCode Go.
- Director tool calls in one assistant message start concurrently and persist their results in the original call order before the next model round.
- Documents have no app destination or Director tools. Existing local document tables/data are preserved solely to avoid destructive cleanup; they are not a user-facing feature.
- Independent background Node: `collab-node serve` runs the foreground Node service, and `collab-node qr` requests and prints a fresh compact Unicode pairing QR from the already-running Node and exits. Closing the QR terminal or its window never affects the Node or its Workers. Scan it in Android to pair; per-device bearer tokens and token invalidation.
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

The node executes only the two allowlisted native provider/model pairs. Unknown Models fail visibly; there is no host agent binary dependency or production endpoint override. The phone's Director model context and provider keys are separate and never sent to the node.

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
./bin/collab-node serve
```

Optional `serve` flags:

```bash
./bin/collab-node serve \
  -dataDir ~/.local/share/collab \
  -listen 0.0.0.0:7443
# Optional on the very first start:
#   -publicOrigin http://192.168.1.20:7443
```

To print a pairing QR from the running Node, use a separate terminal or one-shot command:

```bash
./bin/collab-node qr
# Or target the same non-default data directory:
# ./bin/collab-node qr -dataDir ~/.local/share/collab
```

- `collab-node serve` runs the Agent Node foreground service inside that process. It creates/tightens the data directory to mode `0700`, opens the LAN device API listener, and binds a private local Unix control socket at `<dataDir>/control.sock` (mode `0600`). The Node and its Workers keep running independently of any QR terminal or window.
- `serve` never creates or prints a pairing QR on startup, and there is no TTY requirement, interactive Enter handler, or QR loop. Run `collab-node qr` whenever you need a code: it requests a fresh one-time pairing code from the already-running Node over `<dataDir>/control.sock`, prints the compact Unicode QR code, its expiry, and pairing instructions, then exits. No service restart is needed, and closing the QR terminal/window does not stop the Node or its Workers.
- Each `collab-node qr` request replaces the previous one-time pairing code, invalidating older codes. Scan the printed QR in the Android app to pair and open **Node Config**; the phone receives a device token once and the node stores only its SHA-256 hash. The QR payload is `{v,origin,code,name}` over a plaintext `http://` LAN origin and contains no device token or provider keys.
- The local control socket is accessible only to the current OS user, serves only `POST /pairing` to create fresh pairing QR data, and is not part of the LAN `/v1` API. Stale sockets from a crashed Node are safely replaced; a live Node's socket is never hijacked, and non-socket files are never removed.
- Defaults: `-dataDir` is `$XDG_DATA_HOME/collab` or `~/.local/share/collab`, and `-listen` is `0.0.0.0:7443`. `qr` accepts `-dataDir` with the same default. There is no separate config listener or LAN control endpoint.
- First start creates SQLite node settings with the host name, default limits, a LAN-reachable `http://` public origin (auto-derived from the LAN IPv4 address and listen port, or taken from `-publicOrigin`), and the built-in Models/Profiles.
- Later starts use the stored SQLite settings. `-publicOrigin` only bootstraps first-run settings; if it differs from the stored value it is ignored with a log note. Listener flags remain startup flags.
- **Public origin** is embedded in pairing QR codes and must match a node listener the phone can reach. Changing it in Node Config does not rebind listeners, and existing paired devices may need to re-pair if the origin or address changed.
- Provider API keys are configured only in Android Node Config and AES-GCM encrypted in SQLite with the random runtime key at `<dataDir>/credentials.key` (mode `0600`, not user configuration). Back up that key file with `collab.db` or saved credentials cannot be restored; saved keys are write-only and never returned or exposed.
- Check the binary version with `./bin/collab-node -version`.
- CLI commands are explicit: `collab-node serve`, `collab-node qr`, `collab-node -version`, and `collab-node help`. There is no implicit serve command or legacy flag alias.

### Run as a systemd service

Name the unit `collab-node.service` and execute `collab-node serve` directly so the Node process is the service's MainPID (no `foot`, terminal, or shell wrapper, and no `qr` command in the unit). Example:

```ini
[Unit]
Description=Collab Agent Node
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
ExecStart=/path/to/bin/collab-node serve -dataDir /home/you/.local/share/collab -listen 0.0.0.0:7443
Restart=on-failure

[Install]
WantedBy=default.target
```

Run `collab-node qr -dataDir /home/you/.local/share/collab` separately in a terminal to print a pairing QR; it does not stop or restart the service.

## Pairing and Android Node Config

1. Run `collab-node serve` as the Node service, then run `collab-node qr` in a terminal and scan the fresh pairing QR code it prints using the Android app. Closing the QR terminal or window does not affect the Node or its Workers.
2. In **Node Config** (**Settings → Agent Node**), manage **Projects** (existing absolute directories; delete refused while referenced by Workers), **Models** (full CRUD; no separate catalog), **Profiles** (create/edit/archive), **Provider keys** (Kimi Code `kimi-code` and opencode-go `opencode-go`; write-only and encrypted), and **Node Settings** (node name, public origin, and limits; runtime details read-only). **Devices** and **Logs** are read-only lists; **Workers** are managed in **Tasks**, not Node Config.
3. Limit changes are not all immediate: API request/Worker-count checks use new limits immediately, native read/tool limits apply to new Worker runs, pairing TTL changes apply to new codes, and retention limits prune on later event/log writes.
4. In the Android app, also choose the Director model and save the selected provider's API key in **Settings** (Kimi Code or OpenCode Go; both provider key cards are under **Settings → Large models**). Keys stay encrypted on the phone; Collab uses the fixed provider endpoints and never sends them to the node.

The Node API is `/v1/*` on the node listener, and live events use WebSocket at `ws://<origin-host>:<port>/v1/ws`. All `/v1/*` routes except `POST /v1/pair` require the paired device bearer token; the same token authenticates Node Config and device operations. Remote Workers continue when the phone disconnects or reconnects.

## Android app

```bash
./gradlew :app:testDebugUnitTest
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Collab supports Kimi K3.1 Pro (Kimi Code) and DeepSeek V4.1 Flash (OpenCode Go); each provider's API key is saved encrypted on the device. Android Room v6 uses `fallbackToDestructiveMigration`: an older app database is recreated on open, losing local chat, any legacy document data, and pairing. Release signing reads external properties from `$COLLAB_SIGNING_PROPERTIES` or `~/.local/share/collab/signing.properties`; never commit signing files or secrets.

## Trusted-LAN and execution security warning

**Collab is for a trusted private LAN only.** Pairing, Node Config, the device API, the QR payload, and WebSocket traffic are plaintext HTTP/WS with no transport encryption or certificate pinning. Anyone who can observe the LAN can read traffic, including device bearer tokens. Do not expose the node listener to the public internet, port-forward it, or use Collab on untrusted Wi-Fi. The local control socket (`<dataDir>/control.sock`, mode `0600` under a `0700` data directory) is accessible only to the current OS user and serves only fresh pairing QR data; never expose it as a network listener or add it to `/v1`.

File tools enforce the Worker's captured Project root with Go `os.Root`, bounded arguments/outputs, and atomic edits/writes. This is not an inode sandbox: hard links, concurrent host changes, and overlapping project roots are outside that containment, and there is no inter-Worker file lock. **Bash is not sandboxed**: it runs as the node OS user and can access absolute paths, the network, and anything that user can read or modify. Process-group timeout/abort kills normal children, but processes that create a new session or process group (for example via `setsid`) can survive and keep running after the tool returns; output waits are bounded so held pipes cannot hang the turn. Bash child environments are filtered so secrets are not inherited, but same-user processes may still inspect accessible host state. Only run Workers on trusted Projects for trusted users.

## Documentation

- [docs/node-api.md](docs/node-api.md) — exact Node HTTP/WebSocket API contract.
- [docs/architecture.md](docs/architecture.md) — components, storage, native Worker lifecycle, and security boundaries.
- [AGENTS.md](AGENTS.md) — concise contributor/agent invariants and commands.
