package app.tether.client.link

import android.os.SystemClock
import app.tether.core.AudioFrame
import app.tether.core.Message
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
import org.json.JSONObject
import java.security.KeyPair
import java.util.Random
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * The Android client's remote link (protocol/REMOTE.md §5, client role).
 *
 * It keeps one WebSocket to the signaling server as the client of the configured room and runs the same Tether
 * central session ([CentralSession]) over the carrier the gateway decides (`tether-rtc/1`, §6): the WebRTC data
 * channel when the gateway says `use dc`, the WebSocket relay when it says `use ws` or does not decide within
 * [PATH_DEADLINE_MS]. A data channel lost mid-session ends that Tether session only: a new HELLO follows on the
 * relay, which is always still open. Any other loss reconnects with a fresh ticket, backing off 1 s → 2 s → 5 s →
 * 10 s → 30 s with jitter; the back-off resets when a session comes up.
 *
 * The gateway offers and the client answers: no audio track is created here, so voice travels as sealed Tether
 * audio records on the same carrier as everything else (the microphone is already needed for call audio).
 *
 * The server and TURN relay bytes only: the Tether handshake and its AES-256-GCM sealed records run above both
 * carriers, so neither can read or forge a record. Nothing throws to the caller: every failure is logged and
 * retried, so a broken remote link never breaks the app or the local Bluetooth link.
 */
class RemoteClient(
    private val config: () -> RemoteSettings.Config?,
    private val clientKey: () -> KeyPair,
    private val peerKey: () -> ByteArray?,
    private val pairingToken: () -> ByteArray? = { null },
    private val pairingDone: () -> Unit = {},
    private val expiryChanged: (Long) -> Unit = {},
    private val events: RemoteEvents,
    private val api: RemoteApi = RemoteApi(),
    private val carriers: CarrierFactory? = null,
    private val socketClient: OkHttpClient = defaultSocketClient(),
    private val scheduler: ScheduledExecutorService = defaultScheduler(),
    private val random: Random = Random(),
    private val now: () -> Long = { SystemClock.elapsedRealtime() },
    private val policy: ClientLinkPolicy = ClientLinkPolicy(),
) : LinkCarrier {
    /** What the remote link reports to the client's single link ([ClientLink]). Called on the link thread. */
    interface RemoteEvents {
        fun onState(state: BleCentral.State)
        /** The session came up over [transport] (`webrtc` or `ws`). */
        fun onUp(transport: String)
        fun onDown()
        fun onMessage(m: Message)
        fun onAudio(f: AudioFrame)
        /** The pairing code expired or was used, or the phone does not know this phone. */
        fun onProblem(kind: String)
        fun log(line: String)
    }

    /** What the remote link is doing: off, connecting, waiting, negotiating, linked, reconnecting. */
    @Volatile var phase: String = "off"; private set
    /** The carrier of this session's records: `webrtc`, `ws`, or `none` between sessions. */
    @Volatile override var transport: String = "none"; private set
    /** The WebRTC stack's own state, for the Link screen and the link log. */
    @Volatile var rtcState: String = "idle"; private set
    @Volatile var lastError: String? = null; private set
    @Volatile override var isRunning: Boolean = false; private set
    /** The state the client's UI shows for the remote link (mapped to the same states as Bluetooth). */
    @Volatile override var state: BleCentral.State = BleCentral.State.UNPAIRED; private set
    /** Round trip of the last keep-alive ping, in ms (null until one came back). */
    override val roundTripMs: Int? get() = session?.roundTripMs
    override val isUp: Boolean get() = session?.isUp == true

    private val lock = Any()
    @Volatile private var running = false
    @Volatile private var token = 0
    @Volatile private var networkUp = true
    @Volatile private var socket: WebSocket? = null
    @Volatile private var session: CentralSession? = null
    @Volatile private var socketOpen = false
    private var connecting = false
    private var peerReady = false
    private var carrier: RemoteCarrier? = null
    private var deliveredPath: RtcPathPolicy.Path? = null
    private var pathPolicy = RtcPathPolicy(RtcPathPolicy.Role.CLIENT)
    private var deadline: ScheduledFuture<*>? = null
    private var watchdog: ScheduledFuture<*>? = null
    private var reconnect: ScheduledFuture<*>? = null
    private var ticker: ScheduledFuture<*>? = null
    private var attempts = 0
    private var silenceSince = 0L
    private var lastPingAt = 0L
    /** Records that arrived on a carrier before its session was delivered (the gateway's HELLO can cross `use`). */
    private val earlyWs = ArrayList<ByteArray>()
    private val earlyDc = ArrayList<ByteArray>()

    // ------------------------------------------------------------------ public API (any thread)

    /** Starts the remote link when a room is configured and this phone is paired; does nothing when already running. */
    override fun start() = scheduler.execute { if (!running) startLocked() }

    /** Restarts with the settings as they are now (a new pairing, a new room). */
    override fun restart() = scheduler.execute { stopLocked(); startLocked() }

    /** Stops the remote link: closes the session, the carrier and the WebSocket. Idempotent. */
    override fun stop() = scheduler.execute { stopLocked() }

    /** The app came to the front: a link waiting on a retry comes back at once instead of after its back-off. */
    override fun appActive() = scheduler.execute {
        if (!running) return@execute
        if (socket == null && !connecting) {
            reconnect?.cancel(false); reconnect = null
            attempts = 0
            connect(token)
        }
    }

    /** The network came or went (or changed): a waiting link reconnects at once, a live relay socket is replaced. */
    override fun networkChanged(available: Boolean) = scheduler.execute {
        networkUp = available
        if (!available) { lastError = "No network"; return@execute }
        if (!running) return@execute
        val linked = session?.isUp == true
        if (socket == null && !connecting) {
            reconnect?.cancel(false); reconnect = null
            attempts = 0
            connect(token)
        } else if (linked && transport == "ws") {
            // The relay socket was on the old network: take a fresh ticket and carry on.
            reconnectNow(token, "network changed")
        }
        // A data channel's ICE restart is the gateway's offer (protocol/REMOTE.md §6.3): this side answers it, and
        // a channel that does not recover ends its session only, a new HELLO following on the relay.
    }

    /** Sends a control message; returns the request id when [expectReply] (0 when not sent). */
    override fun send(t: String, b: JSONObject, expectReply: Boolean): Int {
        val s = session ?: return 0
        if (!s.isUp) return 0
        return s.send(t, b, expectReply)
    }

    override fun sendAudio(f: AudioFrame): Boolean {
        val s = session ?: return false
        if (!s.isUp) return false
        return s.sendAudio(f)
    }

    /** A control message with its own `id` / `re` (extensions). */
    override fun sendMessage(m: Message): Boolean {
        val s = session ?: return false
        if (!s.isUp) return false
        return s.sendMessage(m)
    }

    override fun ping() {
        session?.takeIf { it.isUp }?.ping()
    }

    // ------------------------------------------------------------------ connecting

    private fun isCurrent(expected: Int): Boolean = running && token == expected

    private fun usableConfig(): Boolean = config()?.let(::usable) == true

    private fun usable(cfg: RemoteSettings.Config): Boolean =
        RemotePairing.validRoom(cfg.room) && RemotePairing.validSecret(cfg.secret) &&
            (cfg.relay.startsWith("https://", ignoreCase = true) || cfg.relay.startsWith("http://", ignoreCase = true))

    private fun publishState() {
        val next = when {
            !usableConfig() || peerKey() == null -> BleCentral.State.UNPAIRED
            transport != "none" -> BleCentral.State.CONNECTED
            phase == "negotiating" || phase == "connecting" -> BleCentral.State.CONNECTING
            else -> BleCentral.State.SEARCHING
        }
        if (state != next) { state = next; events.onState(next) }
    }

    private fun setPhase(p: String) { phase = p; publishState() }

    private fun setTransport(t: String) { transport = t; publishState() }

    private fun log(line: String) = events.log(line)

    private fun stopLocked() {
        running = false
        isRunning = false
        token += 1
        reconnect?.cancel(false); reconnect = null
        watchdog?.cancel(false); watchdog = null
        deadline?.cancel(false); deadline = null
        val sock = socket
        val c = carrier
        val s = session
        socket = null; socketOpen = false; connecting = false; peerReady = false
        carrier = null
        session = null
        deliveredPath = null
        pathPolicy.reset()
        earlyWs.clear(); earlyDc.clear()
        silenceSince = 0
        rtcState = "idle"
        lastError = null
        phase = "off"
        transport = "none"
        val wasUp = s?.isUp == true
        runCatching { s?.close("stopped") }
        runCatching { c?.close() }
        runCatching { sock?.close(1000, "stopped") }
        publishState()
        if (wasUp) events.onDown()
    }

    private fun startLocked() {
        val cfg = config()
        if (cfg == null || !usable(cfg) || peerKey() == null) {
            running = false
            isRunning = false
            phase = "off"
            transport = "none"
            publishState()
            return
        }
        if (ticker == null) {
            ticker = scheduler.scheduleWithFixedDelay({ tick() }, TICK_MS, TICK_MS, TimeUnit.MILLISECONDS)
        }
        running = true
        isRunning = true
        token += 1
        attempts = 0
        lastError = null
        peerReady = false
        connecting = false
        socketOpen = false
        silenceSince = 0
        val t = token
        setPhase("connecting")
        log("remote: connecting to ${cfg.relay}")
        connect(t)
    }

    private fun connect(expected: Int) {
        if (!isCurrent(expected)) return
        scheduler.execute {
            if (!isCurrent(expected)) return@execute
            val cfg = config()
            if (cfg == null || !usable(cfg) || peerKey() == null) { stopLocked(); return@execute }
            if (!networkUp) { scheduleReconnect(expected, "No network"); return@execute }
            try {
                val join = api.join(cfg.relay, cfg.room, cfg.secret, "client")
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
                    if (socket !== webSocket) {
                        runCatching { webSocket.close(1000, "replaced") }
                        return@execute
                    }
                    socketOpen = true
                    connecting = false
                    log("remote: WebSocket open, waiting for the Android phone")
                    if (phase != "linked") setPhase("waiting")
                    armWatchdog(expected)
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                scheduler.execute { handleText(expected, webSocket, text) }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                scheduler.execute {
                    if (!isCurrent(expected) || socket !== webSocket) return@execute
                    deliverWs(bytes.toByteArray())
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                runCatching { webSocket.close(1000, null) }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                scheduler.execute { if (isCurrent(expected)) socketLost(expected, webSocket, "connection closed ($code)") }
            }

            override fun onFailure(webSocket: WebSocket, error: Throwable, response: Response?) {
                val detail = response?.let { "HTTP ${it.code}" } ?: error.message ?: error.javaClass.simpleName
                scheduler.execute { if (isCurrent(expected)) socketLost(expected, webSocket, detail) }
            }
        }
        if (!running || token != expected) return
        if (socket != null) return
        connecting = true
        socket = socketClient.newWebSocket(request, listener)
    }

    private fun handleText(expected: Int, webSocket: WebSocket, text: String) {
        if (!isCurrent(expected) || socket !== webSocket) return
        when (val event = RemoteEvent.parse(text)) {
            is RemoteEvent.Peer -> when (event.state) {
                "joined" -> peerJoined(expected)
                "left" -> peerLeft(expected)
                else -> Unit
            }
            is RemoteEvent.Opaque -> {
                // WebRTC signaling (SDP, ICE) and the gateway's one path decision, relayed verbatim.
                val signal = RtcSignal.parse(event.text) ?: return
                if (signal.kind == RtcSignal.Kind.USE) signal.path?.let { decide(expected, it) }
                else carrier?.accept(signal)
            }
            else -> Unit
        }
    }

    private fun armWatchdog(expected: Int) {
        watchdog?.cancel(false)
        watchdog = scheduler.schedule({
            if (!isCurrent(expected)) return@schedule
            if (socket == null || !socketOpen || peerReady) return@schedule
            log("remote: no peer yet, reconnecting")
            reconnectNow(expected, "peer timeout")
        }, WATCHDOG_MS, TimeUnit.MILLISECONDS)
    }

    private fun peerJoined(expected: Int) {
        if (!isCurrent(expected)) return
        watchdog?.cancel(false); watchdog = null
        peerReady = true
        endSessionLocked("new peer", notify = true)
        beginSession(expected)
    }

    private fun peerLeft(expected: Int) {
        if (!isCurrent(expected)) return
        peerReady = false
        endSessionLocked("remote peer left", notify = true)
        if (running) {
            setPhase("waiting")
            armWatchdog(expected)
        }
    }

    /**
     * One session starts: fetch TURN credentials (protocol/REMOTE.md §2) and create the client's carrier with the
     * offer unanswered; the gateway's offer arrives on the WebSocket and is answered there. The path decision is
     * the gateway's (`use`), with the 4,000 ms deadline on this side as well.
     */
    private fun beginSession(expected: Int) {
        pathPolicy.onPeerJoined(now())
        deliveredPath = null
        earlyWs.clear(); earlyDc.clear()
        rtcState = "starting"
        setPhase("negotiating")
        val factory = carriers
        if (factory == null) {
            log("remote: no WebRTC carrier in this build; using the relay")
            pathPolicy.noCarrier()
            deliverPath(expected)
            return
        }
        val cfg = config() ?: run { pathPolicy.noCarrier(); deliverPath(expected); return }
        val ice = turnServers(cfg)
        var created: RemoteCarrier? = null
        val made = factory.create(
            CarrierCallbacks(
                sendSignal = { text -> sendText(expected, text) },
                onOpen = {
                    scheduler.execute {
                        if (!isCurrent(expected) || carrier !== created) return@execute
                        pathPolicy.onDataChannelOpen(now())
                        log("remote: data channel open, waiting for the gateway's decision")
                    }
                },
                onMessage = { bytes ->
                    scheduler.execute {
                        if (!isCurrent(expected) || carrier !== created) return@execute
                        when {
                            deliveredPath == RtcPathPolicy.Path.DATACHANNEL -> session?.received(bytes)
                            // The gateway's HELLO can cross the channel before this side delivered its session
                            // (the `use` decision travels on the WebSocket, a different pipe): keep it.
                            deliveredPath == null -> if (earlyDc.size < MAX_EARLY) earlyDc.add(bytes)
                            else -> Unit
                        }
                    }
                },
                onClosed = { why ->
                    scheduler.execute { if (isCurrent(expected) && carrier === created) carrierLost(why) }
                },
                onFailed = { why ->
                    scheduler.execute {
                        if (!isCurrent(expected) || carrier !== created) return@execute
                        carrierLost("WebRTC failed: $why")
                    }
                },
                onState = { s ->
                    rtcState = s
                    log("remote: $s")
                },
            ),
        )
        if (made == null) {
            log("remote: the WebRTC stack is unavailable; using the relay")
            pathPolicy.noCarrier()
            deliverPath(expected)
            return
        }
        created = made
        carrier = made
        made.start(ice, offer = false)
        deadline?.cancel(false)
        deadline = scheduler.schedule({
            if (!isCurrent(expected)) return@schedule
            onPathDeadline(expected)
        }, PATH_DEADLINE_MS, TimeUnit.MILLISECONDS)
    }

    private fun onPathDeadline(expected: Int) {
        if (!isCurrent(expected)) return
        if (deliveredPath == null && pathPolicy.path(now()) == RtcPathPolicy.Path.PENDING) {
            log("remote: the gateway did not decide in $PATH_DEADLINE_MS ms; using the relay")
            pathPolicy.onDataChannelFailed(now())
        }
        if (deliveredPath == null) deliverPath(expected)
    }

    /** The gateway's `use` decision: the session's records move to that carrier (once). */
    private fun decide(expected: Int, path: RtcSignal.Path) {
        if (deliveredPath != null) return
        pathPolicy.onDecision(path, now())
        deliverPath(expected)
    }

    private fun deliverPath(expected: Int) {
        if (!isCurrent(expected)) return
        deadline?.cancel(false); deadline = null
        val chosen = pathPolicy.path(now())
        if (chosen == RtcPathPolicy.Path.PENDING) return
        val carrierNow = carrier
        val sock = socket
        if (chosen == RtcPathPolicy.Path.DATACHANNEL && carrierNow != null && sock != null) {
            log("remote: session over the WebRTC data channel")
            openSession(expected, DcPipe(carrierNow), RtcPathPolicy.Path.DATACHANNEL)
            return
        }
        if (sock == null || !socketOpen) return   // no socket to open a session on: the reconnect loop brings one
        log("remote: session over the WebSocket relay")
        // The relay carries this session: the data channel is not used (if the gateway still opens it, a `use dc`
        // that comes later is ignored, and a channel lost on its side falls back to a new announcement).
        if (carrierNow != null) {
            carrier = null
            runCatching { carrierNow.close() }
        }
        openSession(expected, WsPipe(sock), RtcPathPolicy.Path.WEBSOCKET)
    }

    private fun openSession(expected: Int, pipe: Pipe, path: RtcPathPolicy.Path) {
        val peer = peerKey() ?: return
        if (!isCurrent(expected)) { runCatching { pipe.close() }; return }
        deliveredPath = path
        val s = CentralSession(clientKey(), peer, pairingToken(), pipe, sessionListener, now = { now() })
        session = s
        silenceSince = 0
        lastPingAt = now()
        s.start()
        // The gateway's HELLO may already have arrived on this pipe: hand it over after our own HELLO is queued.
        val early = if (path == RtcPathPolicy.Path.DATACHANNEL) earlyDc else earlyWs
        if (early.isNotEmpty()) {
            val waiting = early.toList()
            early.clear()
            for (bytes in waiting) s.received(bytes)
        }
    }

    // ------------------------------------------------------------------ session events

    private val sessionListener = object : SessionListener {
        override fun onUp(s: CentralSession) {
            scheduler.execute {
                if (session !== s) return@execute
                sessionUp(s)
            }
        }

        override fun onMessage(s: CentralSession, m: Message) {
            scheduler.execute {
                if (session !== s || !s.isUp) return@execute
                events.onMessage(m)
            }
        }

        override fun onAudio(s: CentralSession, f: AudioFrame) {
            // Audio is on the timing path: no hop to the link thread (the session called us outside its lock).
            if (session !== s) return
            events.onAudio(f)
        }

        override fun onRejected(s: CentralSession, reason: Int) {
            scheduler.execute {
                if (session !== s) return@execute
                rejected(reason)
            }
        }

        override fun onFailed(s: CentralSession, reason: String) {
            scheduler.execute {
                if (session !== s) return@execute
                sessionFailed(s, reason)
            }
        }
    }

    private fun sessionUp(s: CentralSession) {
        if (session !== s) return
        // The pairing token is used once: the phone marked it used with this HELLO; later sessions resume.
        if (pairingToken() != null) pairingDone()
        attempts = 0
        lastError = null
        silenceSince = 0
        lastPingAt = now()
        val used = if (deliveredPath == RtcPathPolicy.Path.DATACHANNEL) "webrtc" else "ws"
        transport = used
        phase = "linked"
        publishState()
        log("remote: session up over $used")
        events.onUp(used)
    }

    private fun rejected(reason: Int) {
        log("remote: rejected by the Android phone: $reason")
        val pairing = pairingToken() != null
        endSessionLocked("rejected $reason", notify = true)
        transport = "none"
        when (val r = policy.rejected(reason, pairing)) {
            ClientLinkPolicy.Reject.PairingExpired -> pairingExpired()
            is ClientLinkPolicy.Reject.Wait -> {
                r.problem?.let { events.onProblem(it) }
                log(if (reason == 4) "remote: the Android phone is busy" else "remote: the phone does not know this phone yet")
                // The gateway closed its Transport on the REJECT: a fresh WebSocket makes it see `peer joined`.
                dropSocket(token, "rejected $reason")
            }
            ClientLinkPolicy.Reject.Fail -> dropSocket(token, "rejected $reason")
        }
    }

    /** Closes the current WebSocket: the reconnect back-off takes a fresh ticket and the gateway sees a new peer. */
    private fun dropSocket(expected: Int, why: String) {
        if (!isCurrent(expected)) return
        watchdog?.cancel(false); watchdog = null
        val sock = socket
        socket = null; socketOpen = false; connecting = false; peerReady = false
        runCatching { sock?.cancel() }
        endSessionLocked(why, notify = true)
        transport = "none"
        if (running) scheduleReconnect(expected, why) else publishState()
    }

    private fun pairingExpired() {
        events.onProblem("pairing_expired")
        log("remote: the pairing code expired")
        endSessionLocked("pairing rejected", notify = true)
        transport = "none"
        val old = socket
        socket = null; socketOpen = false; connecting = false; peerReady = false
        runCatching { old?.close(1000, "pairing expired") }
        watchdog?.cancel(false); watchdog = null
        reconnect?.cancel(false); reconnect = null
        running = false; isRunning = false
        token += 1
        phase = "off"
        publishState()
    }

    private fun sessionFailed(s: CentralSession, reason: String) {
        log("remote: session failed: $reason")
        val wasDataChannel = deliveredPath == RtcPathPolicy.Path.DATACHANNEL
        endSessionLocked(reason, notify = true)
        transport = "none"
        if (wasDataChannel) {
            // Protocol/REMOTE.md §6.2 rule 5: the channel went away, so this Tether session ends and a new HELLO
            // follows on the relay, which is always still open.
            pathPolicy.onDataChannelFailed(now())
            val sock = socket
            if (running && sock != null && socketOpen) {
                earlyDc.clear()
                log("remote: continuing on the WebSocket relay")
                openSession(token, WsPipe(sock), RtcPathPolicy.Path.WEBSOCKET)
            } else if (running) {
                reconnectNow(token, "webrtc lost")
            } else {
                publishState()
            }
            return
        }
        // The relay itself failed (framing, handshake, stall): a fresh WebSocket carries the next session.
        if (running) reconnectNow(token, reason) else publishState()
    }

    private fun carrierLost(why: String) {
        log("remote: $why")
        pathPolicy.onDataChannelFailed(now())
        val c = carrier
        carrier = null
        runCatching { c?.close() }
        when {
            deliveredPath == RtcPathPolicy.Path.DATACHANNEL -> {
                // The data channel went away: end this Tether session and start a new HELLO on the relay.
                endSessionLocked("webrtc lost", notify = true)
                transport = "none"
                val sock = socket
                if (running && sock != null && socketOpen) {
                    earlyDc.clear()
                    log("remote: continuing on the WebSocket relay")
                    openSession(token, WsPipe(sock), RtcPathPolicy.Path.WEBSOCKET)
                } else if (running) {
                    reconnectNow(token, "webrtc lost")
                } else {
                    publishState()
                }
            }
            deliveredPath == null -> {
                // Still negotiating: the deadline sends the session to the relay (path is not decided yet).
                if (isRunning) deliverPath(token)
            }
            else -> Unit   // the relay already carries the session: nothing changes
        }
    }

    private fun deliverWs(bytes: ByteArray) {
        when {
            deliveredPath == RtcPathPolicy.Path.WEBSOCKET -> session?.received(bytes)
            deliveredPath == null -> if (earlyWs.size < MAX_EARLY) earlyWs.add(bytes)
            else -> Unit
        }
    }

    private fun socketLost(expected: Int, webSocket: WebSocket, reason: String) {
        if (!isCurrent(expected) || socket !== webSocket) return
        log("remote: $reason")
        dropSocket(expected, reason)
    }

    private fun reconnectNow(expected: Int, why: String) {
        if (!isCurrent(expected)) return
        reconnect?.cancel(false); reconnect = null
        watchdog?.cancel(false); watchdog = null
        attempts = 0
        val sock = socket
        socket = null; socketOpen = false; connecting = false; peerReady = false
        runCatching { sock?.cancel() }
        endSessionLocked(why, notify = true)
        transport = "none"
        if (!running) { publishState(); return }
        phase = "connecting"
        publishState()
        log("remote: reconnecting now ($why)")
        connect(expected)
    }

    private fun scheduleReconnect(expected: Int, why: String) {
        if (!isCurrent(expected)) return
        lastError = why
        phase = "reconnecting"
        publishState()
        attempts += 1
        val delays = longArrayOf(1_000, 2_000, 5_000, 10_000, 30_000)
        val base = delays[(attempts - 1).coerceIn(0, delays.lastIndex)]
        val jitter = (random.nextDouble() * 500).toLong()
        reconnect?.cancel(false)
        reconnect = scheduler.schedule({
            reconnect = null
            connect(expected)
        }, base + jitter, TimeUnit.MILLISECONDS)
        log("remote: reconnecting in ${(base + jitter) / 1000.0} s ($why)")
    }

    /** Ends the current session, its carrier and the path decision; the WebSocket stays. */
    private fun endSessionLocked(reason: String, notify: Boolean) {
        deadline?.cancel(false); deadline = null
        watchdog?.cancel(false); watchdog = null
        val c = carrier
        carrier = null
        val s = session
        session = null
        deliveredPath = null
        pathPolicy.reset()
        earlyWs.clear(); earlyDc.clear()
        rtcState = "idle"
        silenceSince = 0
        // No session, no carrier: whatever the next state is (waiting, negotiating, off), it is not linked.
        transport = "none"
        val wasUp = s?.isUp == true
        runCatching { c?.close() }
        runCatching { s?.close(reason) }
        if (notify && wasUp) events.onDown()
    }

    private fun turnServers(cfg: RemoteSettings.Config): List<IceServerConfig> = try {
        TurnConfig.parse(api.turn(cfg.relay, cfg.room, cfg.secret))
    } catch (e: Exception) {
        log("remote: TURN credentials unavailable (${e.message})")
        emptyList()
    }

    private fun sendText(expected: Int, text: String): Boolean {
        if (!isCurrent(expected) || !socketOpen) return false
        val sock = socket ?: return false
        return runCatching { sock.send(text) }.getOrDefault(false)
    }

    // ------------------------------------------------------------------ keep-alive (link thread)

    private fun tick() {
        try {
            if (!running) return
            val s = session ?: run {
                if (socket == null && !connecting && reconnect == null) connect(token)
                return
            }
            val t = now()
            if (s.stalledMs(t) > ClientLinkPolicy.STALL_MS) { sessionFailed(s, "stream stalled mid-record"); return }
            if (!s.isUp) return
            if (t - s.lastRx > ClientLinkPolicy.SILENCE_MS) {
                // Ping first, then judge: a CPU that slept through our timers is not a dead link.
                if (silenceSince == 0L) { silenceSince = t; s.ping() }
                else if (t - silenceSince > ClientLinkPolicy.SILENCE_GRACE_MS) {
                    sessionFailed(s, "no answer for ${(t - s.lastRx) / 1000} s"); return
                }
            } else {
                silenceSince = 0
            }
            if (t - lastPingAt >= ClientLinkPolicy.PING_MS) { lastPingAt = t; s.ping() }
        } catch (t: Throwable) {
            log("remote: tick failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    // ------------------------------------------------------------------ carriers

    /** The WebSocket relay pipe: one binary WebSocket frame is one Tether record. */
    private inner class WsPipe(private val sock: WebSocket) : Pipe {
        override val label = "ws"
        @Volatile private var closed = false
        override val backlog: Int get() = sock.queueSize().coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

        override fun write(bytes: ByteArray) {
            if (closed) return
            if (!sock.send(bytes.toByteString())) {
                // The queue refused the record: the session ends and the reconnect loop takes over.
                scheduler.execute {
                    val s = session
                    if (s != null && socket === sock) sessionFailed(s, "relay send refused")
                }
            }
        }

        override fun close() { closed = true }
    }

    /** The WebRTC data channel pipe: one binary data channel message is one Tether record. */
    private inner class DcPipe(private val c: RemoteCarrier) : Pipe {
        override val label = "webrtc"
        @Volatile private var closed = false
        override val backlog: Int get() = 0

        override fun write(bytes: ByteArray) {
            if (closed) return
            if (!c.send(bytes)) {
                scheduler.execute { if (carrier === c) carrierLost("the data channel refused a record") }
            }
        }

        override fun close() { closed = true }
    }

    companion object {
        /** How long the gateway has to decide the carrier before this side uses the relay (protocol/REMOTE.md §6.2). */
        const val PATH_DEADLINE_MS = 4_000L
        /** A WebSocket with no peer for this long is replaced (the gateway may have gone away silently). */
        const val WATCHDOG_MS = 20_000L
        /** The keep-alive tick: a stall check, a silence check and the 25 s ping. */
        private const val TICK_MS = 5_000L
        /** Records kept from a carrier before its session is delivered. */
        private const val MAX_EARLY = 64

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
            Thread(r, "tether-client-remote").apply { isDaemon = true }
        }
    }
}
