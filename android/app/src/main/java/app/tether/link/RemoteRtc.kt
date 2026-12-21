package app.tether.link

import android.content.Context
import app.tether.core.remote.RtcSignal
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The WebRTC data carrier of one remote session (protocol/REMOTE.md §6, `tether-rtc/1`).
 *
 * One ordered, reliable data channel (DTLS over SCTP) carries the same binary Tether records the
 * WebSocket relay carries, so the Tether handshake and its AES-256-GCM sealed records sit on top
 * of it unchanged: DTLS protects the packets, Tether protects the content, and neither TURN nor the
 * signaling server can read a record.
 *
 * The gateway creates the offer and the channel; the client answers. No audio track is created:
 * voice already travels as sealed Tether audio records on this same channel (the app holds no
 * microphone permission by design — call audio is captured and injected by the privileged helper),
 * so the stack is never given the microphone.
 *
 * Every failure is reported through [CarrierCallbacks.onFailed]; nothing throws to the caller.
 * A broken WebRTC stack must never break SMS, calls or the link.
 */
class RemoteRtc(
    context: Context,
    override val callbacks: CarrierCallbacks,
    private val executor: Executor,
) : RemoteCarrier {
    private val appContext = context.applicationContext
    private val closed = AtomicBoolean(false)
    private val started = AtomicBoolean(false)

    @Volatile private var factory: PeerConnectionFactory? = null
    @Volatile private var peer: PeerConnection? = null
    @Volatile private var channel: DataChannel? = null
    private val pending = ArrayList<IceCandidate>()

    @Volatile override var state: String = "new"; private set

    override fun start(ice: List<IceServerConfig>, offer: Boolean) {
        if (!started.compareAndSet(false, true)) return
        executor.execute {
            try {
                val f = makeFactory()
                factory = f
                val servers = ice.map { server ->
                    val builder = PeerConnection.IceServer.builder(server.url)
                    server.username?.let { builder.setUsername(it) }
                    server.password?.let { builder.setPassword(it) }
                    builder.createIceServer()
                }
                val config = PeerConnection.RTCConfiguration(servers).apply {
                    sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                    bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
                    rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
                    iceTransportsType = PeerConnection.IceTransportsType.ALL
                    tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.DISABLED
                    continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
                    keyType = PeerConnection.KeyType.ECDSA
                }
                val pc = f.createPeerConnection(config, observer) ?: throw IOException("no peer connection")
                peer = pc
                if (offer) {
                    val dc = pc.createDataChannel("tether", DataChannel.Init().apply { ordered = true })
                        ?: throw IOException("no data channel")
                    channel = dc
                    dc.registerObserver(channelObserver)
                    createOffer(restart = false)
                }
                state = if (offer) "offering" else "answering"
                callbacks.onState(state)
            } catch (t: Throwable) {
                fail("webrtc start: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
    }

    override fun accept(signal: RtcSignal) {
        executor.execute {
            try {
                when (signal.kind) {
                    RtcSignal.Kind.OFFER -> {
                        val sdp = signal.sdp ?: return@execute
                        remoteDescription(SessionDescription(SessionDescription.Type.OFFER, sdp)) { createAnswer() }
                    }
                    RtcSignal.Kind.ANSWER -> {
                        val sdp = signal.sdp ?: return@execute
                        remoteDescription(SessionDescription(SessionDescription.Type.ANSWER, sdp)) { flushCandidates() }
                    }
                    RtcSignal.Kind.ICE -> {
                        val candidate = signal.candidate ?: return@execute
                        addCandidate(IceCandidate(signal.sdpMid, signal.sdpMLineIndex, candidate))
                    }
                    RtcSignal.Kind.USE -> Unit   // the gateway decides the path; a gateway never obeys one
                    RtcSignal.Kind.BYE -> close()
                }
            } catch (t: Throwable) {
                fail("webrtc signal: ${t.javaClass.simpleName}")
            }
        }
    }

    override fun restartIce() {
        executor.execute {
            if (closed.get() || peer == null) return@execute
            createOffer(restart = true)
        }
    }

    override fun send(bytes: ByteArray): Boolean {
        val dc = channel ?: return false
        if (closed.get() || dc.state() != DataChannel.State.OPEN) return false
        return try {
            dc.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), true))
        } catch (t: Throwable) {
            false
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        executor.execute {
            runCatching { channel?.unregisterObserver(); channel?.close(); channel?.dispose() }
            channel = null
            runCatching { peer?.close(); peer?.dispose() }
            peer = null
            runCatching { factory?.dispose() }
            factory = null
            state = "closed"
        }
    }

    private fun makeFactory(): PeerConnectionFactory {
        if (initialized.compareAndSet(false, true)) {
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(appContext)
                    .setEnableInternalTracer(false)
                    .createInitializationOptions(),
            )
        }
        return PeerConnectionFactory.builder().createPeerConnectionFactory()
    }

    private fun createOffer(restart: Boolean) {
        val pc = peer ?: return
        val constraints = MediaConstraints().apply {
            if (restart) mandatory.add(MediaConstraints.KeyValuePair("IceRestart", "true"))
        }
        pc.createOffer(object : SdpObserverAdapter() {
            override fun onCreateSuccess(sdp: SessionDescription) {
                localDescription(sdp) { sendLocal(pc, sdp, RtcSignal.Kind.OFFER) }
            }
        }, constraints)
    }

    private fun createAnswer() {
        val pc = peer ?: return
        pc.createAnswer(object : SdpObserverAdapter() {
            override fun onCreateSuccess(sdp: SessionDescription) {
                localDescription(sdp) { sendLocal(pc, sdp, RtcSignal.Kind.ANSWER) }
            }
        }, MediaConstraints())
    }

    private fun sendLocal(pc: PeerConnection, created: SessionDescription, kind: RtcSignal.Kind) {
        val sdp = pc.localDescription?.description ?: created.description
        val text = RtcSignal(kind, sdp = sdp).encode()
        if (text == null) {
            fail("webrtc: the ${kind.wire} SDP is too large to relay (${sdp.length} bytes)")
            return
        }
        if (!callbacks.sendSignal(text)) fail("webrtc: the ${kind.wire} could not be relayed")
    }

    private fun localDescription(sdp: SessionDescription, then: () -> Unit) {
        peer?.setLocalDescription(object : SdpObserverAdapter() {
            override fun onSetSuccess() = then()
            override fun onSetFailure(error: String?) = fail("webrtc setLocal: $error")
        }, sdp)
    }

    private fun remoteDescription(sdp: SessionDescription, then: () -> Unit) {
        peer?.setRemoteDescription(object : SdpObserverAdapter() {
            override fun onSetSuccess() = then()
            override fun onSetFailure(error: String?) = fail("webrtc setRemote: $error")
        }, sdp)
    }

    @Synchronized
    private fun addCandidate(candidate: IceCandidate) {
        val pc = peer ?: return
        if (pc.remoteDescription == null) {
            if (pending.size < MAX_PENDING) pending.add(candidate)
            return
        }
        if (!pc.addIceCandidate(candidate)) callbacks.onState("candidate refused")
    }

    @Synchronized
    private fun flushCandidates() {
        val pc = peer ?: return
        for (candidate in pending) pc.addIceCandidate(candidate)
        pending.clear()
    }

    private fun fail(why: String) {
        if (closed.get()) return
        state = "failed"
        callbacks.onState(why)
        callbacks.onFailed(why)
    }

    private val observer = object : PeerConnection.Observer {
        override fun onIceCandidate(candidate: IceCandidate) {
            val text = RtcSignal(
                RtcSignal.Kind.ICE,
                candidate = candidate.sdp,
                sdpMid = candidate.sdpMid,
                sdpMLineIndex = candidate.sdpMLineIndex,
            ).encode() ?: return
            callbacks.sendSignal(text)
        }

        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit

        override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState) {
            state = newState.name.lowercase()
            callbacks.onState("ice ${state}")
            if (newState == PeerConnection.IceConnectionState.FAILED) fail("webrtc: ICE failed")
        }

        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit

        override fun onIceGatheringChange(newState: PeerConnection.IceGatheringState) =
            callbacks.onState("gathering ${newState.name.lowercase()}")

        override fun onSignalingChange(newState: PeerConnection.SignalingState) = Unit
        override fun onAddStream(stream: org.webrtc.MediaStream) = Unit
        override fun onRemoveStream(stream: org.webrtc.MediaStream) = Unit

        override fun onDataChannel(dc: DataChannel) {
            // The client side: the gateway's channel arrives with the offer.
            channel = dc
            dc.registerObserver(channelObserver)
        }

        override fun onRenegotiationNeeded() {
            // Only the gateway offers, and it offers once; answering again would fork the negotiation.
        }

        override fun onAddTrack(receiver: org.webrtc.RtpReceiver, streams: Array<out org.webrtc.MediaStream>) = Unit
    }

    private val channelObserver = object : DataChannel.Observer {
        override fun onBufferedAmountChange(previousAmount: Long) = Unit

        override fun onStateChange() {
            when (channel?.state()) {
                DataChannel.State.OPEN -> {
                    state = "open"
                    callbacks.onState("data channel open")
                    callbacks.onOpen()
                }
                DataChannel.State.CLOSED -> {
                    if (closed.get()) return
                    state = "closed"
                    callbacks.onClosed("the data channel closed")
                }
                else -> Unit
            }
        }

        override fun onMessage(buffer: DataChannel.Buffer) {
            if (!buffer.binary) return
            val data = buffer.data
            val bytes = ByteArray(data.remaining())
            data.get(bytes)
            callbacks.onMessage(bytes)
        }
    }

    private abstract class SdpObserverAdapter : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription) = Unit
        override fun onSetSuccess() = Unit
        override fun onCreateFailure(error: String?) = Unit
        override fun onSetFailure(error: String?) = Unit
    }

    companion object {
        /** Candidates that arrive before the remote description; the stack needs at most a handful. */
        private const val MAX_PENDING = 32

        /** The factory initialization is process-wide, so it happens exactly once. */
        private val initialized = AtomicBoolean(false)
    }
}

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
