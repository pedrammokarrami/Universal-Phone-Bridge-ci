# Production readiness report — remote carrier (Android client included)

Repository: `pedrammokarrami/Universal-Phone-Bridge` (private `origin`, public mirror `ci` for Actions).
Branch: `feature/android-remote-client` (forked from the WebRTC phase's `feature/remote-app-integration`).
`main` is untouched (`9f3ef2a`), nothing was merged, nothing was deployed and no production infrastructure or
production credential was modified. Backup branch: `backup/pre-production-validation-2026-12-21` (local, at
`084b99b`).

## Verdict

**Automatically validated and ready for a device validation pass; not yet a store/production release.**

- The production code path for transport switching, the Android client remote link, the signaling server
  (metrics + structured logs), and the real network protocol have all been exercised by real commands in CI
  on this branch, including a real WebRTC DataChannel/TURN/STUN/Caddy-TLS staging stack run in CI.
- **No physical phone test was run** in this cycle (no devices, no SIM pair, no iPhone, no Apple account):
  all device-matrix rows remain NOT RUN/BLOCKED and the audible-call/device/latency/data claims stay open.
- **No store-signed APK/IPA, TestFlight upload, APNs delivery, public staging host or deployment** was done:
  each needs an owner secret, account or host and is listed below with the exact missing item.

## Requirement-by-requirement status

| # | Requirement | Status | Evidence |
| --- | --- | --- | --- |
| 1 | Repo/CI audit: branch, commits, working tree, latest Actions incl. Apple jobs, resolve failures/incomplete builds, verify APK/IPA artifacts, checksums, reproducibility, keep existing features | **PASS** | The branch builds and all CI jobs ran on the final commit (table below); every failure found this mission was fixed and re-verified (Android compile: `ClientLink.scheduler` property; Go: `url` shadowing the `net/url` package; staging: Ubuntu `coturn` occupying 3478, coturn readiness log line; Android tests: probe checking the wrong phone, jitter window measuring trailing silence, old-session receive counter). Artifacts: debug APKs + SHA-256, release APKs (debug-signed in RC, certificate + SHA-256), unsigned IPA + SHA-256, audio metrics, staging logs + CA. Not byte-for-byte reproducible check (no dependency lockfile); see `docs/remote-release.md`. |
| 2 | Bluetooth/Remote integration: actual transport switching, shared state, no duplicate sessions, recovery from Bluetooth and remote loss, cleanup/unpair; integration tests for all transitions, not policy-only | **PASS (automated)**; device **BLOCKED** | `LinkSwitch` extracted from `ClientLink` and shared by `RemoteClient`; `TransportSwitchIntegrationTest` drives the production `LinkSwitch` with two real `CentralSession`s over in-memory wires (real P-256 handshake, AES-256-GCM records): local preferred, remote after 10 s, call keeps remote, local replaces remote, remote loss recovery, local takeover without gap, stop/unpair cleanup, expired pairing. Android JVM; real-phone rows R4/R6/R16 **BLOCKED** (no devices). |
| 3 | Real remote infrastructure: isolated staging environment with HTTPS signaling, WSS, coturn STUN/TURN, TURN over UDP and TCP, TLS certificates, short-lived pairing tickets, device auth, session expiry/revocation, monitoring + structured logs without secrets; no production credentials; document blockers + reproducible scripts if domain/DNS/TLS/hosting unavailable | **PASS (loopback staging in CI)**; public staging host **BLOCKED** | `deploy/staging/` compose (signaling + coturn + Caddy internal CA, loopback), `tools/staging-up.sh` / `tools/staging-down.sh`, `STAGING_DEPLOYMENT_GUIDE.md`. CI job `Staging stack and real WebRTC end-to-end` proves HTTPS through Caddy's CA, WSS, real coturn TURN REST auth, TURN allocations over UDP and TCP (`turnutils_uclient` + `turnutils_peer`), single-use tickets, room rotation, `/metrics`, structured logs without secrets/tickets/SDP/content. Blocker: no domain, DNS record, public host/SSH or hosting account. |
| 4 | WebRTC validation with actual connections: SDP offer/answer, ICE candidates, STUN, TURN relay allocation, DataChannel establishment, DataChannel failure detection, WebSocket fallback, reconnection with fresh tickets, network switching, duplicate message and replay protection | **PASS (real WebRTC in staging CI)**; device **BLOCKED** | `tools/remote-e2e/e2e.py` with aiortc 1.18.0: real offer/answer, host + STUN `srflx` + TURN `relay` candidates, trickled `ice` signal, ICE/DTLS/SCTP DataChannel, `use dc`, Tether handshake + AES-256-GCM records on the DataChannel, DataChannel close detected by the client and a new Tether session on the still-open relay, reconnect after both sockets close with fresh tickets, old-session record refused (auth failure), duplicate record dropped, room rotation with old secret 401. Real Wi-Fi ↔ cellular switch on a phone is R6 **BLOCKED**. |
| 5 | Audio validation: bidirectional audio, sealed audio records, auth/replay protection, ordering/loss, jitter buffering, recovery after reconnect, mic permission handling, background/foreground behaviour; measure latency, packet loss, bandwidth, interruptions; no real-time audio PASS without device evidence | **PASS (JVM transport measurements, automated)**; device audio **BLOCKED** | `RemoteAudioTransportTest` (real handshake/AES-GCM): 200 Opus frames each way, drop-late above 4 KiB, reconnect recovery, 3,000 frames (60 s) with 5 % loss / 2 % duplicates / 3 % swaps, duplicate + strict replay rejection, tamper/old-session/wrong-direction auth failure, playout buffer with 0–4 ms jitter and 200 ms gap; measurements written to `build/audio-metrics/remote-audio-metrics.properties` and uploaded as `remote-audio-metrics`. Mic permission/background on a device and audible quality/latency/interruptions remain **BLOCKED** (`docs/DEVICE_TEST_PROCEDURE.md`). |
| 6 | Device test matrix: automated + manual procedure for Android↔Android, Android↔iOS, iOS↔iOS, Wi-Fi↔Wi-Fi, Wi-Fi↔cellular, NATs, Bluetooth local pairing, Bluetooth→remote fallback; PASS/FAIL/BLOCKED/NOT RUN; no fabricated device results; device-testing package prepared | **BLOCKED / NOT RUN (no devices)**; package ready | `docs/device-matrix.md` (18 rows, all NOT RUN or BLOCKED with reasons), `docs/DEVICE_TEST_PROCEDURE.md` (exact steps/commands/evidence per row), `tools/device-remote-test.sh` (status/install/launch/capture/bluetooth/wifi/matrix), `REAL_DEVICE_VALIDATION_REPORT.md`. No row is marked PASS without device evidence. |
| 7 | Release engineering: debug APK, production release APK, owner-keystore signing workflow, SHA-256 verification; iOS simulator build, unsigned IPA, archive/signing workflow, TestFlight prep, APNs config docs; no invented signing credentials | **PASS (debug/release/unsigned builds automated)**; signed APK/IPA/TestFlight/APNs **BLOCKED** (no secrets) | `remote-rc.yml`: `Android debug APKs` job, release APKs (owner keystore when its secrets exist, otherwise debug-signed and named accordingly). `release-signed.yml` (owner-keystore only, `apksigner` certificate check vs keystore certificate, SHA-256, clear missing-secret error). `ios-signed.yml` + `ios/ExportOptions.plist` (signed archive, export, TestFlight upload via App Store Connect API key, named missing-secret errors). `docs/IOS_SIGNING.md`, `docs/APNS_SETUP.md`. No credential was invented; signed workflows are manual and not run without the owner's secrets. |
| 8 | Security audit: pairing auth, one-time QR tickets, token expiration, replay protection, key rotation, device revocation, TURN credential expiration, relay privacy, session isolation, sensitive data exclusion from logs; add automated regression tests | **PASS (automated rows)**; device rows **BLOCKED** | `server/signaling/metrics_test.go`: logs and `/metrics` hold no room/secret/ticket/SDP/`Authorization`/body; counters move for drops/rate limits/wake outcomes/TURN; rooms isolated; TURN credentials expire, are room+secret scoped and bounded 60 s…24 h. `RemoteAudioTransportTest` replay/duplicate/tamper/old-session/wrong-direction tests. Staging e2e: duplicate + old-session replay over real WSS, single-use tickets, rotation, 401 on wrong secret and reused tickets, log/metrics leak check. `docs/remote-security-audit.md` rows 1–9 + 15 updated with the new evidence; devices R10–R14 remain BLOCKED/NOT RUN. |
| 9 | Deliverables: update `BUILD_REPORT.md`, `docs/remote-audio-network.md`, `docs/remote-security-audit.md`, `docs/device-matrix.md`, `docs/remote-release.md`; create `REAL_DEVICE_VALIDATION_REPORT.md`, `PRODUCTION_READINESS_REPORT.md`, `STAGING_DEPLOYMENT_GUIDE.md` with exact commits, CI job ids, artifact hashes, test commands, real execution evidence | **PASS** | This report, `REAL_DEVICE_VALIDATION_REPORT.md`, `STAGING_DEPLOYMENT_GUIDE.md`, `BUILD_REPORT.md` §3d, the updated docs above, the CI run table below with job ids and artifact names/checksums where downloaded. |
| 10 | Git policy: work on `feature/android-remote-client`, backup before risky changes, commit and push completed work, keep `main` unchanged, no merge, no production deploy | **PASS** | Branch `feature/android-remote-client`; backup branch `backup/pre-production-validation-2026-12-21` at `084b99b`; `main` unchanged at `9f3ef2a`; all commits pushed to `origin` and `ci`; no PR, no merge, no deploy. |

## What changed in code this mission

- Android client:
  - `LinkSwitch` (new) + `LinkCarrier`: one switching core for local Bluetooth and remote; `ClientLink` is a
    thin adapter over `BleCentral` + `RemoteClient`; `RemoteClient` implements `LinkCarrier` (ping now a block
    body, `send` with explicit `expectReply`).
  - `TransportSwitchIntegrationTest` (new, 5 tests) over real `CentralSession`s and in-memory wires.
  - `RemoteAudioTransportTest` (new, 3 tests) over real handshake/AES-GCM and the real `PlayoutBuffer`,
    writing measurements to `build/audio-metrics/remote-audio-metrics.properties`.
  - `RemoteClientTest` updated for the explicit `expectReply`.
- Signaling server (Go):
  - `metrics.go` (new): process-wide Prometheus counters/gauges; `/metrics` route.
  - `server.go`: route/status wrapper that logs one structured line per HTTP answer with fixed fields only,
    counts auth failures/rate limits, logs `ws open`, counts TURN credentials, wake outcomes; `handleMetrics`.
  - `hub.go`: frame/byte counters, dropped/no-peer, rate-limit/too-large counters, `ws closed` log with
    room/role/code/reason.
  - `apns.go`: request URL renamed `endpoint` so `net/url` is not shadowed; APNs errors strip the request URL
    so the device token cannot reach a log line.
  - `metrics_test.go` (new): logs/metrics secret & content leakage, counters, room isolation, TURN expiry and
    bounds tests.
- Staging + e2e:
  - `deploy/staging/` (compose, Caddyfile, `.env.example`, `.gitignore`),
    `server/relay/turnserver.conf.template.staging`, `tools/staging-up.sh`, `tools/staging-down.sh`.
  - `tools/remote-e2e/e2e.py` + `requirements.txt`: real HTTPS/WSS/TURN/WebRTC validation.
- CI:
  - `remote.yml`: new client test filters, audio metrics artifact, `Staging stack and real WebRTC end-to-end`
    job with evidence artifacts, Ubuntu coturn service stopped before staging.
  - `remote-rc.yml`: `Android debug APKs` job, audio metrics artifact.
  - `release-signed.yml` (new), `ios-signed.yml` (new), `ios/ExportOptions.plist` (new).
- Docs/tools: `STAGING_DEPLOYMENT_GUIDE.md`, `REAL_DEVICE_VALIDATION_REPORT.md`,
  `PRODUCTION_READINESS_REPORT.md`, `tools/device-remote-test.sh`, `docs/DEVICE_TEST_PROCEDURE.md`,
  `docs/APNS_SETUP.md`, `docs/IOS_SIGNING.md`, updated `docs/device-matrix.md`,
  `docs/remote-audio-network.md`, `docs/remote-security-audit.md`, `docs/remote-release.md`,
  `docs/production-readiness.md`, `BUILD_REPORT.md`.

## CI on the final commit

FINAL_CI_TABLE

## Reproducing locally

```sh
# Android client tests (the switch, audio transport and remote link tests)
cd android && ./gradlew :client:testDebugUnitTest

# Go signaling server tests (race detector), including metrics/logging/security tests
cd server/signaling && go vet ./... && go test -race ./...

# Staging stack and real WebRTC end-to-end (needs Docker, coturn tools and Python 3.12)
sudo sh tools/staging-up.sh
python3 -m venv .venv && .venv/bin/pip install -r tools/remote-e2e/requirements.txt
.venv/bin/python tools/remote-e2e/e2e.py
sudo sh tools/staging-down.sh

# Device validation (two adb phones)
tools/device-remote-test.sh status
tools/device-remote-test.sh install --phone-apk dist/Tether-debug-<sha>.apk --client-apk dist/Tether-Client-debug-<sha>.apk
tools/device-remote-test.sh launch
# then follow docs/DEVICE_TEST_PROCEDURE.md row by row and capture each step
```

## Exact remaining blockers (no unsupported PASS)

1. **No physical devices in this cycle** (no two Android phones, no iPhone, no SIM pair) → all 18 device rows
   in `docs/device-matrix.md` are NOT RUN/BLOCKED; no device audio, latency, data usage, Bluetooth
   hand-over, Wi-Fi↔cellular switch, airplane-mode, reboot, revoke or real-device PushKit result exists.
   Next: run `docs/DEVICE_TEST_PROCEDURE.md` and attach the captured evidence per row.
2. **No owner Android keystore secrets** (`TETHER_KEYSTORE_BASE64`, `_PASSWORD`, `_ALIAS`, `_KEY_PASSWORD`)
   → store-signed release APKs not built (`Signed Android release (owner keystore)` is ready and fails
   clearly naming the missing secret). RC APKs are debug-signed.
3. **No Apple Developer account / signing identity / provisioning profile / App Store Connect API key** → no
   signed IPA or TestFlight upload (`Signed iOS archive (TestFlight)` ready); the unsigned IPA is built for
   sideloading.
4. **No APNs `.p8` key / Apple account** → PushKit wake not delivered on a device (unit tests only; see
   `docs/APNS_SETUP.md`).
5. **No domain, DNS record, public host or hosting account** → no public staging host, no public ACME
   certificate, no public-network TURN allocation (CI proves all of it on loopback with Caddy's internal CA
   and real coturn).
6. **Deployment** was not done by design (no merge to `main`, no deploy to production).
