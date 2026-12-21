package app.tether.link

import app.tether.core.remote.RtcSignal
import app.tether.remote.RemoteCarrier
import java.io.IOException

/** One WebRTC data channel as a Transport: one sealed Tether record per binary message, in order. */
class RtcTransport(
    private val rtc: RemoteCarrier,
    override val address: String,
    private val onFinished: (Transport) -> Unit,
) : Transport {
    override val label = "webrtc"
    override val packets = false
    @Volatile private var closed = false
    private var onClosed: (() -> Unit)? = null

    @Volatile private var reader: ((ByteArray, Int) -> Unit)? = null

    /**
     * The gateway's HELLO can cross the data channel before the Tether connection has attached its
     * reader (the `use` decision travels on the WebSocket, a different pipe). The first records are
     * held here instead of being dropped; beyond [MAX_EARLY] the pipe is treated as broken, which is
     * a session reset rather than a silently lost handshake.
     */
    private val early = java.util.ArrayDeque<ByteArray>()

    override fun start(onBytes: (ByteArray, Int) -> Unit, onClosed: () -> Unit) {
        this.onClosed = onClosed
        synchronized(early) {
            reader = onBytes
            while (early.isNotEmpty()) {
                val bytes = early.poll() ?: break
                onBytes(bytes, bytes.size)
            }
        }
    }

    /** A message from the data channel: dropped once closed, as a closed pipe does. */
    fun received(bytes: ByteArray) {
        if (closed) return
        val callback = synchronized(early) {
            val current = reader
            if (current == null) {
                if (early.size < MAX_EARLY) early.addLast(bytes)
                null
            } else current
        }
        callback?.invoke(bytes, bytes.size)
    }

    override fun write(bytes: ByteArray) {
        if (closed) throw IOException("closed")
        if (!rtc.send(bytes)) throw IOException("webrtc send failed")
    }

    override fun close() {
        if (closed) return
        closed = true
        synchronized(early) {
            reader = null
            early.clear()
        }
        val callback = onClosed
        onClosed = null
        callback?.invoke()
        onFinished(this)
    }

    private companion object {
        /** About four maximum-size records: enough for a HELLO and a first sync. */
        const val MAX_EARLY = 64
    }
}
