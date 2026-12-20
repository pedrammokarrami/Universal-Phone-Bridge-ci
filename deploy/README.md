# Remote mode deployment (Universal Phone Bridge)

This directory runs the remote carrier of `protocol/REMOTE.md` next to Tether's
unchanged local Bluetooth mode:

- `signaling`: the Go WebSocket signaling and opaque relay server.
- `coturn`: TURN relay with short-lived TURN REST credentials.
- `caddy`: HTTPS in front of the signaling server (automatic certificates).

No SMS, contacts, call history, audio or phone numbers are stored by any of these
services. The signaling server keeps only room metadata, a secret hash, the
gateway name and the iOS PushKit token (see `protocol/REMOTE.md` §7).

## Requirements

- A small Linux server (1 vCPU, 512 MB) with Docker and Docker Compose v2.
- A DNS name pointing at it (`A` and, if wanted, `AAAA` records) for `DOMAIN`.
- Open firewall ports:
  - `80/tcp` and `443/tcp`, `443/udp` for Caddy (HTTPS/HTTP-3),
  - `3478/udp`, `3478/tcp`, `5349/udp`, `5349/tcp` for coturn,
  - `49160:49200/udp` for TURN relay ports.
- For PushKit wake only: an Apple Developer APNs key (`.p8`), its Key ID, Team ID
  and the iPhone app's bundle id (`APNS_TOPIC`).

## Install

```bash
cd deploy
cp .env.example .env
# edit DOMAIN, TURN_SECRET (openssl rand -base64 32), TURN_EXTERNAL_IP, ...
mkdir -p secrets certs
# optional, for PushKit:
# cp /path/to/AuthKey_XXXXXXXXXX.p8 secrets/AuthKey.p8
# set APNS_KEY_FILE=/run/secrets/AuthKey.p8 plus APNS_KEY_ID, APNS_TEAM_ID, APNS_TOPIC in .env
# optional, for TURN TLS/DTLS on 5349: copy fullchain.pem and privkey.pem to certs/
# and set TURN_TLS_CERT=/etc/coturn/certs/fullchain.pem, TURN_TLS_KEY=/etc/coturn/certs/privkey.pem
docker compose up -d --build
```

Check it:

```bash
curl -fsS "https://${DOMAIN}/healthz"
# {"ok":true,"service":"tether-signaling","version":"1.0.0","rooms":0}
```

Caddy obtains the certificate on first start (ports 80/443 must be reachable).
If the server is behind a cloud 1:1 NAT, set `TURN_EXTERNAL_IP` to its public
IPv4; without it TURN allocations advertise the private address and relay fails.
`TURN_LISTENING_IP` optionally binds coturn to one address (empty = all
interfaces, the normal production setting; CI uses `127.0.0.1`).

## TURN check

The turn credentials endpoint needs a registered room and secret. Against the
running server (replace `$ROOM` and `$SECRET` with values from a pairing QR):

```bash
curl -fsS -X POST "https://${DOMAIN}/v1/turn" \
  -H 'content-type: application/json' \
  -d "{\"room\":\"$ROOM\",\"secret\":\"$SECRET\"}"
```

The answer carries `urls`, a short-lived `username` (`<expiry>:<room>`) and its
HMAC-SHA1 `password`; coturn uses the same `TURN_SECRET` with
`use-auth-secret`. A TURN client can be checked from a laptop with coturn's
`turnutils_uclient` and those credentials, for example:

```bash
turnutils_uclient -t -u "$USERNAME" -w "$PASSWORD" -p 3478 "$DOMAIN"
```

The CI workflow proves coturn starts from this template and answers STUN. A real
allocation through TURN from two networks still needs a device or laptop run.

## Operations

- Update: `docker compose pull && docker compose up -d --build` (the data volume
  `signaling_data` is kept).
- Logs: `docker compose logs -f signaling coturn caddy`. The Caddy log has no
  access log and tickets travel in the `Authorization` header, never in a URL.
- Backup: copy the `signaling_data` volume (the JSON file holds room metadata and
  secret hashes only). Losing it forces re-pairing; no message content is lost.
- Rotate a room secret (revokes old QR codes): the gateway calls
  `POST /v1/rooms/rotate`; old tickets die within 60 seconds.
- Rotate the TURN secret: change `TURN_SECRET` in `.env`, then
  `docker compose up -d coturn signaling`; current allocations end when their
  lifetime expires (up to `TURN_TTL_SECONDS`).
- Health: `GET /healthz` is unauthenticated and read-only; every other call is
  HTTPS-only (Caddy sets `X-Forwarded-Proto`), per-IP rate-limited and bounded
  (8 KiB JSON bodies, 72,000-byte binary frames, 16 KiB text frames, 4,000
  messages and 8 MiB per minute per socket, one wake push per 10 s per room).
- Certificates: Caddy stores and renews them in the `caddy_data` volume. TURN TLS
  on 5349 is optional; copy `fullchain.pem`/`privkey.pem` into `certs/` and set
  `TURN_TLS_CERT`/`TURN_TLS_KEY`.

## What is not in this directory

- No payment system, no account system and no message database (by design).
- The mobile apps' Local mode is Tether's existing one, untouched. The remote
  gateway/client adapters (Android `RemoteGateway`/`RemoteTransport` and the iOS
  remote central) are specified in `protocol/REMOTE.md` §4–5 and their shared
  pairing/auth/policy layer is implemented in Kotlin and Swift (`Remote.kt`,
  `Remote.swift`); wiring them into the app screens is the next step and is
  tracking in [BUILD_REPORT.md](../BUILD_REPORT.md).
- One gateway and one client per room. Multiple paired gateways work as separate
  rooms; multiple simultaneous clients to one phone is not in this version.
  Device compatibility and real-device status: [DEVICE_COMPATIBILITY.md](../DEVICE_COMPATIBILITY.md).
