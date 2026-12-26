# Collab

Collab lets you run coding Worker tasks on a server host from a native Android **Super Agent** app.

- **Android app (`app/`)**: one native Kotlin/Jetpack Compose Super Agent with one timeline. The Super Agent uses Kimi K3.1 Pro through fixed Kimi Code endpoints and stores its Kimi Code API key encrypted on the device. It pairs with a Collab server by scanning a QR code, creates remote Workers, steers or aborts them, and follows task progress and results.
- **Server (`server/`)**: a single Go binary with an embedded React/TypeScript Admin UI and SQLite persistence. It owns managed Projects, a non-secret Model catalog, Profiles, pairing/devices, Workers, event/WebSocket replay, logs, and native in-process coding Workers. The phone's Super Agent chat context and Kimi Code API key never leave the phone.

## Features

- One Super Agent and one timeline on Android; no conversation list and no embedded WebView.
- QR pairing over the LAN, per-device bearer tokens, device revoke/disconnect, and token invalidation.
- Native Workers run in the server process with a single-threaded model/tool loop and the fixed coding tools `read`, `list`, `glob`, `grep`, `edit`, `write`, and `bash` inside the selected Project root.
- Durable native steer at safe model boundaries, separate abort (cancels the provider request, tools, and bash process group), durable events and WebSocket replay, and visible failures.
- Immutable Worker snapshots of the Profile prompt, model, and effort; Profile edits apply only to new Workers.
- Built-in Profiles and Models seeded once: `task` (**General Worker**, DeepSeek V4.1 Flash) and `designer` (**Designer**, Kimi K3.1 Pro with effort `high`).
- Local Admin UI with no login: manage Projects, Models, Profiles, Settings, pairing and devices, Workers, and logs.
- All runtime configuration lives in SQLite (`dataDir/collab.db`): settings, Projects, Models, and Profiles. No `server.json` or other runtime config file is required.
- Built-in Model catalog is non-secret metadata only. Server-side provider credentials come only from server environment variables.

## Requirements

- **Go 1.26+** for the server (`server/go.mod`).
- **Node.js 20+ and npm** for the Admin UI build (`web/package.json`).
- **JDK 17 and Android SDK** for the Android app (`app/build.gradle.kts`, Gradle wrapper included).
- Server provider credentials for real Worker execution (never stored by the server):
  - `COLLAB_OPENCODE_GO_API_KEY` for `opencode-go` / `deepseek-v4.1-flash`
  - `COLLAB_KIMI_CODE_API_KEY` for `kimi-code` / `k3.1-pro`

The server executes only the two allowlisted native provider/model pairs. Unknown catalog providers/models fail visibly; there is no host agent binary dependency or production endpoint override. The phone's Kimi key is separate and never sent to the server.

## Build and test

From the repository root:

```bash
# Rebuild Admin UI and the single Go binary -> bin/collab-server
make build

# Web tests + production web build, then gofmt, go vet, and all Go tests
make test

# Single-binary smoke test with the compile-time deterministic fake provider
make smoke
```

Direct equivalents:

```bash
cd web
npm ci --no-audit --no-fund
npm test
npm run build

cd ../server
gofmt -l .
go vet ./...
go test ./...
go build -o ../bin/collab-server ./cmd/collab-server
```

The web build writes embedded Admin assets to `server/internal/webassets/dist`. The smoke/fixture binaries use the test-only `collabtestprovider` build tag to inject a deterministic fake `provider.Streamer`; production builds never include it.

## Run the server

```bash
export COLLAB_OPENCODE_GO_API_KEY="..."   # only if OpenCode Go models will run
export COLLAB_KIMI_CODE_API_KEY="..."     # only if Kimi Code models will run
./bin/collab-server \
  -dataDir ~/.local/share/collab \
  -listen 0.0.0.0:7443 \
  -adminListen 127.0.0.1:8080
# Optional on the very first start:
#   -publicOrigin http://192.168.1.20:7443
```

- Defaults: `-dataDir` is `$XDG_DATA_HOME/collab` or `~/.local/share/collab`, device listen is `0.0.0.0:7443`, and Admin listen is `127.0.0.1:8080`. `-adminListen` must be a numeric loopback address.
- First start creates SQLite settings with the host name, default limits, a LAN-reachable `http://` public origin (auto-derived from the LAN IPv4 address and listen port, or taken from `-publicOrigin`), and the built-in Models/Profiles.
- Later starts use the stored SQLite settings. `-publicOrigin` only bootstraps first-run settings; if it differs from the stored value it is ignored with a log note. Listener flags remain startup flags.
- Check the binary version with `./bin/collab-server -version`.

## Admin and pairing

1. Open the Admin UI at **http://127.0.0.1:8080**. It is loopback-only and has no password, login, or admin token.
2. In **Projects & Models**, create/edit/delete Projects and Models. Project roots must be existing absolute directories; deleting a Project referenced by Workers or a Model referenced by Profiles/Workers is refused.
3. In **Profiles**, create, edit, or archive Profiles. Admin profile edits never change stored prompts: prompts are displayed read-only and preserved by Admin saves. Existing Workers keep their snapshotted prompt, model, and effort.
4. In **Settings & Logs**, edit the server name, plaintext `http://` public origin, and limits, and review redacted logs.
5. In **Pairing & Devices**, generate a one-time pairing code (default lifetime 300 seconds) and show its QR code. The QR contains only the LAN `http://` origin, the one-time code, and the server name.
6. In the Android app, save your Kimi Code API key in Settings and scan the QR code. The phone receives a device token once; the server stores only its SHA-256 hash.

The device API is `/v1/*` on the device listener, and live events use WebSocket at `ws://<origin-host>:<port>/v1/ws`. Remote Workers continue when the phone disconnects or reconnects.

## Android app

```bash
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

The Super Agent is fixed to Kimi K3.1 Pro; its Kimi Code API key is saved encrypted on the device. Release signing reads external properties from `$COLLAB_SIGNING_PROPERTIES` or `~/.local/share/collab/signing.properties`; never commit signing files or secrets.

## Trusted-LAN and execution security warning

**Collab is for a trusted private LAN only.** Device pairing, the device API, the QR payload, and WebSocket traffic are plaintext HTTP/WS with no transport encryption or certificate pinning. Anyone who can observe the LAN can read traffic, including device bearer tokens. Do not expose the device listener to the public internet, port-forward it, or use Collab on untrusted Wi-Fi. The Admin listener is restricted to loopback; expose it only on the local machine.

File tools enforce the Worker's captured Project root with Go `os.Root`, bounded arguments/outputs, and atomic edits/writes. This is not an inode sandbox: hard links, concurrent host changes, and overlapping project roots are outside that containment, and there is no inter-Worker file lock. **Bash is not sandboxed**: it runs as the server OS user and can access absolute paths, the network, and anything that user can read or modify. Process-group timeout/abort kills normal children, but processes that create a new session or process group (for example via `setsid`) can survive and keep running after the tool returns; output waits are bounded so held pipes cannot hang the turn. Bash child environments are filtered so server provider keys are not inherited, but same-user processes may still inspect accessible host state. Only run Workers on trusted Projects for trusted users.

## Documentation

- [docs/server-api.md](docs/server-api.md) — exact device and Admin HTTP/WebSocket API contract.
- [docs/architecture.md](docs/architecture.md) — components, storage, native Worker lifecycle, and security boundaries.
- [AGENTS.md](AGENTS.md) — concise contributor/agent invariants and commands.
