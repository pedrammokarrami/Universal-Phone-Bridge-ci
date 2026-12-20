#!/bin/sh
# Renders turnserver.conf.template from the environment and starts coturn.
# The secret is passed with sed and never printed; the rendered file is 0600.
set -eu
umask 077
: "${TURN_SECRET:?TURN_SECRET is required}"
: "${TURN_REALM:=tether}"
TEMPLATE="${TURN_TEMPLATE:-/etc/coturn/turnserver.conf.template}"
CONF=/tmp/turnserver.conf
sed -e "s|__TURN_SECRET__|${TURN_SECRET}|g" \
    -e "s|__TURN_REALM__|${TURN_REALM}|g" \
    "$TEMPLATE" > "$CONF"
if [ -n "${TURN_LISTENING_IP:-}" ]; then
  echo "listening-ip=${TURN_LISTENING_IP}" >> "$CONF"
fi
if [ -n "${TURN_EXTERNAL_IP:-}" ]; then
  echo "external-ip=${TURN_EXTERNAL_IP}" >> "$CONF"
fi
if [ -n "${TURN_TLS_CERT:-}" ] && [ -n "${TURN_TLS_KEY:-}" ]; then
  echo "cert=${TURN_TLS_CERT}" >> "$CONF"
  echo "pkey=${TURN_TLS_KEY}" >> "$CONF"
fi
exec turnserver -c "$CONF" --log-file=stdout --pidfile=/tmp/turnserver.pid
