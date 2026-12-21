# Remote bridge security audit (Android client included)

Scope: the remote carrier `tether-relay/1` (protocol/REMOTE.md) with the Android phone's app (`android/app`),
the Android client (`android/client`) and the shared modules `android/core` and `android/remote`. This audit is
based on the code, protocol and the automated runs in CI on the branch `feature/android-remote-client`
(including the loopback staging stack: HTTPS with an internal CA, real coturn and a real aiortc WebRTC peer).
No physical devices, public domain/TLS certificate or public TURN host were available in this cycle, so every
row that needs them says **BLOCKED** and lists what to record. Nothing here is marked PASS from a device test
that did not happen.

Statuses: **PASS** = a real command ran and passed (unit test, real local server, real coturn process, build);
**BLOCKED** = needs hardware, a public host or an account.

## What the server and TURN can do

The signaling server stores room id, `SHA-256(secret)`, the gateway's display name, an iOS push token, timestamps
and expiry (`server/signaling/store.go`); it keeps room sockets and one-time ticket hashes in memory. It never
stores SMS, contacts, call history, audio, names from the phones or keys. TURN relays packets only. The Tether
P-256 handshake and AES-256-GCM records run inside both carriers (`CentralSession` on the client,
`PeripheralHandshake`/`SecureSession` in `Connection` on the phone), so a compromised server or TURN host can drop
or delay traffic or deny service, but cannot read or forge a record.

## Audit matrix

| # | Property | What must hold | Where | Automated evidence | Status |
| --- | --- | --- | --- | --- | --- |
| 1 | **Pairing authorization** | A room needs the 256-bit secret to join (HTTP over TLS); a client the phone does not know gets `REJECT 2`; a pairing code is valid only while the phone keeps its token, proved in the handshake (`MODE_PAIR` PSK = token, then `FIN` transcript check) | `server/signaling/auth.go`, `android/core/.../Crypto.kt` (`PeripheralHandshake`/`CentralHandshake`), `android/client/.../RemoteClient.kt` (`rejected`, `pairingExpired`), `Identity.pendingToken` | Go tests (`server/signaling/*_test.go`), core vectors (`RemoteTest`, `RtcTest`, `SessionTest`), `RemoteClientTest.anUnknownDeviceBacksOffAndReconnectsWithAFreshTicket`, `anExpiredPairingCodeIsReportedAndTheLinkStops`, `RemoteApiTest` (401/503 answers) | **PASS (automated)**; wrong-secret/old-QR on real phones **BLOCKED** (device matrix row 13) |
| 2 | **Replay protection** | Every sealed record carries a strict 32-bit counter: a record with a counter below the receive counter is dropped as a duplicate, a gap is detected; a replay of the pairing HELLO needs the token and a fresh ephemeral key; tickets are single-use and bound to room + role | `SecureSession.open/seal` (`android/core/.../Crypto.kt`), `RecordReader` strict record counter, server ticket store (`auth.go`) | Core tests (`TetherCoreTests`, `HandshakeSecurityTests`, `RecordStreamTests`, `RemoteTest`), Go ticket tests (`server/signaling/server_test.go`); the client runs `CentralSession` unchanged (`ClientMessagesTest`, `SessionTest`, `RemoteClientTest` sealed round trips); `RemoteAudioTransportTest` (a replay is rejected by the strict reader, duplicate and old-session records are dropped without changing state); the staging end-to-end relays a duplicate and an old-session record through the real WSS and both are rejected | **PASS (automated, including a real WSS relay)**; a capture-and-replay on a device network **BLOCKED** (device matrix R14) |
| 3 | **Key rotation** | Rotating the room secret revokes old QR codes; tickets issued with the old secret die in 60 s or when used; live sessions keep their keys (the session key comes from the handshake, not from the room secret) | `POST /v1/rooms/rotate` (`server/signaling/server.go`), phone app `PairActivity.rotateRemote` → `RemoteApi.rotate` → `RemoteGateway.restart`, shared `RemoteApi.rotate` used by client tests | Go rotate tests, `RemoteApiTest.registerAndRotateCarryTheGatewayNameAndTheNewSecret`, `RemoteApiTest` (rotate over a real HTTP server), `RemoteSettingsTest`, phone pairing screen tests | **PASS (automated, API and app wiring)**; rotating on a phone and re-pairing the client **BLOCKED** (device) |
| 4 | **Session expiration** | A ticket is valid 60 s and single-use; a room expires after `ROOM_TTL_HOURS` (30 days), renewed by the gateway (`renew`) and updated on join (`roomExpiresAtMs`); the client applies the expiry it gets from join; pairing tokens are one-time and persisted only until the first session | `server/signaling/auth.go`, `store.go`; `RemoteGateway` (`renew`, expiry change), `RemoteClient.connect` (`roomExpiresAtMs` → `RemoteSettings.updateExpiry`), `RemoteClient.sessionUp` (`pairingDone`) | Go ticket/expiry tests; `RemoteGatewayTest` (renew, join, expiry updates), `RemoteClientTest.theRelayCarriesThePairingAndTheSealedRecords` (expiry 123 applied, pairing token cleared, second HELLO resume), `RemoteSettingsTest`; staging end-to-end (a used ticket is refused with 401; fresh tickets after a reconnect; room secret rotation) | **PASS (automated)**; a room expiry after 30 days on a live server **BLOCKED** (device) |
| 5 | **Device revocation** | Unpairing on the client clears the room, the pending token and the peer key, stops the remote link and wipes synced texts/calls/contacts; on the phone, rotating the secret invalidates QR codes and a removed client is refused (`REJECT 2`) | `android/client/.../ClientLink.unpair`, `ClientApp.unpair`, `Identity`, `RemoteSettings.clear`; phone app `PairActivity` (disable/rotate), `Keys` (paired centrals) | `ClientLinkTest` (unpair clears room, key, token; broken room leaves the link unpaired), `RemoteSettingsTest`, `RemoteClientTest` REJECT 2 path, phone app pairing tests | **PASS (automated)**; "unpair here, phone refuses later" on hardware **BLOCKED** (device) |
| 6 | **Relay privacy** | The server relays binary frames and text frames byte-for-byte; it stores no SDP, candidate or content; the room secret is only sent over HTTPS and only its SHA-256 is stored; the secret is never logged and never in the problem report | `server/signaling/server_test.go` (`TestRtcSignalingIsRelayedOpaqueAndNeverStored`), `Protocol/REMOTE.md` §7, `RemoteSettings.toString` (no secret), `ClientReport` (remote phase/carrier/error only, no room secret) | Go relay tests (RTC relay), `RemoteClientTest` (a real local HTTP + WebSocket server carries the sealed records end to end; the report's remote rows carry no room secret), the staging end-to-end (records over the relay and a real data channel; `/metrics` and the signaling logs hold no room, secret, ticket, SDP, Authorization header or body) | **PASS (automated)**; a capture at a public relay **BLOCKED** (device matrix R14) |
| 7 | **ICE credential expiration** | TURN credentials come only from `POST /v1/turn` (HMAC-SHA1 REST credentials valid `TURN_TTL_SECONDS`, default 3600 s); nothing is compiled into the apps; the client fetches them per session on `peer joined` and starts the carrier with whatever the server returns (empty = candidates only); the gateway refetches them for each new client session | `server/signaling/auth.go` (formula), `server/relay/turnserver.conf.template`, `android/remote/.../TurnConfig.kt`, `RemoteClient.beginSession` (`turnServers`), `RemoteGateway.beginSession` | Go formula test and `TestTurnCredentialsExpireScopedAndBounded` (expiry = now + TTL, room- and secret-scoped, TTL bounded 60 s…24 h), coturn CI job (real coturn process answers STUN), `RemoteApiTest.turnAnswersAreParsedAndStunGetsNoCredentials` and `turnConfigDropsBadUrlsAndTurnWithoutCredentials`, `TurnConfigTest`, `RemoteClientTest.aDataChannelLostMidSessionContinuesOnTheRelay` (the client fetches credentials before creating the carrier); staging end-to-end: real coturn allocations with the REST credentials over UDP and TCP (`turnutils_uclient` + `turnutils_peer`), and relay candidates through TURN in aiortc | **PASS (automated, real coturn allocations UDP and TCP)**; an allocation outliving its TTL on a public TURN host and a device refreshing it after expiry **BLOCKED** |
| 8 | **Network transition** | A network change restarts ICE on a live data channel (gateway offers, client answers) and replaces a relay socket on the new network; a channel that does not recover ends its session only and a new HELLO follows on the relay; reconnect backs off 1 → 30 s | `RemoteGateway.networkChanged/reconnectNow/restartIce`, `RemoteClient.networkChanged`, `ClientApp.watchNetwork` (`ConnectivityManager.registerDefaultNetworkCallback`), `RtcPathPolicy`, protocol/REMOTE.md §6.3 | `RemoteGatewayTest` (reconnect with a fresh ticket and `restartIce` on a live session), `RtcTest`/`RemoteTests.testRtcPathPolicyGatewayAndClient` (fallback and late decision), `RemoteClientTest` (4 s deadline fallback, channel lost → relay); staging end-to-end (a real data channel closed mid-session, the client detects the close and a new Tether session runs over the still-open WebSocket relay; reconnect after both sockets close uses fresh tickets) | **PASS (rules + real WebRTC fallback in staging)**; a real Wi-Fi ↔ mobile-data switch on a phone **BLOCKED** (device matrix R6) |
| 9 | **Disconnect recovery** | Any loss closes the socket or session, ends local calls (`core.linkDown`), retries with back-off, and a recovered session resyncs (missed texts and call state are re-sent by the phone); the client's 20 s peer watchdog replaces a silent socket; keep-alive detects a dead link (25 s ping, 80 s silence + 10 s grace, 10 s stall) | `RemoteClient` (`socketLost`, `scheduleReconnect`, `tick`, `armWatchdog`), `LinkSwitch` (one `onDown`/`onUp`), `CentralSession` (`stalledMs`, ping/pong), `ClientCore.linkDown/linkUp` | `RemoteClientTest` (REJECT 2 back-off with a fresh ticket, channel lost → relay, session end and resume on the same socket), `ClientStateTest`/`ClientMessagesTest` (linkDown ends local calls, sync restores), `SessionTest` (stalled stream), `LinkRulesTest` (stall/silence timings), `TransportSwitchIntegrationTest` (real session loss and recovery), `RemoteAudioTransportTest` (audio resumes after a reconnect) | **PASS (automated)**; internet cut for 60 s then restored, app killed, phone reboot **BLOCKED** (device matrix R7–R9) |
| 15 | **Logs and metrics privacy** | The signaling server's structured logs and Prometheus scrape carry fixed names and counts only: no room secret, ticket, Authorization header, SDP, ICE candidate, push token or message body; the APNs request error never carries the device token (its URL is stripped) | `server/signaling/metrics.go`, `server/signaling/server.go` (`route`, `handleMetrics`, `wake`), `server/signaling/hub.go`, `server/signaling/apns.go` (`Push` error) | Go tests `server/signaling/metrics_test.go` (`TestLogsAndMetricsCarryNoSecretsOrContent`, `TestMetricsCountDroppedRateLimitedWakeAndTurn`, `TestRoomsAreIsolated`); the staging end-to-end checks `/metrics` and the signaling container logs against the room, secret, tickets, TURN passwords, message markers, `v=0` SDP and `Authorization`/`Bearer` | **PASS (automated)**; a public deployment's log sink/retention policy **BLOCKED** (owner's hosting) |

## Known limits and residual risks

- **No device run.** Every row above is proven by unit tests, real local HTTP/WebSocket servers, the loopback
  staging stack (Caddy internal CA, real signaling server, real coturn and real aiortc WebRTC peers) and builds
  of both apps, not by two physical phones. Rows that need devices, a public host or accounts remain BLOCKED in
  `docs/device-matrix.md` and `REAL_DEVICE_VALIDATION_REPORT.md`.
- **TLS is the platform's.** The apps use OkHttp's default `SSLSocketFactory` and system trust store; no
  certificate pinning. A trusted CA compromise or a user-installed CA can read the room secret in transit (not the
  content, which is end-to-end sealed). TLS 1.2+ is the protocol requirement; the server terminates TLS behind a
  reverse proxy (`deploy/README.md`).
- **The relay is TCP.** On a bad network, a delayed packet stalls the sealed record stream (head-of-line blocking)
  until the session is declared stalled and restarted; the data channel (SCTP/DTLS) has the same ordered,
  reliable property. The playout buffer hides small jitter, not a multi-second stall.
- **The signaling server is trusted for availability and pairing routing.** It can refuse service, drop frames or
  push the client to the relay; it cannot read or forge a record, and it never sees the room secret in clear
  (only over TLS; only its SHA-256 at rest).
- **Room secret on the client** is stored in app-private SharedPreferences (`RemoteSettings`), readable only by
  the app on an unrooted phone; it is never logged, never in the problem report and never sent except to the
  relay origin over HTTPS (HTTPS only is enforced by `RemoteSettings`/`RemotePairing.normalizeRelay`).
- **Pending pairing token** is stored the same way until the first session comes up, then cleared; a QR code
  photographed by someone else before pairing works only while the phone's pairing window is open (5 minutes) and
  only for a client the phone does not already know.
- **Revoking a client** from the phone side: rotate the room secret so old QR codes fail and pair again; the
  client's own unpair clears its data. Per-client revocation without rotating the room secret is not in this
  version.
- **One gateway and one client per room** (protocol §3.3). A second client of the same role replaces the first
  (close `4001`); there is no multi-client fan-out.
- **Push wake (APNs/PushKit)** concerns the iPhone client; real delivery needs an Apple Developer account and
  `.p8` key and is BLOCKED. The Android client relies on its foreground service and the WebSocket.
- **No rate-limit test against a public IP**; limits are covered by the server's own Go tests and the protocol
  (4,000 msg/min, 8 MiB/min per socket, 8 KiB body, 72 KiB frame, 16 KiB text).

## What to capture for the device audit

For each BLOCKED row of `docs/device-matrix.md`: the Link log of both sides (remote status lines, path decision,
reconnect back-off, REJECT reasons), the problem report from the client (remote section) and the phone, the
signaling server's log without content, and — for row 14 — a packet capture taken at the server side that shows no
plaintext marker (the Go test `TestRtcSignalingIsRelayedOpaqueAndNeverStored` is the method to repeat).
