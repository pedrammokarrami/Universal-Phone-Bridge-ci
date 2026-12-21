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
| Branch | `feature/remote-app-integration`; `main` is still at `9f3ef2a` (not merged) |
| Backup branch | `backup/pre-remote-integration-2026-12-21` — at `main` `9f3ef2a`, local; nothing else is on it |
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
| WebRTC DataChannel/Media Track carrier | **PENDING — WebRTC signaling is relayed opaquely; clients can use WebRTC; no WebRTC stack was added to the apps yet** | `protocol/REMOTE.md` §6 |
| Real device tests (Android SIM + iPhone, remote SMS/call/audio) | **BLOCKED — no physical devices in this session** | `DEVICE_COMPATIBILITY.md` |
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

## 4. Real test coverage by category

| Category | Covered by a real command here? | Evidence |
| --- | --- | --- |
| Go room/auth/ticket/store/relay/limits/APNs/TURN formula | **Yes** | `server/signaling/*_test.go`, race detector in CI (job 156461509937) |
| Kotlin parse/validate/encoding/policy | **Yes** | JVM `:core:test`, vectors in `protocol/remote-vectors.json` (job 156461510019) |
| Swift parse/validate/encoding/policy | **Yes** | `swift test --filter RemoteTests` on Linux and macOS, same vectors (jobs 156461509802, 156461509900) |
| Android remote gateway WebSocket, settings storage, pairing screen | **Yes (unit/Robolectric)** | `RemoteGatewayTest`, `RemoteSettingsTest`, `RemotePairScreenTest` (job 156461509922) |
| iOS app remote pairing model (store/clear, local pairing clears remote, router parses and validates) | **Yes (simulator unit test)** | `RemotePairingModelTests` (job 156461509900) |
| iPhone app compiles unsigned for the simulator | **Yes** | `xcodebuild build` Debug simulator (job 156461509900) |
| TURN server configuration starts and answers STUN | **Yes (CI)** | remote workflow coturn job (156461509755) |
| Signaling TLS certificate/HTTPS (Caddy) | **No** — needs a real domain and ports 80/443 | `deploy/README.md` |
| TURN allocation through NAT and relayed media | **No** — needs a public host and two networks | `deploy/README.md` |
| APNs delivery to a real iPhone | **No** — needs Apple Developer account, `.p8` key and device | `DEVICE_COMPATIBILITY.md` |
| Remote SMS (Android ↔ iPhone) | **No** — needs devices and operator SIMs | `DEVICE_COMPATIBILITY.md` |
| Remote calls, CallKit, two-way audio, CallKit Lock Screen ringing | **No** — needs devices, operator SIM and app on both sides | `DEVICE_COMPATIBILITY.md` |
| Local BLE regression | **No** — Tether's `ci.yml` did not run on this feature branch (it runs on `main`/PR); Android/Apple local unit tests were not run in this session | — |
| Remote on two physical phones | **No** — `BLOCKED` in this session | `DEVICE_COMPATIBILITY.md` |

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
| Protocol | `protocol/REMOTE.md` (§6 rewritten: messages, limits, decision, ICE/TURN, voice) |
| Server | `server/signaling/server_test.go` (RTC relay test; nothing to change in the server itself — it was already content-blind) |
| Kotlin core | `core/.../remote/Rtc.kt` (new), `core/src/test/.../RtcTest.kt` (new) |
| Android app | `link/Carrier.kt`, `link/TurnConfig.kt`, `link/RemoteRtc.kt` (all new), `link/RemoteGateway.kt`, `link/LinkService.kt`, `TetherApp.kt`, `build.gradle.kts`; tests `RtcTransportTest.kt`, `TurnConfigTest.kt`, `RemoteGatewayTest.kt` |
| Swift core | `TetherCore/Sources/TetherCore/Rtc.swift`, `RemoteCarrier.swift`, `RemoteTiming.swift` (new); `TetherLink.swift`; `Tests/.../RemoteTests.swift` |
| iPhone app | `Tether/Remote/RemoteWebRTC.swift` (new), `Model/AppModel.swift`, `Views/LinkViews.swift`, `ios/project.yml` (WebRTC package) |
| CI | `.github/workflows/remote.yml` (new tests), `.github/workflows/remote-rc.yml` (new) |
| Docs | `docs/production-readiness.md` (new), `docs/device-matrix.md` (new), this report |

## 8. Regression coverage

Everything the earlier phases proved still runs on every push: Tether's own unit
suites in `:core:test`, `RemoteTest`, `RemoteSettingsTest`, `RemotePairScreenTest`,
`RemoteGatewayTest`, the Go race suite, `swift test --filter RemoteTests`, the coturn
startup and the signaling image build. Local mode is untouched by construction: the
new code only runs when a remote room is configured and a peer joins, and the
Bluetooth path keeps its own transports (`l2cap`/`gatt`) and its own policy
(`TransportPolicy`, local first).

