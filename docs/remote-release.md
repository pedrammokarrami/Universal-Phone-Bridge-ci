# Remote bridge: release preparation (Android client included)

This page says what exists for a remote-bridge release, how it is built and installed, and what still needs the
owner's keys or devices. Statuses are **PASS** (a real command ran; the job is named), **BLOCKED** (needs a secret,
account or device that was not available), **NOT RUN**.

## What is built and where

| Artifact | Built by | Signing | Status |
| --- | --- | --- | --- |
| Phone app APK (`app.tether.android`), `Tether-remote-<sha>-*.apk` | `Remote release candidate` workflow: `:app:assembleRelease` | owner's release keystore when the four `TETHER_*` secrets exist, otherwise the CI debug key (the file name and `SIGNING-<sha>.txt` say which) | **PASS (CI debug-signed)**; store-signed **BLOCKED** (no keystore secret in this repository) |
| Android client APK (`app.tether.client`), `Tether-Client-remote-<sha>-*.apk` | same workflow: `:client:assembleRelease` | same | **PASS (CI debug-signed)**; store-signed **BLOCKED** |
| iPhone app unsigned IPA, `Tether-remote-<sha>-unsigned.ipa` | `Remote release candidate` workflow: Xcode Release build, packaged with `WebRTC.framework` inside | unsigned, sideloaded with the user's own Apple ID (SideStore/AltStore/Sideloadly) | **IN PROGRESS** at report time (Release device build, job 156701940385); the iPhone Debug simulator build and `RemotePairingModelTests` passed (job 156701715711); store-signed IPA **BLOCKED** (no Apple team, certificate or provisioning profile in this repository) |
| Signaling server image | `deploy/signaling.Dockerfile` in `Remote bridge` workflow (`docker build` + boot + `/healthz`) | not pushed to a registry by the workflow | **PASS (builds and boots)**; deploy **not done** (no server touched) |

Every Android artifact is uploaded with its SHA-256 (`sha256-<sha>.txt`), the certificate it carries
(`certificate-<sha>.txt`, `client-certificate-<sha>.txt`) and a line saying how it was signed
(`SIGNING-<sha>.txt`). The job log states the warning when the throw-away debug key was used.

## Full CI on this branch

Tether's `ci.yml` runs only on `main` pushes and pull requests, so on `feature/android-remote-client` the remote
workflows cover the work:

| Workflow | Triggers | What it runs |
| --- | --- | --- |
| `Remote bridge` (`remote.yml`) | every push, every pull request | Go signaling tests with the race detector, Kotlin core tests without the Android SDK, Swift remote tests on Linux, real coturn startup + STUN binding, signaling Docker image build + `/healthz`, `:remote:testDebugUnitTest`, the app's remote gateway/settings/TURN/RTC/pairing screen tests, the client's `RemoteClientTest` and `ClientLinkTest`, the Apple simulator build and pairing model tests |
| `Remote release candidate` (`remote-rc.yml`) | push to `feature/remote-app-integration` and `feature/android-remote-client`, or by hand | full `:core`, `:remote`, `:client`, `:app` unit tests, `:app:assembleRelease` and `:client:assembleRelease`, the two APKs with their SHA-256 and certificates, and the unsigned IPA |
| `CI` (`ci.yml`) | push to `main`, pull requests | the full upstream checks: coverage reports and floors, lint, release builds of both apps, Swift SDK/DocC/examples, iPhone unit and UI tests, whitespace/script/privacy/docs/feature guardrails |

Nothing is merged to `main` and nothing is deployed. `ci.yml` will run on the pull request when one is opened.

## Dependency audit (Android remote mode)

| Dependency | Version | Fetched by | Licence | Notes |
| --- | --- | --- | --- | --- |
| `com.squareup.okhttp3:okhttp` (+ Okio 3.6.0) | 4.12.0 | Gradle, via `android/remote` (`api`) | Apache-2.0 | Signaling HTTP + WebSocket; already used by the phone app before the client |
| `io.github.webrtc-sdk:android` | 137.7151.05 | Gradle, via `android/remote` (`api`) | BSD-3-Clause (WebRTC) | Data channel carrier; 16 KB page-size aligned; used by both apps now |
| `com.google.zxing:core` | 3.5.4 | Gradle (client) | Apache-2.0 | Reading the pairing QR code (unchanged) |
| `org.json:json` | 20260814 | Gradle, tests only | Public Domain / MIT-style | Test JSON on the JVM (Android has org.json built in) |
| `junit:junit` | 4.13.2 | Gradle, tests only | EPL-1.0 | Tests |
| `com.squareup.okhttp3:mockwebserver` | 4.12.0 | Gradle, tests only | Apache-2.0 | Real local HTTP + WebSocket server in the remote tests (app and client) |
| `org.robolectric:robolectric` | pinned by `gradle/robolectric.gradle.kts` | Gradle, tests only | MIT | Screen and link tests on the JVM (unchanged) |

No new dependency family was added by the Android client's remote mode: `:remote` re-exports the same OkHttp and
WebRTC SDK the phone app already used. `NOTICE` lists them (WebRTC SDK added this cycle). No CVE scan was run here
(no network tooling or account for it); OkHttp 4.12.0 is the version the fork started with, and the WebRTC SDK
version is pinned in `android/remote/build.gradle.kts`.

## Build reproducibility

- Gradle wrapper and Kotlin/AGP versions come from the repository; dependency versions are pinned in the build
  files (`okhttp 4.12.0`, `webrtc-sdk 137.7151.05`, `zxing 3.5.4`, `junit 4.13.2`, `mockwebserver 4.12.0`,
  `json 20260814`).
- No Gradle dependency lockfile is committed, so transitive versions resolved from the repositories are not
  frozen; the same commit built twice on CI resolves from the same repositories and produces the same APK size
  and tests, but byte-for-byte reproducibility was not checked.
- The release workflow runs on the same commit as the tests; a rebuild of the artifacts for this same commit is
  expected to be identical in content (the APK signature and zip timestamps can differ).
- The `.github/workflows/remote-rc.yml` job that produced the APKs and their SHA-256 sums is the build record for
  this cycle; the job ids are in `BUILD_REPORT.md` § 3c.

## Installing the two Android APKs (remote mode)

1. On both phones, install the APK from the `Remote release candidate` run for this commit:
   `Tether-remote-<sha>-*.apk` on the phone with the SIM cards and `Tether-Client-remote-<sha>-*.apk` on the
   second Android phone. Both are signed with the same (debug or owner) key; if a phone already has the debug-signed
   build, install over it. A store build signed with the owner's key must be installed after uninstalling the
   debug-signed one (signatures differ).
2. On the phone with the SIMs: Tether › Pair › **Remote** › enter the relay's https origin (e.g.
   `https://bridge.example.com`) › **Connect**. The phone registers the room with the signaling server and shows a
   QR code that now contains `relay`, `room` and `secret` (`protocol/REMOTE.md` §1).
3. On the second Android phone: Tether Client › Link › Pair… › scan that QR code. The client stores the room and
   starts the remote link at once (the local Bluetooth link is still preferred when it is in range).
4. Verify on the client: Link › Network shows `TETHER DIRECT (WEBRTC)` (or `WS` when only the relay works) and
   Link › Diagnostics shows `Remote: linked (webrtc)`. On the phone: Tether › Link › status shows the remote path
   (`webrtc` or `ws`).
5. Put the phone out of Bluetooth range (or turn Bluetooth off on one phone) to see the remote link take over
   after 10 s; bring them back together to see local replace it.

The relay and TURN server must be running and reachable with a valid TLS certificate (`deploy/README.md`); without
TURN credentials the session stays on the WebSocket relay. A room expires after 30 days unless the phone keeps
renewing it (it renews while its remote link runs).

## Exact remaining blockers

1. **Signed release APK with the owner's keystore** — BLOCKED: secrets `TETHER_KEYSTORE_BASE64`,
   `TETHER_KEYSTORE_PASSWORD`, `TETHER_KEY_ALIAS`, `TETHER_KEY_PASSWORD` are not in the repository. Add them and
   the same workflow builds store-signed APKs named without `-debug-signed`.
2. **Store-signed IPA** — BLOCKED: no Apple Developer team, signing certificate or provisioning profile. The
   unsigned IPA installs with a sideloading tool and the user's Apple ID once its `Remote release candidate` job
   finishes (job 156701940385 was still building when this report was written).
3. **Real devices: Android ↔ Android over the internet** — BLOCKED: needs two Android phones, a SIM in one of them
   and a hosted signaling + TURN server with TLS. All device rows in `docs/device-matrix.md` are NOT RUN.
4. **Android ↔ iOS and iOS ↔ iOS remote sessions** — BLOCKED: needs an iPhone, Apple signing and, for the iOS
   client wake, an APNs `.p8` key.
5. **Real WebRTC data channel and TURN allocation** — BLOCKED: needs the native stack on two devices and a public
   TURN host; CI proves the apps compile and link the stack and that the path/fallback rules work with a fake
   carrier and a real local server.
6. **Audio quality, latency, echo and data usage on a real remote call** — BLOCKED: see
   `docs/remote-audio-network.md` § 5.
7. **TLS certificate and DNS for the signaling server** — BLOCKED: needs a real domain and ports 80/443
   (`deploy/README.md`); the image itself builds and boots in CI.
8. **Deployment of the signaling server and coturn** — not done by design (no deploy without the owner's
   approval); nothing was pushed or deployed from this branch.
9. **Merge to `main`** — not done by design; the branch is pushed to `origin` and `ci` only.
