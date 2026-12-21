# Remote bridge: audio and network report

Scope: call audio and the network path of `tether-relay/1` on the Android phone's app (`android/app`), the
Android client (`android/client`) and the shared modules. This report documents the architecture as built and
states what was verified by a real command in this cycle and what remains **BLOCKED** (no devices, no public TURN
host, no TLS domain). No audio capability is marked PASS without a measurement on a device.

## 1. Audio architecture: sealed audio records, not DTLS-SRTP

Voice is not a WebRTC media track. It travels as Tether **audio records** on the same carrier as every other
record (protocol/REMOTE.md §6.4, protocol/PROTOCOL.md §5):

| Layer | What protects it | What can read it |
| --- | --- | --- |
| Tether record (`Proto.CH_AUDIO`) | AES-256-GCM with the session key from the P-256 handshake (`SecureSession`) | only the phone and the client |
| Carrier: WebRTC data channel (`tether-rtc/1`) | DTLS over SCTP (ordered, reliable) | DTLS terminates at the peers, not at TURN or the server; the record layer above is still sealed |
| Carrier: WebSocket relay (`tether-relay/1`) | TLS to the signaling server; the binary frame is still a sealed Tether record | the server sees ciphertext only |
| TURN | relays DTLS/SCTP packets or TLS to the server | TURN sees addressed ciphertext |

Why no DTLS-SRTP track: the phone app captures and injects call audio through its privileged helper
(`android/helper`), not in-process, so it asks for no `RECORD_AUDIO`; a WebRTC audio track would add a second,
permission-heavy audio route next to the helper's and would echo. The client does use `RECORD_AUDIO` for its own
call audio as before, but no WebRTC audio track is created on either side (the WebRTC stack is never given the
microphone). DTLS-SRTP would add no confidentiality above AES-256-GCM records; it is **not adopted**.

Consequence to keep in mind: the data channel is ordered and reliable (SCTP), so packet loss delays audio behind
the lost packet (head-of-line blocking) instead of being concealed by SRTP's RTP jitter buffer. The client's
playout buffer and the drop-late rule absorb small jitter, not a multi-second stall (which ends the session, see
§3).

## 2. Send and receive paths

Send (client → phone), all on the active link (`ClientLink` picks local or remote):

1. `CallAudio` captures from `AudioRecord` (VOICE_COMMUNICATION: echo canceller, noise suppressor, AGC) or the
   uplink is closed until a call is connected (the iPhone's rule).
2. The codec frame (Opus 16 kHz, 20 ms, 32 kbps through Concentus; PCMU 8 kHz as fallback) becomes an
   `AudioFrame` (`codec ‖ seq ‖ payload`).
3. `CallAudio.send` → `ClientLink.sendAudio` → active side. Local: `BleCentral.sendAudio` → L2CAP/GATT pipe.
   Remote: `RemoteClient.sendAudio` → `CentralSession.sendAudio`.
4. `CentralSession.sendAudio` is drop-late: if the pipe reports more than 4096 bytes queued (`Pipe.backlog`),
   the frame is skipped before sealing. `RemoteClient`'s WebSocket pipe reports OkHttp's `queueSize()`; its data
   channel pipe reports 0 (the shared `RemoteCarrier` interface exposes no `bufferedAmount`), so no drop-late on
   the data channel in this version.
5. `SecureSession.seal(Proto.CH_AUDIO, …)` → one sealed record per audio frame → `pipe.write`:
   - WebSocket: one binary frame per record (`ws.send`, OkHttp's queue);
   - data channel: one binary message per record (`RemoteCarrier.send` → `DataChannel.send`).
6. The phone's `Connection` opens the record, dispatches `Proto.CH_AUDIO` to its audio handler, which feeds the
   privileged helper that injects voice into the call.

Receive (phone → client): the phone's call audio → `AudioFrame` → sealed record on the carrier the session
uses → client `CentralSession.received` (called from the WebSocket reader thread on the relay, or from the
WebRTC callback thread on the data channel) → `RecordReader` (strict record counter) → `SecureSession.open` →
`Proto.CH_AUDIO` → `AudioFrame.parse` → `SessionListener.onAudio`.

- On the remote path, `RemoteClient`'s `onAudio` is invoked directly, without a hop to the link thread (the
  session calls it outside its lock), then `ClientLink` passes it only if the remote side is the active link →
  `ClientApp.onAudio` → `ClientCore.audio` → `CallAudio.frame` → playout buffer (ported from TetherCore: arrivals
  stamped off the link, depth from the arrival spread around the far clock's drift, Opus concealment for late
  frames) → `AudioTrack` (VOICE_COMMUNICATION).
- `AudioFrame` is unchanged between local and remote carriers: the same playout code, the same tests, no second
  audio path.

Call control and media are both sealed records: `audio.start` (codec, rate, frame length, bitrate, uplink),
`audio.stop`, `audio.uplink`, `call.state`/`call.list` take the same route as texts, in either direction, so a
remote call is set up by the same `CallTracker` that works over Bluetooth.

## 3. Network path and its behaviour

| Situation | What happens |
| --- | --- |
| Local (Bluetooth) available | Local is used; the remote room is idle (remote starts after 10 s without local) |
| Local gone for 10 s | Remote link starts: join as `client` → WebSocket → on `peer joined` fetch `/v1/turn` → answer the gateway's offer → obey `use dc`/`use ws` (relay at the 4 s deadline without a decision) |
| Call in progress on remote | Remote stays for the call; local does not replace it until the call ends |
| Data channel lost mid-session | That Tether session ends (local calls end with it), a new HELLO follows on the WebSocket relay (always open); the phone re-sends call state and unread ids, sync catches up |
| Relay socket lost | Session ends, fresh ticket, back-off 1 s → 2 s → 5 s → 10 s → 30 s (+0–0.5 s jitter), back-off resets on a session up |
| Network change | Relay socket on the old network is replaced at once; a data channel gets an ICE restart from the gateway's offer and falls back to the relay if it does not recover |
| No network | Reconnect is attempted with back-off; the phone's `wake` and the iPhone PushKit path are the iOS client's concern |
| REJECT 2 (unknown client) | Problem `unknown_device` shown, keys kept, reconnect with back-off |
| REJECT 3 while pairing | Problem `pairing_expired`, half-made pairing forgotten (room cleared, token cleared), link stops |
| Idle keep-alive | Ping every 25 s, a 10 s stall check mid-record, 80 s silence then a ping and 10 s grace; a 20 s peer watchdog replaces a silent socket; the WebSocket itself pings every 25 s (OkHttp) and the server pings every 25 s, closing a socket silent for 75 s |

Local Bluetooth keeps its own path unchanged (`l2cap`/`gatt`, L2CAP upgrade retry, GATT fallback, the
ClientLinkPolicy rules); `ClientLink` routes to whichever side is active and never runs two sessions in the app
state at once.

## 4. Permissions

| Permission | Phone app | Android client | Used for |
| --- | --- | --- | --- |
| `INTERNET` | already present (updates) | already present (updates) | remote link: signaling HTTP, WebSocket, TURN/DTLS (the default network callback needs no extra permission) |
| `RECORD_AUDIO` | not requested | already present (call audio) | client capture; no WebRTC audio track, so nothing new is asked |
| `BLUETOOTH_SCAN` / `BLUETOOTH_CONNECT` (or fine location ≤ Android 11) | peripheral side | central side, local link only | the remote link starts and keeps running without them (the foreground service starts for a configured room) |
| `FOREGROUND_SERVICE` + `FOREGROUND_SERVICE_CONNECTED_DEVICE` | yes | yes (`LinkService`) | keeps the link alive in the background; call mode adds `PHONE_CALL`/`MICROPHONE` as before |
| `POST_NOTIFICATIONS` | yes | yes | foreground service notification and call/text notifications |

No new permission was added by the remote client.

## 5. Data usage and latency (what is expected, what was measured)

Measured on a device: **nothing yet — BLOCKED** (no devices).

Expected figures from the frame and protocol sizes (to be checked against `adb`/tcpdump on a real run):

| Stream | Per frame (20 ms) | Rate | Per hour (one direction) |
| --- | --- | --- | --- |
| Opus 16 kHz, 32 kbps (default) | ~80 B payload + ~21 B record header/tag + carrier framing ≈ 100–130 B | ~5–6.5 kB/s ≈ 40–52 kbps | ~18–23 MB |
| PCMU 8 kHz (fallback) | 160 B payload + ~21 B overhead ≈ 180–210 B | ~9–10.5 kB/s ≈ 72–84 kbps | ~32–38 MB |
| Control (ping every 25 s, sync, call state) | tens of bytes per message | negligible (< 1 kB/min when idle) | < 1 MB |
| WebSocket ping/pong (25 s, both directions) | 2–6 B frame + overhead | negligible | negligible |

A call is bidirectional → roughly double the audio rows (Opus call ≈ 36–46 MB/h at the relay, less over a data
channel since no WebSocket/TLS framing sits over it). TURN relayed traffic uses the same bytes if TURN relays
the data channel (DTLS/SCTP) or the TLS relay stream. Signalling HTTP is tiny (join, renew, turn, ticket), a
few kB per session.

Latency: an extra network round trip for the join and handshake on a new session (typically 0.3–1 s on mobile
data), then audio travels on the carrier with the phone's normal one-way latency plus playout depth (the same
playout tuning as Bluetooth). WebRTC's own jitter buffer/SRTP is not in the path (no media track), so a lossy link
can add head-of-line delay up to the stall threshold. To measure on a device: ping round-trip (`round_trip_ms` on
the Link screen, from `CentralSession` ping/pong), call audio latency with the phone's test call, bytes with
`adb shell dumpsys netstats` or a capture at TURN, and the link log's path decisions.

## 6. What is verified by a real command in this cycle

| Claim | Evidence | Status |
| --- | --- | --- |
| Audio frames travel as sealed records on both carriers end to end | `RemoteClientTest.aDataChannelLostMidSessionContinuesOnTheRelay` sends an `AudioFrame` over the fake data channel to the fake phone (sealed and opened by the shared core); `RemoteClientTest.theRelayCarriesThePairingAndTheSealedRecords` sends and receives audio over the real local WebSocket; `RemoteAudioTransportTest.audioFlowsBothWaysOverARealClientSessionAndRecoversAfterReconnect` sends 200 Opus frames each way over the real handshake and AES-256-GCM records, then recovers after a cut and a new handshake; the staging end-to-end carries sealed records over the relay and over a real WebRTC DataChannel | **PASS (automated)** |
| The same client session stack carries audio on local and remote | `CentralSession` is unchanged and used by both pipes; `LinkSwitch` routes `sendAudio`/`onAudio` to the active carrier and drops records of an inactive one (`TransportSwitchIntegrationTest`) | **PASS (automated, code + tests)** |
| Drop-late above the 4 KiB backlog, recovery after reconnect | `RemoteAudioTransportTest` measures both (80 frames queued on the pipe drop; after a cut a new handshake and 10 frames each way arrive) and records them in `build/audio-metrics/remote-audio-metrics.properties` (CI artifact `remote-audio-metrics`) | **PASS (automated JVM measurement)** |
| Loss, reordering, duplicates, replay and tampering | `RemoteAudioTransportTest.sealedAudioRecordsMeasuredWithLossReorderingDuplicatesAndReplayProtection`: 3,000 frames (60 s of Opus) through 5 % loss, 2 % duplicates and 3 % swaps; every accepted record authentic, duplicates dropped by the counter, a strict reader rejects a replay, a tampered record changes nothing, an old session's record and a wrong-direction record fail authentication | **PASS (automated)** |
| Jitter buffering conceals a gap and recovers | `RemoteAudioTransportTest.jitterBufferConcealsAGapAndRecoversWithCompletedAudio`: real `PlayoutBuffer` with 0–4 ms arrival jitter and a 200 ms gap; concealed samples, underruns, recovery and the bounded backlog are measured | **PASS (automated JVM measurement)** |
| No WebRTC audio track is created / no new permission | `RemoteClient.beginSession` calls `carrier.start(ice, offer = false)` and `RemoteRtc` creates only a data channel; the client manifest is unchanged and adds no permission; call audio still uses `RECORD_AUDIO` as before | **PASS (automated, build + manifest)** |
| Drop-late on the relay uses the WebSocket queue size; data channel has no drop-late | `RemoteClient.WsPipe.backlog` = `queueSize()`, `DcPipe.backlog` = 0, `CentralSession.MAX_AUDIO_BACKLOG` | **PASS (automated, code)** |
| Opus/PCMU codec frames, playout buffer | Ported rules and tests unchanged (`PlayoutTest`, `ClientCoreTest`, `CallTrackerTest`) | **PASS (automated)** |
| Audio heard on a real remote call, quality, echo, latency, data usage | needs two phones, a SIM and a reachable TURN host; the exact procedure is [DEVICE_TEST_PROCEDURE.md](DEVICE_TEST_PROCEDURE.md) (R1–R6), `tools/device-remote-test.sh` captures the logs; no phone was available in this cycle | **BLOCKED** (all device rows NOT RUN) |

The JVM measurements are transport-level only (sealing/opening, the pipe backlog, the record counter, the
playout buffer); they are not microphone, speaker or radio evidence and do not mark any device row PASS.

In the final CI run on commit `e09c52c` the measurements were uploaded as artifact `remote-audio-metrics`
(artifact id 17434793881, digest `sha256:fb11af1971635d8ca2d40e03f2e9dce5f261fbbfcb08ea83205ef11a84486628`,
584 bytes). Its keys: `opus.*` (frames each way, bytes, `session.frame_roundtrip_us_mean`),
`droplate.dropped_of_80`, `reconnect.*` (recovery ms, frames after reconnect), `sealed.*` (record bytes
min/mean/max, kbps, MB per hour, seal+open µs), `loss.*` (lost, duplicates, reordered, frames delivered,
skipped records, interrupted gaps, auth failures), `security.*` (replay/tamper/old-session/wrong-direction
drop reasons, strict replay rejection) and `jitter.*` (concealed ratio, concealed pulls, underruns, mean
buffered ms, recovery ms, arrival summary). The tests assert the bounds (nothing unauthenticated accepted,
no frame out of order, concealed ratio < 0.25, bounded backlog, recovery after the gap and after a
reconnect); the values themselves are in that artifact and are not copied into this document.


## 7. Open items

1. Real remote call audio in both directions (Opus and PCMU) on Android ↔ Android and Android ↔ iOS — BLOCKED
   (no devices; procedure in [DEVICE_TEST_PROCEDURE.md](DEVICE_TEST_PROCEDURE.md)).
2. Measure latency and data usage on a device against §5 — BLOCKED. The JVM transport measurements are in
   §6 and the CI artifact `remote-audio-metrics`; they do not replace device figures.
3. Data-channel drop-late: `RemoteCarrier` does not expose the SCTP buffered amount; an opt-in field would let
   the client drop late audio frames on a backed-up channel as it does on the relay.
4. A remote call during a network change: the ICE restart path is wired (gateway offers, client answers) and the
   fallback to the relay is tested over a real data channel and relay in the staging end-to-end, but the
   audible gap on a real hand-over between Wi-Fi and cellular is unmeasured — BLOCKED (row R6).
