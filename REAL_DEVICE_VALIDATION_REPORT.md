# Real-device validation report — remote carrier (Android client included)

Branch: `feature/android-remote-client`. Nothing was merged to `main`, nothing was deployed, no production
infrastructure was changed. This report says honestly what was run on real network stacks in CI and what could
**not** be run because no physical devices were available.

## Verdict in one paragraph

No physical phone, iPhone, SIM pair, Apple Developer account or APNs key was available in this cycle, so **no
device test was run and no row of [docs/device-matrix.md](docs/device-matrix.md) is marked PASS**. What was
achieved instead: the transport switching is now one shared `LinkSwitch` core with integration tests over real
Tether sessions; audio transport has JVM measurements over real sealed records; the signaling server has
prometheus metrics and safe structured logs with tests; and a real, isolated staging stack (Caddy internal CA,
real signaling server, real coturn, real aiortc WebRTC peers) runs in CI and validates HTTPS, WSS, TURN (UDP and
TCP), WebRTC offer/answer, STUN `srflx` and TURN `relay` candidates, the DataChannel, the WebSocket fallback,
replay/duplicate rejection, fresh-ticket reconnection, secret rotation, and log/metrics hygiene. Those are real
network executions, but they are **not** device results. Device validation needs the two phones and the
procedure in [docs/DEVICE_TEST_PROCEDURE.md](docs/DEVICE_TEST_PROCEDURE.md); the helper script
`tools/device-remote-test.sh` checks the devices, installs the APKs, toggles Bluetooth/Wi-Fi and captures the
evidence.

## 1. Device test matrix (all rows)

Statuses: **PASS** (run on devices with evidence), **FAIL**, **BLOCKED**, **NOT RUN** (ready, no evidence yet).
None was attempted on hardware this cycle.

| # | Row (docs/device-matrix.md) | Status | Blocker / what is needed |
| --- | --- | --- | --- |
| 1 | Local Bluetooth pairing, SMS, call, no internet | NOT RUN | Two Android phones with Bluetooth and a SIM |
| 2 | Android ↔ Android, same Wi-Fi, remote room | NOT RUN | Two Android phones; reachable signaling/TURN |
| 3 | Android ↔ Android, mobile data on both | NOT RUN | Two Android phones with mobile data; reachable server |
| 4 | iPhone ↔ Android, same Wi-Fi | BLOCKED | An iPhone with the app and an Apple signing identity/account |
| 5 | iPhone ↔ Android, iPhone on mobile data | BLOCKED | Same as row 4 |
| 6 | Network change during a session (Wi-Fi → mobile data) | NOT RUN (Android) / BLOCKED (iOS) | Two phones; manual Wi-Fi/cellular switch |
| 7 | Internet cut for 60 s, then restored | NOT RUN | Two phones; airplane mode / network cut |
| 8 | Phone reboot with the app installed | NOT RUN | Phone with the app and a SIM |
| 9 | Session recovery after the iPhone app is killed | BLOCKED | iPhone and (for a wake) an APNs key |
| 10 | SMS sent from the client, received on the phone's SIM | NOT RUN | Two phones, a SIM with SMS service |
| 11 | Call dialed from the client, answered on the phone, two-way audio | NOT RUN | Two phones, a SIM, the privileged audio helper on the phone |
| 12 | Background for 10 min, then a text arrives | NOT RUN | Two phones |
| 13 | Security: wrong secret / rotated secret / expired room | NOT RUN | Two phones; can use a staging room |
| 14 | Relay cannot read content: capture at the server | BLOCKED | A TLS-terminating public/staging host or a device capture |
| 15 | Android client: remote pairing from QR, then unpair | NOT RUN | Phone + Android client phone |
| 16 | Android client: local Bluetooth and remote on one phone (walk out and back) | NOT RUN | Phone + Android client phone |
| 17 | Android client: remote call during a call (local out of range) | NOT RUN | Same, plus a SIM and audio helper |
| 18 | Android client: remote REJECT 2 (secret rotated on the phone) | NOT RUN | Phone + Android client phone |

The exact steps for each row, the commands, the expected log lines and the evidence names are in
[docs/DEVICE_TEST_PROCEDURE.md](docs/DEVICE_TEST_PROCEDURE.md).

## 2. What ran without devices (real commands, CI)

| Area | What ran | Evidence | Status |
| --- | --- | --- | --- |
| Transport switching | `TransportSwitchIntegrationTest` drives the production `LinkSwitch` with two real `CentralSession`s (real P-256 handshake, AES-256-GCM records over in-memory wires): local preferred, remote after 10 s, call keeps remote, local replaces remote, remote loss recovery, stop/unpair cleanup, expired pairing | `:client:testDebugUnitTest` in CI (Android app remote tests / release APK jobs) | **PASS (automated)** |
| Audio transport | `RemoteAudioTransportTest`: 200 Opus records each way over real sealed sessions; drop-late above the 4 KiB pipe backlog; reconnect recovery; 3,000 records (60 s) with 5 % loss / 2 % duplicates / 3 % reordering, duplicate and strict replay rejection, tamper/old-session/wrong-direction auth failure; playout buffer with 0–4 ms jitter and a 200 ms gap | `:client:testDebugUnitTest`; measurements in `android/client/build/audio-metrics/remote-audio-metrics.properties` uploaded as CI artifact `remote-audio-metrics` | **PASS (JVM measurements; not device audio)** |
| Signaling server | Go tests with race detector incl. `metrics_test.go` (logs/metrics hold no secret, ticket, SDP or content; counters for drops, rate limits, wake outcomes, TURN; rooms isolated; TURN credentials expire, are scoped and bounded) and all existing server tests | `Signaling server (Go)` job | **PASS** |
| Staging Stack | Caddy internal CA + signaling + coturn on loopback via `tools/staging-up.sh`, torn down by `tools/staging-down.sh` | `Staging stack and real WebRTC end-to-end` job 156756623355 (PASS, 1m 05s; `Remote bridge` run 50795555192) | **PASS (CI, loopback staging)** |
| WebRTC end-to-end | `tools/remote-e2e/e2e.py` with real aiortc peers: HTTPS/WSS, tickets, Tether protocol over the relay and a real DataChannel, STUN/Ice/TURN candidates, DataChannel loss → relay, reconnect with fresh tickets, rotation, `turnutils_uclient` TURN UDP and TCP | `Staging stack and real WebRTC end-to-end` job 156756623355 (33 PASS lines); evidence artifact `staging-e2e-evidence` id 17434713002, digest `sha256:e28a15fcfa6116f7d09cd77be12131975c681ee2f20d733c5606d84511b714ee` | **PASS (real WebRTC in CI, not a device)** |
| Android builds | `:app:assembleDebug`, `:client:assembleDebug`, `:app:assembleRelease`, `:client:assembleRelease`, debug APKs uploaded; release APKs debug-signed (no keystore secret) | `Android debug APKs` job 156756619294 (PASS, 2m 12s; artifact `android-debug-e09c52c…` id 17435282403, digest `sha256:31c9c116feb2ae7d4ee636439de1e618218e2f544f62bd635f93b5fbef7dcc3a`); `Android release APK` job 156756618735 (PASS, 5m 51s; artifact `android-release-e09c52c…` id 17436130748, digest `sha256:0408890bffb317bebc303e6d97290bd8e9771ad6d75c53ae673cabc39917734f`) | **PASS (debug-signed release APKs)** |
| Apple builds | Debug simulator build, pairing model tests, unsigned Release build and unsigned IPA packaging with `WebRTC.framework` inside | `Apple app build and remote pairing tests`, `Apple unsigned IPA (sideload)` jobs — see the final CI table in `PRODUCTION_READINESS_REPORT.md` | see `PRODUCTION_READINESS_REPORT.md` |
| Release signing workflows | `Signed Android release (owner keystore)` and `Signed iOS archive (TestFlight)` are written but have not been run with the owner's secrets | Files only; not run | **BLOCKED** (no keystore / Apple secrets) |

## 3. What is needed to finish device validation

1. Two Android phones (one with the SIMs as the gateway, one as the client), USB debugging, and the debug APKs
   from `remote-rc.yml` (or release APKs from the RC workflow).
2. A signaling/TURN server reachable from both phones over the internet (a public staging host per
   [STAGING_DEPLOYMENT_GUIDE.md](STAGING_DEPLOYMENT_GUIDE.md) §2, or the production compose).
3. Run `tools/device-remote-test.sh status`, `install`, `launch`, then follow
   [docs/DEVICE_TEST_PROCEDURE.md](docs/DEVICE_TEST_PROCEDURE.md) row by row, `capture <STEP>` after each step,
   and attach the captured folder to the row. Only then mark a row PASS or FAIL.
4. For rows 4, 5, 9, 13: an iPhone with the iOS app from a signed build (TestFlight per
   [docs/IOS_SIGNING.md](docs/IOS_SIGNING.md)), an Apple Developer account, and — for the PushKit wake — the
   server APNs settings in [docs/APNS_SETUP.md](docs/APNS_SETUP.md).
5. For row 14: a packet capture at the staging/production server (or at TURN) during a known SMS/call and a grep
   for the marker text.

## 4. Exact remaining blockers (no fabricated results)

- No physical Android phones or iPhone were available to this session → **all 18 device rows are NOT RUN or
  BLOCKED** and no audible/latency/data measurement exists on a device.
- No domain, DNS record, public host/SSH access or hosting account → no public staging host, no ACME
  certificate, no public-network TURN allocation.
- No Android keystore secrets (`TETHER_KEYSTORE_BASE64`, password, alias, key password) → no store-signed release
  APK from the new workflow (the RC workflow still produces debug-signed APKs and says so).
- No Apple Developer team, Distribution certificate, provisioning profile or App Store Connect API key → no
  signed IPA, no TestFlight upload.
- No APNs `.p8` key / iPhone → no PushKit wake delivered to a device (the Go APNs unit tests pass).
- No merge to `main` and no deployment were performed, by design.
