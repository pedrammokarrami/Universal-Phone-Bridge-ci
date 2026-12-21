package app.tether.link

import app.tether.core.remote.RemoteEvent
import app.tether.core.remote.RemotePairing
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
 * The byte pipe of one remote iPhone session: one Tether record per binary WebSocket frame, in order.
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
 * The Android gateway's remote link (protocol/REMOTE.md §4). It keeps one WebSocket to the signaling
 * server as the gateway of the configured room, and opens a new [RemoteTransport] for each iPhone
 * session the server reports (peer joined). The server relays bytes only; the Tether handshake and its
 * AES-256-GCM records run above it, so no content is ever readable by the server or TURN.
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
) {
    @Volatile var state: String = "off"; private set
    @Volatile var lastError: String? = null; private set
    @Volatile var peerName: String? = null; private set

    private val lock = Any()
    @Volatile private var running = false
    @Volatile private var token = 0
    private var socket: WebSocket? = null
    private var transport: RemoteTransport? = null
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
        var oldTransport: RemoteTransport? = null
        synchronized(lock) {
            if (!running && socket == null && transport == null) {
                state = "off"
                return
            }
            running = false
            token += 1
            reconnect?.cancel(false); reconnect = null
            oldSocket = socket; socket = null
            oldTransport = transport; transport = null
            state = "off"
            lastError = null
            peerName = null
        }
        runCatching { oldSocket?.close(1000, "stopped") }
        runCatching { oldTransport?.close() }
    }

    /** Reads the settings again: starts, stops or reconnects as the configured room changed. */
    fun restart() {
        stop()
        start()
    }

    /** Network came back or changed: reconnect at once unless a session is live. */
    fun networkChanged(available: Boolean) {
        if (!running) return
        if (!available) {
            lastError = "No network"
            return
        }
        if (state == "linked") return
        reconnectNow()
    }

    /** Reconnects now, replacing a ticket and a half-open socket (network change, app opened). */
    fun reconnectNow() {
        var oldSocket: WebSocket? = null
        var oldTransport: RemoteTransport? = null
        val t = synchronized(lock) {
            if (!running) return
            token += 1
            attempts = 0
            reconnect?.cancel(false); reconnect = null
            oldSocket = socket; socket = null
            oldTransport = transport; transport = null
            state = "connecting"
            token
        }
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
                    transport?.deliver(bytes.toByteArray())
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                runCatching { webSocket.close(1000, null) }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                scheduler.execute {
                    if (!isCurrent(expected)) return@execute
                    clearSocket(webSocket)
                    closeTransport()
                    scheduleReconnect(expected, "connection closed ($code)")
                }
            }

            override fun onFailure(webSocket: WebSocket, error: Throwable, response: Response?) {
                val detail = response?.let { "HTTP ${it.code}" } ?: error.message ?: error.javaClass.simpleName
                scheduler.execute {
                    if (!isCurrent(expected)) return@execute
                    clearSocket(webSocket)
                    closeTransport()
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
                "joined" -> startTransport(expected, webSocket)
                "left" -> {
                    closeTransport()
                    if (isCurrent(expected)) state = "waiting"
                }
                "replaced" -> Unit
            }
            is RemoteEvent.Wake -> {
                if (event.pushed) log("remote: wake push sent") else event.reason?.let { log("remote: wake not sent: $it") }
            }
            else -> Unit // opaque text relayed from the iPhone (WebRTC signaling, extensions)
        }
    }

    private fun startTransport(expected: Int, webSocket: WebSocket) {
        closeTransport()
        val room = config()?.room ?: return
        val next = RemoteTransport(webSocket, "remote:$room", ::transportFinished)
        val accepted = synchronized(lock) {
            if (!running || token != expected) false else {
                transport = next
                state = "linked"
                lastError = null
                true
            }
        }
        if (!accepted) {
            next.close()
            return
        }
        log("remote: iPhone session started")
        deliverTransport(next)
    }

    private fun transportFinished(t: RemoteTransport) {
        val changed = synchronized(lock) {
            if (transport === t) {
                transport = null
                if (running && state == "linked") state = "waiting"
                true
            } else false
        }
        if (changed) log("remote: session ended")
    }

    private fun closeSocket(webSocket: WebSocket) {
        clearSocket(webSocket)
        runCatching { webSocket.close(1000, "closing") }
    }

    private fun clearSocket(webSocket: WebSocket) {
        synchronized(lock) {
            if (socket === webSocket) socket = null
        }
    }

    private fun closeTransport() {
        val old = synchronized(lock) {
            val t = transport
            transport = null
            t
        }
        runCatching { old?.close() }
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
