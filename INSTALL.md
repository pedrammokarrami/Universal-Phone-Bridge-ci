# Install Universal Phone Bridge

This is Tether (MIT, https://github.com/amirwmr/tether) forked as
**Universal Phone Bridge**, keeping every Local capability and adding the remote
stack in `server/signaling`, `server/relay`, `deploy`, `protocol/TRANSPORT.md`
and `protocol/REMOTE.md`.

## A. Local mode (unchanged Tether)

The two apps are still Tether's Android app and iPhone app, paired over Bluetooth
LE with no server or account. Nothing in Local mode changed.

- Full upstream guide: [docs/INSTALL.md](docs/INSTALL.md) (Persian:
  [docs/fa/README.md](docs/fa/README.md))
- Android phone app: build `android/app` (`./gradlew :app:assembleRelease`) or
  install the release APK; it becomes the default phone app and holds the SIMs.
- iPhone app: build `ios/Tether` with Xcode/XcodeGen or sideload the unsigned
  IPA (see `docs/INSTALL.md#4-install-the-iphone-app`). Free Apple accounts must
  refresh every 7 days.
- Android client (`android/client`, Android 10+) works the same way on a second
  Android phone.

## B. Remote server

Requirements: Docker + Compose on a small Linux server, a domain name, open ports
80/443, 3478 and 5349, 49160–49200/udp. Steps are in
[deploy/README.md](deploy/README.md):

```bash
cd deploy && cp .env.example .env    # set DOMAIN, TURN_SECRET, TURN_EXTERNAL_IP
docker compose up -d --build
curl -fsS "https://${DOMAIN}/healthz"
```

Optional PushKit wake: put the APNs `.p8` key in `deploy/secrets/` and set
`APNS_KEY_FILE`, `APNS_KEY_ID`, `APNS_TEAM_ID`, `APNS_TOPIC` in `deploy/.env`.
Without a key, remote calls work while the iPhone app is running and connected;
PushKit wake is not sent (the server answers `apns not configured`).

## C. Remote pairing link (SDK)

The remote pairing code is the Tether link with three extra query items
(`protocol/REMOTE.md` §1):

```
tether://pair?c=<S_P>.<token>.<name>&relay=https%3A%2F%2Fbridge.example.com&room=<room>&secret=<secret>
```

Room and secret are generated on the Android phone (16 and 32 random bytes,
base64url without padding); the phone registers them once with
`POST /v1/rooms`. Older Tether readers ignore the extra query items.

Kotlin (`android/core`, `app.tether.core.remote`):

```kotlin
val remote = RemotePairing.parse(scannedLink) ?: return
// RemotePairing.withRemote(pairingCode.link(), remote) builds the QR link.
// RemoteAuth.secretHashHex(remote.secret) matches the server's stored hash.
// TransportPolicy decides Local first, Remote after 10 s without local;
// it never closes a remote carrier while a call is up.
```

Swift (`ios/TetherCore`):

```swift
guard let remote = RemotePairing.parse(scannedLink) else { return }
// RemotePairing.withRemote(code.link, remote: remote)
// TransportPolicy().desired(nowMs:) and shouldCloseRemote(nowMs:)
```

Both are held to `protocol/remote-vectors.json`.

## D. Build and test from source

```bash
# Go signaling server
cd server/signaling && go mod tidy && go vet ./... && go test -race ./...

# Kotlin core (JVM, no Android SDK needed)
cd android && ./gradlew -Ptether.libraryOnly=true :core:test

# Swift core and remote vectors (macOS or Linux)
swift test --filter RemoteTests

# Coturn template check (Linux with coturn installed)
TURN_SECRET=test TURN_REALM=tether TURN_TEMPLATE="$PWD/server/relay/turnserver.conf.template" \
  sh server/relay/entrypoint.sh

# signaling image
docker build -f deploy/signaling.Dockerfile -t tether-signaling:local server/signaling
```

CI: `.github/workflows/remote.yml` runs all of the above on every push, and
Tether's own `.github/workflows/ci.yml` still runs the Android/Kotlin/Apple
checks on `main`.

## E. What still needs a real device or account

- Remote device E2E (real Android SIM + real iPhone over two networks, real SMS,
  real CallKit call and audio both ways) needs the two phones and is not claimed
  as run here. See `DEVICE_COMPATIBILITY.md`.
- PushKit requires the paid Apple Developer setup and the APNs `.p8` key.
- A signed release APK needs the project's Android keystore; without it CI builds
  debug-signed APKs. A signed IPA needs the Apple team's certificate/profile.
