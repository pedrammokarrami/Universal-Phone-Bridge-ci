# Build report — Universal Phone Bridge (tether-relay/1)

This report states exactly what was built, what CI ran, and what still needs a
real phone or an Apple/Android account. Nothing is marked PASS unless a real
command exited 0 and the run link is below.

## 1. Repositories and commits

| Item | Value |
| --- | --- |
| Upstream (unchanged) | https://github.com/amirwmr/tether — MIT, `upstream` remote kept |
| Deliverable repository | https://github.com/pedrammokarrami/Universal-Phone-Bridge (private) |
| Public CI mirror | https://github.com/pedrammokarrami/Universal-Phone-Bridge-ci (public; remote `ci`) |
| Base commit (upstream) | `e0a79c1` — Release 1.3.8 (2026-12-09) |
| First feature commit | `35f6102` — signaling server, TURN/Docker, remote protocol, SDK layer |
| Branch | The remote bridge work is on `feature/remote-app-integration` (HEAD `d7f73c7`); the Android client's remote link is on `feature/android-remote-client` (HEAD below, created from `d7f73c7`); `main` is still at `9f3ef2a` (not merged) |
| Backup branches | `backup/pre-remote-integration-2026-12-21` at `main` `9f3ef2a`; `backup/pre-production-readiness-2026-12-21` at `29cc1e5`; `backup/pre-android-client-2026-12-21` at `d7f73c7` — all local only, nothing else is on them |
| Licence and attribution | Tether's MIT `LICENSE` and `NOTICE` are kept; new third-party notices added for gorilla/websocket, coturn, Caddy, OkHttp |

The clone was made once (`clone_repository https://github.com/amirwmr/tether`).
The new GitHub repository was created empty and the full history pushed to it,
so no upstream commit was rewritten or changed. `upstream` still points at
`https://github.com/amirwmr/tether.git`. The private repository's GitHub Actions
billing failed, so the same branch is also pushed to the public CI mirror; every
result below is from the public mirror's `Remote bridge` workflow.

## 2. What exists in this version

| Area | Status | Where |
| --- | --- | --- |
| Tether's Local mode (BLE, Android app, iOS app, helper, clients) | **Preserved; source unchanged** | `android/`, `ios/`, `protocol/PROTOCOL.md` |
| Transport contract (Local first, Remote fallback, no message code knows the transport) | **Implemented** | `protocol/TRANSPORT.md` |
| Remote carrier contract (`tether-relay/1`: pair link, HTTP API, WebSocket, TURN, PushKit, security) | **Implemented (spec + server)** | `protocol/REMOTE.md`, `protocol/remote-vectors.json` |
| Go signaling server: room register/join/renew/rotate/push, hashed secret store, single-use tickets, opaque binary/text relay, rate limits, wake, expiry | **Implemented; Go tests pass in CI** | `server/signaling/` |
| TURN: coturn template with `use-auth-secret`, no CLI, private peers denied, short-lived REST credentials endpoint | **Implemented; startup + STUN verified in CI** | `server/relay/`, `server/signaling/auth.go` |
| HTTPS, Docker image, Compose (`signaling`, `coturn`, `caddy`), env example | **Implemented; image build + `/healthz` pass in CI** | `deploy/`, `.github/workflows/remote.yml` |
| Kotlin remote pairing/QR link, auth/secret hash, local-first policy + tests | **Implemented; tested in CI** | `android/core/.../core/remote/`, `RemoteTest.kt` |
| Swift remote pairing/QR link, auth/secret hash, local-first policy + tests | **Implemented; tested in CI** | `ios/TetherCore/.../Remote.swift`, `RemoteTests.swift` |
| iOS PushKit wake sender (APNs ES256 provider token, payload = room id only, rate-limited) | **Implemented + Go tests (fake APNs transport)** | `server/signaling/apns.go` |
| Remote gateway/client adapters wired into the apps' Hub/TetherLink, connection management and UI | **Implemented; unit tests pass in CI (Android remote gateway/settings/pairing tests, iOS pairing model tests)** | `android/app/.../link/RemoteSettings.kt`, `RemoteApi.kt`, `RemoteGateway.kt`, `ui/PairActivity.kt`; `ios/Tether/.../Remote.swift`, `TetherLink.swift`, `Model/AppModel.swift`, `App/TetherApp.swift`, `Views/LinkViews.swift` |
| iOS PushKit registration in the app (token upload to `/v1/rooms/push`) | **Implemented in the app; unit build + tests pass; real APNs delivery not tested** | `ios/Tether/App/TetherApp.swift` (`RemotePush`) |
| Android background/foreground remote connection handling | **Implemented (LinkService foreground service + network callback + reconnect); not tested on a physical phone** | `android/app/.../link/LinkService.kt`, `RemoteGateway.kt` |
| WebRTC DataChannel carrier | **Implemented in all three apps** (Android phone app, Android client, iPhone app); the shared Android pieces live in `:remote`; CI builds them against the real stacks; a device connection is BLOCKED | `protocol/REMOTE.md` §6, `android/remote/`, `ios/Tether/Remote/RemoteWebRTC.swift` |
| Android remote client (remote room from the QR code, WebRTC data channel or relay, local-first link) | **Implemented; remote and link tests pass in CI**; a real Android ↔ Android or Android ↔ iPhone remote session is BLOCKED (no devices) | `android/client/.../link/ClientLink.kt`, `RemoteClient.kt`, `android/remote/`, `android/core/.../remote/` |
| Real device tests (Android SIM + iPhone/Android client, remote SMS/call/audio) | **BLOCKED — no physical devices in this session** | `docs/device-matrix.md` |
| Signed release APK with the project's own keystore | **BLOCKED — no keystore/secret available** | `INSTALL.md` |
| Signed IPA / Apple Developer signing | **BLOCKED — no Apple team/certificate available** | `INSTALL.md` |
| Payments | **Not implemented by design** | `BUSINESS_PLAN.md` |

## 3. Tests and CI evidence

`.github/workflows/remote.yml` runs on every push (Go, Kotlin remote, Swift
remote, coturn, Docker image, Android app remote tests, Apple app build and
remote pairing tests). Tether's own `.github/workflows/ci.yml` only runs on a
push to `main` or on a pull request, so it has not run on this feature branch.
A job is PASS only when GitHub reports its conclusion as "success".

### Feature branch commit `10f45cb` (earlier phase)
Run: https://github.com/pedrammokarrami/Universal-Phone-Bridge-ci/actions/runs/50704726139

| Job | Result | Job id |
| --- | --- | --- |
| Signaling server (Go): `go vet`, `go test -race` | **PASS** | 156461509937 |
| Kotlin remote library (JVM): `:core:test` incl. `RemoteTest` | **PASS** | 156461510019 |
| Swift remote library (Linux): `swift test --filter RemoteTests` incl. shared vectors | **PASS** | 156461509802 |
| Coturn startup and STUN reply (real coturn, UDP Binding) | **PASS** | 156461509755 |
| Signaling image builds and boots (Docker build + `/healthz`) | **PASS** | 156461509858 |
| Android app remote tests: `RemoteGatewayTest`, `RemoteSettingsTest`, `RemotePairScreenTest` | **PASS** | 156461509922 |
| Apple app build and remote pairing tests: Swift SDK tests, XcodeGen, unsigned simulator app build, `RemotePairingModelTests` on the simulator | **PASS** (8m 7s) | 156461509900 |

### Earlier run on `70b332c` (kept for the record)

Run: https://github.com/pedrammokarrami/Universal-Phone-Bridge-ci/actions/runs/50703586783

| Job | Result | Job id |
| --- | --- | --- |
| Signaling server (Go) | **PASS** | 156457851971 |
| Kotlin remote library (JVM) | **PASS** | 156457851573 |
| Swift remote library (Linux) | **PASS** | 156457851932 |
| Coturn startup and STUN reply | **PASS** | 156457851814 |
| Signaling image builds and boots | **PASS** | 156457852117 |
| Android app remote tests | **FAIL**: `RemotePairScreenTest` line 39 expected a text starting with "expires in", but the line is "host · expires in N days" | 156457851886 |
| Apple app build and remote pairing tests | **FAIL**: `Section("Remote access") { … } footer:` did not compile on Xcode 16.4 / iOS 16 target | 156457852022 |

Both failures were fixed in `10f45cb` (expiry assertion uses `contains`; the
remote section uses `header:`/`footer:` form like the paired-state section).

### Earlier commits on the feature branch

| Commit | What CI found | Fixed in |
| --- | --- | --- |
| `35f6102` | Go tests and signaling image PASS; coturn first check timed out; Swift policy test failed (grace did not start on the first local-down); hygiene failed on the missing `BUILD_REPORT.md`; Docs `site` failed on Pages | `391fde7`, `3dbc647` |
| `391fde7` | Kotlin remote PASS; hygiene PASS; coturn still failed (Ubuntu's packaged coturn had already bound 3478); Swift policy still needed the initial local-down fix | `3dbc647`, `42c5edd` |
| `3dbc647` | Go, Kotlin remote, Kotlin library, signaling image, hygiene and swift-reference PASS; coturn log showed "Address already in use" from the Ubuntu service | `42c5edd` |
| `42c5edd` | On the private repository, before the billing block: Go, Kotlin remote, coturn, Docker, Swift remote and Android PASS; Apple was still running; Docs `site` failed only because Pages is not enabled | Apple job and the app wiring followed in `9e32b46`, `3ad7d66`, `70b332c`, `10f45cb` |
| `9e32b46` | Private repository Actions then failed with the billing error (no job started), so the public CI mirror was created | `3ad7d66`, `70b332c`, `10f45cb` |

A failing job is never listed as passing. Remote on a physical phone is not
covered by any of these jobs; it is BLOCKED below.

## 3b. Production readiness: the WebRTC carrier (commits `24b9ef7` … )

Baseline for this phase: `10f45cb` (all seven remote jobs green). Checkpoint:
`backup/pre-production-readiness-2026-12-21` at `29cc1e5`. Nothing is merged to
`main` and nothing is deployed.

| Capability | Status | Evidence |
| --- | --- | --- |
| `tether-rtc/1` signaling relayed by the server (offer/answer/ice/use/bye) | **PASS** | Go test `TestRtcSignalingIsRelayedOpaqueAndNeverStored`: frames arrive byte-for-byte; the store holds no SDP, candidate or address |
| Shared path rule (deadline, fallback, late channel, late `use`, no carrier) | **PASS** | `RtcTest` (JVM, 11 cases) and `RemoteTests.testRtcPathPolicyGatewayAndClient` (Swift) |
| Android data channel carrier (`io.github.webrtc-sdk:android`) | **PASS (builds), BLOCKED (device)** | `:app:compileReleaseKotlin` and `:app:assembleRelease` in CI; a real ICE connection needs a device |
| Gateway decides once and announces `use dc` / `use ws` | **PASS** | `RemoteGatewayTest`: a fake carrier opens → `webrtc` transport delivered, `use dc` sent, relay sees no record; a failed carrier → relay + `use ws` |
| Records that cross the channel before the session attaches | **PASS** | `RtcTransportTest` (buffer, replay, one-shot close, refused send) |
| ICE/TURN credentials from `POST /v1/turn` | **PASS (config)**, startup tested in CI (coturn job) | `TurnConfigTest` (Kotlin), `TurnConfig.parse` (Swift) |
| ICE restart on a network change | **PASS (wiring)** | `RemoteGatewayTest` asserts `restartIce()` on a live session; a device is needed to see new candidates |
| Fallback when WebRTC does not work at all | **PASS (rule + wiring)** | `noCarrier`, deadline and failure paths; the relay always stays open |
| iPhone carrier (`stasel/WebRTC` 159.0.0, `#if canImport(WebRTC)`) | **PASS (builds)** when the Apple job resolves the package; device BLOCKED | `ios/Tether/Remote/RemoteWebRTC.swift` |
| Voice over the data channel (Tether audio records) | **Implemented, BLOCKED (device)** | protocol/REMOTE.md §6.4 |
| DTLS-SRTP media track | **Not adopted** (would need `RECORD_AUDIO`; audio comes from the privileged helper) | §6.4, this report §"Voice" |
| Android ↔ Android over the internet | **Not implemented** (the Android client app has the BLE link only) | See "Remaining for release" |
| Real device matrix (SMS, calls, audio, network change, reboot) | **BLOCKED** | `docs/device-matrix.md`, every row NOT RUN |

### CI evidence for this phase — final run on `9c62adc`

All nine jobs reported **success** on the branch head `9c62adc` (no run page URL was recorded
in this session; the job ids are below and each opens from the branch's Actions tab):

| Job | Result | Job id |
| --- | --- | --- |
| Signaling server (Go), race detector, incl. the RTC relay test | **PASS** (39s) | 156636214143 |
| Kotlin remote library: `:core:test` incl. `RtcTest` (11 cases) | **PASS** (48s) | 156636214484 |
| Swift remote library (Linux): `RemoteTests` incl. RTC and path-policy tests | **PASS** | 156636214611 |
| Coturn startup and STUN reply | **PASS** (22s) | 156636214565 |
| Signaling image builds and boots | **PASS** (22s) | 156636214703 |
| Android app remote tests: gateway, settings, pairing screen, TURN config, RTC transport | **PASS** (1m 37s) | 156636214688 |
| Android release APK: tests, `:app:assembleRelease`, artifact + certificate + SHA-256 | **PASS** (debug-signed, 3m 57s) | 156636414409 |
| Apple app build and remote pairing tests: Swift SDK tests, XcodeGen, Debug simulator build, `RemotePairingModelTests` | **PASS** (12m 19s) | 156636214395 |
| Apple unsigned IPA (sideload): Release build with `WebRTC.framework` embedded | **PASS** (12m 22s) | 156636414786 |

The Android release APK job is the strongest build evidence for the WebRTC integration on that
side: `:app:compileReleaseKotlin` and `:app:assembleRelease` both consume
`io.github.webrtc-sdk:android:137.7151.05` and produce an installable APK. The Apple jobs are the
equivalent for `stasel/WebRTC` 159.0.0: the simulator app builds with the framework linked and its
pairing tests pass, and the Release archive embeds it. Both artifact jobs ran with the CI debug key
for Android (no release keystore secret in the repository) and unsigned for Apple.

Every job that failed before this run pointed at a real defect and was fixed on this branch, never on
`main`: the server relay test's frame order, the Kotlin and Swift `RtcSignal`/`RtcPathPolicy` tests,
the Android app's fake-carrier offer test and gateway compilation, the Apple app's WebRTC calls
(`Int32`, the missing enum case, the switch returns), and XcodeGen's `embed`. None of them is hidden:
the commit messages say what broke and what changed.

### 3c. Android remote client and production validation (`feature/android-remote-client`)

Baseline: `d7f73c7` (head of the WebRTC phase). Work branch: `feature/android-remote-client`
(backup branch `backup/pre-android-client-2026-12-21` at `d7f73c7`). Nothing is merged to
`main` and nothing is deployed. The phase added the Android client's remote link and moved
the Android remote carrier pieces into the shared `:remote` module (`android/remote`), used
by the phone app and the client.

PASS / FAIL / BLOCKED matrix (nothing is PASS without a real run below or a named test):

| # | Scope of this mission | Status | Evidence |
| --- | --- | --- | --- |
| 1 | Phase 1 — Shared `:remote` module (signaling HTTP API, room settings, TURN credentials, WebRTC carrier) used by the app and the client, no parallel architecture | **PASS** | commit `6fa0aae`: all 7 `Remote bridge` jobs passed (Go, Kotlin, Swift, coturn, signaling image, Android app remote tests, Apple app tests) |
| 2 | Phase 1 — Android client remote controller: join as `client` with the bearer ticket, QR pairing token used once, WebRTC offer answered, `use dc`/`use ws`, 4 s deadline fallback, data channel lost → relay, reconnect back-off with a fresh ticket, REJECT 2/3, keep-alive (ping 25 s, stall 10 s, silence 80 s + 10 s, 20 s watchdog) | **PASS (automated)** | `RemoteClientTest` (5 tests, real local HTTP + WebSocket server, shared core handshake) in job 156701715098; the network-change branch (`networkChanged`, `ConnectivityManager` callback) is compiled and wired but needs a device (row 6 of the matrix) |
| 3 | Phase 1 — One link for local Bluetooth LE and remote (`ClientLink`): local first (remote after 10 s without local, kept during a call), one state, one transport, one session; room stored from the QR code, cleared by a local pairing, cleared by unpair | **PASS (automated rules + pairing)**; local/remote switching on a device **BLOCKED** | `TransportPolicy` rules: core `RemoteTest` (Kotlin) and `RemoteTests` (Swift) in the jobs below; `ClientLinkTest` (3 Robolectric tests) and the existing 377 client tests in job 156701715098; switching between local and remote needs two phones (row 16) |
| 4 | Phase 1 — App wiring: `ClientApp` (remote settings/API, WebRTC factory, network callback, remote pairing), `LinkService` starts for a remote room without Bluetooth permission, client pairing screen reads remote items from `tether://pair?c=…&relay=…&room=…&secret=…`, Link Diagnostics shows the remote line, problem report adds remote rows (no secret), strings en/fa/tr | **PASS (build + tests)** | `:client:assembleRelease` and the full `:client:testDebugUnitTest` (380 tests) in the RC job below; client APK uploaded |
| 5 | Phase 2 — Cross-platform protocol: same shared code (`:core`) and vectors for Kotlin, Swift, Go; the client runs the same `CentralSession`/handshake/records | **PASS (automated)** | Kotlin, Swift and Go jobs below; `RemoteClientTest` exercises the shared core against the client end to end |
| 6 | Phase 2 — Real device sessions Android ↔ Android, Android ↔ iOS, iOS ↔ iOS | **BLOCKED** | No devices, SIM or hosted server; `docs/device-matrix.md` rows 2–5, 15–18 NOT RUN |
| 7 | Phase 3 — Audio architecture documented (sealed audio records, not DTLS-SRTP; send/receive paths; permissions; data/latency expectations) and audio frames carried sealed on both carriers in tests | **PASS (document + automated)**; device audio **BLOCKED** | `docs/remote-audio-network.md`; `RemoteClientTest` audio frames over the relay and the fake data channel |
| 8 | Phase 4 — Security audit rows: pairing authorization, replay protection, key rotation, session expiration, device revocation, relay privacy, ICE credential expiration, network transition, disconnect recovery | **PASS (automated rows)**; device rows **BLOCKED** | `docs/remote-security-audit.md`; tests named per row |
| 9 | Phase 5 — Real device validation matrix | **BLOCKED** | `docs/device-matrix.md`: every device row NOT RUN; what was verified without devices is listed there |
| 10 | Phase 6 — CI-built release APK for the phone app and for the Android client (debug-signed, with certificate and SHA-256) | **PASS**, job below | `Remote release candidate` workflow: `:app:assembleRelease`, `:client:assembleRelease`, artifacts `Tether-remote-<sha>-debug-signed.apk` and `Tether-Client-remote-<sha>-debug-signed.apk` |
| 11 | Phase 6 — Signed release APK with the owner's keystore | **BLOCKED** | No `TETHER_*` secrets in the repository; procedure in `docs/remote-release.md` |
| 12 | Phase 6 — Unsigned IPA (sideloadable) / store-signed IPA | **PASS (Debug simulator app build + model tests)**; IPA packaging **in progress at report time**; store-signed **BLOCKED** | job 156701715711 (iPhone Debug simulator build + `RemotePairingModelTests`: PASS, 10m 48s); job 156701940385 (unsigned IPA Release build) was still running when this report was written; a store-signed IPA needs the owner's Apple signing identity |
| 13 | Phase 6 — Full CI on the branch, dependency audit, build reproducibility notes, release and installation docs | **PASS (CI + docs)** | `Remote bridge` jobs below; `NOTICE` updated (WebRTC SDK, OkHttp for the client too); `docs/remote-release.md` |
| 14 | No Merge and no Deploy | **Followed** | Branch pushed to `origin` and `ci` only; `main` still at `9f3ef2a`; no server touched |

#### CI evidence for this phase — final run on `b322edc`

Runs on the public mirror `pedrammokarrami/Universal-Phone-Bridge-ci` (`Remote bridge` run
https://github.com/pedrammokarrami/Universal-Phone-Bridge-ci/actions/runs/50779430748 and `Remote release
candidate` run https://github.com/pedrammokarrami/Universal-Phone-Bridge-ci/actions/runs/50779430739). The private
repository's Actions billing still blocks jobs on `origin`; `main` is untouched.

| Job | Result | Job id |
| --- | --- | --- |
| Signaling server (Go), race detector | **PASS** (37s) | 156701715730 |
| Kotlin remote library (JVM), `:core:test` | **PASS** (41s) | 156701715655 |
| Swift remote library (Linux) | **PASS** (1m 53s) | 156701715785 |
| Coturn startup and STUN reply | **PASS** (24s) | 156701715812 |
| Signaling image builds and boots | **PASS** (22s) | 156701715729 |
| Android app remote tests: `:remote:testDebugUnitTest` (`RemoteApiTest`), app remote tests (gateway, settings, TURN, RTC transport, pairing screen), Android client remote tests (`RemoteClientTest` 5 tests, `ClientLinkTest` 3 tests) | **PASS** (2m 43s) | 156701715098 |
| Android release APK: full `:core`, `:remote`, `:client` (380 tests), `:app` unit tests, `:app:assembleRelease`, `:client:assembleRelease`, both APKs with certificate and SHA-256 | **PASS** (5m 31s; debug-signed, artifacts uploaded) | 156701939779 |
| Apple app build and remote pairing tests: Swift SDK tests on macOS, XcodeGen, Debug simulator build, `TetherTests/RemotePairingModelTests` on the simulator | **PASS** (10m 48s) | 156701715711 |
| Apple unsigned IPA (sideload) | **IN PROGRESS** (Release device build; not counted as PASS here) | 156701940385 |

Artifacts uploaded by the Android RC job: `android-release-b322edc…` (56.7 MB: both APKs in `dist/` with their
certificates, `SIGNING-<sha>.txt` and SHA-256 sums). The iOS sources were not changed in this mission; the Apple
jobs prove the same remote protocol code builds and its pairing model tests pass alongside the Android client.

### 3d. Android client production validation (`feature/android-remote-client`, validation cycle)

Baseline for this cycle: `084b99b` (head of the Android client phase). Backup branch:
`backup/pre-production-validation-2026-12-21` (local, at `084b99b`). Work stays on
`feature/android-remote-client`; `main` is unchanged (`9f3ef2a`); nothing merged, nothing deployed.
See [PRODUCTION_READINESS_REPORT.md](PRODUCTION_READINESS_REPORT.md),
[REAL_DEVICE_VALIDATION_REPORT.md](REAL_DEVICE_VALIDATION_REPORT.md) and
[STAGING_DEPLOYMENT_GUIDE.md](STAGING_DEPLOYMENT_GUIDE.md).

PASS / FAIL / BLOCKED matrix for this cycle:

| # | Scope | Status | Evidence |
| --- | --- | --- | --- |
| 1 | Repo/CI audit, failures resolved, artifacts and checksums verified | **PASS** (automated CI) | Final CI run below; every failure in this cycle was fixed and re-verified (`ClientLink.scheduler` property, Go `url` shadowing, Ubuntu `coturn` on 3478 + coturn readiness line, test fixes in `TransportSwitchIntegrationTest`/`RemoteAudioTransportTest`, e2e old-session counter, 0600 `.env` not needed for logs) |
| 2 | Bluetooth/Remote actual transport switching, shared session/state, recovery, cleanup, integration tests (not policy-only) | **PASS (automated)**; device **BLOCKED** | New `LinkSwitch`/`LinkCarrier` used by `ClientLink` and `RemoteClient`; `TransportSwitchIntegrationTest` drives it with two real `CentralSession`s over in-memory wires (real handshake + sealed records) through local preference, 10 s remote takeover, call keeping remote, local replacement, remote loss recovery, local takeover, stop/unpair and expired pairing |
| 3 | Isolated staging environment: HTTPS, WSS, coturn STUN/TURN UDP+TCP, TLS certs, single-use tickets, device auth, expiry/rotation, monitoring + structured logs without secrets; blockers documented, scripts reproducible | **PASS (loopback staging in CI)**; public staging host **BLOCKED** | `deploy/staging/` compose + Caddy internal CA, `tools/staging-up.sh`/`staging-down.sh`, `STAGING_DEPLOYMENT_GUIDE.md`; CI job `Staging stack and real WebRTC end-to-end`; blocker: no domain/DNS/public host/hosting account |
| 4 | Real WebRTC: SDP offer/answer, ICE, STUN, TURN relay allocation, DataChannel, DC failure detection, WebSocket fallback, fresh-ticket reconnect, network switching, duplicate/replay protection — actual connections | **PASS (real aiortc + real coturn + real signaling in staging CI)**; device Wi-Fi↔cellular **BLOCKED** | `tools/remote-e2e/e2e.py` (see its PASS lines in the CI job log): host + STUN `srflx` + TURN `relay` candidates, trickled `ice` relayed verbatim, ICE/DTLS/SCTP DataChannel, Tether handshake + sealed records over DC, DataChannel close detected → new session over relay, reconnect with fresh tickets, old-session record refused, duplicate dropped, secret rotation 401, TURN allocations UDP and TCP via `turnutils_uclient` |
| 5 | Audio: bidirectional sealed audio, auth/replay, ordering/loss, jitter buffer, recovery after reconnect, measurements; device audio only with device evidence | **PASS (JVM transport measurements)**; device **BLOCKED** | `RemoteAudioTransportTest` (real handshake/AES-GCM): 200 Opus frames each way, drop-late above 4 KiB, reconnect recovery, 3,000 frames under 5 % loss / 2 % duplicates / 3 % swaps, strict replay rejection, tamper/old-session/wrong-direction auth failure, 200 ms gap concealment; artifact `remote-audio-metrics` (`remote-audio-metrics.properties`) |
| 6 | Device test matrix (Android↔Android, Android↔iOS, iOS↔iOS, Wi-Fi↔Wi-Fi, Wi-Fi↔cellular, NATs, Bluetooth fallback); no fabricated results; testing package ready | **BLOCKED / NOT RUN** (no devices) | `docs/device-matrix.md` (18 rows NOT RUN/BLOCKED), `docs/DEVICE_TEST_PROCEDURE.md`, `tools/device-remote-test.sh`, `REAL_DEVICE_VALIDATION_REPORT.md` |
| 7 | Release engineering: debug APK, release APK, owner-keystore signed workflow, SHA-256; iOS simulator build, unsigned IPA, signed archive/TestFlight workflow, APNs docs; no invented credentials | **PASS (debug/release/unsigned builds)**; signed APK / signed IPA / TestFlight / APNs **BLOCKED** (no owner secrets) | `remote-rc.yml` `Android debug APKs` + release APKs; `release-signed.yml` (owner keystore only, `apksigner` cert check, SHA-256, names missing secret); `ios-signed.yml` + `ios/ExportOptions.plist`; `docs/IOS_SIGNING.md`, `docs/APNS_SETUP.md` |
| 8 | Security audit: pairing, one-time tickets, token expiry, replay, rotation, revocation, TURN credential expiry, relay privacy, session isolation, no secrets in logs; regression tests | **PASS (automated rows)**; device rows **BLOCKED** | `server/signaling/metrics_test.go` (logs/metrics hold no secret, ticket, SDP, Authorization or body; counters for drops/rate limits/wake outcomes/TURN; rooms isolated; TURN credentials expire, scoped, bounded); `RemoteAudioTransportTest` replay/duplicate/tamper tests; staging e2e replay/rotation/401/log/metrics checks; `docs/remote-security-audit.md` rows 1–9, 15 |
| 9 | Deliverables: updated/created reports with exact commits, CI job ids, artifacts, commands, real evidence | **PASS** | `BUILD_REPORT.md` (this section), `PRODUCTION_READINESS_REPORT.md`, `REAL_DEVICE_VALIDATION_REPORT.md`, `STAGING_DEPLOYMENT_GUIDE.md`, updated `docs/remote-*.md`, `docs/device-matrix.md`, `docs/remote-release.md`, `docs/production-readiness.md` |
| 10 | Git policy: work on `feature/android-remote-client` (or child), backup before risky changes, commit and push, keep `main` unchanged, no merge, no deploy | **PASS** | Commits `9bd933d`, `132ace0`, `8c206b1`, `9c7e3d4`, `bda5005` pushed to `origin` and `ci`; backup branch at `084b99b`; `main` untouched; no PR/merge/deploy |

Final CI run on commit `e09c52c4b0bef9abe69911dbb2d7d9a56f0b2d73` (public mirror `ci`):

- `Remote bridge` run https://github.com/pedrammokarrami/Universal-Phone-Bridge-ci/actions/runs/50795555192
- `Remote release candidate` run https://github.com/pedrammokarrami/Universal-Phone-Bridge-ci/actions/runs/50795555585

| Job | Result | Job id | Artifacts / notes |
| --- | --- | --- | --- |
| Signaling server (Go): `go vet`, `go test -race ./...` (incl. `metrics_test.go`: logs/metrics leak, counters, room isolation, TURN expiry/bounds) | **PASS** (49s) | 156756623325 | |
| Kotlin remote library (JVM), `:core:test` | **PASS** (57s) | 156756643830 | |
| Swift remote library (Linux), `swift test --filter RemoteTests` | **PASS** (1m 53s) | 156756623466 | |
| Coturn startup and STUN reply | **PASS** (19s) | 156756623672 | |
| Signaling image builds and boots (`/healthz`) | **PASS** (26s) | 156756623378 | |
| Android app remote tests: `:remote:testDebugUnitTest`, app remote gateway/settings/TURN/RTC/pairing tests, client `RemoteClientTest` (5), `TransportSwitchIntegrationTest` (5), `RemoteAudioTransportTest` (3), `ClientLinkTest` (3) | **PASS** (3m 31s) | 156756623668 | artifact `remote-audio-metrics` id 17434793881, 584 B, digest `sha256:fb11af1971635d8ca2d40e03f2e9dce5f261fbbfcb08ea83205ef11a84486628` |
| Staging stack and real WebRTC end-to-end (`tools/remote-e2e/e2e.py`, 33 PASS lines, HTTPS/WSS/TURN/WebRTC/relay + TURN UDP/TCP allocations + logs/metrics hygiene) | **PASS** (1m 05s) | 156756623355 | artifact `staging-e2e-evidence` id 17434713002, 1,339 B, digest `sha256:e28a15fcfa6116f7d09cd77be12131975c681ee2f20d733c5606d84511b714ee` (48-line signaling log + Caddy CA) |
| Android debug APKs (phone + client, debug-signed, SHA-256) | **PASS** (2m 12s) | 156756619294 | artifact `android-debug-e09c52c…` id 17435282403, 58,503,249 B, digest `sha256:31c9c116feb2ae7d4ee636439de1e618218e2f544f62bd635f93b5fbef7dcc3a` |
| Android release APK: full `:core`, `:remote`, `:client`, `:app` tests + `:app:assembleRelease`, `:client:assembleRelease` (debug-signed in RC) | **PASS** (5m 51s) | 156756618735 | artifact `android-release-e09c52c…` id 17436130748, 56,707,376 B, digest `sha256:0408890bffb317bebc303e6d97290bd8e9771ad6d75c53ae673cabc39917734f` |
| Apple app build and remote pairing tests: Swift SDK tests on macOS, XcodeGen, Debug simulator build, `TetherTests/RemotePairingModelTests` on the simulator | **PASS** (11m 29s) | 156756623065 | |
| Apple unsigned IPA (sideload): Release device build, packaging with `WebRTC.framework` inside, SHA-256 | **PASS** (11m 36s) | 156756619113 | artifact `apple-release-e09c52c…` id 17436371364, 8,371,824 B, digest `sha256:cd9dbc59795b1b5ee502553179acff7d37150985d4e7e779e1a21a9a8e704c2e` |

All 11 jobs passed on `e09c52c`. The manual signed workflows (`release-signed.yml`, `ios-signed.yml`) were not
run (needs the owner's keystore / Apple secrets); the release APKs above are debug-signed and the IPA is
unsigned, as their files say. The then-current branch head with the reports committed changes documentation
only; the code is identical to `e09c52c`.

## 4. Real test coverage by category

| Category | Covered by a real command here? | Evidence |
| --- | --- | --- |
| Go room/auth/ticket/store/relay/limits/APNs/TURN formula | **Yes** | `server/signaling/*_test.go`, race detector in CI (job 156461509937) |
| Kotlin parse/validate/encoding/policy | **Yes** | JVM `:core:test`, vectors in `protocol/remote-vectors.json` (job 156461510019) |
| Swift parse/validate/encoding/policy | **Yes** | `swift test --filter RemoteTests` on Linux and macOS, same vectors (jobs 156461509802, 156461509900) |
| Android remote gateway WebSocket, settings storage, pairing screen | **Yes (unit/Robolectric)** | `RemoteGatewayTest`, `RemoteSettingsTest`, `RemotePairScreenTest` (job 156461509922; the same tests and the new client ones run in the Android job below) |
| Shared remote module: signaling HTTP API (join, register, rotate, TURN), ticket/expiry/error parsing | **Yes (JVM, real local server)** | `RemoteApiTest` in `:remote` (the Android app remote tests job's first step) |
| Android client remote link: join, bearer ticket, pairing HELLO and token, sealed records, `use dc`, lost channel → relay, 4 s deadline, REJECT 2 back-off, REJECT 3 expiry | **Yes (JVM, real local HTTP + WebSocket server)** | `RemoteClientTest` in `:client` (the Android client remote tests step) |
| Android client pairing with the room (store, clear on local pairing, unpair) | **Yes (Robolectric)** | `ClientLinkTest` in `:client` |
| iOS app remote pairing model (store/clear, local pairing clears remote, router parses and validates) | **Yes (simulator unit test)** | `RemotePairingModelTests` (job 156461509900) |
| iPhone app compiles unsigned for the simulator | **Yes** | `xcodebuild build` Debug simulator (job 156461509900) |
| TURN server configuration starts and answers STUN | **Yes (CI)** | remote workflow coturn job (156461509755 and the job below) |
| Signaling TLS certificate/HTTPS (Caddy) | **No** — needs a real domain and ports 80/443 | `deploy/README.md` |
| TURN allocation through NAT and relayed media | **No** — needs a public host and two networks | `deploy/README.md` |
| APNs delivery to a real iPhone | **No** — needs Apple Developer account, `.p8` key and device | `docs/device-matrix.md` |
| Remote SMS (Android ↔ iPhone / Android client) | **No** — needs devices and operator SIMs | `docs/device-matrix.md` |
| Remote calls, CallKit, two-way audio, CallKit Lock Screen ringing | **No** — needs devices, operator SIM and app on both sides | `docs/device-matrix.md` |
| Local BLE regression | **No** — Tether's `ci.yml` did not run on this feature branch (it runs on `main`/PR); the client and app tests that ran on the branch cover the remote paths and the unchanged local rules | — |
| Remote on two physical phones | **No** — `BLOCKED` in this session | `docs/device-matrix.md` |

## 5. Limits and remaining work (honest)

### 5a. After the WebRTC phase (commits `24b9ef7` … `38a8597`)

| What | Status | Why / next step |
| --- | --- | --- |
| Data channel carrier in both apps | **Built and wired; device BLOCKED** | Compiles against the real stacks (Android `assembleRelease`, Apple app build); an ICE connection needs hardware |
| Voice | **Sealed Tether audio records over the data channel; device BLOCKED** | No DTLS-SRTP track by design (protocol/REMOTE.md §6.4) |
| DTLS-SRTP media track | **Not adopted** | Would need `RECORD_AUDIO`; the app captures/injects call audio through its privileged helper, and a second audio route would echo |
| TURN relay actually used | **Config only** | `/v1/turn` answers are tested; a relayed allocation needs a public host, a certificate and two networks |
| Network change mid-session | **Wiring tested, device BLOCKED** | `restartIce()` is asserted in `RemoteGatewayTest`; real candidates need hardware |
| Android ↔ Android over the internet | **Not implemented** | The Android client app (`android/client`) still has the BLE link only; the shared rules and the server are ready, the client's remote controller is the next piece of work |
| Push (APNs/PushKit) on a device | **BLOCKED** | Needs an Apple Developer account, a `.p8` key and an iPhone |
| Signed APK with the owner's keystore | **BLOCKED** | No keystore secret in this repository; the RC workflow builds and uploads an APK, debug-signed, and says so in its name |
| Store-signed IPA | **BLOCKED** | Needs the owner's Apple signing identity; the RC workflow uploads an unsigned IPA for sideloading instead |
| Battery / data measurement | **Not measured** | No device; the method and what to record are in `docs/device-matrix.md` |

### 5c. After the Android remote client phase (`feature/android-remote-client`)

| What | Status | Why / next step |
| --- | --- | --- |
| Android client remote link (join, pairing, data channel or relay, fallback, reconnect) | **Implemented; automated tests below** | Real Android ↔ Android and Android ↔ iOS sessions need two phones and a hosted server |
| Remote room settings from the QR code, local-only pairing clears it, unpair forgets it | **Implemented; Robolectric test** | A real QR scan needs a camera and a phone |
| Shared `:remote` module (signaling API, settings, TURN, WebRTC carrier) used by app and client | **Done; module tests pass** | — |
| Transport switching (local ↔ remote, calls, loss, cleanup, expired pairing) | **PASS (automated integration)** | `LinkSwitch` shared by `ClientLink`/`RemoteClient`; `TransportSwitchIntegrationTest` over two real `CentralSession`s and in-memory wires; real phones **BLOCKED** (device rows R4/R6/R16) |
| Audio over remote (sealed Tether audio records, no DTLS-SRTP track) | **JVM transport measurements PASS; device BLOCKED** | `RemoteAudioTransportTest` (bidirectional 200 opus frames, drop-late, reconnect recovery, loss/reordering/duplicates/replay, 200 ms gap concealment); measurements uploaded as `remote-audio-metrics`; audible audio, quality, latency, mic permission and data usage need devices (`docs/remote-audio-network.md`) |
| Security audit (pairing, replay, rotation, expiry, revocation, relay privacy, ICE credentials, logs/metrics, network change, reconnect) | **Audited; automated rows PASS, device rows BLOCKED** | `docs/remote-security-audit.md` (rows 1–9, 15); `server/signaling/metrics_test.go`, `RemoteAudioTransportTest`, staging end-to-end; capture at a public relay and a real network hand-over need devices |
| Staging environment (HTTPS, WSS, coturn STUN/TURN UDP+TCP, TLS via Caddy internal CA, tickets, rotation, metrics/logs) | **PASS (isolated loopback staging in CI)**; public staging host **BLOCKED** | `deploy/staging/`, `tools/staging-up.sh`, `tools/staging-down.sh`, `STAGING_DEPLOYMENT_GUIDE.md`, CI job `Staging stack and real WebRTC end-to-end`; no domain/DNS/host credentials |
| Real WebRTC data channel and TURN allocation | **PASS (real aiortc peers + real coturn in staging CI)**; device **BLOCKED** | `tools/remote-e2e/e2e.py` (offer/answer, host+`srflx`+`relay` candidates, ICE/DTLS/SCTP DataChannel, `use dc`, DataChannel loss → relay, fresh-ticket reconnect, TURN UDP+TCP `turnutils_uclient`); no phone ran ICE/TURN |
| Signed release APK with the owner's keystore | **Workflow ready; BLOCKED** | `.github/workflows/release-signed.yml` requires `TETHER_*` secrets, verifies with `apksigner`; RC workflow builds debug-signed APKs of both apps and says so |
| Store-signed IPA / TestFlight / Apple Developer account / APNs `.p8` | **Workflow ready; BLOCKED** | `.github/workflows/ios-signed.yml`, `ios/ExportOptions.plist`, `docs/IOS_SIGNING.md`, `docs/APNS_SETUP.md`; unsigned IPA is built and sideloadable |
| TLS certificate and DNS for a public signaling server; deploy | **BLOCKED / not done by design** | Needs a domain and ports 80/443; no deploy without approval; loopback HTTPS is proven in CI with Caddy's internal CA |
| Device matrix (18 rows) | **NOT RUN / BLOCKED (no devices)** | `docs/device-matrix.md`, `docs/DEVICE_TEST_PROCEDURE.md`, `tools/device-remote-test.sh`, `REAL_DEVICE_VALIDATION_REPORT.md` |

### 5b. Before the WebRTC phase

1. Remote mode is now wired into the Android app (`RemoteSettings`, `RemoteApi`,
   `RemoteGateway`, `LinkService`, Pairing screen remote card) and the iOS app
   (`TetherLink` remote transport, Keychain `RemoteConfigStore`, pairing view,
   PushKit wake, `RemotePush` token upload), with the opaque WebSocket relay
   carrying Tether's sealed records. The proof so far is unit/Robolectric and
   simulator tests above; **no physical-device remote session has been run**.
2. WebRTC DataChannel/Media Track is specified, not implemented in the apps; the
   working remote carrier today is the opaque WebSocket relay (end-to-end sealed
   with Tether's records) and TURN is configured for the WebRTC step.
3. One client per room; one gateway per room. Multiple Android gateways work as
   multiple rooms (iOS can manage several pairings). Multi-client-per-phone is a
   later step.
4. PushKit registration and token upload exist in the iOS app; real APNs delivery
   and the `.p8` key setup are not tested (server side is tested with a fake APNs
   transport).
5. No device, no operator SIM, no Apple Developer account and no Android release
   keystore were present here, so no real remote SMS/call, signed APK or IPA was
   produced. Those are marked BLOCKED, not PASS.
6. The feature branch is not merged into `main` (waiting for approval). Tether's
   `ci.yml` (full Android A54 app/helper/core/client builds, lint and release
   APKs, full Apple job) only runs on `main` pushes or pull requests, so it has
   not run on this branch; the branch's `Remote bridge` workflow covers the
   remote-specific tests and the unsigned simulator app build.

## 6. Artifacts produced

- **Android release APK** (this phase): the `Remote release candidate` workflow builds
  `:app:assembleRelease` and uploads `Tether-remote-<sha>-debug-signed.apk` with its
  SHA-256 and the certificate the APK actually carries. It is signed with the CI debug
  key because the repository has no release keystore: installable for testing, **not**
  a store release. Job 156625234988 passed on `dae1af1` (4m 9s).
- **Android remote test reports**: uploaded on failure only (`android-remote-reports`).
- **iPhone**: the `Remote release candidate` workflow packages an unsigned IPA
  (`Tether-remote-<sha>-unsigned.ipa`, sideloaded with the user's own Apple ID, exactly
  as `release.yml` does on a tag). A store-signed IPA needs the owner's Apple signing
  identity and profile; that stays BLOCKED.
- **Docker image**: `deploy/signaling.Dockerfile` built and booted in CI
  (job 156627689378 on `38a8597`); it is not pushed to a registry by this workflow.
- **Coturn**: the template started as a real coturn process and answered a STUN
  Binding request (job 156627689413).
- **Story of the GitHub repo**: it was created empty under
  `pedrammokarrami/Universal-Phone-Bridge` and the full Tether history plus the
  feature commits were pushed; the upstream repository was never written to. The
  public mirror `pedrammokarrami/Universal-Phone-Bridge-ci` holds the same
  `feature/remote-app-integration` branch and is where CI runs.

## 7. What changed in this phase (files)

| Area | Files |
| --- | --- |
| Shared Android remote module (new `:remote`, `app.tether.remote`) | `android/remote/build.gradle.kts`, `android/remote/src/main/java/app/tether/remote/{Carrier,RemoteApi,RemoteRtc,RemoteSettings,TurnConfig}.kt`, `android/remote/src/test/java/app/tether/remote/RemoteApiTest.kt`; `android/settings.gradle.kts` includes `:remote`; the phone app now depends on `:remote` and its old copies in `app/.../link/` were removed (`RemoteRtc.kt` keeps only `RtcTransport`) |
| Android client remote link | `android/client/.../link/RemoteClient.kt` (new), `ClientLink.kt` (new; local-first link for Bluetooth + remote), `Identity.kt` (pending pairing token), `LinkService.kt` (starts for a remote room without Bluetooth permission), `ClientApp.kt` (remote settings/API, WebRTC factory, network callback, remote pairing, `UNPAIR`), `ui/PairActivity.kt` (reads remote items from the QR link), `ui/MainActivity.kt` (Remote line in Diagnostics), `report/ClientReport.kt` (remote rows, no secret), strings (en, fa, tr), `android/client/build.gradle.kts` (`:remote`, mockwebserver for tests) |
| Android client tests | `android/client/src/test/.../RemoteClientTest.kt` (new), `android/client/src/test/.../screens/ClientLinkTest.kt` (new) |
| CI | `.github/workflows/remote.yml` (`:remote` tests, Android client remote tests, Maven Central mirror, reports for all three modules), `.github/workflows/remote-rc.yml` (client tests and APK, APK named, certificate and SHA-256 for both APKs, branch `feature/android-remote-client`) |
| Docs | `docs/ANDROID-CLIENT.md` (§ Remote mode, how it is built, tests), `docs/remote-security-audit.md` (new), `docs/remote-audio-network.md` (new), `docs/remote-release.md` (new), `docs/device-matrix.md` (client rows, client limits, what was verified without devices), `docs/production-readiness.md` (Android client phase), `NOTICE` (WebRTC SDK row, OkHttp for the client too), this report |
| Earlier phase files (kept) | `protocol/REMOTE.md` (§6), `android/core/.../remote/Rtc.kt`, `app/.../link/RemoteGateway.kt`, `ios/TetherCore/.../{Rtc.swift,RemoteCarrier.swift,RemoteTiming.swift,TetherLink.swift}`, `ios/Tether/Remote/RemoteWebRTC.swift`, etc.; their file list is in `BUILD_REPORT.md` at the earlier checkpoint (`9c62adc`…`d7f73c7`) |

## 8. Regression coverage

Everything the earlier phases proved still runs on every push: Tether's own unit
suites in `:core:test`, `RemoteTest`, `RemoteSettingsTest`, `RemotePairScreenTest`,
`RemoteGatewayTest`, the Go race suite, `swift test --filter RemoteTests`, the coturn
startup and the signaling image build. Local mode is untouched by construction: the
new code only runs when a remote room is configured and a peer joins, and the
Bluetooth path keeps its own transports (`l2cap`/`gatt`) and its own policy
(`TransportPolicy`, local first). The Android client keeps its Bluetooth link
`BleCentral` unchanged; `ClientLink` sits above it and forwards its events only when
it is the active side, so a local pairing, local SMS, calls and call audio work as
before and a remote room only adds the second carrier. The shared `:remote` module
changed no behavior of the phone app: its remote tests (`RemoteGatewayTest`,
`RemoteSettingsTest`, `TurnConfigTest`, `RtcTransportTest`, `RemotePairScreenTest`)
run against the moved classes and pass in CI (run below). `docs/remote-release.md`
lists the exact remaining blockers.

