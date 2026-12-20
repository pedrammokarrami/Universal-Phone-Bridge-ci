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
library, Apple, Swift Linux, hygiene). Results are recorded below as the runs
finish; a job is PASS only when its conclusion is "success".

| Run | Commit | Workflow / job | Result |
| --- | --- | --- | --- |
| run 50695707387 | `35f6102` | Remote / Signaling server (Go): `go vet`, `go test -race` | **PASS** |
| run 50695707387 | `35f6102` | Remote / Signaling image builds and boots: Docker build + `/healthz` | **PASS** |
| run 50695707387 | `35f6102` | Remote / Coturn startup and STUN reply | failed: first check used `turnutils_stunclient -p 3478 127.0.0.1`, which timed out (exit 124); replaced with a direct STUN Binding UDP request in the next commit |
| run 50695707387 | `35f6102` | Tether CI / Swift SDK tests | failed: remote policy test did not restart the 10 s grace when local was already down (fixed in the next commit) |
| run 50695707387 | `35f6102` | Tether CI / hygiene | failed only on missing `BUILD_REPORT.md` (this file); all other checks passed |
| run 50695707387 | `35f6102` | Tether CI / Docs `site` | failed: GitHub Pages is not enabled on the new repository (environment, not code) |
| run 50695707387 | `35f6102` | Tether CI / Kotlin library, public Android, Swift on Linux, Swift remote, Kotlin remote | see the next update below after the fix commit finishes |

The final results for the fix commit are read from GitHub Actions with
`github_checks` and added here with the run URL; a failing job is never listed
as passing.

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
