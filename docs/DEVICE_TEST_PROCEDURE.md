# Remote carrier: device test procedure

This is the exact procedure for the rows of [docs/device-matrix.md](device-matrix.md). The automated runs
(unit tests, the staging stack and the real-WebRTC end-to-end) are in CI; **nothing in this file is marked
PASS without evidence from a real device run** attached to its row. In this cycle no two physical phones were
available, so every row here stays **NOT RUN** or **BLOCKED** (see
[REAL_DEVICE_VALIDATION_REPORT.md](../REAL_DEVICE_VALIDATION_REPORT.md)).

Statuses: **PASS** (the row was run and the captured logs show it), **FAIL** (the row was run and the logs show
why), **BLOCKED** (a device, SIM, Apple account or APNs key is missing), **NOT RUN** (ready to run, no evidence
yet).

## What you need

- Two Android phones with USB debugging enabled (phone 1: the gateway role, with the SIMs and a SIM that can
  receive a test SMS and, for call rows, a call to a second number; phone 2: the client role).
- The two APKs from the same commit: `Tether-debug-<sha>.apk` (or `Tether-remote-<sha>-*.apk`) and
  `Tether-Client-debug-<sha>.apk` (or `Tether-Client-remote-<sha>-*.apk`) from the `Remote release candidate`
  workflow, or the store-signed pair from `Signed Android release (owner keystore)`.
- A signaling server and TURN reachable from both phones over HTTPS/WSS. For a first pass use the production stack
  (`deploy/README.md`); for a private pass use the staging stack (`STAGING_DEPLOYMENT_GUIDE.md`) reachable from
  the phones (not only the test host's loopback).
- A Wi-Fi network and mobile data on both phones (for R1–R3, R6), and the pairing QR code from the phone app.
- For R5 and R13: an iPhone with the iOS app; for R13 also the APNs key on the server
  ([docs/APNS_SETUP.md](APNS_SETUP.md)).

## Automated helper

```sh
tools/device-remote-test.sh status          # shows both devices, installed apps, Bluetooth state
tools/device-remote-test.sh install --phone-apk dist/Tether-debug-<sha>.apk --client-apk dist/Tether-Client-debug-<sha>.apk
tools/device-remote-test.sh launch
tools/device-remote-test.sh capture <STEP>  # saves logcat, link logs, network/TURN/telephony state under device-evidence/<STEP>/
tools/device-remote-test.sh bluetooth off   # (or on) both phones, for the Bluetooth hand-over rows
tools/device-remote-test.sh wifi <adb-serial> off
tools/device-remote-test.sh matrix          # prints the rows and their evidence names
```

The capture step saves `*-logcat.txt`, `*-bluetooth.txt`, `*-network.txt`, `*-telephony.txt`, the app's own
`client-link-log.txt` / `phone-link-events.log` (debuggable builds) and the installed app version. It never
marks a row PASS; attach the folder to the row and mark the row after reading it.

The app's own Link screen (client) and Tether › Help › Link log (phone) show the same lines on the phone if
`run-as` cannot read the files on a release build.

## Pairing once (needed by every row)

1. Phone (gateway): Tether › Pair › **Remote** › enter the relay's `https://` origin › **Connect**. The phone
   registers the room and shows the QR code (`relay`, `room`, `secret` are in it, protocol/REMOTE.md §1).
2. Client: Tether Client › Link › Pair… › scan the QR code. The client stores the room and starts the remote link
   at once; the local Bluetooth link is still preferred when in range.

## Rows

### R1 — Android ↔ Android, Wi-Fi ↔ Wi-Fi, no Bluetooth (remote carrier)

1. Turn Bluetooth off on both phones (`tools/device-remote-test.sh bluetooth off`), keep both on the same Wi-Fi.
2. Launch both apps (`launch`). On the client open Link › Network and Link › Diagnostics; on the phone open
   Tether › Link.
3. Wait up to 10 s after the local link is gone: the remote link starts.
4. Send a test SMS from the client's New thread to a number you can read; place a short outgoing call from the
   client and answer it on the phone; talk in both directions for 30 s, then hang up.
5. `capture R1-remote-wifi`. Expected evidence: client Diagnostics `Remote: linked (webrtc)` (or `(ws)` if only
   the relay worked), phone remote path `webrtc`/`ws`, round trip in the Link screen, the SMS on the phone with the
   right body, the call answered/ended with call audio heard both ways, and no duplicate texts.
6. Mark **PASS** only if all of the above is in the capture.

### R2 — Android ↔ Android, Wi-Fi ↔ cellular (different networks)

1. Put the phone on Wi-Fi and the client on mobile data (Wi-Fi off), repeat R1's steps.
2. `capture R2-wifi-cellular`. Expected: same as R1, with the phone's remote path `webrtc` (through TURN when the
   networks are behind NAT) or `ws`; the call audio still works both ways.
3. Mark **PASS** only if the capture shows the connection came up across the two networks and audio was heard.

### R3 — Android ↔ Android, different NATs

1. Put the two phones on two different networks/NATs where a direct path is not possible (for example the
   phone on a mobile hotspot and the client on mobile data, or two separate Wi-Fi networks). The gateway must
   get TURN credentials: `POST /v1/turn` returning `turn:` URLs is required.
2. Repeat R1's steps; keep the call up for a minute and watch the Link screen's round trip.
3. `capture R3-nat-to-nat`. Expected: the data channel works through the relay (the TURN allocation carries the
   DTLS/SCTP packets); if it cannot, the session falls back to the WebSocket relay after at most 4 s.
4. Mark **PASS** only if the capture shows traffic through TURN or the documented WebSocket fallback.

### R4 — Bluetooth local pairing, then Bluetooth → remote fallback and back

1. With Bluetooth on, pair the two Android phones locally (Tether › Pair, client scans the pairing code) and make
   sure the local link is connected.
2. `capture R4-bt-local` (local link up, local transport in the logs). Send a text to confirm local works.
3. With the remote room also configured, turn Bluetooth off on the client (or walk out of range):
   `tools/device-remote-test.sh bluetooth off` or the system toggle.
4. After 10 s the remote link must start; wait for `Remote: linked` on the client and send a text/call.
   `capture R4-bt-off-remote`.
5. Turn Bluetooth back on (and bring the phones together if the step was a range test). The local link must
   replace the remote within one policy tick (2 s) unless a remote call is up; `capture R4-bt-back-local`.
   A remote call keeps the remote carrier until it ends, then local replaces it.
6. Mark **PASS** only if the three captures show the transitions with exactly one up/down pair each, no
   duplicate texts and working call audio.

### R5 — Android ↔ iOS and iOS ↔ iOS

1. Install the iOS app from the signed archive/TestFlight ([docs/IOS_SIGNING.md](IOS_SIGNING.md)) or the
   unsigned IPA with a sideloading tool.
2. Pair the iOS client with the Android phone (scan the phone's remote QR code in the iOS app), then repeat R1.
   For iOS ↔ iOS, pair one iPhone as the gateway (with the SIMs) and the other as the client.
3. `capture R5-android-ios` on the Android phone side; attach the iPhone's Link screen/console output and the
   problem report from the iOS app.
4. Mark **PASS** only if both sides' evidence shows the session, the SMS and two-way call audio.

### R6 — Wi-Fi ↔ cellular switch during a live session

1. Connect the client over Wi-Fi to the phone's remote link (R1) and start an SMS exchange and a call.
2. Turn Wi-Fi off on the client (mobile data on): `tools/device-remote-test.sh wifi <client-serial> off`.
3. Watch the Link screen and the logs for 60 s: a live relay socket is replaced with a fresh ticket at once; a
   data channel gets an ICE restart from the gateway's offer and, if it does not recover, the session ends and a new
   HELLO follows on the relay (REMOTE.md §6.2 rule 5). The call audio must come back; the call stays bridged.
4. `capture R6-network-switch`. Mark **PASS** only if audio comes back and the logs show which of the two paths
   happened, with no lost text and no duplicate call state.

### R7 — Internet cut for 60 s, then restored

1. With the remote link up, turn on airplane mode on the client (or cut the network) for 60 s.
2. Restore the network. The client backs off 1 s → 2 s → 5 s → 10 s → 30 s (+ jitter) and reconnects with a fresh
   ticket; the phone re-sends call state and unread ids and the client catches up (sync).
3. `capture R7-internet-cut-60s`. Mark **PASS** only if the logs show the back-off, the fresh ticket and the
   resync, and a text sent after recovery arrives once.

### R8 — App killed and reopened on the client

1. With the remote link up, force-stop the client app (`adb -s <client> shell am force-stop app.tether.client`).
2. Reopen it; the foreground service and link must come back and reconnect (fresh ticket). Send a text.
3. `capture R8-app-restart`. Mark **PASS** only if the logs show the reconnect and the text arriving once.

### R9 — Phone (gateway) rebooted

1. Reboot the phone with the SIMs (`adb -s <phone> reboot`) while the client stays open.
2. After the phone boots and the app restarts, the gateway re-registers the room (or re-joins the existing
   room), shows `peer joined`, and the client reconnects with a fresh ticket.
3. `capture R9-phone-reboot`. Mark **PASS** only if the logs show the room restore and a text/call working
   afterwards.

### R10 — Pairing authorization: wrong secret / unknown client

1. On the client, change the room secret to a wrong value (or use an old QR code whose secret was rotated) and
   try to join: the server answers 401 and the app logs the rejected join.
2. On the phone, remove the client from its paired list and let the client try again: the phone answers
   `REJECT 2` (unknown device); the client shows the problem and backs off.
3. `capture R10-wrong-secret`. Mark **PASS** only if the logs show the 401 and/or the `REJECT 2` and that no
   content was delivered.

### R11 — Room secret rotated on the phone

1. On the phone's Pair screen rotate the room secret (a new QR code). Existing live sessions keep their keys;
   old tickets die within 60 s.
2. Pair a fresh client with the new QR code; the old secret is refused on join/TURN (401).
3. `capture R11-rotate-secret`. Mark **PASS** only if the capture shows the old secret refused and the new
   client working.

### R12 — Client unpaired/revoked on the phone

1. Remove the client's key from the phone (revoked) while the client is connected; the client's session ends on
   the phone's refusal and its reconnect fails with `REJECT 2`.
2. Unpair on the client (Tether Client › Link › Unpair): the room, pending token and peer key are cleared, the
   remote link stops and the synced texts/calls are wiped.
3. `capture R12-revoke-client`. Mark **PASS** only if the capture shows the refusal and the cleanup.

### R13 — PushKit wake (iPhone client offline)

1. On the server set `APNS_KEY_FILE`, `APNS_KEY_ID`, `APNS_TEAM_ID`, `APNS_TOPIC`, `APNS_ENV` and mount the
   `.p8` in `deploy/secrets` ([docs/APNS_SETUP.md](APNS_SETUP.md)). Register the iOS client's push token with
   `POST /v1/rooms/push` (role `client`).
2. Put the iOS client in the background/offline (no WebSocket), then from the phone's gateway press wake (or
   have the phone dial: the gateway sends `{"t":"wake"}`). The server sends one VoIP push (payload carries only
   the room id), the iPhone wakes and joins the room; the gateway sees `peer joined`.
3. Attach the server log lines (`msg=wake`, `pushed=true`), the iOS device console and the call evidence.
4. **BLOCKED** until an Apple Developer account, a `.p8` key and an iPhone are available.

### R14 — Relay privacy: capture at the server shows no plaintext

1. While a call with known audio and an SMS with a known marker body is running over the remote link, capture on
   the server host (or at TURN with `tcpdump -i any -s0 -w capture.pcap port 3478 or port 5349 or port 443`) for
   30 s.
2. Search the capture for the marker text and for the audio (for example the known test tone) — neither may
   appear; the binary records are AES-256-GCM ciphertext.
3. Attach the capture and the grep output. Mark **PASS** only if the marker is absent and the session is shown
   up. `TestRtcSignalingIsRelayedOpaqueAndNeverStored` in the Go tests is the automated half of this row.

## Marking a row

- **PASS** only with the captured evidence attached to the row and the logs showing the behaviour.
- **FAIL** with the capture attached and one line saying what went wrong.
- **BLOCKED** when a device, SIM, Apple account, APNs key or reachable server was missing; say which.
- **NOT RUN** when it is ready but has not been run yet.

The automated rows (unit tests, the staging WebRTC end-to-end, real coturn STUN/TURN, CI builds) are not
substitutes for these rows and do not mark any of them PASS.
