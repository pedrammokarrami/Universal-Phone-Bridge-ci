#!/usr/bin/env python3
"""Real-world end-to-end validation of the remote carrier against the staging stack.

Runs on the same host as the loopback staging stack (deploy/staging/docker-compose.yml) and exercises:
  * HTTPS through Caddy's internal CA: health, metrics, room register/join/rotate, wrong-secret refusal,
  * WSS on the signaling server: single-use tickets, fresh tickets after a reconnect, peer events,
  * the Tether handshake (P-256, HKDF-SHA256) and AES-256-GCM sealed records over the WebSocket relay,
  * real WebRTC with aiortc: SDP offer/answer, STUN srflx + TURN relay candidates, ICE, DTLS,
    SCTP DataChannel, `tether-rtc/1` signals, `use dc`, a data channel lost mid-session and the fallback to
    the still-open WebSocket relay,
  * duplicate and old-session record replay rejection (nothing is accepted twice),
  * real TURN relay allocations over UDP and TCP with the TURN REST credentials (turnutils_uclient +
    turnutils_peer),
  * /metrics and the signaling logs: counters and fixed names only, never a secret, ticket, SDP or message.

Nothing here mocks the network: every frame goes through the staging signaling server, Caddy, coturn,
DTLS/SCTP and the AES-256-GCM record layer of the Tether protocol.
"""

from __future__ import annotations

import asyncio
import base64
import hashlib
import json
import os
import re
import secrets
import ssl
import subprocess
import sys
import time

import requests
import websockets
from websockets.exceptions import InvalidStatusCode

from aiortc import (
    RTCConfiguration,
    RTCIceServer,
    RTCPeerConnection,
    RTCSessionDescription,
)
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
BASE = os.environ.get("E2E_BASE", "https://staging.tether.test:8443").rstrip("/")
CA = os.environ.get("E2E_CA", os.path.join(ROOT, "deploy", "staging", "ca", "root.crt"))
WS_URL = BASE.replace("https://", "wss://").replace("http://", "ws://") + "/v1/ws"

# Tether protocol constants (protocol/PROTOCOL.md, android/core Records.kt, Crypto.kt).
KIND_HELLO = 0x01
KIND_HELLO_ACK = 0x02
KIND_SEALED = 0x10
CH_CONTROL = 0x00
CH_AUDIO = 0x01
CH_FINISH = 0xFF
HS_LABEL = b"TETHER-HS-1"
HKDF_INFO = b"tether/1 keys"
HELLO_LEN = 148
ACK_LEN = 82

MARKERS = []
TICKETS = []
SECRETS = []
TURN_PASSWORDS = []
SSL = None


def pass_line(text: str) -> None:
    print(f"PASS: {text}", flush=True)


def fail(text: str) -> None:
    raise AssertionError(text)


# ---------------------------------------------------------------- Tether protocol over any pipe


class TetherError(Exception):
    pass


def new_key():
    return ec.generate_private_key(ec.SECP256R1())


def public_bytes(private_key) -> bytes:
    return private_key.public_key().public_bytes(
        serialization.Encoding.X962, serialization.PublicFormat.UncompressedPoint
    )


def ecdh(private_key, peer_public: bytes) -> bytes:
    peer = ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(), peer_public)
    return private_key.exchange(ec.ECDH(), peer)


def frame(kind: int, body: bytes) -> bytes:
    length = len(body) + 1
    if length > 0xFFFF:
        raise TetherError("record body too large")
    return bytes([(length >> 8) & 0xFF, length & 0xFF, kind]) + body


class RecordReader:
    def __init__(self) -> None:
        self.buf = bytearray()

    def feed(self, data: bytes) -> None:
        self.buf.extend(data)

    def next(self):
        if len(self.buf) < 2:
            return None
        length = (self.buf[0] << 8) | self.buf[1]
        if length == 0:
            raise TetherError("zero-length record")
        if len(self.buf) < 2 + length:
            return None
        kind = self.buf[2]
        body = bytes(self.buf[3 : 2 + length])
        del self.buf[: 2 + length]
        return kind, body


class SecureSession:
    """AES-256-GCM sealed records with strict per-direction counters (protocol §4)."""

    def __init__(self, send_key: bytes, recv_key: bytes) -> None:
        self.send_key = send_key
        self.recv_key = recv_key
        self.send_counter = 0
        self.recv_counter = 0

    def seal(self, channel: int, payload: bytes) -> bytes:
        if self.send_counter >= (1 << 32):
            raise TetherError("session exhausted")
        ctr = self.send_counter
        self.send_counter += 1
        ctr_bytes = ctr.to_bytes(8, "big")
        nonce = b"\x00\x00\x00\x00" + ctr_bytes
        aad = b"\x10" + ctr_bytes
        ct = AESGCM(self.send_key).encrypt(nonce, bytes([channel]) + payload, aad)
        return ctr_bytes + ct

    def open(self, body: bytes, lenient: bool = False):
        if len(body) < 8 + 16 + 1:
            if lenient:
                return "too short", None
            raise TetherError("too short")
        ctr_bytes = body[:8]
        ctr = int.from_bytes(ctr_bytes, "big")
        if lenient:
            if ctr < self.recv_counter:
                return "duplicate", None
            if ctr >= (1 << 32):
                return "auth failed", None
        elif ctr != self.recv_counter:
            raise TetherError(f"counter mismatch: expected {self.recv_counter} got {ctr}")
        nonce = b"\x00\x00\x00\x00" + ctr_bytes
        aad = b"\x10" + ctr_bytes
        try:
            plain = AESGCM(self.recv_key).decrypt(nonce, body[8:], aad)
        except Exception:
            if lenient:
                return "auth failed", None
            raise TetherError("auth failed")
        if not plain:
            raise TetherError("empty sealed record")
        skipped = ctr - self.recv_counter
        self.recv_counter = ctr + 1
        return "ok", (plain[0], plain[1:], skipped)


def derive_keys(dh1: bytes, dh2: bytes, dh3: bytes, th: bytes):
    # Resume mode: the pairing token is empty (protocol §3).
    okm = HKDF(algorithm=hashes.SHA256(), length=64, salt=th, info=HKDF_INFO).derive(
        dh1 + dh2 + dh3
    )
    return okm[:32], okm[32:]


class Tether:
    """One side of the Tether session: gateway = phone (peripheral), client = central."""

    def __init__(self, role, static_key, ephemeral_key, nonce, peer_static=None):
        self.role = role
        self.static = static_key
        self.ephemeral = ephemeral_key
        self.nonce = nonce
        self.peer_static = peer_static
        self.phase = "wait_hello" if role == "gateway" else "start"
        self.up = False
        self.session = None
        self.th = None
        self.hello_body = None
        self.inbox = []
        self.next_id = 1
        self.duplicates = 0
        self.rejected = []
        self.skipped = 0
        self.audio = 0

    def begin(self) -> bytes:
        if self.role != "client" or self.phase != "start":
            raise TetherError("begin is the client's HELLO")
        hello = (
            bytes([1, 0])
            + public_bytes(self.ephemeral)
            + self.nonce
            + public_bytes(self.static)
        )
        if len(hello) != HELLO_LEN:
            raise TetherError("bad hello length")
        self.hello_body = hello
        self.phase = "wait_ack"
        return frame(KIND_HELLO, hello)

    def control(self, t: str, b: dict, expect_reply: bool = False, re=None) -> bytes:
        if not self.up:
            raise TetherError("session is not up")
        msg = {"t": t, "b": b}
        if expect_reply:
            msg["id"] = self.next_id
            self.next_id += 1
        if re is not None:
            msg["re"] = re
        payload = json.dumps(msg, separators=(",", ":")).encode("utf-8")
        return frame(KIND_SEALED, self.session.seal(CH_CONTROL, payload))

    def on_frame(self, data: bytes, lenient: bool = False) -> list[bytes]:
        reader = RecordReader()
        reader.feed(data)
        rec = reader.next()
        if rec is None or reader.buf:
            raise TetherError("bad record framing")
        kind, body = rec

        if self.phase == "up":
            if kind != KIND_SEALED:
                raise TetherError("expected a sealed record")
            status, opened = self.session.open(body, lenient=lenient)
            if status == "duplicate":
                self.duplicates += 1
                return []
            if status != "ok":
                if lenient:
                    self.rejected.append(status)
                    return []
                raise TetherError(status)
            channel, payload, skipped = opened
            self.skipped += skipped
            if channel == CH_CONTROL:
                try:
                    msg = json.loads(payload.decode("utf-8"))
                except Exception as exc:
                    raise TetherError(f"bad control message: {exc}")
                if not isinstance(msg, dict) or not isinstance(msg.get("t"), str):
                    raise TetherError("bad control message")
                self.inbox.append(
                    {
                        "t": msg["t"],
                        "b": msg.get("b") if isinstance(msg.get("b"), dict) else {},
                        "id": msg.get("id"),
                        "re": msg.get("re"),
                    }
                )
            elif channel == CH_AUDIO:
                self.audio += 1
            else:
                raise TetherError(f"unknown channel {channel}")
            return []

        if self.role == "gateway":
            if self.phase == "wait_hello":
                if kind != KIND_HELLO or len(body) != HELLO_LEN:
                    raise TetherError("expected HELLO")
                if body[0] != 1 or body[1] not in (0, 1):
                    raise TetherError("bad HELLO version or mode")
                if body[1] != 0:
                    raise TetherError("this run uses resume mode")
                peer_ephemeral = body[2:67]
                peer_nonce = body[67:83]
                peer_static = body[83:148]
                ack = bytes([1]) + public_bytes(self.ephemeral) + self.nonce
                if len(ack) != ACK_LEN:
                    raise TetherError("bad ack length")
                dh1 = ecdh(self.ephemeral, peer_ephemeral)
                dh2 = ecdh(self.static, peer_ephemeral)
                dh3 = ecdh(self.ephemeral, peer_static)
                th = hashlib_sha256(HS_LABEL + body + ack)
                c2p, p2c = derive_keys(dh1, dh2, dh3, th)
                self.th = th
                self.session = SecureSession(send_key=p2c, recv_key=c2p)
                self.phase = "wait_fin"
                return [frame(KIND_HELLO_ACK, ack)]
            if self.phase == "wait_fin":
                if kind != KIND_SEALED:
                    raise TetherError("expected the client's FIN")
                status, opened = self.session.open(body)
                if status != "ok":
                    raise TetherError(status)
                channel, payload, _ = opened
                if channel != CH_FINISH or payload != self.th:
                    raise TetherError("finish mismatch")
                self.phase = "up"
                self.up = True
                return [frame(KIND_SEALED, self.session.seal(CH_FINISH, self.th))]
            raise TetherError(f"gateway in unexpected phase {self.phase}")

        if self.phase == "wait_ack":
            if kind != KIND_HELLO_ACK or len(body) != ACK_LEN:
                raise TetherError("expected HELLO_ACK")
            if body[0] != 1:
                raise TetherError("bad HELLO_ACK version")
            peer_ephemeral = body[1:66]
            dh1 = ecdh(self.ephemeral, peer_ephemeral)
            dh2 = ecdh(self.ephemeral, self.peer_static)
            dh3 = ecdh(self.static, peer_ephemeral)
            th = hashlib_sha256(HS_LABEL + self.hello_body + body)
            c2p, p2c = derive_keys(dh1, dh2, dh3, th)
            self.th = th
            self.session = SecureSession(send_key=c2p, recv_key=p2c)
            self.phase = "wait_fin"
            return [frame(KIND_SEALED, self.session.seal(CH_FINISH, th))]
        if self.phase == "wait_fin":
            if kind != KIND_SEALED:
                raise TetherError("expected the gateway's FIN")
            status, opened = self.session.open(body)
            if status != "ok":
                raise TetherError(status)
            channel, payload, _ = opened
            if channel != CH_FINISH or payload != self.th:
                raise TetherError("finish mismatch")
            self.phase = "up"
            self.up = True
            return []
        raise TetherError(f"client in unexpected phase {self.phase}")


def hashlib_sha256(data: bytes) -> bytes:
    return hashlib.sha256(data).digest()


# ---------------------------------------------------------------- WebSocket endpoints


class Endpoint:
    def __init__(self, role: str, ws) -> None:
        self.role = role
        self.ws = ws
        self.binary: asyncio.Queue[bytes] = asyncio.Queue()
        self.text: asyncio.Queue[dict] = asyncio.Queue()
        self.events: asyncio.Queue[dict] = asyncio.Queue()
        self.reader = asyncio.create_task(self._read())

    async def _read(self) -> None:
        try:
            async for message in self.ws:
                if isinstance(message, bytes):
                    self.binary.put_nowait(message)
                    continue
                try:
                    obj = json.loads(message)
                except ValueError:
                    continue
                if not isinstance(obj, dict):
                    continue
                if obj.get("t") in ("hello", "peer", "pong", "wake"):
                    self.events.put_nowait(obj)
                else:
                    self.text.put_nowait(obj)
        except websockets.ConnectionClosed:
            pass

    async def next_event(self, timeout: float = 10.0) -> dict:
        return await asyncio.wait_for(self.events.get(), timeout)

    async def next_binary(self, timeout: float = 10.0) -> bytes:
        return await asyncio.wait_for(self.binary.get(), timeout)

    async def next_text(self, timeout: float = 10.0) -> dict:
        return await asyncio.wait_for(self.text.get(), timeout)

    async def close(self) -> None:
        self.reader.cancel()
        try:
            await self.ws.close()
        except Exception:
            pass


class Channel:
    def __init__(self, label, send, recv) -> None:
        self.label = label
        self._send = send
        self._recv = recv

    async def send(self, data: bytes) -> None:
        await self._send(data)

    async def recv(self, timeout: float = 15.0) -> bytes:
        return await asyncio.wait_for(self._recv(), timeout)

    def __repr__(self) -> str:
        return f"Channel({self.label})"


async def open_session(gw_ch: Channel, cl_ch: Channel, gw_static, cl_static, label: str):
    gw = Tether(
        "gateway", gw_static, new_key(), secrets.token_bytes(16), public_bytes(cl_static)
    )
    cl = Tether(
        "client", cl_static, new_key(), secrets.token_bytes(16), public_bytes(gw_static)
    )
    try:
        await cl_ch.send(cl.begin())
        ack = await gw_ch.recv()
        replies = gw.on_frame(ack)
        if len(replies) != 1:
            fail(f"{label}: the gateway did not answer the HELLO")
        await gw_ch.send(replies[0])
        fin = await cl_ch.recv()
        replies = cl.on_frame(fin)
        if len(replies) != 1:
            fail(f"{label}: the client did not send its FIN")
        await cl_ch.send(replies[0])
        gw_fin = await gw_ch.recv()
        replies = gw.on_frame(gw_fin)
        if len(replies) != 1:
            fail(f"{label}: the gateway did not send its FIN")
        await gw_ch.send(replies[0])
        cl_fin = await cl_ch.recv()
        if cl.on_frame(cl_fin) != []:
            fail(f"{label}: unexpected frame after the client's FIN")
    except TetherError as exc:
        fail(f"{label}: Tether handshake failed: {exc}")
    if not gw.up or not cl.up:
        fail(f"{label}: the session did not come up")
    return gw, cl


async def exchange_control(
    from_ch: Channel,
    from_tether: Tether,
    to_ch: Channel,
    to_tether: Tether,
    t: str,
    b: dict,
    reply_t: str | None = None,
    reply_b: dict | None = None,
) -> None:
    if to_tether.inbox:
        fail(f"unexpected messages already waiting at the receiver: {to_tether.inbox}")
    expect_reply = reply_t is not None
    msg_id = from_tether.next_id if expect_reply else None
    await from_ch.send(from_tether.control(t, b, expect_reply=expect_reply))
    delivered = await to_ch.recv()
    try:
        to_tether.on_frame(delivered)
    except TetherError as exc:
        fail(f"{from_ch.label}: the receiver refused a sealed {t}: {exc}")
    if len(to_tether.inbox) != 1:
        fail(f"{to_ch.label}: the sealed {t} was not delivered")
    got = to_tether.inbox.pop(0)
    if got["t"] != t or got["b"] != b:
        fail(f"{to_ch.label}: got {got['t']} {got['b']}, want {t} {b}")
    if not expect_reply:
        return
    if got["id"] != msg_id:
        fail(f"request id {msg_id} not answered as {got['id']}")
    await to_ch.send(to_tether.control(reply_t, reply_b or {}, re=got["id"]))
    answer = await from_ch.recv()
    try:
        from_tether.on_frame(answer)
    except TetherError as exc:
        fail(f"{to_ch.label}: the sender refused the sealed {reply_t}: {exc}")
    if len(from_tether.inbox) != 1:
        fail(f"{from_ch.label}: the sealed {reply_t} did not come back")
    back = from_tether.inbox.pop(0)
    if back["t"] != reply_t or back["b"] != (reply_b or {}) or back["re"] != msg_id:
        fail(f"{from_ch.label}: wrong reply {back}")


# ---------------------------------------------------------------- HTTP helpers


def make_room() -> str:
    return base64.urlsafe_b64encode(secrets.token_bytes(16)).decode().rstrip("=")


def make_secret() -> str:
    return base64.urlsafe_b64encode(secrets.token_bytes(32)).decode().rstrip("=")


def check(response: requests.Response, want: int, what: str) -> dict:
    if response.status_code != want:
        fail(f"{what}: HTTP {response.status_code} (want {want})")
    if not response.content:
        return {}
    try:
        return response.json()
    except ValueError:
        return {}


def join(http: requests.Session, room: str, secret: str, role: str) -> str:
    response = http.post(
        BASE + "/v1/rooms/join",
        json={"room": room, "secret": secret, "role": role},
        timeout=10,
    )
    body = check(response, 200, f"join as {role}")
    ticket = body.get("ticket")
    if not isinstance(ticket, str) or len(ticket) != 43:
        fail(f"join as {role}: no ticket in the answer ({sorted(body)})")
    TICKETS.append(ticket)
    return ticket


def turn_credentials(http: requests.Session, room: str, secret: str) -> dict:
    body = check(
        http.post(
            BASE + "/v1/turn",
            json={"room": room, "secret": secret},
            timeout=10,
        ),
        200,
        "TURN credentials",
    )
    urls = body.get("urls") or []
    username = body.get("username") or ""
    password = body.get("password") or ""
    if not urls or not username.endswith(":" + room) or len(password) < 20:
        fail(f"TURN credentials are incomplete: {sorted(body)}")
    if not any(u.startswith("turn:") and "transport=udp" in u for u in urls):
        fail("no TURN over UDP URL")
    if not any(u.startswith("turn:") and "transport=tcp" in u for u in urls):
        fail("no TURN over TCP URL")
    if not any(u.startswith("stun:") for u in urls):
        fail("no STUN URL")
    if body.get("ttlSeconds") != 600:
        fail(f"staging TURN TTL should be 600 s, got {body.get('ttlSeconds')}")
    TURN_PASSWORDS.append(password)
    return body


def ice_server(creds: dict) -> RTCIceServer:
    return RTCIceServer(
        urls=list(creds["urls"]),
        username=creds["username"],
        credential=creds["password"],
    )


def sdp_candidates(sdp: str) -> list[str]:
    out = []
    for line in sdp.splitlines():
        if line.startswith("a=candidate:"):
            out.append(line[2:])
    return out


def sdp_mid(sdp: str) -> str:
    match = re.search(r"^a=mid:(\S+)\s*$", sdp, re.MULTILINE)
    return match.group(1) if match else "0"


def require_media_candidates(sdp: str, label: str) -> list[str]:
    candidates = sdp_candidates(sdp)
    if not any(" typ host" in c for c in candidates):
        fail(f"{label}: no host candidate in the SDP")
    if not any(" typ srflx" in c for c in candidates):
        fail(f"{label}: no STUN server-reflexive candidate in the SDP")
    if not any(" typ relay" in c for c in candidates):
        fail(f"{label}: no TURN relay candidate in the SDP")
    return candidates


async def ws_status(ticket: str | None, want: int) -> None:
    headers = {}
    if ticket is not None:
        headers["Authorization"] = f"Bearer {ticket}"
    try:
        async with websockets.connect(
            WS_URL, ssl=SSL, extra_headers=headers, open_timeout=10
        ):
            fail(f"expected the WebSocket to be refused with {want}")
    except InvalidStatusCode as exc:
        if exc.status_code != want:
            fail(f"WebSocket refused with {exc.status_code}, want {want}")


async def expect_hello(ep: Endpoint) -> None:
    event = await ep.next_event()
    if event.get("t") != "hello" or event.get("role") != ep.role:
        fail(f"{ep.role}: unexpected first event {event}")


async def wait_peer(ep: Endpoint, state: str) -> None:
    deadline = time.monotonic() + 10
    while time.monotonic() < deadline:
        try:
            event = await ep.next_event(timeout=max(0.1, deadline - time.monotonic()))
        except asyncio.TimeoutError:
            fail(f"{ep.role}: timed out waiting for peer {state}")
        if event.get("t") == "peer" and event.get("state") == state:
            return
        if event.get("t") in ("pong", "wake"):
            continue
        fail(f"{ep.role}: expected peer {state}, got {event}")
    fail(f"{ep.role}: no peer {state} event")


async def expect_rtc(ep: Endpoint, kind: str) -> dict:
    msg = await ep.next_text()
    if msg.get("t") != "rtc" or msg.get("v") != 1 or msg.get("kind") != kind:
        fail(f"{ep.role}: expected rtc {kind}, got {msg.get('t')} {msg.get('kind')} v{msg.get('v')}")
    return msg


def make_pc(creds: dict):
    pc = RTCPeerConnection(
        RTCConfiguration(iceServers=[ice_server(creds)])
    )
    return pc


async def wait_flag(flag: asyncio.Event, what: str, timeout: float = 20.0) -> None:
    try:
        await asyncio.wait_for(flag.wait(), timeout)
    except asyncio.TimeoutError:
        fail(f"timed out waiting for {what}")


def data_channel_state(prefix: str) -> dict:
    state = {"channel": None}
    state["open"] = asyncio.Event()
    state["closed"] = asyncio.Event()
    state["messages"] = asyncio.Queue()
    return state


def wire_channel(state: dict, channel) -> None:
    state["channel"] = channel
    channel.on("open", lambda: state["open"].set())
    channel.on("message", lambda message: state["messages"].put_nowait(message))
    channel.on("close", lambda: state["closed"].set())
    if channel.readyState == "open":
        state["open"].set()


# ---------------------------------------------------------------- TURN relay allocations


def compose_logs(service: str, lines: int = 40) -> str:
    """The last lines of a staging container's log (safe fields; the root-owned .env is not read)."""
    cmd = [
        "docker",
        "compose",
        "-f",
        os.path.join(ROOT, "deploy", "staging", "docker-compose.yml"),
        "logs",
        "--no-color",
        "--tail",
        str(lines),
        service,
    ]
    env = dict(os.environ)
    env["TURN_SECRET"] = "staging-logs-safe-value"
    try:
        result = subprocess.run(cmd, capture_output=True, text=True, timeout=30, env=env)
    except Exception as exc:  # noqa: BLE001 - diagnostics only
        return f"(could not read the {service} log: {exc})"
    return (result.stdout + result.stderr)[-4000:]


def check_turn_allocations(room: str, secret: str, http: requests.Session) -> None:
    creds = turn_credentials(http, room, secret)
    try:
        peer = subprocess.Popen(
            ["turnutils_peer", "-L", "127.0.0.1", "-p", "3480"],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )
    except FileNotFoundError:
        fail("turnutils_peer is missing (install coturn to run the TURN UDP/TCP allocation check)")
    try:
        time.sleep(0.5)
        for label, extra in (("UDP", []), ("TCP", ["-t"])):
            cmd = [
                "turnutils_uclient",
                "-c",
                # Send/Data indications instead of ChannelBind: TURN permission + relayed echo to the peer is
                # what is proven here.
                "-s",
                "-X",
                "-n",
                "3",
                "-m",
                "1",
                "-l",
                "64",
                "-e",
                "127.0.0.1",
                "-r",
                "3480",
                "-u",
                creds["username"],
                "-w",
                creds["password"],
                "-p",
                "3478",
                *extra,
                "127.0.0.1",
            ]
            result = subprocess.run(cmd, capture_output=True, text=True, timeout=45)
            if result.returncode != 0:
                tail = (result.stdout + "\n" + result.stderr)[-1200:]
                fail(
                    f"turnutils_uclient {label} allocation failed (exit {result.returncode}):\n{tail}\n"
                    f"coturn log:\n{compose_logs('coturn')}"
                )
            pass_line(f"TURN allocation and relayed echo over {label} with TURN REST credentials")
    finally:
        peer.terminate()
        try:
            peer.wait(timeout=5)
        except subprocess.TimeoutExpired:
            peer.kill()


# ---------------------------------------------------------------- the end-to-end run


async def run(http: requests.Session) -> None:
    if not os.path.exists(CA):
        fail(f"staging CA not found at {CA} (run tools/staging-up.sh first)")
    http.verify = CA

    # 1. HTTPS through Caddy's internal CA, health, metrics and pairing metadata.
    health = check(http.get(BASE + "/healthz", timeout=10), 200, "health")
    if health.get("ok") is not True or health.get("service") != "tether-signaling":
        fail(f"health: {health}")
    pass_line("HTTPS through Caddy's internal CA, /healthz ok")

    metrics_before = http.get(BASE + "/metrics", timeout=10)
    if metrics_before.status_code != 200 or "tether_ws_connections_open" not in metrics_before.text:
        fail(f"/metrics: {metrics_before.status_code}")
    pass_line("/metrics answers Prometheus text on HTTPS")

    room = make_room()
    secret = make_secret()
    SECRETS.append(secret)
    check(
        http.post(
            BASE + "/v1/rooms",
            json={"room": room, "secret": secret, "gatewayName": "Staging gateway"},
            timeout=10,
        ),
        201,
        "register",
    )
    pass_line("room registered over HTTPS with a 256-bit secret")

    check(
        http.post(
            BASE + "/v1/rooms/join",
            json={"room": room, "secret": make_secret(), "role": "client"},
            timeout=10,
        ),
        401,
        "join with a wrong secret",
    )
    pass_line("wrong room secret refused with 401")

    # 2. TURN credentials (short-lived REST credentials), checked through the real relay below.
    turn_credentials(http, room, secret)
    pass_line("TURN REST credentials issued (UDP + TCP TURN, STUN, 600 s TTL)")

    # 3. A WebSocket needs a valid single-use ticket.
    await ws_status(None, 401)
    await ws_status("unknown-ticket", 401)
    pass_line("WebSocket without a ticket or with an unknown ticket refused with 401")

    gw_ticket = join(http, room, secret, "gateway")
    cl_ticket = join(http, room, secret, "client")
    TICKETS.extend([gw_ticket, cl_ticket])

    gw_ws = await websockets.connect(
        WS_URL,
        ssl=SSL,
        extra_headers={"Authorization": f"Bearer {gw_ticket}"},
        max_size=None,
        open_timeout=10,
    )
    gw = Endpoint("gateway", gw_ws)
    cl = None
    try:
        await expect_hello(gw)
        # The same ticket cannot be used a second time.
        await ws_status(gw_ticket, 401)
        pass_line("tickets are single-use: the consumed gateway ticket was refused")

        cl_ws = await websockets.connect(
            WS_URL,
            ssl=SSL,
            extra_headers={"Authorization": f"Bearer {cl_ticket}"},
            max_size=None,
            open_timeout=10,
        )
        cl = Endpoint("client", cl_ws)
        await expect_hello(cl)
        await wait_peer(gw, "joined")
        await wait_peer(cl, "joined")
        pass_line("both roles joined the room over WSS and saw each other")

        gw_static = new_key()
        cl_static = new_key()

        ws_gw = Channel("ws-gateway", gw.ws.send, gw.next_binary)
        ws_cl = Channel("ws-client", cl.ws.send, cl.next_binary)

        # 4. Tether handshake and sealed control messages over the WebSocket relay.
        ws_gw_t, ws_cl_t = await open_session(
            ws_gw, ws_cl, gw_static, cl_static, "ws"
        )
        pass_line("Tether handshake over WSS (HELLO, HELLO_ACK, FIN both ways, P-256 + HKDF)")

        marker_ws = "e2e-ws-sms-marker"
        MARKERS.append(marker_ws)
        await exchange_control(
            ws_cl, ws_cl_t, ws_gw, ws_gw_t, "sms.send",
            {"to": "+10000000001", "body": marker_ws}, "sms.result", {"ok": True},
        )
        marker_call = "e2e-ws-call-marker"
        MARKERS.append(marker_call)
        await exchange_control(
            ws_gw, ws_gw_t, ws_cl, ws_cl_t, "call.state",
            {"cid": "e2e-call", "num": "+10000000001", "state": "active", "body": marker_call},
        )
        pass_line("AES-256-GCM sealed control messages both ways over the WebSocket relay")

        # 5. Duplicate record: the same sealed record is relayed twice and accepted once.
        dup_marker = "e2e-ws-dup-marker"
        MARKERS.append(dup_marker)
        dup_frame = ws_cl_t.control(
            "sms.send", {"to": "+10000000001", "body": dup_marker}
        )
        await ws_cl.send(dup_frame)
        ws_gw_t.on_frame(await ws_gw.recv())
        if ws_gw_t.inbox.pop(0)["b"]["body"] != dup_marker:
            fail("the first copy of the record was not delivered")
        counter_before = ws_gw_t.session.recv_counter
        await ws_cl.send(dup_frame)
        ws_gw_t.on_frame(await ws_gw.recv(), lenient=True)
        if ws_gw_t.duplicates != 1 or ws_gw_t.inbox:
            fail(f"duplicate record: duplicates={ws_gw_t.duplicates} inbox={ws_gw_t.inbox}")
        if ws_gw_t.session.recv_counter != counter_before:
            fail("a duplicate record changed the receive counter")
        after_marker = "e2e-ws-after-marker"
        MARKERS.append(after_marker)
        await exchange_control(
            ws_cl, ws_cl_t, ws_gw, ws_gw_t, "sms.send",
            {"to": "+10000000001", "body": after_marker}, "sms.result", {"ok": True},
        )
        pass_line("duplicate sealed record dropped as a duplicate and nothing accepted twice")

        # 6. Real WebRTC: offer/answer with STUN srflx + TURN relay candidates, ICE, DTLS, SCTP DC.
        gw_turn = turn_credentials(http, room, secret)
        cl_turn = turn_credentials(http, room, secret)
        gw_pc = make_pc(gw_turn)
        gw_state = data_channel_state("gw")
        gw_dc_created = gw_pc.createDataChannel("webrtc", ordered=True)
        wire_channel(gw_state, gw_dc_created)
        offer = await gw_pc.createOffer()
        await gw_pc.setLocalDescription(offer)
        offer_sdp = gw_pc.localDescription.sdp
        if len(offer_sdp) > 12000:
            fail(f"offer SDP is over the 12,000 character limit: {len(offer_sdp)}")
        offer_candidates = require_media_candidates(offer_sdp, "gateway offer")
        offer_mid = sdp_mid(offer_sdp)
        await gw.ws.send(
            json.dumps({"t": "rtc", "v": 1, "kind": "offer", "sdp": offer_sdp})
        )
        pass_line("gateway offer with real STUN srflx and TURN relay candidates sent")

        offer_msg = await expect_rtc(cl, "offer")
        cl_pc = make_pc(cl_turn)
        cl_state = data_channel_state("cl")

        @cl_pc.on("datachannel")
        def on_cl_datachannel(channel):
            wire_channel(cl_state, channel)

        await cl_pc.setRemoteDescription(
            RTCSessionDescription(sdp=offer_msg["sdp"], type="offer")
        )
        answer = await cl_pc.createAnswer()
        await cl_pc.setLocalDescription(answer)
        answer_sdp = cl_pc.localDescription.sdp
        if len(answer_sdp) > 12000:
            fail(f"answer SDP is over the 12,000 character limit: {len(answer_sdp)}")
        answer_candidates = require_media_candidates(answer_sdp, "client answer")
        await cl.ws.send(
            json.dumps({"t": "rtc", "v": 1, "kind": "answer", "sdp": answer_sdp})
        )
        pass_line("client answer with real STUN srflx and TURN relay candidates sent")

        answer_msg = await expect_rtc(gw, "answer")
        await gw_pc.setRemoteDescription(
            RTCSessionDescription(sdp=answer_msg["sdp"], type="answer")
        )

        # One trickled ICE candidate through the relayed `ice` signal (shape of tether-rtc/1).
        relayed = next(c for c in offer_candidates if " typ relay" in c)
        if len(relayed) > 512:
            fail("relay candidate is over the 512 character limit")
        await gw.ws.send(
            json.dumps(
                {"t": "rtc", "v": 1, "kind": "ice", "candidate": relayed, "mid": offer_mid}
            )
        )
        ice_msg = await expect_rtc(cl, "ice")
        if ice_msg.get("candidate") != relayed or ice_msg.get("mid") != offer_mid:
            fail("the relayed ICE candidate changed on the way")
        pass_line("ICE candidate relayed verbatim as tether-rtc/1")

        await wait_flag(gw_state["open"], "the gateway data channel to open")
        await wait_flag(cl_state["open"], "the client data channel to open")
        pass_line("WebRTC ICE + DTLS + SCTP DataChannel established with real peers")

        await gw.ws.send(json.dumps({"t": "rtc", "v": 1, "kind": "use", "path": "dc"}))
        use_msg = await expect_rtc(cl, "use")
        if use_msg.get("path") != "dc":
            fail(f"unexpected path decision: {use_msg.get('path')}")
        pass_line("gateway announced `use dc` and the client applied it")

        # 7. A new Tether session over the DataChannel (one binary message per sealed record).
        async def dc_send_gw(data: bytes) -> None:
            gw_state["channel"].send(data)

        async def dc_recv_gw() -> bytes:
            message = await gw_state["messages"].get()
            if not isinstance(message, bytes):
                fail("a text message arrived on the binary DataChannel")
            return message

        async def dc_send_cl(data: bytes) -> None:
            cl_state["channel"].send(data)

        async def dc_recv_cl() -> bytes:
            message = await cl_state["messages"].get()
            if not isinstance(message, bytes):
                fail("a text message arrived on the binary DataChannel")
            return message

        dc_gw = Channel("dc-gateway", dc_send_gw, dc_recv_gw)
        dc_cl = Channel("dc-client", dc_send_cl, dc_recv_cl)
        dc_gw_t, dc_cl_t = await open_session(
            dc_gw, dc_cl, gw_static, cl_static, "dc"
        )
        pass_line("Tether handshake over the WebRTC DataChannel")

        marker_dc = "e2e-dc-sms-marker"
        MARKERS.append(marker_dc)
        await exchange_control(
            dc_cl, dc_cl_t, dc_gw, dc_gw_t, "sms.send",
            {"to": "+10000000001", "body": marker_dc}, "sms.result", {"ok": True},
        )
        marker_dc_call = "e2e-dc-call-marker"
        MARKERS.append(marker_dc_call)
        await exchange_control(
            dc_gw, dc_gw_t, dc_cl, dc_cl_t, "call.state",
            {"cid": "e2e-call", "num": "+10000000001", "state": "active", "body": marker_dc_call},
        )
        pass_line("AES-256-GCM sealed control messages both ways over the DataChannel")

        if not gw.binary.empty() or not cl.binary.empty():
            fail("records crossed the WebSocket relay while the DataChannel carried the session")
        pass_line("the WebSocket relay carried no record of the DataChannel session")

        # 8. The DataChannel is lost mid-session: the client ends that Tether session and a new HELLO follows
        # on the relay, which is always still open (REMOTE.md §6.2 rule 5).
        gw_state["channel"].close()
        await wait_flag(cl_state["closed"], "the client to see the data channel close", 15)
        pass_line("data channel loss detected by the client")
        await gw_pc.close()
        await cl_pc.close()

        fallback_gw_t, fallback_cl_t = await open_session(
            ws_gw, ws_cl, gw_static, cl_static, "fallback-ws"
        )
        marker_fallback = "e2e-fallback-marker"
        MARKERS.append(marker_fallback)
        await exchange_control(
            ws_cl, fallback_cl_t, ws_gw, fallback_gw_t, "sms.send",
            {"to": "+10000000001", "body": marker_fallback}, "sms.result", {"ok": True},
        )
        pass_line("a new Tether session over the WebSocket relay after the DataChannel was lost")

        # 9. Room secret rotation: the old secret stops working, the new one works, and the session is unchanged.
        new_secret = make_secret()
        SECRETS.append(new_secret)
        check(
            http.post(
                BASE + "/v1/rooms/rotate",
                json={"room": room, "secret": secret, "newSecret": new_secret},
                timeout=10,
            ),
            200,
            "rotate",
        )
        old_secret = secret
        secret = new_secret
        check(
            http.post(
                BASE + "/v1/rooms/join",
                json={"room": room, "secret": old_secret, "role": "client"},
                timeout=10,
            ),
            401,
            "join with the rotated-out secret",
        )
        check(
            http.post(
                BASE + "/v1/turn",
                json={"room": room, "secret": old_secret},
                timeout=10,
            ),
            401,
            "TURN credentials with the rotated-out secret",
        )
        pass_line("room secret rotated: the old secret is refused for join and TURN")

        # 10. Reconnection with fresh tickets (what a network change or a socket loss does).
        stale_frame = fallback_cl_t.control(
            "sms.send", {"to": "+10000000001", "body": "stale-nothing"}
        )
        await gw_ws.close()
        await cl_ws.close()
        gw.reader.cancel()
        cl.reader.cancel()

        gw_ticket2 = join(http, room, secret, "gateway")
        cl_ticket2 = join(http, room, secret, "client")
        # The tickets used before the reconnect were already consumed: a repeated dial is refused.
        await ws_status(gw_ticket, 401)
        await ws_status(cl_ticket, 401)
        gw_ws2 = await websockets.connect(
            WS_URL,
            ssl=SSL,
            extra_headers={"Authorization": f"Bearer {gw_ticket2}"},
            max_size=None,
            open_timeout=10,
        )
        gw2 = Endpoint("gateway", gw_ws2)
        try:
            await expect_hello(gw2)
            cl_ws2 = await websockets.connect(
                WS_URL,
                ssl=SSL,
                extra_headers={"Authorization": f"Bearer {cl_ticket2}"},
                max_size=None,
                open_timeout=10,
            )
            cl2 = Endpoint("client", cl_ws2)
            try:
                await expect_hello(cl2)
                await wait_peer(gw2, "joined")
                await wait_peer(cl2, "joined")
                pass_line("reconnected over WSS with fresh tickets after the sockets were closed")

                gw2_static, cl2_static = gw_static, cl_static
                ws_gw2 = Channel("ws-gateway-2", gw2.ws.send, gw2.next_binary)
                ws_cl2 = Channel("ws-client-2", cl2.ws.send, cl2.next_binary)
                rec_gw_t, rec_cl_t = await open_session(
                    ws_gw2, ws_cl2, gw2_static, cl2_static, "reconnect"
                )
                pass_line("a new Tether handshake with new session keys after the reconnect")

                # A record sealed by the previous session must not open in the new one: its counter matches
                # the next expected one, its authentication does not (different session keys).
                counter_before = rec_gw_t.session.recv_counter
                await ws_cl2.send(stale_frame)
                rec_gw_t.on_frame(await ws_gw2.recv(), lenient=True)
                if rec_gw_t.rejected != ["auth failed"] or rec_gw_t.inbox:
                    fail(f"old-session record: rejected={rec_gw_t.rejected} inbox={rec_gw_t.inbox}")
                if rec_gw_t.session.recv_counter != counter_before:
                    fail("an old-session record changed the new session's receive counter")
                pass_line("a record from the old session is refused by the new session (auth failed)")

                marker_reconnect = "e2e-reconnect-marker"
                MARKERS.append(marker_reconnect)
                await exchange_control(
                    ws_cl2, rec_cl_t, ws_gw2, rec_gw_t, "sms.send",
                    {"to": "+10000000001", "body": marker_reconnect}, "sms.result", {"ok": True},
                )
                pass_line("sealed messages flow again after the reconnect")

                # Duplicate in the new session is dropped too.
                duplicate = rec_cl_t.control(
                    "sms.send", {"to": "+10000000001", "body": "duplicate-again"}
                )
                await ws_cl2.send(duplicate)
                rec_gw_t.on_frame(await ws_gw2.recv())
                if rec_gw_t.inbox.pop(0)["t"] != "sms.send":
                    fail("the first copy was not delivered after reconnect")
                await ws_cl2.send(duplicate)
                rec_gw_t.on_frame(await ws_gw2.recv(), lenient=True)
                if rec_gw_t.duplicates != 1:
                    fail("a duplicate was not dropped after reconnect")
                pass_line("duplicate record dropped after the reconnect too")
            finally:
                await cl2.close()
        finally:
            await gw2.close()
    finally:
        if cl is not None:
            await cl.close()
        await gw.close()

    # 11. /metrics after the traffic: counters moved and carry no secret, ticket or content.
    metrics = http.get(BASE + "/metrics", timeout=10)
    if metrics.status_code != 200:
        fail(f"/metrics after traffic: {metrics.status_code}")
    metrics_text = metrics.text
    for need in (
        "tether_ws_connections_opened_total",
        "tether_ws_frames_in_total",
        "tether_ws_frames_out_total",
        "tether_ws_dropped_no_peer_total",
        "tether_auth_failures_total",
        'tether_http_requests_total{route="/v1/ws",method="GET",status="401"}',
    ):
        if need not in metrics_text:
            fail(f"/metrics has no {need}")
    pass_line("/metrics exposes the signaling counters")

    # 12. TURN allocations over UDP and TCP with the rest credentials (real relayed echo to a peer).
    check_turn_allocations(room, secret, http)
    pass_line("TURN REST credentials allocated and relayed traffic over UDP and TCP")


def check_logs_and_metrics(metrics_text: str) -> None:
    # The logs and the metrics must never carry a secret, a ticket, a body marker, an SDP or TURN passwords.
    forbidden = list(SECRETS) + list(TICKETS) + list(MARKERS) + list(TURN_PASSWORDS)
    forbidden += ["v=0", "Authorization", "Bearer", "sdp"]
    for text in forbidden:
        if text and text in metrics_text:
            fail(f"/metrics holds a secret, a ticket, a marker or an SDP ({text!r})")

    logs = compose_logs("signaling", lines=2000)
    for need in (
        "msg=http",
        "route=/v1/ws",
        'msg="ws open"',
        'msg="ws closed"',
        "route=/v1/rooms/rotate",
    ):
        if need not in logs:
            fail(f"the signaling logs have no {need!r}")
    for text in forbidden:
        if text and text in logs:
            fail(f"the signaling logs hold a secret, a ticket, a marker or an SDP ({text!r})")
    if "e2e-" in logs:
        fail("the signaling logs hold a message body")
    pass_line("signaling logs: structured lines by route/status/role, no secret, ticket, SDP or content")


def main() -> int:
    global SSL
    if not os.path.exists(CA):
        fail(f"staging CA not found at {CA} (run tools/staging-up.sh first)")
    SSL = ssl.create_default_context(cafile=CA)
    with requests.Session() as http:
        asyncio.run(run(http))
        metrics = http.get(BASE + "/metrics", timeout=10)
        check_logs_and_metrics(metrics.text)
    print("PASS: remote carrier validated against the real staging stack (HTTPS, WSS, TURN, WebRTC, relay)")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except AssertionError as exc:
        print(f"FAIL: {exc}", file=sys.stderr)
        sys.exit(1)
    except Exception as exc:  # noqa: BLE001 - the CI log gets the exact cause
        print(f"FAIL: {type(exc).__name__}: {exc}", file=sys.stderr)
        sys.exit(1)
