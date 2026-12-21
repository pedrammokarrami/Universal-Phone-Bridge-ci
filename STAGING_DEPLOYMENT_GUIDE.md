# Staging deployment guide (remote carrier)

This guide is about an **isolated staging environment** for the remote carrier (`tether-relay/1`): HTTPS
signaling, WSS, coturn STUN/TURN (UDP and TCP), TLS certificates, short-lived pairing tickets, device auth,
session expiry/revocation, monitoring and structured logs — with no production credentials and no production
infrastructure touched.

Two things are separated:

1. **The staging stack that runs in CI** (`deploy/staging/`): one host, loopback only, Caddy's own internal CA
   for `staging.tether.test:8443`, the real signaling server, the real coturn and the real WebRTC end-to-end
   (`tools/remote-e2e/e2e.py`). It needs no domain, no DNS provider, no ACME, no hosting account and no
   credentials; it runs on every push in the `Remote bridge` workflow.
2. **A public staging host** (a domain with DNS and ACME, a reachable server): this is where the blockers are.
   No domain, DNS/TLS credentials or hosting account were available in this cycle, so that part is
   **BLOCKED** and the exact steps and scripts to run it are below.

## 1. The loopback staging stack (runs now)

Files:

- `deploy/staging/docker-compose.yml` — signaling (built from `deploy/signaling.Dockerfile`), coturn
  (`coturn/coturn:4.19.2-r0`) and Caddy (`caddy:2.8.4-alpine`), all with `network_mode: host` so the loopback
  addresses are shared.
- `deploy/staging/Caddyfile` — `https://staging.tether.test:8443` with `tls internal` (Caddy's private CA),
  proxies `/healthz`, `/metrics` and `/v1/*` to `127.0.0.1:8080`, no access log.
- `server/relay/turnserver.conf.template.staging` — the real coturn template with `use-auth-secret`,
  `static-auth-secret=__TURN_SECRET__`, bounded relay ports, `allow-loopback-peers` (coturn refuses loopback
  peers by default; a one-host staging relay has to relay to `127.0.0.1`).
- `deploy/staging/.env.example` — defaults; `tools/staging-up.sh` generates `deploy/staging/.env` (0600) with a
  throw-away `TURN_SECRET` if it is missing. `.env`, `ca/` and `certs/` are git-ignored.
- `tools/staging-up.sh` / `tools/staging-down.sh` — start, verify and tear down.

What the up script does:

1. Requires docker + compose v2; refuses if port 3478 is already in use (the Ubuntu `coturn` package starts its
   own service; stop it with `sudo systemctl stop coturn`).
2. Generates `deploy/staging/.env` with a random `TURN_SECRET` when missing.
3. Adds `127.0.0.1 staging.tether.test` to `/etc/hosts` (run with `sudo` if that file is not writable).
4. `docker compose up -d --build`.
5. Waits for signaling on `http://127.0.0.1:8080/healthz`, for coturn's "TURN server" log line, for Caddy's
   first TLS handshake on `https://staging.tether.test:8443/healthz`.
6. Copies Caddy's internal CA root to `deploy/staging/ca/root.crt` and verifies `/healthz` through it.

What it does **not** do: it writes no production data, uses no production domain or secret, opens no public
port (the stack listens on loopback) and deploys nothing.

Run it locally (from the repository root):

```sh
sudo sh tools/staging-up.sh
# the printed health answer comes through Caddy's internal CA:
curl -fsS --cacert deploy/staging/ca/root.crt https://staging.tether.test:8443/healthz
curl -fsS --cacert deploy/staging/ca/root.crt https://staging.tether.test:8443/metrics

python3 -m venv .venv && .venv/bin/pip install -r tools/remote-e2e/requirements.txt
.venv/bin/python tools/remote-e2e/e2e.py

sudo sh tools/staging-down.sh   # removes volumes (staging state is disposable)
```

The end-to-end (`tools/remote-e2e/e2e.py`) proves on every CI push:

- HTTPS through the internal CA: `/healthz`, `/metrics`, register, join, wrong secret 401, TURN credentials
  (`turn:` UDP + TCP, `stun:`, 600 s TTL), room secret rotation (old secret refused for join and TURN);
- WSS: no ticket / unknown ticket / used ticket 401; fresh tickets after a reconnect; peer `hello` and `peer`
  `joined` events;
- the Tether protocol over the relay and over a real WebRTC DataChannel: P-256 handshake
  (HELLO/HELLO_ACK/FIN), HKDF-SHA256 keys, AES-256-GCM sealed control messages both ways, duplicate record
  dropped, old-session record refused with `auth failed`;
- real WebRTC (aiortc): SDP offer and answer (under the 12,000 character limit), host + STUN `srflx` + TURN
  `relay` candidates, trickled `ice` signal relayed verbatim, ICE + DTLS + SCTP DataChannel up, `use dc`,
  data-channel loss detected by the client and a new Tether session over the still-open WebSocket relay;
- real coturn with the TURN REST credentials: `turnutils_uclient` relayed echo to `turnutils_peer` over UDP
  **and** TCP;
- monitoring/log hygiene: `/metrics` carries the counters and no room/secret/ticket/content; the signaling logs
  have structured `http`, `ws open`/`ws closed`, `wake` lines and no secret, ticket, SDP (`v=0`), Authorization
  header or message body.

CI keeps as artifacts: `staging-e2e-evidence` (the signaling logs and the CA root) and
`remote-audio-metrics` (the JVM audio measurements from `RemoteAudioTransportTest`).

### CI evidence (final run, commit `e09c52c`)

- Job `Staging stack and real WebRTC end-to-end`, job id **156756623355** (PASS, 1m 05s), in
  `Remote bridge` run https://github.com/pedrammokarrami/Universal-Phone-Bridge-ci/actions/runs/50795555192.
- The job ran 33 PASS lines, ending with `TURN allocation and relayed echo over UDP with TURN REST
  credentials`, `TURN allocation and relayed echo over TCP with TURN REST credentials`,
  `signaling logs: structured lines by route/status/role, no secret, ticket, SDP or content` and
  `remote carrier validated against the real staging stack (HTTPS, WSS, TURN, WebRTC, relay)`.
- Evidence artifact `staging-e2e-evidence`, artifact id **17434713002**, archive digest
  `sha256:e28a15fcfa6116f7d09cd77be12131975c681ee2f20d733c5606d84511b714ee`
  (the 48-line signaling log and Caddy's root CA; the stack log is added on failures).

### Security properties of the staging stack

- The TURN secret exists only in `deploy/staging/.env` (0600, git-ignored) and in memory of the running
  containers; it is generated per run and never printed.
- The signaling room store is a temporary volume (`staging_signaling_data`, removed on teardown); it holds only
  room metadata and SHA-256(secret), never content.
- TURN credentials are short-lived (`TURN_TTL_SECONDS=600`), scoped to one room (`<expiry>:<room>`) and signed
  with the REST secret; an old credential expires and a rotated room secret stops issuing them.
- Caddy's internal CA is private to this run (`staging_caddy_data`, removed on teardown); no public CA is
  involved.
- The staging compose sets `ALLOW_INSECURE=0` and `TRUST_PROXY=1`, so API calls arriving through Caddy
  (X-Forwarded-Proto: https) are accepted and plain HTTP to the signaling port is refused (403).
- Logs and metrics are the server's own: fixed fields only, no secrets, no content (tested by
  `server/signaling/metrics_test.go` and checked by the end-to-end).

## 2. A public staging host (exact steps; currently BLOCKED)

What is needed from the owner (none of it is in this repository):

1. A domain, e.g. `staging.bridge.example.com`, with an `A` (and optionally `AAAA`) DNS record to the server.
2. A Linux host (1 vCPU / 512 MB is enough) with Docker and Compose v2, reachable on the public internet.
3. Firewall: `80/tcp`, `443/tcp`, `443/udp` (Caddy/ACME + HTTPS), `3478/udp`, `3478/tcp`, `5349/udp`, `5349/tcp`
   and `49160:49200/udp` (coturn).
4. No production credentials: use a separate staging host, a separate domain and a separate TURN secret.

Then, on that host (the existing production compose in `deploy/` works for staging too, with a staging domain
and secret):

```sh
git clone <this repository> tether-staging && cd tether-staging/deploy
cp .env.example .env
# DOMAIN=staging.bridge.example.com
# TURN_SECRET=$(openssl rand -base64 32)   (a staging-only secret, never production's)
# TURN_EXTERNAL_IP=<the host's public IPv4 if it sits behind 1:1 NAT>
docker compose up -d --build
curl -fsS "https://staging.bridge.example.com/healthz"
curl -fsS "https://staging.bridge.example.com/metrics"
docker compose logs -f signaling
```

- Caddy obtains the public certificate over ACME on first start (ports 80/443 reachable).
- TURN over TLS/DTLS on 5349 is optional: copy `fullchain.pem` and `privkey.pem` into `deploy/certs/` and set
  `TURN_TLS_CERT` / `TURN_TLS_KEY`.
- Verify from a network outside the host with `turnutils_uclient` and the credentials from
  `POST /v1/turn` (register a throw-away room first).
- Android devices can then use `https://staging.bridge.example.com` in the phone app's remote pairing screen
  and run the device rows of [docs/DEVICE_TEST_PROCEDURE.md](DEVICE_TEST_PROCEDURE.md).

**Blocker (exact):** no domain, DNS record, public host/SSH access or hosting account was available in this
cycle, so the public staging host and a public CA certificate were not created. The same services were instead
proven on loopback with Caddy's internal CA and real coturn by CI.

## 3. What the guide still cannot claim

- No device has connected to this staging stack (no phones in CI): the device rows stay NOT RUN/BLOCKED.
- No public DNS/ACME certificate and no public-network TURN allocation were exercised.
- No APNs wake was sent (no Apple key or iPhone).
- No production deployment was done (by design: no merge to `main`, no deploy without the owner's approval).
