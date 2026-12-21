#!/bin/sh
# Stops the staging stack and removes its volumes (room data and Caddy's CA are disposable staging state).
set -eu

ROOT=$(cd "$(dirname "$0")/.." && pwd)
STAGING="$ROOT/deploy/staging"
if [ -f "$STAGING/.env" ]; then
  docker compose -f "$STAGING/docker-compose.yml" --env-file "$STAGING/.env" down --volumes --remove-orphans
else
  # Compose still interpolates TURN_SECRET while parsing; any value is enough to tear down.
  TURN_SECRET=staging-down docker compose -f "$STAGING/docker-compose.yml" down --volumes --remove-orphans
fi
rm -f "$STAGING/ca/root.crt"
echo "staging: stopped"
