# Device compatibility — Universal Phone Bridge

## Local mode (inherited from Tether, unchanged)

Tether's own table describes what was really tested. Keep it as the source of
truth: https://github.com/amirwmr/tether#compatibility

| Device pair | Evidence in Tether | Status here |
| --- | --- | --- |
| Samsung Galaxy A54, Android 17 (One UI) + iPhone 17 | Tether's tested pair: calls, SMS, contacts, audio both ways | Local: Tether-tested. Remote: not yet tested on devices |
| iPhone app on iOS 16+ | Tether builds in the simulator; device reports exist | Local: as upstream. Remote: not yet tested |
| Android 8–10 | Tether: everything except call audio (11+ for call audio) | Local: as upstream. Remote calls: carrier feature limited by the phone's audio APIs |
| Android 13+ phones with call-audio access | Tether: call audio works when the build allows shell call-audio interception | Remote: same prerequisite. If the Android phone cannot capture/inject audio, remote calls are **Limited** (audio stays on the phone or is unavailable), not "supported" |
| Second Android phone (Android 10+) as client | Tether's Android client is tested against a simulated phone | Not part of this remote MVP (One gateway + one client room) |

No test in this repository ran on a physical Android phone or iPhone: this
development session had no device and no signing account. Nothing here changes
Tether's local device evidence.

## Remote mode — what was actually run

| Test | Environment | Result |
| --- | --- | --- |
| Signaling API and WebSocket relay | GitHub Actions Ubuntu, Go `go test -race ./...` | See `BUILD_REPORT.md` (real CI run) |
| Kotlin remote pairing/auth/policy | GitHub Actions Ubuntu, JVM `:core:test` | See `BUILD_REPORT.md` |
| Swift remote pairing/auth/policy | GitHub Actions Ubuntu, Swift 6 Linux `swift test --filter RemoteTests` | See `BUILD_REPORT.md` |
| Coturn template startup + STUN | GitHub Actions Ubuntu, real coturn | See `BUILD_REPORT.md` |
| Signaling container image | GitHub Actions Docker build + `/healthz` | See `BUILD_REPORT.md` |
| Real Android SIM phone + real iPhone, remote SMS | Needs both physical devices and the app remote adapter | **BLOCKED / not run in this session** |
| Real incoming/outgoing call, CallKit, two-way audio | Needs both phones, carrier SIM, APNs key | **BLOCKED / not run in this session** |
| PushKit wake on a device | Needs paid Apple Developer account + APNs `.p8` | **BLOCKED / not run in this session** |
| TURN allocation through two NATs | Needs host with public IP and two networks | **BLOCKED / not run in this session** (formula and server endpoint tested; coturn startup tested) |
| App integration (remote button in Android/iOS UI) | Needs the gateway/client adapters wired into `Hub`/`TetherLink` and an app build | **PENDING — not in this version** |

## Known limits to record per device (when device tests run)

For every remote test record: phone model, Android/iOS version, carrier, app
build/SHA, network (Wi-Fi/mobile), timestamp, PASS/FAIL/BLOCKED and the log.

Inherited limits from Tether that remote mode does not remove:

- An Android phone whose build refuses call-audio capture/injection: calls work
  without bridged audio; the client shows "Limited" (status reports the audio
  method and `why`). Never claim two-way audio there.
- iOS allows no app to inject SMS into Apple Messages: remote SMS is shown in
  Universal Phone Bridge's own inbox, not in Messages.
- iOS App Transport/background rules: without PushKit the app must be running and
  connected for incoming calls; with PushKit the wake push carries only the room
  id and the app must fetch `call.state` to report the call to CallKit.
- Tether's call audio is Opus in Tether's sealed records; no carrier call
  cost is changed by the relay. Call/SMS operator charges stay separate.
