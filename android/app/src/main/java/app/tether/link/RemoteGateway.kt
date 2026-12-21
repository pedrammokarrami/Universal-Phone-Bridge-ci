package app.tether.link

import app.tether.core.remote.RemoteEvent
import app.tether.core.remote.RemotePairing
import app.tether.core.remote.RtcPathPolicy
import app.tether.core.remote.RtcSignal
import app.tether.remote.CarrierCallbacks
import app.tether.remote.CarrierFactory
import app.tether.remote.IceServerConfig
import app.tether.remote.RemoteApi
import app.tether.remote.RemoteCarrier
import app.tether.remote.RemoteSettings
import app.tether.remote.TurnConfig
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.IOException
import java.util.Random
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * The byte pipe of one remote session over the WebSocket relay: one Tether record per binary frame, in order.
 * It is the same contract as [L2capTransport] (Transport), so the Tether handshake, sealed records,
 * SMS, calls and call audio above it do not know it is remote.
 */
class RemoteTransport internal constructor(
    private val socket: WebSocket,
    override val address: String,
    private val onFinished: (RemoteTransport) -> Unit,
) : Transport {
    override val label = "remote"
    override val packets = false
    @Volatile private var closed = false
    private var onBytes: ((ByteArray, Int) -> Unit)? = null
    private var onClosed: (() -> Unit)? = null

    @Synchronized
    override fun start(onBytes: (ByteArray, Int) -> Unit, onClosed: () -> Unit) {
        this.onBytes = onBytes
        this.onClosed = onClosed
        if (closed) onClosed()
    }

    /** A binary frame from the other peer (one complete Tether record). */
    fun deliver(bytes: ByteArray) {
        if (closed) return
        val callback = synchronized(this) { onBytes } ?: return
        callback(bytes, bytes.size)
    }

    override fun write(bytes: ByteArray) {
        if (closed) throw IOException("closed")
        if (!socket.send(bytes.toByteString())) throw IOException("remote send failed")
    }

    override fun close() {
        if (closed) return
        val callback = synchronized(this) {
            if (closed) return
            closed = true
            onBytes = null
            val c = onClosed
            onClosed = null
            c
        }
        try {
            callback?.invoke()
        } finally {
            onFinished(this)
        }
    }
}

/**
 * The Android gateway's remote link (protocol/REMOTE.md §4).
 *
 * It keeps one WebSocket to the signaling server as the gateway of the configured room — the
 * signaling channel and the fallback carrier — and opens one Transport per iPhone session the
 * server reports (`peer joined`):
 *
 * 1. it offers a WebRTC data channel (`tether-rtc/1`, §6) and, once the channel is open, decides
 *    that this session uses it (`use dc`);
 * 2. if the channel does not open within [PATH_DEADLINE_MS], or the stack fails, the session
 *    stays on the WebSocket relay and the client is told so (`use ws`);
 * 3. on a network change it restarts ICE on a live channel, and a channel lost mid-session ends
 *    only that Tether session: a new HELLO follows on the relay.
 *
 * The server and TURN relay bytes only; the Tether handshake and its AES-256-GCM records run
 * above every carrier, so neither can read or forge a record.
 */
class RemoteGateway(
    private val deliverTransport: (Transport) -> Unit,
    private val config: () -> RemoteSettings.Config?,
    private val expiryChanged: (Long) -> Unit = {},
    private val api: RemoteApi = RemoteApi(),
    private val socketClient: OkHttpClient = defaultSocketClient(),
    private val scheduler: ScheduledExecutorService = defaultScheduler(),
    private val random: Random = Random(),
    private val log: (String) -> Unit = {},
    /** The WebRTC stack, or null on a build/device without one: the session then stays on the relay. */
    private val carriers: CarrierFactory? = null,
    private val now: () -> Long = { System.currentTimeMillis() },
) {
    @Volatile var state: String = "off"; private set
    @Volatile var lastError: String? = null; private set
    @Volatile var peerName: String? = null; private set
    /** The carrier this session's records use: `webrtc`, `ws`, or `none` between sessions. */
    @Volatile var path: String = "none"; private set
    /** The WebRTC stack's own state, for the Link screen and the link log. */
    @Volatile var rtcState: String = "idle"; private set

    private val lock = Any()
    @Volatile private var running = false
    @Volatile private var token = 0
    private var socket: WebSocket? = null
    private var transport: Transport? = null
    private var deliveredPath: RtcPathPolicy.Path? = null
    private var pathPolicy = RtcPathPolicy(RtcPathPolicy.Role.GATEWAY)
    private var rtc: RemoteCarrier? = null
    private var deadline: ScheduledFuture<*>? = null
    private var reconnect: ScheduledFuture<*>? = null
    private var attempts = 0

    /** Starts the gateway if a remote room is configured; does nothing when already running. */
    fun start() {
        val cfg = config() ?: return setStopped("off")
        if (!usable(cfg)) return setStopped("off")
        val t = synchronized(lock) {
            if (running) return
            running = true
            token += 1
            attempts = 0
            lastError = null
            peerName = null
            state = "connecting"
            token
        }
        log("remote: connecting to ${cfg.relay}")
        connect(t)
    }

    /** Stops the gateway, closes the current session and the WebSocket. Idempotent. */
    fun stop() {
        var oldSocket: WebSocket? = null
        var oldTransport: Transport? = null
        var oldRtc: RemoteCarrier? = null
        synchronized(lock) {
            if (!running && socket == null && transport == null && rtc == null) {
                state = "off"
                return
            }
            running = false
            token += 1
            reconnect?.cancel(false); reconnect = null
            deadline?.cancel(false); deadline = null
            oldSocket = socket; socket = null
            oldTransport = transport; transport = null
            oldRtc = rtc; rtc = null
            deliveredPath = null
            pathPolicy.reset()
            state = "off"
            path = "none"
            rtcState = "idle"
            lastError = null
            peerName = null
        }
        runCatching { oldRtc?.close() }
        runCatching { oldSocket?.close(1000, "stopped") }
        runCatching { oldTransport?.close() }
    }

    /** Reads the settings again: starts, stops or reconnects as the configured room changed. */
    fun restart() {
        stop()
        start()
    }

    /** Network came back or changed: renegotiate a live channel, or reconnect at once otherwise. */
    fun networkChanged(available: Boolean) {
        if (!running) return
        if (!available) {
            lastError = "No network"
            return
        }
        if (state == "linked") {
            rtc?.restartIce()
            return
        }
        reconnectNow()
    }

    /** Reconnects now, replacing a ticket and a half-open socket (network change, app opened). */
    fun reconnectNow() {
        var oldSocket: WebSocket? = null
        var oldTransport: Transport? = null
        var oldRtc: RemoteCarrier? = null
        val t = synchronized(lock) {
            if (!running) return
            token += 1
            attempts = 0
            reconnect?.cancel(false); reconnect = null
            deadline?.cancel(false); deadline = null
            oldSocket = socket; socket = null
            oldTransport = transport; transport = null
            oldRtc = rtc; rtc = null
            deliveredPath = null
            pathPolicy.reset()
            path = "none"
            state = "connecting"
            token
        }
        runCatching { oldRtc?.close() }
        runCatching { oldSocket?.cancel() }
        runCatching { oldTransport?.close() }
        connect(t)
    }

    private fun connect(expected: Int) {
        if (!isCurrent(expected)) return
        scheduler.execute {
            if (!isCurrent(expected)) return@execute
            val cfg = config()
            if (cfg == null || !usable(cfg)) {
                setStopped("off")
                return@execute
            }
            try {
                // Best effort: keep the room's 30-day expiry rolling while the phone is online.
                runCatching { api.renew(cfg.relay, cfg.room, cfg.secret) }.getOrNull()?.let(expiryChanged)
                val join = api.join(cfg.relay, cfg.room, cfg.secret, "gateway")
                join.roomExpiresAtMs?.let(expiryChanged)
                if (!isCurrent(expected)) return@execute
                openSocket(expected, cfg, join.ticket)
            } catch (e: Exception) {
                if (isCurrent(expected)) scheduleReconnect(expected, e.message ?: "connect failed")
            }
        }
    }

    private fun openSocket(expected: Int, cfg: RemoteSettings.Config, ticket: String) {
        val request = Request.Builder()
            .url(wsUrl(cfg.relay, "/v1/ws"))
            .header("Authorization", "Bearer $ticket")
            .build()
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                scheduler.execute {
                    if (!isCurrent(expected)) {
                        runCatching { webSocket.close(1000, "stopped") }
                        return@execute
                    }
                    log("remote: WebSocket open, waiting for the iPhone")
                    if (state != "linked") state = "waiting"
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                scheduler.execute { handleText(expected, webSocket, text) }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                scheduler.execute {
                    if (!isCurrent(expected)) return@execute
                    (transport as? RemoteTransport)?.deliver(bytes.toByteArray())
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                runCatching { webSocket.close(1000, null) }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                scheduler.execute {
                    if (!isCurrent(expected)) return@execute
                    clearSocket(webSocket)
                    endSession()
                    scheduleReconnect(expected, "connection closed ($code)")
                }
            }

            override fun onFailure(webSocket: WebSocket, error: Throwable, response: Response?) {
                val detail = response?.let { "HTTP ${it.code}" } ?: error.message ?: error.javaClass.simpleName
                scheduler.execute {
                    if (!isCurrent(expected)) return@execute
                    clearSocket(webSocket)
                    endSession()
                    scheduleReconnect(expected, detail)
                }
            }
        }
        synchronized(lock) {
            if (!running || token != expected) return
            socket = socketClient.newWebSocket(request, listener)
        }
    }

    private fun handleText(expected: Int, webSocket: WebSocket, text: String) {
        if (!isCurrent(expected)) return
        when (val event = RemoteEvent.parse(text)) {
            is RemoteEvent.Hello -> if (state != "linked") state = "waiting"
            is RemoteEvent.Peer -> when (event.state) {
                "joined" -> beginSession(expected, webSocket)
                "left" -> {
                    endSession()
                    if (isCurrent(expected)) state = "waiting"
                }
                "replaced" -> Unit
            }
            is RemoteEvent.Wake -> {
                if (event.pushed) log("remote: wake push sent") else event.reason?.let { log("remote: wake not sent: $it") }
            }
            // WebRTC signaling (SDP, ICE) and the path decision are relayed verbatim by the server.
            is RemoteEvent.Opaque -> RtcSignal.parse(event.text)?.let { rtc?.accept(it) }
            else -> Unit
        }
    }

    /**
     * One iPhone session starts: offer the data channel and let the path policy decide the carrier.
     * The WebSocket stays open as the signaling channel and as the fallback for the whole session.
     */
    private fun beginSession(expected: Int, webSocket: WebSocket) {
        endSession()
        if (!isCurrent(expected)) return
        pathPolicy.onPeerJoined(now())
        state = "connecting"
        rtcState = "starting"
        val cfg = config()
        // Only ask for TURN credentials when this build can actually use WebRTC.
        val factory = carriers
        val ice = if (factory != null && cfg != null) turnServers(cfg) else null
        if (factory == null || ice.isNullOrEmpty()) {
            log("remote: no WebRTC carrier (${if (factory == null) "this build" else "no TURN credentials"}); using the relay")
            pathPolicy.noCarrier()
            deliverChosen(expected, webSocket, RtcPathPolicy.Path.WEBSOCKET)
            return
        }
        val carrier = factory.create(
            CarrierCallbacks(
                sendSignal = { text -> sendSignal(expected, webSocket, text) },
                onOpen = {
                    scheduler.execute {
                        if (!isCurrent(expected)) return@execute
                        pathPolicy.onDataChannelOpen(now())
                        if (pathPolicy.path(now()) == RtcPathPolicy.Path.DATACHANNEL &&
                            deliveredPath != RtcPathPolicy.Path.DATACHANNEL
                        ) {
                            deliverChosen(expected, webSocket, RtcPathPolicy.Path.DATACHANNEL)
                        }
                    }
                },
                onMessage = { bytes ->
                    scheduler.execute { (transport as? RtcTransport)?.received(bytes) }
                },
                onClosed = { why ->
                    scheduler.execute {
                        if (!isCurrent(expected)) return@execute
                        onCarrierLost(expected, webSocket, why)
                    }
                },
                onFailed = { why ->
                    scheduler.execute {
                        if (!isCurrent(expected)) return@execute
                        pathPolicy.onDataChannelFailed(now())
                        log("remote: WebRTC failed: $why")
                        if (deliveredPath != RtcPathPolicy.Path.WEBSOCKET) {
                            deliverChosen(expected, webSocket, RtcPathPolicy.Path.WEBSOCKET)
                        }
                    }
                },
                onState = { s ->
                    rtcState = s
                    log("remote: $s")
                },
            ),
        )
        if (carrier == null) {
            log("remote: the WebRTC stack is unavailable; using the relay")
            pathPolicy.noCarrier()
            deliverChosen(expected, webSocket, RtcPathPolicy.Path.WEBSOCKET)
            return
        }
        synchronized(lock) { rtc = carrier }
        carrier.start(ice, offer = true)
        deadline?.cancel(false)
        deadline = scheduler.schedule({ onPathDeadline(expected, webSocket) }, PATH_DEADLINE_MS, TimeUnit.MILLISECONDS)
    }

    private fun onPathDeadline(expected: Int, webSocket: WebSocket) {
        if (!isCurrent(expected)) return
        if (pathPolicy.path(now()) == RtcPathPolicy.Path.PENDING) {
            log("remote: no data channel within $PATH_DEADLINE_MS ms; using the relay")
            pathPolicy.onDataChannelFailed(now())
        }
        if (deliveredPath == null) deliverChosen(expected, webSocket, RtcPathPolicy.Path.WEBSOCKET)
    }

    /** The gateway's single decision for this session: tell the client, then deliver that Transport. */
    private fun deliverChosen(expected: Int, webSocket: WebSocket, chosen: RtcPathPolicy.Path) {
        if (!isCurrent(expected) || deliveredPath == chosen) return
        pathPolicy.announcement(now())?.let { announced ->
            val text = RtcSignal(RtcSignal.Kind.USE, path = announced).encode()
            if (text != null) sendSignal(expected, webSocket, text)
        }
        val room = config()?.room ?: return
        val next: Transport = when (chosen) {
            RtcPathPolicy.Path.DATACHANNEL -> {
                val peer = rtc ?: return
                RtcTransport(peer, "webrtc:$room") { transportFinished(it) }
            }
            else -> RemoteTransport(webSocket, "remote:$room") { transportFinished(it) }
        }
        val accepted = synchronized(lock) {
            if (!running || token != expected) false else {
                val old = transport
                transport = next
                deliveredPath = chosen
                path = if (chosen == RtcPathPolicy.Path.DATACHANNEL) "webrtc" else "ws"
                state = "linked"
                lastError = null
                deadline?.cancel(false); deadline = null
                if (old != null && old !== next) runCatching { old.close() }
                true
            }
        }
        if (!accepted) {
            runCatching { next.close() }
            return
        }
        log("remote: session over ${if (chosen == RtcPathPolicy.Path.DATACHANNEL) "the WebRTC data channel" else "the WebSocket relay"}")
        deliverTransport(next)
    }

    /** The data channel went away mid-session: end this Tether session and continue on the relay. */
    private fun onCarrierLost(expected: Int, webSocket: WebSocket, why: String) {
        log("remote: $why; falling back to the relay")
        val wasDataChannel = deliveredPath == RtcPathPolicy.Path.DATACHANNEL
        pathPolicy.onDataChannelFailed(now())
        if (wasDataChannel) {
            val old = synchronized(lock) {
                val t = transport
                transport = null
                deliveredPath = null
                t
            }
            runCatching { old?.close() }        // the Tether layer starts a new HELLO on the next pipe
        }
        if (deliveredPath == null) deliverChosen(expected, webSocket, RtcPathPolicy.Path.WEBSOCKET)
    }

    private fun sendSignal(expected: Int, webSocket: WebSocket, text: String): Boolean {
        if (!isCurrent(expected)) return false
        return runCatching { webSocket.send(text) }.getOrDefault(false)
    }

    private fun turnServers(cfg: RemoteSettings.Config): List<IceServerConfig>? = try {
        TurnConfig.parse(api.turn(cfg.relay, cfg.room, cfg.secret)).ifEmpty { null }
    } catch (e: Exception) {
        log("remote: TURN credentials unavailable (${e.message}); using the relay")
        null
    }

    private fun transportFinished(t: Transport) {
        val changed = synchronized(lock) {
            if (transport === t) {
                transport = null
                deliveredPath = null
                path = "none"
                if (running && state == "linked") state = "waiting"
                true
            } else false
        }
        if (changed) log("remote: session ended")
    }

    /** Closes this session's transport and its WebRTC peer; the WebSocket stays for the next client. */
    private fun endSession() {
        var oldTransport: Transport? = null
        var oldRtc: RemoteCarrier? = null
        synchronized(lock) {
            deadline?.cancel(false); deadline = null
            oldTransport = transport; transport = null
            oldRtc = rtc; rtc = null
            deliveredPath = null
            path = "none"
            rtcState = "idle"
        }
        runCatching { oldRtc?.close() }
        runCatching { oldTransport?.close() }
    }

    private fun clearSocket(webSocket: WebSocket) {
        synchronized(lock) {
            if (socket === webSocket) socket = null
        }
    }

    private fun scheduleReconnect(expected: Int, why: String) {
        if (!isCurrent(expected)) return
        lastError = why
        state = "reconnecting"
        attempts += 1
        val delays = longArrayOf(1000, 2000, 5000, 10000, 30000)
        // attempts starts at 1 for the first failure: the shortest wait, then the next.
        val base = delays[(attempts - 1).coerceIn(0, delays.lastIndex)]
        val jitter = (random.nextDouble() * 500).toLong()
        reconnect?.cancel(false)
        reconnect = scheduler.schedule({ connect(expected) }, base + jitter, TimeUnit.MILLISECONDS)
        log("remote: reconnecting in ${(base + jitter) / 1000.0} s ($why)")
    }

    private fun isCurrent(expected: Int): Boolean = running && token == expected

    /** A room the server can use (its relay is an http(s) origin; production only accepts https in RemoteSettings). */
    private fun usable(cfg: RemoteSettings.Config): Boolean =
        RemotePairing.validRoom(cfg.room) && RemotePairing.validSecret(cfg.secret) &&
            (cfg.relay.startsWith("https://", ignoreCase = true) || cfg.relay.startsWith("http://", ignoreCase = true))

    private fun setStopped(newState: String) {
        synchronized(lock) {
            if (!running) state = newState
        }
    }

    companion object {
        /** How long the iPhone has to answer before the session goes to the WebSocket relay. */
        const val PATH_DEADLINE_MS = 4_000L

        fun wsUrl(relay: String, path: String): String {
            val base = when {
                relay.startsWith("https://", ignoreCase = true) -> "wss://" + relay.substring("https://".length)
                relay.startsWith("http://", ignoreCase = true) -> "ws://" + relay.substring("http://".length)
                else -> relay
            }.trimEnd('/')
            return base + path
        }

        fun defaultSocketClient(): OkHttpClient = OkHttpClient.Builder()
            .pingInterval(25, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .connectTimeout(10, TimeUnit.SECONDS)
            .build()

        fun defaultScheduler(): ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "tether-remote").apply { isDaemon = true }
        }
    }
}
