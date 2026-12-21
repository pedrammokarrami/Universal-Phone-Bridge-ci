# Remote bridge on real devices: the matrix

Every row is filled in on real hardware. A row is **PASS** only when the run happened on devices and
its evidence (screenshots, `adb logcat`, the Link log, the signaling server's log without content)
is attached to the report. CI passing is never evidence for a device row.

Statuses used here: **PASS** (ran, observed), **FAIL** (ran, did not work), **BLOCKED** (could not
run — say why), **NOT RUN** (not attempted this cycle).

**The exact procedure, commands and evidence names for every row are in
[DEVICE_TEST_PROCEDURE.md](DEVICE_TEST_PROCEDURE.md); `tools/device-remote-test.sh` checks the two adb devices,
installs the APKs, toggles Bluetooth/Wi-Fi and captures the logs.** In the Android-client production-validation
cycle no two physical phones (and no iPhone, Apple account or APNs key) were available, so **all 18 rows below
remain NOT RUN or BLOCKED**; see [REAL_DEVICE_VALIDATION_REPORT.md](../REAL_DEVICE_VALIDATION_REPORT.md). The
staging end-to-end exercises the same protocol between two real aiortc WebRTC peers through the real signaling
server, Caddy and coturn, but it is not a device result and marks none of these rows PASS.

## What a run needs

| Item | Needed for |
| --- | --- |
| Android phone with a SIM (the gateway) | every row |
| A second Android phone with the client app | `Android ↔ Android` |
| An iPhone with the app | `iPhone ↔ Android` |
| A TURN endpoint reachable from both (`server/relay/`, `DEPLOY.md`) | rows outside a LAN |
| The signaling server with a TLS certificate | every remote row |
| `adb` (USB or wireless debugging) for logs | evidence |

## Matrix

| # | Row | Status | Evidence to attach |
| --- | --- | --- | --- |
| 1 | Local (Bluetooth) pairing, SMS, call, no internet, no account | NOT RUN | Link log "link up (… l2cap)"; a sent and a received text; a call's two-way audio |
| 2 | Android ↔ Android, same Wi-Fi, remote room (Android client, `app.tether.client`) | NOT RUN | both gateways show `path: webrtc` (phone app) and client Link › Network shows `WEBRTC`; a text in both directions |
| 3 | Android ↔ Android, mobile data on both | NOT RUN | `path: webrtc`, ICE type in the log (`relay` when only TURN works) |
| 4 | iPhone ↔ Android, same Wi-Fi, remote room | NOT RUN | Link screen "Connected over the internet (WebRTC)"; a text both ways |
| 5 | iPhone ↔ Android, iPhone on mobile data | NOT RUN | same, plus the server log showing the room only |
| 6 | Network change during a session (Wi-Fi → mobile data) | NOT RUN | ICE restart in the link log (phone app), the client's remote log ("reconnecting now (network changed)" or the relay fallback), session recovers, no lost text |
| 7 | Internet cut for 60 s, then restored | NOT RUN | reconnect backoff in the log ("reconnecting in …"), session back, queued text arrives once |
| 8 | Phone reboot with the app installed | NOT RUN | the service returns (boot receiver), room rejoined, client reconnects |
| 9 | Session recovery after the iPhone app is killed | NOT RUN | PushKit wake or reconnect, new HELLO, no duplicate text |
| 10 | SMS: send from iPhone or Android client, receive on the phone's SIM | NOT RUN | `sms.send` in the log; the SMS app's sent folder; the recipient's reply |
| 11 | Call: dial from iPhone or Android client, answer on the phone, two-way audio | NOT RUN | `call.state` transitions; audio both ways (see §"Voice" below) |
| 12 | Background: app in background 10 min, then a text arrives | NOT RUN | notification delivered; foreground-service notification still shown |
| 13 | Security: wrong secret / rotated secret / expired room | NOT RUN | `401` in the client's remote log; old QR rejected; new QR pairs |
| 14 | Relay cannot read content: capture the server's traffic | NOT RUN | the capture holds no plaintext marker (see the Go test for the method) |
| 15 | Android client: remote pairing from a QR code that carries the room, then unpair | NOT RUN | client Link › Diagnostics shows `Remote: linked (webrtc)` then `Remote` gone after Unpair; the phone app shows the client gone |
| 16 | Android client: local Bluetooth and remote on one phone (walk out of range and back) | NOT RUN | client log: remote starts after 10 s without local, local replaces it on return (or after the call ends) |
| 17 | Android client: remote call during a call (local out of range) | NOT RUN | `call.state` both ways, audio both ways, local link back does not interrupt the call |
| 18 | Android client: remote REJECT 2 (phone rotated the secret) | NOT RUN | `unknown_device` banner, back-off in the log, a new QR pairs again |

## Per-platform limits to record with the result

**Android**

- SMS sending needs the default-SMS-app role or `SEND_SMS`; reading needs `READ_SMS`. Both are
  granted during setup (some through the app's adb helper), and the OS revokes them if the user
  changes the default SMS app.
- `FOREGROUND_SERVICE_CONNECTED_DEVICE` keeps the link alive; a vendor battery manager (Xiaomi,
  Samsung, Huawei) can still kill it unless the app is exempt from battery optimisation.
- Call audio is captured and injected by the privileged helper (adb/root), not by the app: without
  the helper, calls connect but carry no audio — that is the current design, not a remote issue.
- A WebRTC data channel needs no permission; no microphone permission is requested by this app.

**iOS**

- PushKit wakes the app only for a VoIP push with the `.voip` topic; a development APNs environment
  cannot deliver to a TestFlight/App Store build and vice versa.
- CallKit must be told about a call within the push handler's window, so the app connects the
  carrier and waits for `call.state` before reporting the call (Apple's VoIP push rules).
- Background execution is time-boxed: a suspended app cannot hold a socket open; the reconnect and
  the PushKit wake are what bring it back.
- Local Network permission is only needed for the local (Bluetooth) path; remote uses the internet.

**Android client (remote)**

- No Bluetooth permission is needed for remote: the foreground service starts for a configured room, and
  Bluetooth keeps scanning for the local link in the background. The client is never suspended like an iPhone
  app, so the keep-alive treats 80 s of silence (plus a ping and 10 s grace) as a dead link.
- The client takes the room from the QR code (app-private prefs, never logged, never in a problem report);
  rotating the secret on the phone makes old QR codes fail and needs a new QR scan.
- A call on the remote link keeps it until the call ends: if the local Bluetooth link comes back during such
  a call it stays open but inactive, and local replaces remote within 2 s after the call ends.
- Remote mode uses `INTERNET` (already used by the updater) and the existing `RECORD_AUDIO` for call audio;
  no permission is added. The WebRTC stack creates a data channel only (no audio track, no `RECORD_AUDIO`
  from the stack).

## Voice

Call audio travels as sealed Tether audio records on whichever carrier is up (WebRTC data channel or
the relay). A device row passes audio only when both directions are audible in a real call. There is
no DTLS-SRTP media track in this release, by design (protocol/REMOTE.md §6.4): the app holds no
microphone permission, and the telephony bridge injects audio from the privileged helper.

## What was verified without devices in this cycle

- The **staging end-to-end** (`tools/remote-e2e/e2e.py`, CI job `Staging stack and real WebRTC end-to-end`):
  two real aiortc peers through Caddy's internal CA, the real signaling server and the real coturn on loopback —
  SDP offer/answer, host + STUN `srflx` + TURN `relay` candidates, ICE/DTLS/SCTP DataChannel, `use dc`,
  data-channel loss and fallback to the relay, the Tether handshake and AES-256-GCM records on both carriers,
  duplicate/old-session replay rejection, fresh tickets after a reconnect, room secret rotation, and
  `turnutils_uclient` TURN allocations over UDP and TCP. This is a real network stack in CI, **not** a phone.
- **Transport switching** (`TransportSwitchIntegrationTest`, `:client:testDebugUnitTest`): the production
  `LinkSwitch` drives two real Tether sessions (real P-256 handshake and AES-256-GCM records over in-memory
  wires) — local preferred, remote after 10 s without local, a call keeping the remote carrier, local
  replacing remote, remote loss reconnecting, stop/unpair cleanup and an expired pairing.
- **Audio transport** (`RemoteAudioTransportTest`, `:client:testDebugUnitTest`): 200 Opus frames each way over
  real sealed records (CentralSession ↔ phone session), drop-late above the 4 KiB backlog, reconnect recovery
  (frames both ways after a new handshake), 3,000 frames under 5 % loss / 2 % duplicates / 3 % reordering with
  duplicate and replay rejection, and playout concealment of a 200 ms gap. Measurements are written to
  `build/audio-metrics/remote-audio-metrics.properties` and uploaded as the `remote-audio-metrics` CI artifact.
  They measure the JVM transport, not radio, microphone or speakers.
- The signaling server's **logs and metrics** carry only counts and fixed names
  (`server/signaling/metrics_test.go`): no secret, ticket, SDP, Authorization header or message body in the
  `/metrics` scrape or the structured logs; counters move for drops, rate limits, wake outcomes, TURN
  credentials; rooms are isolated; TURN credentials expire, are scoped to one room/secret and bounded to
  60 s…24 h.
- The signaling server relays `tether-rtc/1` frames byte-for-byte and stores none of them
  (`server/signaling/server_test.go`, `TestRtcSignalingIsRelayedOpaqueAndNeverStored`).
- The path rules (deadline, fallback, late decision, late channel) are tested on the JVM and in
  Swift (`RtcTest`, `RemoteTests.testRtcPathPolicyGatewayAndClient`).
- The Android gateway's decision wiring is tested against a real local HTTP/WebSocket server with a
  fake carrier (`RemoteGatewayTest`), including `use dc`, the fallback, the relay never seeing the
  records, and an ICE restart on a network change.
- Both apps compile against the real WebRTC stack in CI (Android `:app:assembleRelease` and
  `:client:assembleRelease`, Apple `xcodebuild archive`), which proves the integration builds, **not**
  that a device connects.
- The Android client's remote link is tested against a real local HTTP + WebSocket server with the
  shared core's handshake as the phone's end (`RemoteClientTest`): join as `client` with the ticket
  only in a header, pairing HELLO with the QR token then cleared, a sealed control message and audio
  frames both ways, `use dc` with records over a fake data channel, a lost data channel continuing on
  the relay, the 4 s deadline without a decision, REJECT 2 with back-off and a fresh ticket, and
  REJECT 3 reporting an expired pairing code. `ClientLinkTest` covers storing the room from the QR
  code, clearing it on a local pairing and unpairing; `RemoteApiTest` covers the shared HTTP API.
- The local-first rule (`TransportPolicy`), the path rule (`RtcPathPolicy`) and the sealed record
  stream are the same shared code (`:core`) that the phone app and the iPhone app use, so the protocol
  between the Android client and either phone is the same implementation, held to the same vectors.
