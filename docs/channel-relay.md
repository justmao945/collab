# Collab Sealed Channel and Public Relay v1

Latest-only transport for the Android app and `collab-node`. The plaintext LAN
HTTP `/v1` transport is gone: the app talks to the Node over an end-to-end
AES-256-GCM WebSocket channel with no TLS anywhere (`ws://`). A content-blind
`collab-relay` binary lets a Node behind NAT accept the same channel from the
public internet without exposing its LAN listener.

This document is the exact protocol implemented by `node/internal/channel`,
`node/internal/relay`, `node/internal/relayclient`, and
`node/cmd/collab-relay`.

## Keys and files

- **Channel key**: 32 random bytes in `<dataDir>/channel.json`
  (`0600`, Node-managed): `{"version":1,"key":"<32 bytes b64>"}`.
  - Created atomically by `qr` or `serve` when missing (temp file + fsync +
    link/create + dir fsync); never rewritten once present.
  - Strictly validated when present: regular file, current-user owner `0600`,
    bounded size, exact keys `version`/`key`, no trailing data, version `1`,
    canonical standard base64 of exactly 32 bytes. Invalid files fail closed.
  - If `channel.json` is missing while `devices.json` or any `tasks/*.jsonl`
    exists, startup and `qr` fail closed and tell the operator to delete
    `devices.json` and `tasks/*.jsonl` to re-pair. (`pairing.json` alone is
    ephemeral and does not block creation.)
- **accessKey** = HMAC-SHA256(key, `"collab/channel-access"`).
- **connKey** = HKDF-SHA256(IKM=key, salt=saltA‖saltN, info=`"collab/channel/v1"`,
  length 32), where HKDF is RFC 5869 (PRK = HMAC-SHA256(salt, IKM); OKM =
  HMAC-SHA256(PRK, info ‖ 0x01) for a single block; Go's `crypto/hkdf`).
- **relaySecret**: 32 bytes configured in `config.json`
  `"relay":{"url":"ws://HOST:PORT","secret":"<32 bytes b64>"}`. The same secret
  is loaded by `collab-relay -secret-file PATH` (strictly canonical base64 of
  exactly 32 bytes, regular current-user file with no group/other access).
- **relay registration key** = HKDF-SHA256(IKM=relaySecret, salt=challenge
  nonce, info=`"collab/relay-register/v1"`, length 32).

All binary values inside JSON use standard base64 with padding
(`base64.StdEncoding`) and are decoded strictly (canonical, no whitespace).
Control messages are WebSocket **TEXT** frames (one UTF-8 JSON object per
frame). Sealed data travels in WebSocket **BINARY** frames.

## App connection handshake

Identical for LAN (`ws://LAN_HOST:PORT/n/<nodeId>`) and relay
(`ws://RELAY_HOST:PORT/n/<nodeId>`) endpoints. The app appends `/n/<nodeId>` to
the endpoint URL carried in the pairing QR.

1. Server → App TEXT `{"type":"challenge","v":1,"nonce":"<16 bytes b64>"}`.
2. App → Server TEXT
   `{"type":"hello","v":1,"nodeId":"...","clientNonce":"<16 bytes b64>","saltA":"<32 bytes b64>","mac":"<b64 HMAC-SHA256(accessKey, nonce_bytes‖clientNonce_bytes)>"}`.
   The server checks `nodeId` and verifies `mac`. On the relay path the relay
   verifies against the registered `accessKey` and the Node re-verifies when the
   relay forwards the `hello` in `open`. Failure closes with `4401` (a `nodeId`
   mismatch on the direct LAN listener closes with `4404`).
3. Server → App TEXT
   `{"type":"welcome","v":1,"saltN":"<32 random bytes b64>","nodeName":"<name>","version":"<node version>"}`.
   On the relay path the relay forwards the Node's `welcome` verbatim inside
   `open-ack`.
4. Keepalive: App → Server TEXT `{"type":"ping"}` every 30 s; Server → App TEXT
   `{"type":"pong"}`. (The Node's Go client sends this ping; the relay bridges
   the TEXT frame verbatim with kind `0x01`.) The server closes an App
   connection with no frame for 10 minutes.

## Sealed frames

BINARY frame layout, both directions:

```text
ver(1 byte, 0x01) ‖ seq(8 bytes big-endian, starts at 1, +1 per frame, per direction)
‖ nonce(12 random bytes) ‖ AES-256-GCM ciphertext ‖ tag(16 bytes)
```

- AAD = `ver ‖ seq(8 bytes big-endian) ‖ dir(1 byte)` where `dir` is `0x01` for
  App→Node and `0x02` for Node→App.
- Receiver closes with `4410` on `ver != 1`, `seq <= last seq seen from that
  direction`, or AEAD failure. A sealed frame longer than 8 MiB closes with
  `4409`.
- Malformed JSON or an unknown `type` in a TEXT control frame closes with
  `4400`.

### Request / response plaintext

Request (plaintext of an App→Node sealed frame, UTF-8 JSON):

```json
{"id":"<1..64 chars, unique per connection>","method":"GET","path":"/v1/workers?limit=200","headers":{"Name":"value"},"body":"<b64, omitted when empty>"}
```

Response (plaintext of a Node→App sealed frame):

```json
{"id":"<same>","status":200,"headers":{"Name":"value"},"body":"<b64, omitted when empty>"}
```

- Each request executes through the existing `/v1` handler
  (`api.Node.ServeHTTP`), including `POST /v1/pair`.
- `Host` is the endpoint host; `RequestURI` is the request path.
- Hop-by-hop headers (`Connection`, `Keep-Alive`, `Transfer-Encoding`,
  `Upgrade`, `Content-Length`) are dropped in both directions; `Content-Length`
  is derived from the body.
- Requests run concurrently and are correlated by `id`; a duplicate in-flight
  id closes with `4400`.
- The Node response recorder caps response bodies at 8 MiB; an overflowing
  handler response becomes a `500 internal_error` envelope. A sealed response
  that would exceed 8 MiB is likewise replaced with a `500` error envelope.
- Server-side limits: 32 App connections total across LAN and relay; extra
  connections close with `4429`.

### Close codes

| Code | Meaning |
| --- | --- |
| 4400 | bad frame / malformed JSON / unknown control type / bad handshake shape |
| 4401 | authentication failed (hello MAC or registration) |
| 4404 | unknown `nodeId` on a LAN listener |
| 4409 | frame too large (sealed > 8 MiB; relay TEXT > 64 KiB; relay BINARY > 8 MiB + 64 bytes) |
| 4410 | crypto / sequence failure |
| 4429 | too many connections (Node 32 total; relay 8 per node / 32 per client IP / 64 nodes) |
| 4500 | node offline (relay, before challenge) |
| 4501 | node replaced (relay, old control socket and its App connections) |

## Node LAN listener

`config.listen` (default `0.0.0.0:7443`) is a plain HTTP listener with no TLS:

- `GET /healthz` → `{"status":"ok","version":"<version>"}`.
- `GET /n/<nodeId>` → WebSocket upgrade then the handshake above; a `nodeId`
  mismatch closes with `4404`.
- Everything else → `404`. Plaintext `/v1/*` requests are `404`.

## Public relay

`collab-relay -listen ADDR -secret-file PATH` (default listen `0.0.0.0:7444`):

- `GET /healthz` → `{"status":"ok"}`.
- `GET /node` → Node control socket registration.
- `GET /n/<nodeId>` → App WebSocket; if no Node is registered for `nodeId`,
  close `4500` before the challenge; otherwise perform the challenge/hello
  verification, send `open` to the Node, then bridge frames.
- Everything else → `404`.
- The relay stores nothing on disk and never interprets sealed frames.

Relay limits: 64 registered nodes; 8 App connections per node (beyond →
`4429`); 32 App connections per client IP (beyond → `4429`); TEXT frames
≤ 64 KiB; BINARY frames ≤ 8 MiB + 64 bytes (oversized → `4409`); App
connection idle 10 minutes; control socket closed when no frame arrives for
60 seconds. Registering an already-registered `nodeId` replaces it: the old
control socket is closed `4501` and its App connections are closed `4501`.

### Node → relay control socket

The Node dials `ws://RELAYHOST:PORT/node`:

1. Relay → Node TEXT `{"type":"challenge","v":1,"nonce":"<16 bytes b64>"}`.
2. Node → Relay TEXT
   `{"type":"register","v":1,"nodeNonce":"<16 random bytes b64>","seal":"<b64 of nonce(12)‖AES-256-GCM ciphertext‖tag>"}`
   where `regKey = HKDF(relaySecret, challenge nonce, "collab/relay-register/v1")`
   and the plaintext is the UTF-8 JSON
   `{"nodeId":"...","accessKey":"<accessKey b64>"}` in that key order, AAD
   empty.
3. Relay → Node TEXT
   `{"type":"registered","v":1,"mac":"<b64 HMAC-SHA256(relaySecret, nodeNonce_bytes)>"}`.
   The Node verifies the MAC; a mismatch closes the socket, logs
   `relay authentication failed`, and retries later.
4. Relay → Node TEXT
   `{"type":"open","conn":"<id>","serverNonce":"<b64 challenge nonce>","hello":{...exact hello object...}}`.
   The Node re-verifies `hello.mac` over `serverNonce‖clientNonce` and replies
   TEXT `{"type":"open-ack","conn":"<id>","welcome":{...welcome object...}}`
   or `{"type":"close","conn":"<id>","reason":"auth"}` (relay closes the App
   with `4401`).
5. Data both directions: BINARY frames shaped
   `0xC1 ‖ connIdLen(1 byte) ‖ connId(UTF-8) ‖ kind(1 byte: 0x01 = App TEXT frame, 0x02 = App BINARY frame) ‖ payload`
   where payload is the exact App WebSocket frame payload. The relay bridges
   verbatim; App TEXT frames (pings) travel this way with kind `0x01` and are
   forwarded as TEXT.
6. Close: either side sends TEXT
   `{"type":"close","conn":"<id>","reason":"<short text>"}`; the peer closes
   the mapped App connection. Mapped protocol close codes travel as their
   decimal string in `reason` (`4400`/`4401`/`4404`/`4409`/`4410`/`4429`/
   `4500`/`4501`); `auth` maps to `4401`; any other reason maps to `1000`.
7. Keepalive: Node → Relay TEXT `{"type":"ping"}` every 20 s; Relay → Node TEXT
   `{"type":"pong"}` in reply. Node reconnect backoff is 1 s doubling to 60 s,
   reset after a successful registration. An unreachable relay is non-fatal
   (LAN keeps working); one redacted log line is emitted per connection state
   change.

## Deployment and security notes

- Build: `make build` produces `bin/collab-node` and `bin/collab-relay`.
- Relay host: create a 32-byte secret (e.g. `head -c 32 /dev/urandom | base64`)
  in a `0600` file; run
  `collab-relay -listen 0.0.0.0:7444 -secret-file /etc/collab-relay.secret`.
- Firewall: expose exactly **one inbound TCP port** on the relay (7444, or
  whatever `-listen` uses) to the public internet. The Node needs only
  **outbound** connectivity to the relay port and makes no inbound public
  connection; its LAN listener (`config.listen`, default 7443) stays on the
  private LAN. The Android app connects to the relay endpoint outbound.
- Node `config.json` relay block (both fields required when present; unknown
  fields rejected; URL must be `ws://HOST:PORT` with no path/query/fragment/
  userinfo; secret must decode to exactly 32 bytes):

```json
{
  "relay": {"url": "ws://relay.example:7444", "secret": "<32 bytes b64>"}
}
```

  Without the block the Node is LAN-only. Existing configs without it stay
  valid.
- Secrets: `relay.secret` (config.json and relay secret file) and
  `channel.json` (includes the channel key) are sensitive. Never log keys,
  tokens, sealed plaintext, prompts, or bodies. `relay.secret` plus a captured
  relay registration transcript is enough to impersonate a Node to the relay
  and to verify hello MACs, but not to decrypt sealed channel frames; the
  channel key never leaves the Node and the pairing QR.
- **What the relay sees:** client IPs and connection metadata, the App's
  `nodeId` path, the `hello` control object (`nodeId`, `clientNonce`, `saltA`,
  the opaque `mac`) during its own handshake, the Node's `nodeId` and
  `accessKey` inside the registered seal (which it decrypts with the shared
  relay secret), the `welcome` object (`saltN`, `nodeName`, `version`), frame
  lengths/timing, and plaintext control frames (`ping`/`pong`,
  `open`/`open-ack`/`close`, registration).
- **What the relay never sees:** the channel key or `connKey`, sealed frame
  plaintext, request/response JSON, HTTP paths/headers/bodies (all inside
  sealed BINARY frames), device bearer tokens, provider keys, task data, or
  any persisted state (it stores nothing on disk). Because AES-GCM is applied
  end-to-end between App and Node, the relay can bridge but cannot read or
  forge sealed payloads.

## Pairing QR v2

The only QR version (compact JSON, exact keys, no others):

```json
{"v":2,"nodeId":"...","name":"...","key":"<32 bytes b64>","endpoints":[{"type":"lan","url":"ws://HOST:PORT"},{"type":"relay","url":"ws://HOST:PORT"}],"code":"..."}
```

- `endpoints` is in priority order: `lan` first when derivable from
  `config.listen` (specific host verbatim, IPv6 bracketed, or wildcard requiring
  exactly one current non-loopback/non-link-local LAN IPv4; `ws://` and no
  path), then `relay` when configured. At least one endpoint is required.
  If LAN derivation fails and a relay is configured, `lan` is omitted.
- URLs carry no path; the app appends `/n/<nodeId>`.
- `collab-node qr` prints the payload's endpoints as text lines next to the QR.
- `pairing.json` handling is unchanged: hashed 5-minute one-time code under
  flock+fsync, plaintext code never persisted or logged, fresh `qr` invalidates
  earlier codes, `POST /v1/pair` consumes before atomic `devices.json` commit.
  Pairing is performed over the sealed channel.

## Conformance test vectors

Shared v1 vectors (computed with Go stdlib and cross-checked; HKDF per
RFC 5869). Reproduced by
`node/internal/channel/vectors_test.go` from
`node/internal/channel/testdata/vectors.json`.

Definitions: key = 0x01×32, nonce = 0x02×16, clientNonce = 0x03×16,
saltA = 0x04×32, saltN = 0x05×32, relaySecret = 0x06×32, relayNonce = 0x08×16,
nodeNonce = 0x09×16, frameNonce = 0x0A×12, regNonce = 0x0B×12,
nodeId = `"11111111-2222-3333-4444-555555555555"`, plaintext = `"collab"`.
All values base64 standard with padding.

```json
{
  "key": "AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=",
  "nonce": "AgICAgICAgICAgICAgICAg==",
  "clientNonce": "AwMDAwMDAwMDAwMDAwMDAw==",
  "saltA": "BAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQ=",
  "saltN": "BQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQU=",
  "relaySecret": "BgYGBgYGBgYGBgYGBgYGBgYGBgYGBgYGBgYGBgYGBgY=",
  "relayNonce": "CAgICAgICAgICAgICAgICA==",
  "nodeNonce": "CQkJCQkJCQkJCQkJCQkJCQ==",
  "frameNonce": "CgoKCgoKCgoKCgoK",
  "regNonce": "CwsLCwsLCwsLCwsL",
  "accessKey": "maErY3U2wr4z89Dpjs6b4MCSB55Q94ofKHcAi5iAalc=",
  "helloMac": "fbH9z47Rt4a59UCj3dxZjRSyDsULOBvlALovGveXFAc=",
  "connKey": "1bGsdXeb/0Y51cCZq3IkkdwEVGg25T4okN4/0Irx4Us=",
  "sealedFrame": "AQAAAAAAAAABCgoKCgoKCgoKCgoKfkWR/5/P1JtfXxI7/tNKWTUj/meWKg==",
  "registerPlaintext": "{\"nodeId\":\"11111111-2222-3333-4444-555555555555\",\"accessKey\":\"maErY3U2wr4z89Dpjs6b4MCSB55Q94ofKHcAi5iAalc=\"}",
  "regKey": "QI1wObkv2DahMb81LVbs1Pa/psBk2trVbYWta9ZB/AA=",
  "registerSeal": "CwsLCwsLCwsLCwsLc7SVqviWEoxw5E9nzUT1V/FC1M+871iHFU2dE3kVBbFXx2HGoVGD/Mbk2rnaCgfNp0t3fVYCibAVKMKDQ1+lwsZU55996LK3Npx+KssAjdg61S/tzH2t4b9+0mn1dvgzF0IisBLD7t3VFrFTvz/adXNmWwWfOxwxifaNrw==",
  "registeredMac": "7EeTa1QdDhwMaJ/YHnQYjiG9ZxZ9tZmjO1OI4O4nYLg="
}
```

- `accessKey = HMAC-SHA256(key, "collab/channel-access")`.
- `helloMac = HMAC-SHA256(accessKey, nonce ‖ clientNonce)`.
- `connKey = HKDF(IKM=key, salt=saltA‖saltN, info="collab/channel/v1")`.
- `sealedFrame = 0x01 ‖ uint64be(1) ‖ frameNonce ‖ AES-256-GCM(connKey, frameNonce, "collab", aad = 0x01 ‖ uint64be(1) ‖ 0x01)`.
- `registerPlaintext = {"nodeId":"11111111-2222-3333-4444-555555555555","accessKey":"maErY3U2wr4z89Dpjs6b4MCSB55Q94ofKHcAi5iAalc="}` (exact key order).
- `regKey = HKDF(IKM=relaySecret, salt=relayNonce, info="collab/relay-register/v1")`.
- `registerSeal = regNonce ‖ AES-256-GCM(regKey, regNonce, registerPlaintext, aad = empty)`.
- `registeredMac = HMAC-SHA256(relaySecret, nodeNonce)`.
