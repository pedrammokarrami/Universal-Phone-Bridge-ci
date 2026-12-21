# Tether remote carrier, version 1 (`tether-relay/1`)

This is the remote mode of transport/TRANSPORT.md. It carries the **same Tether record stream**
(protocol/PROTOCOL.md §2) between the Android phone and its client over the internet, end-to-end
encrypted, with no server, account or storage of private content.

- The signaling server routes and authenticates; it never stores SMS, contacts, call data or audio.
- TURN only relays packets; it never sees keys or plaintext.
- The Tether P-256 handshake and AES-256-GCM sealed records run **inside** the carrier, unchanged.
  Losing the carrier is the only thing the network can do; it cannot read or forge a record.

## 1. Pairing link

Remote pairing extends the existing Tether link (protocol/PROTOCOL.md §3) with three query items:

```
tether://pair?c=<S_P>.<token>.<name>&relay=<https URL>&room=<room>&secret=<secret>
```

| Item | Meaning |
| --- | --- |
| `relay` | Base URL of the signaling server, `https://` only, no path, no query, no fragment |
| `room` | 16 random bytes, base64url without padding (22 characters) |
| `secret` | 32 random bytes, base64url without padding (43 characters) |

`c` is unchanged, so older Tether readers ignore the extra query items and still pair locally.
Base64url is without padding (RFC 4648 §5), as in the existing code. The `secret` is a long-lived
room credential, shown only in the QR code; rotate it (`POST /v1/rooms/rotate`) to revoke old QRs.
`token` remains Tether's one-time pairing token; the Android phone still marks it used locally.

The public verification vectors for parsing and validation are in `remote-vectors.json`.

## 2. HTTP API

All HTTP over HTTPS (TLS 1.2+). JSON bodies are at most 8 KiB. Every request except `/healthz` is
also rate-limited per client IP. Error bodies are `{"error":"..."}`.

### `GET /healthz`

`200 {"ok":true,"service":"tether-signaling","version":"1.0.0","rooms":<n>}`

### `POST /v1/rooms`

The gateway (Android phone) registers the room before showing the QR code.

Request: `{"room":"<room>","secret":"<secret>","gatewayName":"<name>"}`
- `201 {"ok":true,"expiresAtMs":<ms>}` — created; `expiresAtMs` is the room's new expiry.
- `409` — the room already exists (generate a new room id and retry).
- `400` — bad format; `429` rate-limited; `503` store full.

The server stores only `SHA-256(secret)` (hex), never the secret. `gatewayName` is shown in the
client's device list (max 64 bytes, no control characters).

### `POST /v1/rooms/join`

Obtains a one-time WebSocket ticket. The gateway uses this too, and uses it again on every reconnect.

Request: `{"room":"<room>","secret":"<secret>","role":"gateway"|"client"}`
- `200 {"ticket":"<43 chars>","expiresInMs":60000,"roomExpiresAtMs":<ms>}`.
- `401` wrong room/secret or expired; `400` bad input.

The ticket is 32 random bytes, single-use, valid 60 s, bound to room + role, kept only in memory
and only as a hash. It is presented in the `Authorization: Bearer <ticket>` header of the WebSocket
upgrade, so it never appears in a URL or an access log.

### `POST /v1/rooms/renew`

Renews the room expiry (default 30 days) without changing the secret.

Request: `{"room":"<room>","secret":"<secret>"}` → `200 {"ok":true,"expiresAtMs":<ms>}`.

### `POST /v1/rooms/rotate`

Rotates the room secret and expiry; every ticket issued with the old secret stays valid until it is
used or expires. The gateway generates a new QR code containing the new secret.

Request: `{"room":"<room>","secret":"<old>","newSecret":"<new>"}` → `200 {"ok":true,"expiresAtMs":<ms>}`.

### `POST /v1/rooms/push`

Registers the iOS client's PushKit token for a wake push.

Request: `{"room":"<room>","secret":"<secret>","role":"client","token":"<hex>"}`
(`token`: 32–100 bytes, hex, 64–200 characters.) → `200 {"ok":true}`.
The token is the only per-device metadata kept for push; a rotated secret does not erase it, a
rotation overwrites it with the next registration.

### `POST /v1/turn`

Returns short-lived TURN credentials (coturn TURN REST API, RFC-style `use-auth-secret`).

Request: `{"room":"<room>","secret":"<secret>"}`
- `200 {"urls":["turn:...","stun:..."],"username":"<expiry>:<room>","password":"<base64>","ttlSeconds":3600}`.
- `503` TURN is not configured on this server.

`password = base64(HMAC-SHA1(TURN_SECRET, username))`, `username = "<unix expiry>:<room>"`.
coturn must use the same `static-auth-secret` and `use-auth-secret`. Credentials are valid for
`TURN_TTL_SECONDS` (default 3600). TURN relays DTLS-SRTP/DataChannel packets or opaque WebSocket
messages; it never holds a Tether key and cannot read SMS or audio.

## 3. WebSocket signaling and relay

`GET /v1/ws` with `Authorization: Bearer <ticket>`; on failure the HTTP upgrade is refused with
`401`. After upgrade the socket is bound to the ticket's room and role.

### 3.1 Frames

| Frame | Direction | Meaning |
| --- | --- | --- |
| WebSocket binary | both | One complete Tether record from PROTOCOL.md §2, relayed byte-for-byte to the other peer. At most 72,000 bytes; larger closes with `1009`. Dropped if the other peer is absent (no queue). |
| WebSocket text | both | JSON, at most 16 KiB. `{"t":"ping"}` is answered with `{"t":"pong"}` on the same socket. All other text except `wake` is relayed byte-for-byte to the other peer (WebRTC SDP/ICE and extension signaling are opaque to the server). Dropped if the other peer is absent. |
| WebSocket ping/pong | server | Server sends a ping every 25 s; a socket silent for 75 s is closed. Clients must answer pongs (RFC 6455; browser and native stacks do this automatically). |
| WebSocket close | both | Codes: `4001` replaced by a newer connection of the same role/room; `4002` room removed; `1000` normal; `1009` message too large; `1008` policy/rate limit; `1011` internal. |

Binary frames preserve record order: the server relays them in arrival order and never splits,
joins or parses them. A sender MUST write exactly one Tether record per binary frame. The receiver
treats each binary frame as one link packet and runs Tether's strict record counter (a remote
WebSocket is ordered and reliable, so a gap is a session failure and a new HELLO).

### 3.2 Room states

Each room has at most one gateway and one client socket. A new socket of the same role replaces the
old one: the old socket gets close `4001` (and then `{"t":"peer","state":"left"}` is **not** sent for
that replaced role; the peer sees the new one's `joined`).

Server events (text JSON):

- `{"t":"hello","role":"gateway"|"client"}` — sent once to the socket as soon as it is attached.
- `{"t":"peer","state":"joined"}` — sent to a socket when the other role is attached (including to
  the newly attached socket if the other role was already there).
- `{"t":"peer","state":"left"}` — sent to the remaining socket when the other role disconnects.
- `{"t":"wake","pushed":true|false,"reason":"..."}` — answer to the gateway's `{"t":"wake"}`.

The gateway's controller (Android `RemoteGateway`) creates a **new Transport** for each client
session and delivers it to `Hub.onTransport`; when the client leaves, it closes that Transport. The
client starts a new Tether HELLO when it sees `peer joined` (or after it attaches if the gateway is
already there). The iPhone's Tether protocol is the source of truth for pairing state; the server
only routes.

`{"t":"wake"}` from the gateway asks the server to send an APNs VoIP push to the client when the
client socket is **not** connected and a PushKit token is registered. The push carries only the room
id, never SMS, call or audio content:

```
topic:   <APNS_TOPIC>.voip
payload: {"aps":{"content-available":1},"tether":{"room":"<room>"}}
headers: apns-push-type: voip, apns-priority: 10, apns-expiration: now+30
```

Push is rate-limited to one per 10 s per room. With APNs unconfigured the answer is
`{"t":"wake","pushed":false,"reason":"apns not configured"}`. The push is only a wake-up: it never
creates a call or a notification by itself. On iOS the app must connect the remote carrier and
receive the pending Tether `call.state` before reporting the call to CallKit (Apple's VoIP push
rules). PushKit is never used for SMS notifications or fake calls.

### 3.3 Limits

- One gateway and one client per room; max 72,000-byte binary frames; max 16 KiB text frames.
- Per-socket token bucket: 4,000 messages per minute, 8 MiB per minute; excess closes with `1008`.
- No retransmit queue, no offline store: if the other peer is not connected, a frame is dropped.
  The Tether layer already recovers: the phone re-sends `call.state` and unread ids, and a sync
  after reconnect carries what was missed.
- Rooms expire after `ROOM_TTL_HOURS` (default 720 = 30 days); renew or rotate to keep.

## 4. Gateway controller (Android)

`RemoteGateway` owns one persistent WebSocket per configured room and reconnect loop:

1. On start: `POST /v1/rooms` once when the room/secret is first configured, then `join` as
   `gateway`, connect `/v1/ws`, and send `{"t":"wake"}` after a reconnection (the client may have
   been suspended while the phone was away).
2. On `{"t":"peer","state":"joined"}`: build `RemoteTransport(ws, address="remote:<room>")` and call
   `onTransport(t)`. The Tether `Connection` then answers HELLO itself, unchanged.
3. On `{"t":"peer","state":"left"}`: close that Transport (`onClosed`), which closes the Tether
   connection; keep the WebSocket for the next client.
4. On WebSocket loss: close the current Transport and reconnect with a fresh ticket
   (`join`), backing off 1 s → 2 s → 5 s → 10 s → 30 s with jitter. A new client gets a new HELLO.

`RemoteTransport` implements the byte-stream Transport contract (TRANSPORT.md): `write` sends one
binary frame (one record), incoming binary frames call `onBytes`, close calls `onClosed` once.
`label = "remote"`, `address = "remote:<room>"`, `packets = false`, `dry = false`.

## 5. iPhone client controller

The Swift counterpart performs the Tether central logic (HELLO, handshake, sealed records) over the
same WebSocket, using `TetherCore`'s `RecordReader`, `CentralHandshake`, `SecureSession` and
`Messages`. It keeps the local BLE `TetherLink` untouched: local wins when it is connected, remote
is used when the phone is out of Bluetooth range and the client is configured with a remote link.
On `peer left` it stops the remote session; on `peer joined` it starts a new HELLO. CallKit is fed
from the `call.state` messages exactly as in local mode; audio frames travel in sealed records over
the same carrier (WebRTC Media Track when the WebRTC carrier is negotiated, otherwise the opaque
WebSocket relay; both are E2E-sealed).

## 6. WebRTC carrier (`tether-rtc/1`)

Where both peers negotiate WebRTC, the **same** sealed Tether record stream travels over a WebRTC
carrier instead of the WebSocket relay. The signaling server only forwards the text frames below
byte-for-byte (§3.1): it never parses, rewrites or stores SDP, ICE candidates or decisions.

### 6.1 Signaling messages

One JSON text frame per message, relayed on the room's existing WebSocket:

| `kind` | Direction | Fields | Meaning |
| --- | --- | --- | --- |
| `offer` | gateway → client | `sdp` | The offer; the gateway also creates the data channel with it. |
| `answer` | client → gateway | `sdp` | The answer. |
| `ice` | both | `candidate`, `mid`, `mline` | One trickled ICE candidate. |
| `use` | gateway → client | `path` (`dc`\|`ws`) | The carrier both sides use for this session. |
| `bye` | both | — | The sender leaves this carrier. |

Every message carries `"t":"rtc"` and `"v":1`. Limits: `sdp` ≤ 12,000 characters, `candidate` ≤ 512,
`mid` ≤ 32, and the whole frame under the 16 KiB text limit (a larger frame closes the socket, so an
oversized signal is refused before it is sent). Anything else — another `v`, an unknown `kind`, a
foreign `t` — is ignored: a malformed signal never changes a session.

### 6.2 Path decision

The carriers are not interchangeable in the middle of a session: sealed records carry a strict
counter, so a different pipe means a new Tether HELLO. Both sides therefore agree **once**:

1. On `peer joined` the gateway fetches `POST /v1/turn` and offers; the client answers. Neither
   opens a Tether session yet.
2. When the data channel opens, the gateway announces `{"kind":"use","path":"dc"}`. Both sides then
   deliver the record stream on the channel.
3. If the channel does not open within 4,000 ms, or the stack fails, the gateway announces
   `{"kind":"use","path":"ws"}` (or simply lets the deadline pass) and both use the WebSocket relay.
4. A client that receives no `use` before the deadline uses the relay. A `use` that arrives after
   the deadline cannot move a session that already started: it is ignored, so the two sides can
   never end up on different pipes.
5. A data channel lost mid-session ends that Tether session only: the client resets it and starts a
   new HELLO on the relay, which is always still open.

The data channel is ordered and reliable (`SCTP`, `DTLS`), one Tether record per binary message,
exactly like the relay's binary frames. `packets = false`, `label = "webrtc"`.

### 6.3 ICE, TURN and NAT

- ICE servers come only from `POST /v1/turn` (coturn's REST credentials, §2). No server, URL or
  credential is compiled into the apps.
- `iceTransportPolicy` is `all` first; a network that only permits relayed traffic still works
  through coturn, which sees DTLS/STUN packets and never a Tether key or a plaintext record.
- A network change (Wi-Fi ↔ mobile data, a new NAT) triggers an ICE restart on the live channel.
  If that does not recover, the session falls back to the relay by rule 5.
- Credentials expire after `TURN_TTL_SECONDS`; a negotiation or ICE restart after that fetches a
  fresh answer, so a long-lived room does not need a restart.

### 6.4 Voice

Call audio already travels as Tether audio records (Opus or G.711) inside the sealed stream, so it
moves to the data channel with everything else and needs no second path. The apps create **no
WebRTC audio track**: doing so would require `RECORD_AUDIO`, and Tether captures and injects call
audio through its privileged helper rather than in-process, so a media track would add a second,
permission-heavy audio route next to the one the telephony bridge uses. DTLS-SRTP would also add
nothing to confidentiality here: Tether's AES-256-GCM records already protect the audio end to end,
above both carriers.

If WebRTC negotiation fails or is unsupported, the same sealed records continue over the WebSocket
relay (§3.1); no SMS, call or audio feature changes and nothing is lost.


## 7. Security notes

- The signaling server stores: room id, SHA-256(room secret), gateway display name, iOS PushKit token,
  timestamps and expiry. It holds no SMS, contacts, call history, audio or names from the phones.
- Room secrets are 256-bit random and only ever sent over HTTPS; the server hashes them at rest.
  Tickets are single-use, 60 s, hashed in memory, sent in a header. Secrets are never logged.
- The server and TURN are untrusted for content: Tether's P-256 handshake authenticates the phones
  and AES-256-GCM records protect everything end-to-end; a server compromise cannot read or forge
  content, and can only deny or drop service.
- PushKit payloads contain only the room id and are only sent when the client is offline.
- Limits (body 8 KiB, frame 72 KiB, 4,000 msg/min, 8 MiB/min, 10 s wake interval, room TTL) bound
  abuse; rate limits are per IP at HTTP (with `TRUST_PROXY=1` behind the TLS proxy) and per socket at
  the WebSocket.
- Rotation: rotate the room secret to revoke old QR codes; old tickets die in 60 s. Rotating the
  TURN secret is a coturn restart; existing TURN allocations end when their lifetime expires.
