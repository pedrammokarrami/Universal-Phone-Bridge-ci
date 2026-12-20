# Transport contract (Local first, Remote when apart)

Tether's SMS, call, contacts and history code never knows which transport carries its records.
Everything above the record stream (protocol/PROTOCOL.md §2) sees one interface:

```
Transport
  label: string                  "l2cap" | "gatt" | "lan" | "remote" | "memory"
  address: string                a stable id the code may log (never a secret)
  dry: bool                      a test transport never touches a real call or SMS
  packets: bool                  each read is one link packet (lenient record recovery)
  start(onBytes, onClosed)       bytes arrive exactly once, in order, until closed
  write(bytes)                   one whole Tether record, ordered, reliable
  close()                        idempotent; onClosed fires once
```

A Transport is a reliable, ordered, bidirectional byte stream that preserves record order. It does not
parse Tether records, does not seal or open them, and never sees plaintext. Tether's own handshake
(P-256, protocol §3) and sealed records (AES-256-GCM, protocol §4) run inside every transport, so a
transport can be untrusted: losing the link is the only thing it may do.

## Priority

1. **Local** — Bluetooth LE (L2CAP, then GATT fallback). No server, no account, no network. This is
   always preferred when a local link is up.
2. **Remote** — when the paired phones have no local link for `REMOTE_AFTER` (10 s), a remote carrier
   (protocol/REMOTE.md) starts. When a local link comes up again, the local session is kept and the
   remote carrier is closed after quiet traffic (no call in progress and nothing queued). An active call
   is never cut over: its transport stays until the call ends.
3. **No transport** — the Hub stays up, clients reconnect, nothing is sent into a dead link.

The Android phone is the SIM owner and the hub. It accepts a new local link or a new remote session
the same way (`Hub.onTransport`): a new Transport starts a new handshake/session and replaces an older
connection from the same client key. The remote gateway must therefore create one Transport per remote
client session and end it when that session ends (protocol/REMOTE.md §4).

## Failure rules

- `write` may throw/return an error only when the transport is closed; the caller closes the link.
- A close from either side calls `onClosed` once; nothing arrives after it.
- Reconnect is the controller's job (TetherLink / Hub / Remote): a new Transport starts a new Tether
  session with HELLO, never resumes counters on a new byte stream.
- `packets` is true only where the link can duplicate, drop or damage whole records (L2CAP); a
  WebSocket/reliable stream keeps it false and stays strict.
- A lost remote record is handled exactly like a lost record today: the phone re-sends `call.state`
  for live calls and clients treat unchanged repeats as no change (protocol §4).

## Platform bindings (implemented in the SDKs)

| Binding | Where | What |
| --- | --- | --- |
| Kotlin | `android/core/.../core/remote/` | `RemotePairing` (QR link), `RemoteAuth` (room/secret/proof), `TransportPolicy` (local-first state) |
| Swift | `ios/TetherCore/.../Remote*.swift` | the same three types, held to the same vectors in `protocol/remote-vectors.json` |

The BLE apps already implement this interface (`android/app/.../link/Transport.kt`,
`ios/TetherCore/.../TetherLink.swift`); the remote carrier implements the same contract in the
gateway and client adapters described in REMOTE.md.
