#!/bin/sh
# Stops the staging stack and removes its volumes (room data and Caddy's CA are disposable staging state).
set -eu

ROOT=$(cd "$(dirname "$0")/.." && pwd)
STAGING="$ROOT/deploy/staging"
# Compose interpolates TURN_SECRET while parsing the file; any value is enough to stop the containers and
# remove their volumes, so the 0600 .env is not needed (and a missing one cannot break teardown).
TURN_SECRET=staging-down docker compose -f "$STAGING/docker-compose.yml" down --volumes --remove-orphans
rm -f "$STAGING/ca/root.crt"
echo "staging: stopped"
