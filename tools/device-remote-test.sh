#!/usr/bin/env bash
# Device-side helper for the remote-carrier test matrix (docs/DEVICE_TEST_PROCEDURE.md).
# It runs only what adb can automate: checking the two devices, installing the APKs, launching the apps,
# toggling Bluetooth/Wi-Fi for the local/remote hand-over steps, and capturing evidence (logcat, the link
# logs, network/TURN state, app versions). Pairing and the manual steps stay manual; the script never
# claims a PASS on its own: it prints NOT RUN for the rows that need a person to observe and attach evidence.
#
# Usage:
#   tools/device-remote-test.sh status
#   tools/device-remote-test.sh install [--phone-apk PATH] [--client-apk PATH]
#   tools/device-remote-test.sh launch
#   tools/device-remote-test.sh capture STEP     (evidence/STEP/ gets logcat + link logs from both phones)
#   tools/device-remote-test.sh bluetooth on|off (both phones, or SERIAL_SERIAL via TETHER_PHONE/TETHER_CLIENT)
#   tools/device-remote-test.sh wifi SERIAL on|off
#   tools/device-remote-test.sh matrix          (prints the rows with their required evidence)
#
# Devices: set TETHER_PHONE and TETHER_CLIENT to the adb serials, or let the script take the first two
# online devices (the first is the phone with the SIMs, the second is the client).
set -u

ROOT=$(cd "$(dirname "$0")/.." && pwd)
EVIDENCE="$ROOT/device-evidence"
PHONE_PKG="app.tether.android"
CLIENT_PKG="app.tether.client"
ADB=${ADB:-adb}

say() { printf '%s\n' "$*"; }
blocked() { printf 'BLOCKED: %s\n' "$*" >&2; exit 2; }

require_adb() {
  command -v "$ADB" >/dev/null 2>&1 || blocked "adb is not installed on this computer"
  "$ADB" get-state >/dev/null 2>&1 || blocked "no adb device is online"
}

serials() {
  "$ADB" devices | awk 'NR > 1 && $2 == "device" { print $1 }'
}

pick_devices() {
  if [ -n "${TETHER_PHONE:-}" ] && [ -n "${TETHER_CLIENT:-}" ]; then
    PHONE="$TETHER_PHONE"
    CLIENT="$TETHER_CLIENT"
    return 0
  fi
  mapfile -t devices < <(serials)
  if [ "${#devices[@]}" -lt 2 ]; then
    blocked "two adb devices are needed (one Android phone with the SIMs in the gateway role and one client); found ${#devices[@]}. Connect both with USB debugging on, or set TETHER_PHONE and TETHER_CLIENT."
  fi
  PHONE=${TETHER_PHONE:-${devices[0]}}
  CLIENT=${TETHER_CLIENT:-${devices[1]}}
}

cmd_status() {
  require_adb
  say "adb devices:"
  "$ADB" devices -l
  for s in $(serials); do
    model=$("$ADB" -s "$s" shell getprop ro.product.model 2>/dev/null | tr -d '\r')
    release=$("$ADB" -s "$s" shell getprop ro.build.version.release 2>/dev/null | tr -d '\r')
    say "- $s ($model, Android $release)"
    for pkg in "$PHONE_PKG" "$CLIENT_PKG"; do
      if "$ADB" -s "$s" shell pm list packages "$pkg" 2>/dev/null | grep -q "package:$pkg"; then
        say "    $pkg: installed"
      else
        say "    $pkg: not installed"
      fi
    done
    bt=$("$ADB" -s "$s" shell settings get global bluetooth_on 2>/dev/null | tr -d '\r')
    say "    bluetooth_on=${bt:-unknown}"
  done
  mapfile -t devices < <(serials)
  if [ "${#devices[@]}" -lt 2 ]; then
    say "Devices: ${#devices[@]}/2 -> device rows are BLOCKED until two phones are connected."
  else
    say "Devices: ${#devices[@]} online. Device rows still need the manual steps in docs/DEVICE_TEST_PROCEDURE.md; nothing is PASS until its evidence is attached."
  fi
}

cmd_install() {
  require_adb
  pick_devices
  phone_apk=""
  client_apk=""
  while [ $# -gt 0 ]; do
    case "$1" in
      --phone-apk) phone_apk=${2:-}; shift 2 ;;
      --client-apk) client_apk=${2:-}; shift 2 ;;
      *) blocked "unknown option $1" ;;
    esac
  done
  if [ -z "$phone_apk" ]; then
    phone_apk=$(ls -t "$ROOT"/dist/Tether-debug-*.apk "$ROOT"/dist/Tether-remote-*.apk "$ROOT"/dist/Tether-store-*.apk 2>/dev/null | grep -v Client | head -1)
  fi
  if [ -z "$client_apk" ]; then
    client_apk=$(ls -t "$ROOT"/dist/Tether-Client-debug-*.apk "$ROOT"/dist/Tether-Client-remote-*.apk "$ROOT"/dist/Tether-Client-store-*.apk 2>/dev/null | head -1)
  fi
  [ -n "$phone_apk" ] && [ -f "$phone_apk" ] || blocked "no phone APK (build one with remote-rc.yml's debug APKs or pass --phone-apk)"
  [ -n "$client_apk" ] && [ -f "$client_apk" ] || blocked "no client APK (build one or pass --client-apk)"
  say "Installing $phone_apk on $PHONE"
  "$ADB" -s "$PHONE" install -r "$phone_apk" || blocked "could not install the phone APK"
  say "Installing $client_apk on $CLIENT"
  "$ADB" -s "$CLIENT" install -r "$client_apk" || blocked "could not install the client APK"
  say "Installed. Next: tools/device-remote-test.sh launch, then the pairing steps in docs/DEVICE_TEST_PROCEDURE.md."
}

cmd_launch() {
  require_adb
  pick_devices
  "$ADB" -s "$PHONE" shell am start -n "$PHONE_PKG/.ui.MainActivity" >/dev/null || blocked "could not open the phone app"
  "$ADB" -s "$CLIENT" shell am start -n "$CLIENT_PKG/.ui.MainActivity" >/dev/null || blocked "could not open the client app"
  say "Opened $PHONE_PKG on $PHONE and $CLIENT_PKG on $CLIENT"
}

cmd_capture() {
  require_adb
  pick_devices
  step=${1:-manual}
  dir="$EVIDENCE/$step"
  mkdir -p "$dir"
  for pair in "phone:$PHONE:$PHONE_PKG" "client:$CLIENT:$CLIENT_PKG"; do
    role=${pair%%:*}
    rest=${pair#*:}
    serial=${rest%%:*}
    pkg=${rest#*:}
    "$ADB" -s "$serial" logcat -d -v threadtime > "$dir/$role-logcat.txt" 2>/dev/null || true
    "$ADB" -s "$serial" shell dumpsys bluetooth_manager > "$dir/$role-bluetooth.txt" 2>/dev/null || true
    "$ADB" -s "$serial" shell dumpsys connectivity > "$dir/$role-network.txt" 2>/dev/null || true
    "$ADB" -s "$serial" shell dumpsys telephony.registry > "$dir/$role-telephony.txt" 2>/dev/null || true
    if [ "$role" = "phone" ]; then
      "$ADB" -s "$serial" shell run-as "$pkg" cat files/link-events.log > "$dir/phone-link-events.log" 2>/dev/null || true
    else
      "$ADB" -s "$serial" shell run-as "$pkg" cat files/link-log.txt > "$dir/client-link-log.txt" 2>/dev/null || true
    fi
    "$ADB" -s "$serial" shell dumpsys package "$pkg" | grep -E 'versionName|versionCode|lastUpdateTime' > "$dir/$role-app.txt" 2>/dev/null || true
  done
  say "Captured evidence for step '$step' in $dir"
  say "Attach those files to the matching row in docs/device-matrix.md; keep the status NOT RUN until they show the result."
}

cmd_bluetooth() {
  require_adb
  pick_devices
  state=${1:-}
  case "$state" in on|off) ;; *) blocked "usage: bluetooth on|off" ;; esac
  # adb cannot toggle Bluetooth silently on Android 13+; cmd bluetooth_manager works on most devices, the
  # notification shade toggle is the manual fallback. Both phones are switched together: this is the
  # local Bluetooth link going away (or coming back) while the remote path stays up.
  for serial in "$PHONE" "$CLIENT"; do
    if ! "$ADB" -s "$serial" shell cmd bluetooth_manager "$state" >/dev/null 2>&1; then
      say "Could not toggle Bluetooth on $serial from adb: switch it $state by hand on that phone, then run capture."
    fi
  done
  say "Bluetooth $state requested on both phones"
}

cmd_wifi() {
  require_adb
  serial=${1:-}
  state=${2:-}
  [ -n "$serial" ] && [ -n "$state" ] || blocked "usage: wifi SERIAL on|off"
  case "$state" in on|off) ;; *) blocked "usage: wifi SERIAL on|off" ;; esac
  if [ "$state" = "off" ]; then
    "$ADB" -s "$serial" shell svc wifi disable || blocked "could not turn Wi-Fi off on $serial"
  else
    "$ADB" -s "$serial" shell svc wifi enable || blocked "could not turn Wi-Fi on on $serial"
  fi
  say "Wi-Fi $state requested on $serial (for the Wi-Fi <-> cellular step keep mobile data on)"
}

cmd_matrix() {
  cat <<'EOF'
Rows in docs/device-matrix.md and what each needs (none is PASS without its own attached evidence):

  R1  Android <-> Android, Wi-Fi / Wi-Fi, Bluetooth off      capture: first-remote, handshake, sms, call, audio
  R2  Android <-> Android, Wi-Fi / cellular                  capture: wifi-cellular-handover (before/after network)
  R3  Android <-> Android, two different NATs / networks      capture: nat-to-nat
  R4  Bluetooth local pairing, then Bluetooth -> remote       capture: bt-local, bt-off-remote-after-10s, bt-back-local
  R5  Android <-> iOS, iOS <-> iOS                            capture on the iOS side too (Xcode console / Link log)
  R6  Wi-Fi <-> cellular switch during a live session          capture: network-switch (round trip, carrier, reconnect)
  R7  Internet cut for 60 s, then restored                     capture: internet-cut-60s
  R8  App killed and reopened on the client                    capture: app-restart
  R9  Phone rebooted, then the client reconnects               capture: phone-reboot
  R10 Pairing wrong QR / old secret refused                    capture: wrong-secret
  R11 Room secret rotated on the phone                         capture: rotate-secret
  R12 Client unpaired on the phone (device revoked)            capture: revoke-client
  R13 PushKit wake (iPhone client, offline)                    needs APNs key and iPhone; BLOCKED without them
  R14 Relay capture shows no plaintext                         needs a TLS-terminating host or device capture

Commands for each row: launch -> do the manual step -> capture STEP (this script) -> attach files to the
row. Report the result as PASS only when the captured logs show it; otherwise FAIL (with the log) or
BLOCKED (say what was missing).
EOF
}

main() {
  command_name=${1:-}
  shift || true
  case "$command_name" in
    status) cmd_status ;;
    install) cmd_install "$@" ;;
    launch) cmd_launch ;;
    capture) cmd_capture "$@" ;;
    bluetooth) cmd_bluetooth "$@" ;;
    wifi) cmd_wifi "$@" ;;
    matrix) cmd_matrix ;;
    *)
      sed -n '2,22p' "$0"
      exit 1
      ;;
  esac
}

main "$@"
