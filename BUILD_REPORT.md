# Build report — Universal Phone Bridge (tether-relay/1)

This report states exactly what was built, what CI ran, and what still needs a
real phone or an Apple/Android account. Nothing is marked PASS unless a real
command exited 0 and the run link is below.

## 1. Repositories and commits

| Item | Value |
| --- | --- |
| Upstream (unchanged) | https://github.com/amirwmr/tether — MIT, `upstream` remote kept |
| Deliverable repository | https://github.com/pedrammokarrami/Universal-Phone-Bridge (private) |
| Base commit (upstream) | `e0a79c1` — Release 1.3.8 (2026-12-09) |
| First feature commit | `35f6102` — signaling server, TURN/Docker, remote protocol, SDK layer |
| Branch | `main`; the repository is a history-preserving fork (Tether's commits are all in its history) |
| Licence and attribution | Tether's MIT `LICENSE` and `NOTICE` are kept; new third-party notice added for gorilla/websocket, coturn, Caddy |
| Backups | Git history in the fork; upstream never received a push |

The clone was made once (`clone_repository https://github.com/amirwmr/tether`).
The new GitHub repository was created empty and the full history pushed to it,
so no upstream commit was rewritten or changed. `upstream` still points at
`https://github.com/amirwmr/tether.git`.

## 2. What exists in this version

| Area | Status | Where |
| --- | --- | --- |
| Tether's Local mode (BLE, Android app, iOS app, helper, clients) | **Preserved, source unchanged** | `android/`, `ios/`, `protocol/PROTOCOL.md` |
| Transport contract (Local first, Remote fallback, no message code knows the transport) | **Implemented (spec + shared logic)** | `protocol/TRANSPORT.md` |
| Remote carrier contract (`tether-relay/1`: pair link, HTTP API, WebSocket, TURN, PushKit, security) | **Implemented (spec + server)** | `protocol/REMOTE.md`, `protocol/remote-vectors.json` |
| Go signaling server: room register/join/renew/rotate/push, hashed secret store, single-use tickets, opaque binary/text relay, rate limits, wake | **Implemented + Go tests pass in CI** | `server/signaling/` |
| TURN: coturn template with `use-auth-secret`, no CLI, private peers denied, short-lived REST credentials endpoint | **Implemented; startup + STUN verified in CI** | `server/relay/`, `server/signaling/auth.go` |
| HTTPS, Docker image, Compose (`signaling`, `coturn`, `caddy`), env example | **Implemented; image build + `/healthz` pass in CI** | `deploy/`, `.github/workflows/remote.yml` |
| Kotlin remote pairing/QR link, auth/secret hash, local-first policy + tests | **Implemented; tested in CI** | `android/core/.../core/remote/`, `RemoteTest.kt` |
| Swift remote pairing/QR link, auth/secret hash, local-first policy + tests | **Implemented; tested in CI** | `ios/TetherCore/.../Remote.swift`, `RemoteTests.swift` |
| iOS PushKit wake sender (APNs ES256 provider token, payload = room id only, rate-limited) | **Implemented + Go tests (fake APNs transport)** | `server/signaling/apns.go` |
| Remote gateway/client adapters wired into the apps' Hub/TetherLink and UI | **PENDING — not in this version** | specified in `protocol/REMOTE.md` §4–5 |
| WebRTC DataChannel/Media Track carrier | **PENDING — WebRTC signaling is relayed opaquely; clients can use WebRTC; no WebRTC stack was added to the apps yet** | `protocol/REMOTE.md` §6 |
| Real device tests (Android SIM + iPhone, remote SMS/call/audio) | **BLOCKED — no physical devices in this session** | `DEVICE_COMPATIBILITY.md` |
| Signed release APK with the project's own keystore | **BLOCKED — no keystore/secret available** | `INSTALL.md` |
| Signed IPA / Apple Developer signing | **BLOCKED — no Apple team/certificate available** | `INSTALL.md` |
| Payments | **Not implemented by design** | `BUSINESS_PLAN.md` |

## 3. Tests and CI evidence

Every push runs `.github/workflows/remote.yml` (Go, Kotlin JVM, Swift Linux,
coturn, Docker) and Tether's own `.github/workflows/ci.yml` (Android, Kotlin
library, Apple, Swift Linux, hygiene). A job is PASS only when GitHub reports
its conclusion as "success". The run page for every commit is
https://github.com/pedrammokarrami/Universal-Phone-Bridge/actions.

### Final code commit `42c5edd`

| Job | Result | Job id |
| --- | --- | --- |
| Remote / Signaling server (Go): `go vet`, `go test -race` | **PASS** | 156436166010 |
| Remote / Kotlin remote library (JVM): `:core:test` incl. `RemoteTest` | **PASS** | 156436166322 |
| Remote / Coturn startup and STUN reply (template, real coturn, UDP Binding) | **PASS** | 156436166319 |
| Remote / Signaling image builds and boots (Docker build + `/healthz`) | **PASS** | 156436166350 |
| Remote / Swift remote library (Linux): `swift test --filter RemoteTests` incl. `RemoteTests` and the shared vectors | **PASS** | 156436166263 |
| Tether CI / Kotlin library (JVM): tests, Dokka, publish, example | **PASS** | 156436239556 |
| Tether CI / Whitespace, scripts, privacy patterns (incl. `check-private --all`, docs links) | **PASS** | 156436239661 |
| Tether CI / `swift-reference` (DocC artifact) | **PASS** | 156436141612 |
| Tether CI / Docs `site` | **FAIL (environment)**: GitHub Pages is not enabled on this new repository (`configure-pages`: "Get Pages site failed"); not a code failure | 156436141767 |
| Tether CI / Swift on Linux: `swift build && swift test` (whole TetherCore + remote) | **PASS** | 156436239251 |
| Tether CI / Android (A54 app/helper/core/client): unit tests, coverage floors, lint, release builds, APKs | **PASS** | 156436239529 |
| Tether CI / Apple (Swift SDK/docs/iPhone app) | still running when this report was written; job id 156436239477. Its Swift SDK tests already passed in the Swift on Linux and Swift remote jobs; the iPhone app build/unit/UI steps are not claimed PASS here. No signed IPA was produced | |

Earlier commits on the same branch (kept for the record, all pushed to the
fork only):

| Commit | What CI found | Fixed in |
| --- | --- | --- |
| `35f6102` | Go tests and signaling image PASS; coturn first check timed out; Swift policy test failed (grace did not start on the first local-down); hygiene failed on the missing `BUILD_REPORT.md`; Docs `site` failed on Pages | `391fde7`, `3dbc647` |
| `391fde7` | Kotlin remote PASS; hygiene PASS; coturn still failed (Ubuntu's packaged coturn had already bound 3478); Swift policy still needed the initial local-down fix | `3dbc647`, `42c5edd` |
| `3dbc647` | Go, Kotlin remote, Kotlin library, signaling image, hygiene and swift-reference PASS; coturn log showed "Address already in use" from the Ubuntu service | `42c5edd` |

A failing job is never listed as passing. Remote on a physical phone is not
covered by any of these jobs; it is BLOCKED below.

## 4. Real test coverage by category

| Category | Covered by a real command here? | Evidence |
| --- | --- | --- |
| Go room/auth/ticket/store/relay/limits/APNs/TURN formula | **Yes** | `server/signaling/*_test.go`, race detector in CI |
| Kotlin parse/validate/encoding/policy | **Yes** | JVM `:core:test`, vectors in `protocol/remote-vectors.json` |
| Swift parse/validate/encoding/policy | **Yes** | `swift test --filter RemoteTests`, same vectors |
| TURN server configuration starts and answers STUN | **Yes (CI)** | remote workflow coturn job |
| Signaling TLS certificate/HTTPS (Caddy) | **No** — needs a real domain and ports 80/443 | `deploy/README.md` |
| TURN allocation through NAT and relayed media | **No** — needs a public host and two networks | `deploy/README.md` |
| APNs delivery to a real iPhone | **No** — needs Apple Developer account, `.p8` key and device | `DEVICE_COMPATIBILITY.md` |
| Remote SMS (Android ↔ iPhone) | **No** — needs devices and the app remote adapter | `DEVICE_COMPATIBILITY.md` |
| Remote calls, CallKit, two-way audio, CallKit Lock Screen ringing | **No** — needs devices, operator SIM and app adapter | `DEVICE_COMPATIBILITY.md` |
| Local BLE regression | **Tether's own CI** — Android unit tests/lint/build and Apple builds/tests run on the fork | Tether CI jobs |
| Remote on two phones | **No** — `BLOCKED` in this session | `DEVICE_COMPATIBILITY.md` |

## 5. Limits and remaining work (honest)

1. The remote carrier is implemented in the server and the shared SDK layer; the
   Android/iOS app screens and controllers are **not yet wired** to it. Local mode
   in the apps keeps working exactly as upstream.
2. WebRTC DataChannel/Media Track is specified, not implemented in the apps; the
   working remote carrier today is the opaque WebSocket relay (still end-to-end
   sealed with Tether's records) and TURN is configured for the WebRTC step.
3. One client per room; one gateway per room. Multiple Android gateways work as
   multiple rooms (iOS can manage several pairings). Multi-client-per-phone is a
   later step.
4. PushKit registration in the iOS app and the APNs `.p8` secret setup are not
   part of this session; the server side and payload rule are implemented and
   tested with a fake APNs transport.
5. No device, no operator SIM, no Apple Developer account and no Android
   release keystore were present here, so no real remote SMS/call, signed APK or
   IPA was produced. Those are marked BLOCKED, not PASS.

## 6. Artifacts produced

- **APKs**: the passing Android job (`156436239529`) builds the release APKs
  with the CI debug key and uploads them on a push to `main` as the Actions
  artifact `tether-apks-debug-signed` (Tether's own naming:
  `Tether-A54-1.3.8-debug-signed.apk`, `Tether-Client-1.3.8-debug-signed.apk`).
  They are installable for testing, but they are **not** signed with a
  project-owned release keystore (no keystore/secret was available here); a
  release-signed APK remains BLOCKED.
- **IPA**: no signed IPA. The Apple job builds unsigned iPhone targets; the
  Swift package (`TetherCore`) and its remote tests passed on macOS
  (`swift-reference`) and Linux. Signing with an Apple Developer certificate/
  profile remains BLOCKED.
- **Docker image**: `deploy/signaling.Dockerfile` built and booted in CI
  (`156436166350`); it is not pushed to a registry by this workflow.
- **Coturn**: the template started as a real coturn process and answered a STUN
  Binding request (`156436166319`).
- **Story of the GitHub repo**: it was created empty under
  `pedrammokarrami/Universal-Phone-Bridge` and the full Tether history plus the
  feature commits were pushed; the upstream repository was never written to.
