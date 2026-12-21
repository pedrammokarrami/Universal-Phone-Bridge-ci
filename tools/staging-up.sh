#!/bin/sh
# Starts the one-host staging stack (deploy/staging) on loopback:
#   https://staging.tether.test:8443 -> Caddy (internal CA) -> signaling on 127.0.0.1:8080,
#   coturn on 127.0.0.1:3478 (UDP and TCP) with throw-away TURN REST credentials.
# Needs docker with compose v2, curl and write access to /etc/hosts (run with sudo in CI).
set -eu

ROOT=$(cd "$(dirname "$0")/.." && pwd)
STAGING="$ROOT/deploy/staging"
COMPOSE="docker compose -f $STAGING/docker-compose.yml --env-file $STAGING/.env"

if ! command -v docker >/dev/null 2>&1; then
  echo "staging: docker is required" >&2
  exit 1
fi
if ! docker compose version >/dev/null 2>&1; then
  echo "staging: docker compose v2 is required" >&2
  exit 1
fi

if [ ! -f "$STAGING/.env" ]; then
  secret=$(openssl rand -base64 32 | tr -d '\n')
  sed "s|^TURN_SECRET=.*|TURN_SECRET=$secret|" "$STAGING/.env.example" > "$STAGING/.env"
  chmod 600 "$STAGING/.env"
  # Compose reads deploy/staging/.env even for `logs`/`down` (no --env-file): it must be readable by the user
  # that runs the e2e/teardown, not only by root (this script is run with sudo in CI).
  if [ -n "${SUDO_USER:-}" ] && id "$SUDO_USER" >/dev/null 2>&1; then
    chown "$SUDO_USER":"$(id -gn "$SUDO_USER")" "$STAGING/.env" 2>/dev/null || true
  fi
  echo "staging: wrote $STAGING/.env with a throw-away TURN secret"
fi

if ss -lntu 2>/dev/null | grep -qE '[:.]3478[[:space:]]'; then
  echo "staging: port 3478 is already in use (often the system coturn package); stop it first: sudo systemctl stop coturn" >&2
  ss -lntu 2>/dev/null | grep -E '[:.]3478[[:space:]]' >&2 || true
  exit 1
fi

# staging.tether.test must resolve to loopback on this host (Caddy cert, TURN and the test client).
if ! grep -qE '^[[:space:]]*127\.0\.0\.1[[:space:]].*staging\.tether\.test' /etc/hosts; then
  printf '127.0.0.1 staging.tether.test\n' >> /etc/hosts
  echo "staging: added staging.tether.test -> 127.0.0.1 to /etc/hosts"
fi

mkdir -p "$STAGING/ca" "$STAGING/certs"
$COMPOSE up -d --build

# Signaling first: it is the health of the stack.
ok=0
for i in $(seq 1 60); do
  if curl -fsS --max-time 2 http://127.0.0.1:8080/healthz > /dev/null 2>&1; then ok=1; break; fi
  sleep 1
done
if [ "$ok" != 1 ]; then
  echo "staging: signaling did not answer on 127.0.0.1:8080" >&2
  $COMPOSE logs signaling >&2 || true
  exit 1
fi

# coturn: the relay ports being initialized (or the TURN server line) means the listener is up.
ok=0
for i in $(seq 1 30); do
  if $COMPOSE logs --no-color coturn 2>/dev/null | grep -qiE "Relay ports initialization done|TURN server"; then ok=1; break; fi
  sleep 1
done
if [ "$ok" != 1 ]; then
  echo "staging: coturn did not start" >&2
  $COMPOSE logs coturn >&2 || true
  exit 1
fi

# Caddy: the first TLS handshake makes Caddy issue the internal certificate, then its root CA is copied.
ok=0
for i in $(seq 1 30); do
  if curl -ksS --max-time 3 https://staging.tether.test:8443/healthz > /dev/null 2>&1; then ok=1; break; fi
  sleep 1
done
if [ "$ok" != 1 ]; then
  echo "staging: Caddy did not answer for staging.tether.test:8443" >&2
  $COMPOSE logs caddy >&2 || true
  exit 1
fi

ok=0
for i in $(seq 1 30); do
  if $COMPOSE cp caddy:/data/caddy/pki/authorities/local/root.crt "$STAGING/ca/root.crt" > /dev/null 2>&1; then ok=1; break; fi
  sleep 1
done
if [ "$ok" != 1 ]; then
  echo "staging: Caddy's root CA was not found in the caddy container" >&2
  exit 1
fi
chmod 644 "$STAGING/ca/root.crt"
if [ -n "${SUDO_USER:-}" ] && id "$SUDO_USER" >/dev/null 2>&1; then
  chown -R "$SUDO_USER":"$(id -gn "$SUDO_USER")" "$STAGING/ca" "$STAGING/certs" 2>/dev/null || true
fi

# Verified through the internal CA: this is the exact request the apps and the e2e make.
curl -fsS --max-time 5 --cacert "$STAGING/ca/root.crt" https://staging.tether.test:8443/healthz
echo
echo "staging: up (signaling 127.0.0.1:8080, https://staging.tether.test:8443, coturn 127.0.0.1:3478)"
echo "staging: CA at $STAGING/ca/root.crt"
