package app.tether.client.link

import android.content.Context
import app.tether.core.AudioFrame
import app.tether.core.Message
import app.tether.core.PairingCode
import app.tether.core.remote.Carrier
import app.tether.core.remote.RemotePairing
import app.tether.core.remote.TransportPolicy
import app.tether.remote.CarrierFactory
import app.tether.remote.RemoteApi
import app.tether.remote.RemoteSettings
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * The Android client's link: the local Bluetooth LE link ([ble]) and the remote link over the internet ([remote]).
 *
 * Local is always preferred (protocol/TRANSPORT.md "Priority", the iPhone's rules in [TransportPolicy]): remote starts
 * once no local link has been present for 10 s, never ends during a call, and closes once the local link is back.
 * Both links run the same Tether session ([CentralSession]) over their own pipe: the app sees one link, one transport
 * and one state, so SMS, calls, call audio and extensions work the same over either carrier.
 *
 * A pairing QR code that carries the remote items (`relay`, `room`, `secret`, protocol/REMOTE.md §1) also stores the
 * room and starts the remote link at once; a local pairing (no remote items) clears any earlier room.
 */
class ClientLink(
    ctx: Context,
    private val identity: Identity,
    private val settings: RemoteSettings,
    private val events: LinkEvents,
    private val api: RemoteApi = RemoteApi(),
    private val carriers: CarrierFactory? = null,
    private val bleAllowed: () -> Boolean = { true },
    private val callsActive: () -> Boolean = { false },
    private val scheduler: ScheduledExecutorService = defaultScheduler(),
    private val now: () -> Long = { System.currentTimeMillis() },
) {
    private enum class Side { NONE, LOCAL, REMOTE }

    private val lock = Any()
    private var policy = TransportPolicy()
    @Volatile private var active = Side.NONE
    @Volatile private var connected = false
    private var localUp = false
    private var localTransport = "none"
    private var remoteUp = false
    private var remoteTransport = "none"
    @Volatile private var networkUp = true
    @Volatile private var lastTrafficAt = 0L
    private var published: BleCentral.State? = null
    private var ticker: ScheduledFuture<*>? = null
    private var stopped = false

    /** Runs the local link; the remote link is told to reconnect to the room when it is the one in use. */
    private val localEvents: LinkEvents = object : LinkEvents {
        override fun onState(s: BleCentral.State) { synchronized(lock) { publish() } }

        override fun onUp(transport: String) {
            synchronized(lock) {
                localUp = true
                localTransport = transport
                if (identity.pendingToken != null) identity.pendingToken = null
                noteTrafficLocked()
                if (active == Side.NONE) {
                    switchTo(Side.LOCAL)
                } else if (active == Side.REMOTE) {
                    // Local is preferred: it replaces the remote session at once, unless a call is on the remote link.
                    if (!callsActive()) {
                        switchTo(Side.LOCAL)
                        remote.stop()
                    }
                }
                publish()
            }
        }

        override fun onDown() {
            synchronized(lock) {
                localUp = false
                localTransport = "none"
                if (active == Side.LOCAL) switchTo(Side.NONE)
                publish()
            }
        }

        override fun onMessage(m: Message) {
            if (active == Side.LOCAL) { noteTraffic(); events.onMessage(m) }
        }

        override fun onAudio(f: AudioFrame) {
            if (active == Side.LOCAL) events.onAudio(f)
        }

        override fun onProblem(kind: String) { synchronized(lock) { problem(kind) } }

        override fun log(line: String) { events.log(line) }
    }

    private val remoteEvents: RemoteClient.RemoteEvents = object : RemoteClient.RemoteEvents {
        override fun onState(state: BleCentral.State) { synchronized(lock) { publish() } }

        override fun onUp(transport: String) {
            synchronized(lock) {
                remoteUp = true
                remoteTransport = transport
                if (identity.pendingToken != null) identity.pendingToken = null
                noteTrafficLocked()
                when {
                    active == Side.LOCAL -> {
                        // Local is up and active: the remote session is not used (a call keeps the local link).
                        remote.stop()
                    }
                    active == Side.NONE -> switchTo(Side.REMOTE)
                    else -> Unit
                }
                publish()
            }
        }

        override fun onDown() {
            synchronized(lock) {
                remoteUp = false
                remoteTransport = "none"
                if (active == Side.REMOTE) switchTo(if (localUp) Side.LOCAL else Side.NONE)
                publish()
            }
        }

        override fun onMessage(m: Message) {
            if (active == Side.REMOTE) { noteTraffic(); events.onMessage(m) }
        }

        override fun onAudio(f: AudioFrame) {
            if (active == Side.REMOTE) events.onAudio(f)
        }

        override fun onProblem(kind: String) { synchronized(lock) { problem(kind) } }

        override fun log(line: String) { events.log(line) }
    }

    val ble: BleCentral = BleCentral(ctx, identity, localEvents)

    val remote: RemoteClient = RemoteClient(
        config = { settings.load() },
        clientKey = { identity.keyPair },
        peerKey = { identity.peerKey },
        pairingToken = { identity.pendingToken },
        pairingDone = { identity.pendingToken = null },
        expiryChanged = { settings.updateExpiry(it) },
        events = remoteEvents,
        api = api,
        carriers = carriers,
    )

    val isConnected get() = connected
    val isPaired get() = identity.isPaired
    val roundTripMs: Int? get() = when (active) {
        Side.LOCAL -> ble.roundTripMs
        Side.REMOTE -> remote.roundTripMs
        else -> null
    }
    /** What the client's UI shows: one state for both links. */
    val state: BleCentral.State get() = published ?: BleCentral.State.UNPAIRED

    // ------------------------------------------------------------------ public API (any thread)

    fun start() {
        if (bleAllowed()) ble.start()
        synchronized(lock) {
            stopped = false
            ensureTicker()
        }
        scheduler.execute { tickLocked() }
    }

    fun stop() {
        synchronized(lock) {
            stopped = true
            ticker?.cancel(false); ticker = null
            switchTo(Side.NONE)
            remote.stop()
            publish()
        }
    }

    fun appActive() {
        if (bleAllowed()) ble.appActive()
        scheduler.execute { tickLocked() }
        remote.appActive()
    }

    fun networkChanged(available: Boolean) {
        networkUp = available
        scheduler.execute { tickLocked() }
        remote.networkChanged(available)
    }

    fun setHighPriority(on: Boolean) = ble.setHighPriority(on)

    fun ping() {
        when (active) {
            Side.LOCAL -> ble.ping()
            Side.REMOTE -> remote.ping()
            else -> Unit
        }
    }

    fun send(t: String, b: JSONObject = JSONObject(), expectReply: Boolean = false): Int {
        noteTraffic()
        return when (active) {
            Side.LOCAL -> ble.send(t, b, expectReply)
            Side.REMOTE -> remote.send(t, b, expectReply)
            else -> 0
        }
    }

    fun sendAudio(f: AudioFrame): Boolean = when (active) {
        Side.LOCAL -> ble.sendAudio(f)
        Side.REMOTE -> remote.sendAudio(f)
        else -> false
    }

    fun sendMessage(m: Message): Boolean = when (active) {
        Side.LOCAL -> ble.sendMessage(m)
        Side.REMOTE -> remote.sendMessage(m)
        else -> false
    }

    /**
     * Pairs with the phone. With [remote] (the QR code carried `relay`, `room` and `secret`), the room is stored and
     * the remote link starts at once (the QR code was scanned away from Bluetooth); a local pairing clears any room.
     */
    fun pair(code: PairingCode, remote: RemotePairing? = null) {
        val remoteRoom = remote
        val relay = remoteRoom?.let { r ->
            RemotePairing.normalizeRelay(r.relay)?.takeIf { RemotePairing.validRoom(r.room) && RemotePairing.validSecret(r.secret) }
        }
        if (remoteRoom != null && relay != null) {
            settings.save(RemoteSettings.Config(relay, remoteRoom.room, remoteRoom.secret, 0))
            identity.pendingToken = code.token
            identity.peerKey = code.peripheralKey
            identity.peerName = code.deviceName
            // The room is the remote pairing: start it now, whatever the local link has been doing.
            scheduler.execute {
                synchronized(lock) {
                    policy = TransportPolicy()
                    policy.onLocal(up = false, nowMs = now())
                    policy.onRemoteAvailable(true)
                    stopped = false
                    ensureTicker()
                }
                this.remote.restart()
            }
            if (bleAllowed()) ble.pair(code)
        } else {
            settings.clear()
            identity.pendingToken = null
            this.remote.stop()
            if (bleAllowed()) {
                ble.pair(code)
            } else {
                // No Bluetooth permission: the pairing still records the phone (remote-only use is possible later).
                identity.peerKey = code.peripheralKey
                identity.peerName = code.deviceName
                identity.lastAddress = null
            }
        }
        synchronized(lock) { publish() }
    }

    fun unpair() {
        settings.clear()
        identity.pendingToken = null
        ble.unpair()
        // Forget the phone now, so the UI and the remote link never see a half-unpaired state: BleCentral clears
        // the same fields after it sends its UNPAIR message, which needs no key.
        identity.peerKey = null
        identity.peerName = null
        identity.lastAddress = null
        remote.stop()
        synchronized(lock) {
            stopped = true
            ticker?.cancel(false); ticker = null
            policy = TransportPolicy()
            localUp = false
            localTransport = "none"
            switchTo(Side.NONE)
            publish()
        }
    }

    /** Starts the local-first ticker once (a stopped link has none: the scheduler keeps running for the remote). */
    private fun ensureTicker() {
        if (ticker == null) {
            ticker = scheduler.scheduleWithFixedDelay({ tick() }, TICK_MS, TICK_MS, TimeUnit.MILLISECONDS)
        }
    }

    // ------------------------------------------------------------------ policy

    private fun tick() {
        try {
            tickLocked()
        } catch (t: Throwable) {
            events.log("link policy: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun tickLocked() {
        synchronized(lock) {
            if (stopped) return
            val t = now()
            if (lastTrafficAt > 0) policy.onTraffic(lastTrafficAt)
            val configured = settings.load() != null
            policy.onLocal(localUp, t)
            policy.onCall(callsActive())
            policy.onRemote(remoteUp || remote.isRunning)
            policy.onRemoteAvailable(configured && networkUp)
            if (!identity.isPaired) {
                if (remote.isRunning) remote.stop()
                publish()
                return
            }
            if (configured && policy.desired(t) == Carrier.REMOTE && !remote.isRunning) {
                events.log("link: local link is not available; starting the remote link")
                remote.start()
            }
            if (remote.isRunning && remoteUp) {
                if (active == Side.REMOTE && localUp && !callsActive()) {
                    // Local is back and holds no call on the remote link: local takes over now.
                    events.log("link: local link is back; replacing the remote session")
                    switchTo(Side.LOCAL)
                    remote.stop()
                } else if (!localUp && policy.shouldCloseRemote(t)) {
                    // Safety: a quiet remote link closes once the local link is back.
                    remote.stop()
                }
            }
            if (!configured && remote.isRunning) remote.stop()
            publish()
        }
    }

    private fun switchTo(side: Side) {
        val from = active
        if (from == side) return
        if (from != Side.NONE) {
            active = Side.NONE
            connected = false
            events.onDown()
        }
        if (side != Side.NONE) {
            active = side
            connected = true
            lastTrafficAt = now()
            events.onUp(if (side == Side.LOCAL) localTransport else remoteTransport)
        }
        publish()
    }

    private fun problem(kind: String) {
        if (kind == "pairing_expired") {
            // Pairing code expired or already used: forget the half-made pairing (remote room included).
            identity.peerKey = null
            identity.peerName = null
            identity.pendingToken = null
            settings.clear()
            localUp = false
            localTransport = "none"
            switchTo(Side.NONE)
        }
        events.onProblem(kind)
        publish()
    }

    private fun noteTraffic() {
        lastTrafficAt = now()
    }

    private fun noteTrafficLocked() {
        lastTrafficAt = now()
    }

    /** One state for the UI: connected wherever the session is, connecting while either link sets up, else searching. */
    private fun publish() {
        val l = ble.state
        val r = remote.state
        val next = when {
            active == Side.LOCAL || active == Side.REMOTE -> BleCentral.State.CONNECTED
            !identity.isPaired -> if (l == BleCentral.State.OFF) BleCentral.State.OFF else BleCentral.State.UNPAIRED
            l == BleCentral.State.CONNECTING || l == BleCentral.State.HANDSHAKING -> l
            r == BleCentral.State.CONNECTING -> BleCentral.State.CONNECTING
            l == BleCentral.State.OFF && settings.load() == null -> BleCentral.State.OFF
            else -> BleCentral.State.SEARCHING
        }
        if (published != next) {
            published = next
            events.onState(next)
        }
    }

    companion object {
        /** How often the local-first policy is checked (protocol/TRANSPORT.md: 10 s without local, 60 s quiet). */
        private const val TICK_MS = 2_000L

        fun defaultScheduler(): ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "tether-client-link").apply { isDaemon = true }
        }
    }
}
