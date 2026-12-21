# APNs PushKit setup (remote gateway wake)

The signaling server can send one PushKit VoIP wake to an iPhone client that is offline
(protocol/REMOTE.md §3.2). It is **optional**: without it, the iPhone client simply reconnects when the app comes
to the foreground. This page says exactly what to create and where to put it. Nothing here was run in this
repository's CI, because an Apple Developer account and an iPhone are not available there — the APNs code path
is covered by the Go tests (`TestAPNSProviderTokenAndPayload`, `TestWakeOnlyWhenClientOfflineAndRateLimited`,
`TestWakeWithoutAPNSOrPushToken`, `TestAPNSPushFailureIsReported`).

## What to create

1. An APNs token-authentication key (`.p8`): Apple Developer › Certificates, Identifiers & Profiles › **Keys** ›
   create a key with **Apple Push Notifications service (APNs)** enabled. Download `AuthKey_XXXXXXXXXX.p8`
   **once** (Apple does not let you download it again). Note its **Key ID** (`XXXXXXXXXX`).
2. Your **Team ID** (Developer › Membership details).
3. The iOS app's **bundle id** (the `TETHER_BUNDLE_ID` of the release you installed, `ios/Config/Tether.xcconfig`
   or `ios/Config/Local.xcconfig`). The server sends to `<APNS_TOPIC>.voip`; set `APNS_TOPIC` to the bundle id
   without `.voip` (the server appends it if missing).
4. The client's **PushKit device token**: the iOS app registers its VoIP push token and reports it through
   `POST /v1/rooms/push` with `"role":"client"` and the token metadata (the phone stores it in the room, §3.2).

## Server settings

The server reads these environment variables (`server/signaling/config.go`):

| Variable | Value |
| --- | --- |
| `APNS_KEY_FILE` | path to the mounted `.p8`, e.g. `/run/secrets/AuthKey.p8` |
| `APNS_KEY_ID` | the key ID (10 characters) |
| `APNS_TEAM_ID` | your Apple team ID (10 characters) |
| `APNS_TOPIC` | the iOS bundle id, e.g. `app.universalphonebridge` |
| `APNS_ENV` | `production` (default) or `sandbox` |

All four of the first variables must be set together; a partial set is a configuration error and the server
refuses to start (`APNS_KEY_FILE, APNS_KEY_ID, APNS_TEAM_ID and APNS_TOPIC must be set together`).

### Production deployment (`deploy/`)

`deploy/docker-compose.yml` already mounts `./secrets` at `/run/secrets` (read-only) and passes the APNs
variables through from `.env`:

```sh
# deploy/secrets/ is git-ignored except .gitkeep; never commit the key
cp AuthKey_XXXXXXXXXX.p8 deploy/secrets/AuthKey.p8

# deploy/.env
APNS_KEY_FILE=/run/secrets/AuthKey.p8
APNS_KEY_ID=XXXXXXXXXX
APNS_TEAM_ID=YYYYYYYYYY
APNS_TOPIC=com.example.tether
APNS_ENV=production
```

Then `docker compose up -d signaling` (inside `deploy/`). The server logs `apns=true` on start. A push failure
is logged as one safe line (`msg="apns push"`, room, error) and the gateway gets `{"t":"wake","pushed":false,
"reason":"push failed"}`; the error never contains the device token (the server strips the request URL from
net/http errors).

## Staging (`deploy/staging/`)

The staging compose file does not mount APNs secrets by default. To try PushKit on the staging stack, add the
same `.env` variables and a bind mount of the `.p8` into the signaling service, then restart it. Real delivery
still needs an iPhone with the same bundle id and the production (or sandbox) APNs host reachable from the
server; on GitHub-hosted CI there is no iPhone, so this stays a manual step.

## What a wake carries

Only the room id: `{"aps":{"content-available":1},"tether":{"room":"<room>"}}`. Never an SMS, a call, a name or
audio. The push is sent only when the client is offline and at most once per 10 s per room; a wake with the
client online, without APNs, without a push token or rate-limited is answered with `pushed:false` and a reason.
The payload and the 10 s limit are tested by `TestWakeOnlyWhenClientOfflineAndRateLimited`.

## Checklist for R13 (device)

- [ ] `.p8` mounted and the five variables set; the server started with `apns=true`.
- [ ] iOS app installed from a signed build with the same bundle id and PushKit entitlement; its VoIP token
      registered (`POST /v1/rooms/push` role `client`).
- [ ] With the client offline, a gateway wake sends the push (server log `msg=wake` with `pushed=true`) and the
      iPhone joins the room (`peer joined`).
- [ ] Capture the server log lines, the iPhone console and the call evidence; attach them to row R13 of
      `docs/device-matrix.md`.
