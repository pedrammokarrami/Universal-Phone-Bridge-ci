# Remote bridge, production readiness (working plan)

Branch `feature/remote-app-integration`, baseline `10f45cb`. Nothing here is merged to `main`
and nothing is deployed: every step is a commit on the feature branch with its own evidence.

## Checkpoint

- `backup/pre-production-readiness-2026-12-21` — the branch as it was before this work
  (`29cc1e5`, the passing public CI run).
- `feature/remote-app-integration` — this work, one commit per phase.

## Order of work

1. **Transport.** `tether-rtc/1` signaling relayed as opaque text over the existing WebSocket;
   one ordered, reliable DataChannel carrying the same sealed Tether records; ICE/STUN/TURN
   credentials from `/v1/turn`; ICE restart on a network change; a deadline after which both
   sides fall back to the WebSocket relay, decided once per session by the gateway.
2. **Apps.** Android gateway and iPhone client both negotiate the carrier, deliver the record
   stream over the chosen path, and keep the local (Bluetooth) behaviour untouched.
3. **Devices.** The matrix in `docs/device-matrix.md`. A row is only PASS with a real device
   run; without devices the rows stay BLOCKED and say what was measured instead.
4. **Release.** Signed Android artifact when a keystore is configured; an unsigned iOS archive
   otherwise, never a fake IPA. Security, battery and data review written down with its limits.

## Rules this work follows

- Voice keeps travelling as Tether audio records (end-to-end sealed) over the WebRTC data path.
  DTLS-SRTP media tracks are **not** adopted: they need `RECORD_AUDIO`, and the app deliberately
  holds no microphone permission (call audio is captured and injected by the privileged helper),
  so a WebRTC media track would add a second, permission-heavy audio path next to the one the
  telephony bridge uses. See `docs/production-readiness.md` §"Voice" in the release report.
- The server stays content-blind: it relays SDP/ICE text byte-for-byte and stores no media.
- No feature is removed or rewritten: local (Bluetooth) pairing, SMS, calls and extensions keep
  working exactly as they did, and the WebSocket relay stays as the fallback carrier.

## Android client (next phase, branch `feature/android-remote-client`)

The Android client (`android/client`) now has the same remote mode as the iPhone client: a QR code with
the remote items stores the room, the client joins as `client`, answers the gateway's WebRTC offer and
follows its path decision (relay as fallback and when the data channel is lost). The shared Android
pieces (signaling API, room settings, TURN credentials, WebRTC carrier) moved into the `:remote`
library (`android/remote`) used by both the phone app and the client. Details and evidence:

- [ANDROID-CLIENT.md](ANDROID-CLIENT.md) § Remote mode
- [remote-security-audit.md](remote-security-audit.md) (phase 4: pairing, replay, rotation, expiry,
  revocation, relay privacy, ICE credentials, network change, disconnect recovery, plus logs/metrics privacy)
- [remote-audio-network.md](remote-audio-network.md) (phase 3: sealed audio records, receive/send
  paths, permissions, data and latency expectations; JVM transport measurements in `remote-audio-metrics`)
- [device-matrix.md](device-matrix.md) (rows for the Android client; every device row stays
  NOT RUN/BLOCKED without two phones; procedure in [DEVICE_TEST_PROCEDURE.md](DEVICE_TEST_PROCEDURE.md))
- [remote-release.md](remote-release.md) (debug APKs, owner-keystore signing workflow, iOS signing/TestFlight
  workflow, APNs setup: [APNS_SETUP.md](APNS_SETUP.md), [IOS_SIGNING.md](IOS_SIGNING.md))
- [STAGING_DEPLOYMENT_GUIDE.md](../STAGING_DEPLOYMENT_GUIDE.md) (loopback staging stack with Caddy internal CA,
  signaling, coturn and the real-WebRTC end-to-end; the public staging host is blocked on a domain/host)
- [REAL_DEVICE_VALIDATION_REPORT.md](../REAL_DEVICE_VALIDATION_REPORT.md) (device rows and honest blockers)
- [PRODUCTION_READINESS_REPORT.md](../PRODUCTION_READINESS_REPORT.md) (final PASS/FAIL/BLOCKED assessment)
- [BUILD_REPORT.md](../BUILD_REPORT.md) § 3c and § 3d (PASS/FAIL/BLOCKED matrix and the exact remaining
  blockers)
