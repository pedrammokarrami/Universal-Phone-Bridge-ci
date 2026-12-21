# Remote bridge on real devices: the matrix

Every row is filled in on real hardware. A row is **PASS** only when the run happened on devices and
its evidence (screenshots, `adb logcat`, the Link log, the signaling server's log without content)
is attached to the report. CI passing is never evidence for a device row.

Statuses used here: **PASS** (ran, observed), **FAIL** (ran, did not work), **BLOCKED** (could not
run — say why), **NOT RUN** (not attempted this cycle).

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
| 2 | Android ↔ Android, same Wi-Fi, remote room | NOT RUN | both gateways show `path: webrtc`; a text in both directions |
| 3 | Android ↔ Android, mobile data on both | NOT RUN | `path: webrtc`, ICE type in the log (`relay` when only TURN works) |
| 4 | iPhone ↔ Android, same Wi-Fi, remote room | NOT RUN | Link screen "Connected over the internet (WebRTC)"; a text both ways |
| 5 | iPhone ↔ Android, iPhone on mobile data | NOT RUN | same, plus the server log showing the room only |
| 6 | Network change during a session (Wi-Fi → mobile data) | NOT RUN | ICE restart in the link log, session recovers, no lost text |
| 7 | Internet cut for 60 s, then restored | NOT RUN | reconnect backoff in the log, session back, queued text arrives once |
| 8 | Phone reboot with the app installed | NOT RUN | the service returns (boot receiver), room rejoined, client reconnects |
| 9 | Session recovery after the iPhone app is killed | NOT RUN | PushKit wake or reconnect, new HELLO, no duplicate text |
| 10 | SMS: send from iPhone, receive on the phone's SIM | NOT RUN | `sms.send` in the log; the SMS app's sent folder; the recipient's reply |
| 11 | Call: dial from iPhone, answer on the phone, two-way audio | NOT RUN | `call.state` transitions; audio both ways (see §"Voice" below) |
| 12 | Background: app in background 10 min, then a text arrives | NOT RUN | notification delivered; foreground-service notification still shown |
| 13 | Security: wrong secret / rotated secret / expired room | NOT RUN | `401` in the client; old QR rejected; new QR pairs |
| 14 | Relay cannot read content: capture the server's traffic | NOT RUN | the capture holds no plaintext marker (see the Go test for the method) |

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

## Voice

Call audio travels as sealed Tether audio records on whichever carrier is up (WebRTC data channel or
the relay). A device row passes audio only when both directions are audible in a real call. There is
no DTLS-SRTP media track in this release, by design (protocol/REMOTE.md §6.4): the app holds no
microphone permission, and the telephony bridge injects audio from the privileged helper.

## What was verified without devices in this cycle

- The signaling server relays `tether-rtc/1` frames byte-for-byte and stores none of them
  (`server/signaling/server_test.go`, `TestRtcSignalingIsRelayedOpaqueAndNeverStored`).
- The path rules (deadline, fallback, late decision, late channel) are tested on the JVM and in
  Swift (`RtcTest`, `RemoteTests.testRtcPathPolicyGatewayAndClient`).
- The Android gateway's decision wiring is tested against a real local HTTP/WebSocket server with a
  fake carrier (`RemoteGatewayTest`), including `use dc`, the fallback, the relay never seeing the
  records, and an ICE restart on a network change.
- Both apps compile against the real WebRTC stack in CI (Android `:app:assembleRelease`, Apple
  `xcodebuild archive`), which proves the integration builds, **not** that a device connects.
