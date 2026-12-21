package app.tether.core.remote

import app.tether.core.Bytes
import app.tether.core.P256
import app.tether.core.PairingCode

/** Which carrier carries the Tether record stream (protocol/TRANSPORT.md). */
enum class Carrier { NONE, LOCAL, REMOTE }

/**
 * Remote pairing data added to the Tether pairing link (protocol/REMOTE.md §1):
 * `tether://pair?c=…&relay=<https URL>&room=<room>&secret=<secret>`.
 *
 * The parser keeps working with the old Tether reader: `PairingCode.parse` still
 * accepts the extended link and ignores the extra query items.
 */
data class RemotePairing(val relay: String, val room: String, val secret: String) {
    companion object {
        const val ROOM_LENGTH = 22
        const val SECRET_LENGTH = 43
        const val MAX_RELAY_LENGTH = 200
        private const val HEX = "0123456789ABCDEF"

        /** 16 random bytes, base64url without padding. */
        fun validRoom(room: String): Boolean = room.length == ROOM_LENGTH && allowed(room)

        /** 32 random bytes, base64url without padding. */
        fun validSecret(secret: String): Boolean = secret.length == SECRET_LENGTH && allowed(secret)

        private fun allowed(s: String): Boolean = s.all {
            it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_'
        }

        /**
         * An https origin only: no path, query, fragment or credentials, no IPv6
         * literals. A single trailing slash is removed; the host is lower-cased.
         */
        fun normalizeRelay(value: String): String? {
            val raw = value.trim()
            if (raw.isEmpty() || raw.length > MAX_RELAY_LENGTH) return null
            if (!raw.startsWith("https://", ignoreCase = true)) return null
            var rest = raw.substring("https://".length)
            if (rest.endsWith("/")) rest = rest.dropLast(1)
            if (rest.isEmpty()) return null
            if (rest.any { it == '/' || it == '?' || it == '#' || it == '@' || it == '[' || it == ']' || it.isWhitespace() }) {
                return null
            }
            val colon = rest.indexOf(':')
            if (colon != rest.lastIndexOf(':')) return null
            val host = if (colon >= 0) rest.substring(0, colon) else rest
            val portText = if (colon >= 0) rest.substring(colon + 1) else ""
            if (host.isEmpty() || host.length > 253) return null
            if (!isAsciiDigitOrLetter(host.first()) || !isAsciiDigitOrLetter(host.last())) return null
            if (!host.all { isAsciiDigitOrLetter(it) || it == '-' || it == '.' }) return null

            var port = -1
            if (colon >= 0) {
                if (portText.isEmpty() || portText.length > 5 || !portText.all { it in '0'..'9' }) return null
                port = portText.toIntOrNull() ?: return null
                if (port !in 1..65535) return null
            }
            val normalizedHost = buildString(host.length) {
                for (c in host) append(if (c in 'A'..'Z') (c.code + 32).toChar() else c)
            }
            return "https://$normalizedHost${if (port > 0) ":$port" else ""}"
        }

        private fun isAsciiDigitOrLetter(c: Char): Boolean =
            c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9'

        /** RFC 3986 unreserved characters stay as they are; every other byte is %HH. */
        fun percentEncode(value: String): String {
            val out = StringBuilder(value.length)
            for (byte in value.toByteArray(Charsets.UTF_8)) {
                val c = byte.toInt() and 0xff
                if (c in 0x41..0x5A || c in 0x61..0x7A || c in 0x30..0x39 ||
                    c == 0x2D || c == 0x2E || c == 0x5F || c == 0x7E
                ) {
                    out.append(c.toChar())
                } else {
                    out.append('%').append(HEX[c ushr 4]).append(HEX[c and 15])
                }
            }
            return out.toString()
        }

        /** Strict percent-decoding as UTF-8; null for a bad escape or bad UTF-8. */
        fun percentDecode(value: String): String? {
            val input = value.toByteArray(Charsets.UTF_8)
            val out = java.io.ByteArrayOutputStream(input.size)
            var i = 0
            while (i < input.size) {
                val b = input[i].toInt() and 0xff
                if (b == 0x25) {
                    if (i + 2 >= input.size) return null
                    val hi = hexValue(input[i + 1].toInt().toChar())
                    val lo = hexValue(input[i + 2].toInt().toChar())
                    if (hi < 0 || lo < 0) return null
                    out.write((hi shl 4) or lo)
                    i += 3
                } else {
                    out.write(b)
                    i += 1
                }
            }
            return try {
                val decoder = Charsets.UTF_8.newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                decoder.decode(java.nio.ByteBuffer.wrap(out.toByteArray())).toString()
            } catch (e: Exception) {
                null
            }
        }

        private fun hexValue(c: Char): Int = when (c) {
            in '0'..'9' -> c - '0'
            in 'a'..'f' -> c - 'a' + 10
            in 'A'..'F' -> c - 'A' + 10
            else -> -1
        }

        /** Reads the remote items from a Tether pair link; null when anything is missing or invalid. */
        fun parse(link: String): RemotePairing? {
            val text = link.trim()
            if (!PairingCode.isPairLink(text) || PairingCode.parse(text) == null) return null
            val query = text.substringAfter('?', "")
            if (query.isEmpty()) return null
            val values = HashMap<String, String>()
            for (part in query.split('&')) {
                if (part.isEmpty()) continue
                val index = part.indexOf('=')
                if (index <= 0) continue
                val key = percentDecode(part.substring(0, index)) ?: return null
                val value = percentDecode(part.substring(index + 1)) ?: return null
                if (key == "relay" || key == "room" || key == "secret") {
                    if (values.containsKey(key)) return null
                    values[key] = value
                }
            }
            val relay = normalizeRelay(values["relay"] ?: return null) ?: return null
            val room = values["room"] ?: return null
            val secret = values["secret"] ?: return null
            if (!validRoom(room) || !validSecret(secret)) return null
            return RemotePairing(relay, room, secret)
        }

        /** The Tether pair link with the three remote items added, or null when it is not one. */
        fun withRemote(pairLink: String, remote: RemotePairing): String? {
            val text = pairLink.trim()
            if (!PairingCode.isPairLink(text) || PairingCode.parse(text) == null) return null
            val relay = normalizeRelay(remote.relay) ?: return null
            if (!validRoom(remote.room) || !validSecret(remote.secret)) return null
            val query = text.substringAfter('?', "")
            if (query.split('&').any { it.startsWith("relay=") || it.startsWith("room=") || it.startsWith("secret=") }) {
                return null
            }
            return "$text&relay=${percentEncode(relay)}&room=${remote.room}&secret=${remote.secret}"
        }
    }
}

/** Remote authentication values and their public checks (protocol/REMOTE.md §2, §7). */
object RemoteAuth {
    const val TICKET_LENGTH = 43

    fun validRoom(room: String): Boolean = RemotePairing.validRoom(room)
    fun validSecret(secret: String): Boolean = RemotePairing.validSecret(secret)

    /** A PushKit token: 32–100 bytes, written as 64–200 hex characters. */
    fun validPushToken(token: String): Boolean =
        token.length in 64..200 && token.length % 2 == 0 && token.all {
            it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F'
        }

    /** SHA-256 of the 32 decoded secret bytes, as the signaling server stores it. */
    fun secretHash(secret: String): ByteArray? {
        if (!validSecret(secret)) return null
        val raw = try {
            Bytes.unb64url(secret)
        } catch (e: Exception) {
            return null
        }
        if (raw.size != 32) return null
        return P256.sha256(raw)
    }

    fun secretHashHex(secret: String): String? = secretHash(secret)?.let { Bytes.hex(it) }
}

/**
 * Local-first transport choice (protocol/TRANSPORT.md "Priority"). Pure logic,
 * so both apps and the tests share the same rule:
 *
 * - a local link is always preferred;
 * - remote starts only after local has been gone for [remoteAfterMs];
 * - an active call keeps its transport: remote is not closed until the call ends;
 * - once local is back, remote closes only when no call is up and the link has
 *   been quiet for [remoteQuietMs].
 */
class TransportPolicy(
    private val remoteAfterMs: Long = 10_000,
    private val remoteQuietMs: Long = 60_000,
) {
    private var localConnected = false
    private var localDownAt: Long? = null
    private var callActive = false
    private var remoteAvailable = false
    private var remoteConnected = false
    private var lastTrafficAt = 0L

    val isLocalConnected get() = localConnected
    val isRemoteConnected get() = remoteConnected
    val isCallActive get() = callActive

    fun onLocal(up: Boolean, nowMs: Long) {
        if (up == localConnected) {
            // The first observation that there is no local link starts the grace.
            if (!up && localDownAt == null) localDownAt = nowMs
            return
        }
        localConnected = up
        localDownAt = if (up) null else nowMs
    }

    fun onRemoteAvailable(available: Boolean) {
        remoteAvailable = available
        if (!available) remoteConnected = false
    }

    fun onRemote(connected: Boolean) {
        remoteConnected = connected
    }

    fun onCall(active: Boolean) {
        callActive = active
    }

    fun onTraffic(nowMs: Long) {
        if (nowMs > lastTrafficAt) lastTrafficAt = nowMs
    }

    /** The carrier that should carry traffic now. */
    fun desired(nowMs: Long): Carrier {
        if (localConnected) return Carrier.LOCAL
        if (!remoteAvailable) return Carrier.NONE
        val since = localDownAt ?: return Carrier.NONE
        return if (nowMs - since >= remoteAfterMs) Carrier.REMOTE else Carrier.NONE
    }

    /** True when a remote link that is up should now be closed because local is back and idle. */
    fun shouldCloseRemote(nowMs: Long): Boolean =
        remoteConnected && localConnected && !callActive && nowMs - lastTrafficAt >= remoteQuietMs
}

/** One text event from the signaling server (protocol/REMOTE.md §3.2). */
sealed class RemoteEvent {
    data class Hello(val role: String) : RemoteEvent()
    data class Peer(val state: String) : RemoteEvent()
    data class Wake(val pushed: Boolean, val reason: String?) : RemoteEvent()
    object Pong : RemoteEvent()
    /** JSON the server relayed from the other peer (WebRTC signaling, extensions). */
    data class Opaque(val text: String) : RemoteEvent()

    companion object {
        /** Null when the text is not JSON at all (relayed opaque text). */
        fun parse(text: String): RemoteEvent? {
            val obj = try {
                org.json.JSONObject(text)
            } catch (e: Exception) {
                return null
            }
            return when (obj.optString("t")) {
                "hello" -> Hello(obj.optString("role"))
                "peer" -> Peer(obj.optString("state"))
                "wake" -> Wake(obj.optBoolean("pushed", false), obj.optString("reason").ifEmpty { null })
                "pong" -> Pong
                "ping" -> Pong // the server answers a socket ping itself; nothing for the app to do
                else -> Opaque(text)
            }
        }
    }
}

/** Small JSON contracts of the signaling HTTP API (protocol/REMOTE.md §2). */
object RemoteHttp {
    fun registerBody(room: String, secret: String, gatewayName: String): org.json.JSONObject =
        org.json.JSONObject().put("room", room).put("secret", secret).put("gatewayName", gatewayName)

    fun joinBody(room: String, secret: String, role: String): org.json.JSONObject =
        org.json.JSONObject().put("room", room).put("secret", secret).put("role", role)

    fun secretBody(room: String, secret: String): org.json.JSONObject =
        org.json.JSONObject().put("room", room).put("secret", secret)

    fun rotateBody(room: String, secret: String, newSecret: String): org.json.JSONObject =
        org.json.JSONObject().put("room", room).put("secret", secret).put("newSecret", newSecret)

    fun pushBody(room: String, secret: String, role: String, token: String): org.json.JSONObject =
        org.json.JSONObject().put("room", room).put("secret", secret).put("role", role).put("token", token)

    fun parseTicket(text: String): String? = try {
        org.json.JSONObject(text).optString("ticket").takeIf { it.length == RemoteAuth.TICKET_LENGTH }
    } catch (e: Exception) {
        null
    }

    /** Room expiry in Unix ms from a register, join, renew or rotate answer. */
    fun parseExpiresAt(text: String): Long? = try {
        val obj = org.json.JSONObject(text)
        when {
            obj.has("roomExpiresAtMs") -> obj.optLong("roomExpiresAtMs").takeIf { it > 0 }
            obj.has("expiresAtMs") -> obj.optLong("expiresAtMs").takeIf { it > 0 }
            else -> null
        }
    } catch (e: Exception) {
        null
    }

    /** The server's own error message in a failed answer, for the UI and the link log. */
    fun parseError(text: String): String? = try {
        org.json.JSONObject(text).optString("error").ifEmpty { null }
    } catch (e: Exception) {
        null
    }
}
