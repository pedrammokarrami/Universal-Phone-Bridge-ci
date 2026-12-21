package app.tether.core.remote

import org.json.JSONObject

/**
 * The WebRTC carrier's signaling (protocol/REMOTE.md §6, `tether-rtc/1`).
 *
 * These messages are relayed **verbatim** as WebSocket text frames by the signaling server, which
 * never parses them. They only ever carry SDP, ICE candidates and one path decision — never a
 * Tether record, a key or a piece of content.
 *
 * Limits match the server's text frame limit (16 KiB): an SDP above [MAX_SDP] would close the
 * socket, so an oversized signal is dropped at the sender and refused at the receiver.
 */
data class RtcSignal(
    val kind: Kind,
    val sdp: String? = null,
    val candidate: String? = null,
    val sdpMid: String? = null,
    val sdpMLineIndex: Int = 0,
    val path: Path? = null,
) {
    enum class Kind(val wire: String) {
        /** Gateway → client: the offer that also creates the data channel. */
        OFFER("offer"),

        /** Client → gateway: the answer. */
        ANSWER("answer"),

        /** Both ways: one trickled ICE candidate. */
        ICE("ice"),

        /** Gateway → client: the carrier both sides use for this session (`dc` or `ws`). */
        USE("use"),

        /** Both ways: the sender gives up this carrier (peer leaving, session replaced). */
        BYE("bye"),

        ;

        companion object {
            fun of(wire: String): Kind? = values().firstOrNull { it.wire == wire }
        }
    }

    enum class Path(val wire: String) {
        /** One ordered, reliable WebRTC data channel: DTLS over SCTP. */
        DATACHANNEL("dc"),

        /** The opaque WebSocket relay the session already has. */
        WEBSOCKET("ws"),

        ;

        companion object {
            fun of(wire: String): Path? = values().firstOrNull { it.wire == wire }
        }
    }

    /** The JSON text frame; null when the signal is not one this protocol can carry. */
    fun encode(): String? {
        if (!valid()) return null
        val obj = JSONObject().put("t", "rtc").put("v", VERSION).put("kind", kind.wire)
        sdp?.let { obj.put("sdp", it) }
        candidate?.let { obj.put("candidate", it) }
        sdpMid?.let { obj.put("mid", it) }
        if (kind == Kind.ICE && sdpMLineIndex > 0) obj.put("mline", sdpMLineIndex)
        path?.let { obj.put("path", it.wire) }
        return obj.toString()
    }

    fun valid(): Boolean = when (kind) {
        Kind.OFFER, Kind.ANSWER -> !sdp.isNullOrEmpty() && sdp.length <= MAX_SDP
        Kind.ICE -> !candidate.isNullOrEmpty() && candidate.length <= MAX_CANDIDATE &&
            (sdpMid == null || sdpMid.length <= MAX_MID)
        Kind.USE -> path != null
        Kind.BYE -> true
    }

    companion object {
        const val VERSION = 1
        const val MAX_SDP = 12_000
        const val MAX_CANDIDATE = 512
        const val MAX_MID = 32

        /** Null for anything that is not a valid `tether-rtc/1` message. */
        fun parse(text: String): RtcSignal? {
            if (text.length > MAX_TEXT || !text.contains("\"rtc\"")) return null
            val obj = try {
                JSONObject(text)
            } catch (e: Exception) {
                return null
            }
            if (obj.optString("t") != "rtc") return null
            if (obj.optInt("v", 0) != VERSION) return null
            val kind = Kind.of(obj.optString("kind")) ?: return null
            val path = obj.optString("path").ifEmpty { null }?.let { Path.of(it) ?: return null }
            val signal = RtcSignal(
                kind = kind,
                sdp = obj.optString("sdp").ifEmpty { null },
                candidate = obj.optString("candidate").ifEmpty { null },
                sdpMid = obj.optString("mid").ifEmpty { null },
                sdpMLineIndex = obj.optInt("mline", 0).coerceAtLeast(0),
                path = path,
            )
            return if (signal.valid()) signal else null
        }

        /** The whole text frame must stay under the server's limit, with room for JSON overhead. */
        const val MAX_TEXT = 15_000
    }
}

/**
 * Which carrier carries this session's records (protocol/REMOTE.md §6).
 *
 * Both sides must agree, and a session never switches carriers in the middle: sealed records carry
 * a strict counter, so a different pipe means a new Tether session and a new handshake. The
 * gateway decides once — when its data channel opens, or when it fails — and announces it with a
 * `use` signal; the client waits for that message and falls back at the same deadline if it never
 * comes (the gateway's WebSocket may be the thing that is broken).
 *
 * Pure logic: no WebRTC, no clock. Both apps test the same rules.
 */
class RtcPathPolicy(
    val role: Role,
    private val deadlineMs: Long = 4_000,
) {
    enum class Role { GATEWAY, CLIENT }
    enum class Path { PENDING, DATACHANNEL, WEBSOCKET }

    private var startedAt: Long? = null
    private var decided = Path.PENDING
    private var announced = false

    /** True once a data channel opened in this session (it may still be the WebSocket that is used). */
    var dataChannelOpen = false
        private set

    /** True when this session's negotiation failed; the WebSocket carries it. */
    var dataChannelFailed = false
        private set

    fun onPeerJoined(nowMs: Long) {
        startedAt = nowMs
        decided = Path.PENDING
        announced = false
        dataChannelOpen = false
        dataChannelFailed = false
    }

    fun onDataChannelOpen(nowMs: Long) {
        if (startedAt == null) return
        dataChannelOpen = true
        // A channel that opens after the gateway already fell back changes nothing: the session's
        // records are already on the relay, and sealed records cannot move pipes mid-session.
        if (role == Role.GATEWAY && decided == Path.PENDING) decided = Path.DATACHANNEL
    }

    fun onDataChannelFailed(nowMs: Long) {
        if (startedAt == null) return
        dataChannelFailed = true
        dataChannelOpen = false
        if (role == Role.GATEWAY) {
            decided = Path.WEBSOCKET
            // A channel lost mid-session falls back on a new announcement: the client obeyed `use dc`.
            announced = false
        }
    }

    /**
     * This side has no carrier at all — no stack in this build, no TURN credentials — so a data
     * channel cannot exist and the session uses the relay at once, without waiting for the deadline.
     */
    fun noCarrier() {
        if (startedAt == null) return
        dataChannelFailed = true
        dataChannelOpen = false
        decided = Path.WEBSOCKET
        if (role == Role.GATEWAY) announced = false
    }

    /**
     * The gateway's `use` announcement, applied only by the client (a gateway never obeys its peer).
     * A decision that arrives after the deadline cannot move a session whose records already went
     * over the relay: the two sides must never end up on different pipes.
     */
    fun onDecision(path: RtcSignal.Path, nowMs: Long) {
        if (role != Role.CLIENT) return
        if (path(nowMs) != Path.PENDING) return
        decided = when (path) {
            RtcSignal.Path.DATACHANNEL -> Path.DATACHANNEL
            RtcSignal.Path.WEBSOCKET -> Path.WEBSOCKET
        }
    }

    /** The carrier for this session now: PENDING means keep negotiating. */
    fun path(nowMs: Long): Path {
        if (decided != Path.PENDING) return decided
        val at = startedAt ?: return Path.WEBSOCKET
        return if (nowMs - at >= deadlineMs) Path.WEBSOCKET else Path.PENDING
    }

    /** Gateway only: the decision to announce exactly once (null for the client, or before one is made). */
    fun announcement(nowMs: Long): RtcSignal.Path? {
        if (role != Role.GATEWAY) return null
        val now = path(nowMs)
        if (now == Path.PENDING || announced) return null
        announced = true
        return if (now == Path.DATACHANNEL) RtcSignal.Path.DATACHANNEL else RtcSignal.Path.WEBSOCKET
    }

    fun reset() {
        startedAt = null
        decided = Path.PENDING
        announced = false
        dataChannelOpen = false
        dataChannelFailed = false
    }
}
