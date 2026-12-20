# Security

## What Tether protects

Tether carries calls, texts, contacts and call history between two phones you own. The design goal: nobody but
those two devices can read or inject anything on the link, and no third party is involved at all.

- **No server, no account, no internet.** The phones talk directly over Bluetooth.
- **Updates** (the two Android apps, Help › Check for updates) are the only internet the apps use themselves, and only
  when the user asks or turned on the daily check: they read `api.github.com/repos/amirwmr/tether/releases/latest`
  and download the release's own APK and `SHA256SUMS` from GitHub. The APK is installed only if its SHA-256 matches
  `SHA256SUMS`, it is this app with a higher version, and it is signed with the same key as the installed app; then
  Android's installer asks the user. A build signed with any other key is never offered.
- **Pairing**: the Android phone shows a QR code with its long-term P-256 public key and a random one-time token,
  valid for 5 minutes. The iPhone scans it, so it learns the right key out of band; the token proves the iPhone
  was shown the code. After pairing, each side stores the other's public key.
- **Sessions**: every connection starts with three P-256 key agreements (ephemeral-ephemeral for forward secrecy,
  plus one with each side's long-term key, so both are authenticated), then all traffic is sealed with AES-256-GCM under per-direction keys and counters.
  Replayed, reordered or altered records are rejected. The exact construction is in
  [protocol/PROTOCOL.md](protocol/PROTOCOL.md) §3–4.
- **Bluetooth's own security is not relied on.** No characteristic requires Bluetooth encryption and no Bluetooth
  pairing is triggered; an attacker who can talk Bluetooth to either phone still has to break the handshake.
- **The shell helper** listens only on 127.0.0.1 and accepts the app only after a mutual HMAC challenge-response
  with a fresh random secret and port per launch, so another app on the phone cannot take its place or use it.
- **The Share VPN proxy** listens only on hotspot and tethering interfaces (not on Wi-Fi or mobile networks) and
  refuses connections to the phone itself and to local addresses.
- **Debug hooks** are reachable only from adb (they require the `DUMP` permission) and never print message text,
  phone numbers or keys.

## What it does not protect against

- **TCP debugging, if you enable it** (Android 8 to 10, or a phone without Wireless debugging): `adb tcpip` makes the
  phone's adbd listen on **every network interface**, including Wi-Fi, the hotspot and Bluetooth tethering, guarded
  only by the approval of a computer's RSA key. Anyone on those networks who can get you to accept a key prompt, or
  who holds an already approved key, gets a shell. Tether never turns this mode on by itself and connects only to
  `127.0.0.1`; keep it off on untrusted networks, accept key prompts only for your own computer, and switch it off
  with `adb usb` when you do not need it. Wireless debugging (TLS, pairing code) is the safer default.

- Someone with your **unlocked Android phone** or **unlocked iPhone** can read what those phones show, as with any
  phone.
- The Android phone grants Tether broad permissions (default phone app, SMS, contacts) and, through Wireless
  debugging, a shell helper with system-level audio and network permissions. Install only builds you made from
  source you trust.
- **Bluetooth metadata**: someone nearby can see that a device advertises Tether's service UUID and that the phones
  exchange traffic, but not what it is.
- The iOS app's data is protected by iOS data protection. The Android app's long-term key is in the Android Keystore
  (non-exportable where the phone supports key agreement there; otherwise in the app's private storage).

## Remote mode (`tether-relay/1`) — fork addition

Remote mode is optional and never replaces Local Bluetooth mode. Its full design
is in [protocol/REMOTE.md](protocol/REMOTE.md) and
[protocol/TRANSPORT.md](protocol/TRANSPORT.md).

- **End-to-end first.** The same Tether P-256 handshake and AES-256-GCM sealed
  records run *inside* the remote carrier. The signaling server and TURN are
  untrusted for content: they can drop or delay traffic (denial of service), but
  cannot read or forge an SMS, contact, call state or audio record. TURN sees at
  most DTLS-SRTP/STUN packets and relayed opaque frames.
- **What the signaling server stores.** Room id, SHA-256 of the 256-bit room
  secret (never the secret), the gateway display name, the iOS PushKit token,
  timestamps and expiry — nothing else. The secret is sent only over HTTPS and
  the server hashes it at rest. WebSocket tickets are single-use, 60 seconds,
  stored hashed in memory and sent in the `Authorization` header, never in a URL.
- **No content queue.** Binary records and JS text are relayed in arrival order
  and dropped when the other peer is absent; no SMS, contact, call, audio,
  phone number or text is written to disk, queued or logged. The server never
  parses binary records.
- **Pairing and rotation.** The QR code carries a 16-byte one-time Tether token
  (marked used on the phone, as before), a random room id and a 256-bit room
  secret. `POST /v1/rooms/rotate` replaces the secret (old QR codes stop
  working); tickets issued before the rotation die within 60 seconds.
  `POST /v1/rooms/renew` extends expiry (default 30 days).
- **TURN credentials** are short-lived (default 1 hour) TURN REST credentials:
  `username = <expiry>:<room>`, `password = base64(HMAC-SHA1(TURN_SECRET,
  username))`. coturn is configured with `use-auth-secret`, no CLI, no multicast
  and denied private-range peers; it never holds a Tether key.
- **APNs/PushKit.** A push is sent only to wake an offline iOS client for a real
  incoming call, at most once per 10 seconds per room. The payload is only
  `{"aps":{"content-available":1},"tether":{"room":"<room>"}}`; it carries no
  SMS, number or call content and is never used for SMS notifications or fake
  calls. The APNs `.p8` key stays an operator secret in `deploy/.env`/secrets
  and is never committed; the server's APNs provider token is signed ES256.
- **Transport security.** All HTTP is HTTPS-only behind Caddy (TLS 1.2+,
  HSTS); `ALLOW_INSECURE=1` exists only for local tests. HTTP is limited to
  8 KiB bodies, 60 requests/minute per IP (behind the trusted proxy), 20,000
  rooms by default; WebSocket frames are limited to 72,000 bytes binary / 16 KiB
  text, 4,000 messages and 8 MiB per minute per socket, with a 75 s silence
  timeout. Room metadata is stored atomically, mode 0600, in a directory 0700.
- **Compatibility readers.** Older Tether readers ignore the extra query items
  in `tether://pair?c=…&relay=…&room=…&secret=…`; the local apps and their
  MIT licence and NOTICE are unchanged.

Remote-mode limits: the server learns room ids, IP addresses and traffic timing;
it can deny service; an attacker with the QR code has the room secret until it
is rotated; WebRTC and app-level remote integration are specified but not yet
wired into the apps (see `BUILD_REPORT.md`).

## Reporting a vulnerability

Please report security problems privately, not in a public issue: use GitHub's private vulnerability reporting
(**Security › Report a vulnerability** on this repository, or
[this link](https://github.com/amirwmr/tether/security/advisories/new)). Include the version, the devices and steps
to reproduce, and leave out real phone numbers, keys and tokens. You will get an answer within a week; fixes are
released as soon as they are ready, with a GitHub security advisory and credit if you want it.

## Supported versions

Fixes go into the latest release and `main`. Older releases are not patched; update to the latest one.
