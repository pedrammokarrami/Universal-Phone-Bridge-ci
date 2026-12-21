# Remote bridge: release preparation (Android client included)

This page says what exists for a remote-bridge release, how it is built and installed, and what still needs the
owner's keys or devices. Statuses are **PASS** (a real command ran; the job is named), **BLOCKED** (needs a secret,
account or device that was not available), **NOT RUN**.

## What is built and where

| Artifact | Built by | Signing | Status |
| --- | --- | --- | --- |
| Phone app APK (`app.tether.android`), `Tether-remote-<sha>-*.apk` | `Remote release candidate` workflow: `:app:assembleRelease` | owner's release keystore when the four `TETHER_*` secrets exist, otherwise the CI debug key (the file name and `SIGNING-<sha>.txt` say which) | **PASS (CI debug-signed)**; store-signed **BLOCKED** (no keystore secret in this repository) |
| Android client APK (`app.tether.client`), `Tether-Client-remote-<sha>-*.apk` | same workflow: `:client:assembleRelease` | same | **PASS (CI debug-signed)**; store-signed **BLOCKED** |
| Android **debug** APKs, `Tether-debug-<sha>.apk` and `Tether-Client-debug-<sha>.apk` | `Remote release candidate` workflow: `:app:assembleDebug`, `:client:assembleDebug` (job `Android debug APKs`) | Android debug key, for testing only (`DEBUG-<sha>.txt`) | **PASS** (CI, SHA-256 with the APKs) |
| Phone app and client APKs signed by the **owner's keystore**, `Tether-store-<sha>.apk` / `Tether-Client-store-<sha>.apk` | by hand: `Signed Android release (owner keystore)` workflow (`.github/workflows/release-signed.yml`) | requires `TETHER_KEYSTORE_BASE64`, `TETHER_KEYSTORE_PASSWORD`, `TETHER_KEY_ALIAS`, `TETHER_KEY_PASSWORD`; fails and names the missing secret; verifies both APKs with `apksigner` against the keystore certificate and records certificates + SHA-256 | **NOT RUN** (workflow ready; **BLOCKED** until the owner adds the secrets) |
| iPhone app unsigned IPA, `Tether-remote-<sha>-unsigned.ipa` | `Remote release candidate` workflow: Xcode Release build, packaged with `WebRTC.framework` inside | unsigned, sideloaded with the user's own Apple ID (SideStore/AltStore/Sideloadly) | **PASS** (CI, see the run table in `PRODUCTION_READINESS_REPORT.md`) |
| Store-signed IPA and TestFlight upload | by hand: `Signed iOS archive (TestFlight)` workflow (`.github/workflows/ios-signed.yml`) with `ios/ExportOptions.plist` | requires `IOS_TEAM_ID`, `IOS_BUNDLE_ID`, `IOS_SIGNING_CERT_P12`, `IOS_SIGNING_CERT_PASSWORD`, `IOS_PROVISIONING_PROFILE`, plus App Store Connect API key secrets for the upload; fails and names the missing secret | **NOT RUN** (workflow ready; **BLOCKED** until the owner adds the secrets); steps in [IOS_SIGNING.md](IOS_SIGNING.md) |
| iPhone simulator build, pairing model tests | `Remote bridge` workflow `Apple app build and remote pairing tests` | unsigned (`CODE_SIGNING_ALLOWED=NO`) | **PASS** (CI) |
| Signaling server image | `deploy/signaling.Dockerfile` in `Remote bridge` workflow (`docker build` + boot + `/healthz`) | not pushed to a registry by the workflow | **PASS (builds and boots)**; deploy **not done** (no server touched) |
| Staging stack (signaling + coturn + Caddy internal CA) and real WebRTC end-to-end | `Remote bridge` workflow `Staging stack and real WebRTC end-to-end` (`tools/staging-up.sh`, `tools/remote-e2e/e2e.py`) | loopback only, throw-away TURN secret and Caddy internal CA | **PASS** (see `PRODUCTION_READINESS_REPORT.md` for the run); public staging host **BLOCKED** (no domain/DNS/host) |

Every Android artifact is uploaded with its SHA-256 (`sha256-<sha>.txt` or `sha256-debug-<sha>.txt`), the
certificate it carries where applicable (`certificate-<sha>.txt`, `client-certificate-<sha>.txt`) and a line
saying how it was signed (`SIGNING-<sha>.txt` or `DEBUG-<sha>.txt`). The `Remote release candidate` job log
states the warning when the throw-away debug key was used.

The signed workflows are manual (`Actions › Run workflow`): they never run on a push, never fall back to a
debug key or a self-signed certificate, and never deploy anything. APNs setup for PushKit is in
[APNS_SETUP.md](APNS_SETUP.md).

### Artifacts from the final CI run (commit `e09c52c`)

`Remote bridge` run https://github.com/pedrammokarrami/Universal-Phone-Bridge-ci/actions/runs/50795555192 and
`Remote release candidate` run https://github.com/pedrammokarrami/Universal-Phone-Bridge-ci/actions/runs/50795555585:

| Artifact | Id | Size | Archive digest (sha256) |
| --- | --- | --- | --- |
| `android-debug-e09c52c…` (phone + client debug APKs, `DEBUG-<sha>.txt`, `sha256-debug-<sha>.txt`) | 17435282403 | 58,503,249 B | `31c9c116feb2ae7d4ee636439de1e618218e2f544f62bd635f93b5fbef7dcc3a` |
| `android-release-e09c52c…` (phone + client release APKs debug-signed, certificates, `SIGNING-<sha>.txt`, `sha256-<sha>.txt`) | 17436130748 | 56,707,376 B | `0408890bffb317bebc303e6d97290bd8e9771ad6d75c53ae673cabc39917734f` |
| `remote-audio-metrics` (JVM measurements from `RemoteAudioTransportTest`) | 17434793881 | 584 B | `fb11af1971635d8ca2d40e03f2e9dce5f261fbbfcb08ea83205ef11a84486628` |
| `remote-audio-metrics-e09c52c…` (same measurements from the RC run) | 17434259424 | 584 B | `8e43e3bb709a5dae03da9a42e0f582dc81bbf1e352ea2573f4bcf2b3e04bd24e` |
| `staging-e2e-evidence` (48-line signaling log + Caddy internal CA root) | 17434713002 | 1,339 B | `e28a15fcfa6116f7d09cd77be12131975c681ee2f20d733c5606d84511b714ee` |
| `apple-release-e09c52c…` (unsigned IPA + `IPA-<sha>.txt` + `sha256-<sha>.txt`) | 17436371364 | 8,371,824 B | `cd9dbc59795b1b5ee502553179acff7d37150985d4e7e779e1a21a9a8e704c2e` |

The SHA-256 of each individual APK is inside the artifact (`sha256-<sha>.txt` / `sha256-debug-<sha>.txt`); the
archive digests above are of the uploaded artifact zips. The APK certificates are in
`certificate-<sha>.txt` / `client-certificate-<sha>.txt` (debug key for the RC artifacts; the signed workflow
compares the certificate against the owner's keystore).

## Full CI on this branch

Tether's `ci.yml` runs only on `main` pushes and pull requests, so on `feature/android-remote-client` the remote
workflows cover the work:

| Workflow | Triggers | What it runs |
| --- | --- | --- |
| `Remote bridge` (`remote.yml`) | every push, every pull request | Go signaling tests with the race detector, Kotlin core tests without the Android SDK, Swift remote tests on Linux, real coturn startup + STUN binding, signaling Docker image build + `/healthz`, `:remote:testDebugUnitTest`, the app's remote gateway/settings/TURN/RTC/pairing screen tests, the client's `RemoteClientTest`, `TransportSwitchIntegrationTest`, `RemoteAudioTransportTest` and `ClientLinkTest` (with the audio measurements artifact), the loopback staging stack and real WebRTC end-to-end (`tools/remote-e2e/e2e.py`), the Apple simulator build and pairing model tests |
| `Remote release candidate` (`remote-rc.yml`) | push to `feature/remote-app-integration` and `feature/android-remote-client`, or by hand | debug APKs of the phone app and the client (`Android debug APKs`), full `:core`, `:remote`, `:client`, `:app` unit tests, `:app:assembleRelease` and `:client:assembleRelease` (signed with the owner's keystore if its secrets exist, otherwise debug-signed), the two APKs with their SHA-256 and certificates, the unsigned IPA, and the audio measurement artifact |
| `Signed Android release (owner keystore)` (`release-signed.yml`) | by hand only | requires the owner's keystore secrets, builds store-signed release APKs of both apps, verifies both with `apksigner` against the keystore certificate, uploads certificates + SHA-256 |
| `Signed iOS archive (TestFlight)` (`ios-signed.yml`) | by hand only | requires the owner's Apple signing and App Store Connect secrets, archives Release signed, exports an IPA with `ios/ExportOptions.plist`, uploads it to TestFlight |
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

The staging end-to-end in CI uses tools and test-only Python packages that are **not shipped in the apps**:
`coturn`'s `turnutils_uclient` / `turnutils_peer` (installed by apt in the CI job) and the PyPI packages in
`tools/remote-e2e/requirements.txt` (`aiortc` 1.18.x, `websockets` 12.x, `requests` 2.x, with their transitive
`aioice`, `av`, `cryptography`, `pyee`, `pylibsrtp`, `pyopenssl`, `ifaddr`, `dnspython`; BSD-3-Clause and
Apache-2.0 licences). They are pinned by the version ranges in that file and only run in the
`Staging stack and real WebRTC end-to-end` job.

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
   `TETHER_KEYSTORE_PASSWORD`, `TETHER_KEY_ALIAS`, `TETHER_KEY_PASSWORD` are not in the repository. Add them
   and run `Signed Android release (owner keystore)` (or the RC workflow, which then signs with the keystore
   too). The workflow verifies the certificate with `apksigner` and names any missing secret.
2. **Store-signed IPA / TestFlight** — BLOCKED: no Apple Developer team, Distribution certificate,
   provisioning profile or App Store Connect API key. Add the secrets listed in
   [IOS_SIGNING.md](IOS_SIGNING.md) and run `Signed iOS archive (TestFlight)`. The unsigned IPA installs with
   a sideloading tool and the user's Apple ID.
3. **Real devices: Android ↔ Android over the internet** — BLOCKED: needs two Android phones, a SIM in one of
   them and a hosted signaling + TURN server with TLS. All device rows in `docs/device-matrix.md` are NOT RUN;
   the procedure is [DEVICE_TEST_PROCEDURE.md](DEVICE_TEST_PROCEDURE.md) and the helper script is
   `tools/device-remote-test.sh`.
4. **Android ↔ iOS and iOS ↔ iOS remote sessions** — BLOCKED: needs an iPhone, Apple signing and, for the iOS
   client wake, an APNs `.p8` key ([APNS_SETUP.md](APNS_SETUP.md)).
5. **TURN on a public host** — BLOCKED: needs a public IPv4/firewall and a domain. The loopback staging stack
   proves real coturn TURN allocations over UDP and TCP with the REST credentials and real WebRTC relay
   candidates in CI; a public-network allocation is not run.
6. **Audio quality, latency, echo and data usage on a real remote call** — BLOCKED: see
   `docs/remote-audio-network.md` § 5. The JVM transport measurements are in CI (artifact
   `remote-audio-metrics`), not device figures.
7. **TLS certificate and DNS for a public signaling server** — BLOCKED: needs a real domain and ports 80/443
   (`deploy/README.md`); in CI Caddy's internal CA covers HTTPS for the staging stack
   ([STAGING_DEPLOYMENT_GUIDE.md](../STAGING_DEPLOYMENT_GUIDE.md)).
8. **Deployment of the signaling server and coturn** — not done by design (no deploy without the owner's
   approval); nothing was pushed or deployed from this branch.
9. **Merge to `main`** — not done by design; the branch is pushed to `origin` and `ci` only.
