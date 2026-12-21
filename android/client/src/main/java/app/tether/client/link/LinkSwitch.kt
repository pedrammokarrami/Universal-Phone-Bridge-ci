package app.tether.client.link

import app.tether.core.AudioFrame
import app.tether.core.Message
import app.tether.core.remote.Carrier
import app.tether.core.remote.TransportPolicy
import org.json.JSONObject
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * One carrier of the client's link (the local Bluetooth LE link or the remote link) as the single link drives it:
 * the switch reads its state, sends through the active one, and the carrier reports its own events to the switch.
 */
interface LinkCarrier {
    val state: BleCentral.State
    val isUp: Boolean
    val isRunning: Boolean
    val transport: String
    val roundTripMs: Int?
    fun start()
    fun stop()
    fun restart()
    fun appActive()
    fun networkChanged(available: Boolean) {}
    fun ping()
    fun send(t: String, b: JSONObject = JSONObject(), expectReply: Boolean = false): Int
    fun sendAudio(f: AudioFrame): Boolean
    fun sendMessage(m: Message): Boolean
}

/**
 * The switching core of the client's single link (protocol/TRANSPORT.md "Priority", protocol/REMOTE.md §5).
 *
 * Local Bluetooth is always preferred: the remote link starts once no local link has been present for 10 s
 * ([TransportPolicy]), never ends during a call, and closes once the local link is back. Exactly one carrier is
 * active at a time: every switch emits one down and then one up to [events], records from a carrier that is not
 * active are dropped, and [send]/[sendAudio]/[sendMessage] always go to the active carrier's own session.
 *
 * [ClientLink] wires the real [BleCentral] and [RemoteClient] to this; `TransportSwitchIntegrationTest` drives
 * the same code with two real Tether sessions over in-memory wires (real handshake, real sealed records).
 */
class LinkSwitch(
    private val local: LinkCarrier,
    private val remote: LinkCarrier,
    private val events: LinkEvents,
    private val isPaired: () -> Boolean,
    private val configured: () -> Boolean,
    private val clearPairing: () -> Unit = {},
    private val pairingTokenUsed: () -> Unit = {},
    private val callsActive: () -> Boolean = { false },
    private val scheduler: ScheduledExecutorService,
    private val now: () -> Long = { System.currentTimeMillis() },
    private val scheduleTicks: Boolean = true,
) {
    enum class Side { NONE, LOCAL, REMOTE }

    private val lock = Any()
    private var policy = TransportPolicy()
    @Volatile var active: Side = Side.NONE; private set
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

    val isConnected get() = connected
    val roundTripMs: Int? get() = when (active) {
        Side.LOCAL -> local.roundTripMs
        Side.REMOTE -> remote.roundTripMs
        else -> null
    }
    /** What the client's UI shows: one state for both links. */
    val state: BleCentral.State get() = published ?: BleCentral.State.UNPAIRED

    // ------------------------------------------------------------------ carrier events (link thread)

    fun onStateChanged() {
        synchronized(lock) { publish() }
    }

    fun onLocalUp(transport: String) {
        synchronized(lock) {
            localUp = true
            localTransport = transport
            policy.onLocal(true, now())
            pairingTokenUsed()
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

    fun onLocalDown() {
        synchronized(lock) {
            localUp = false
            localTransport = "none"
            policy.onLocal(false, now())
            if (active == Side.LOCAL) switchTo(Side.NONE)
            publish()
        }
    }

    fun onLocalMessage(m: Message) {
        if (active == Side.LOCAL) { noteTraffic(); events.onMessage(m) }
    }

    fun onLocalAudio(f: AudioFrame) {
        if (active == Side.LOCAL) events.onAudio(f)
    }

    fun onRemoteUp(transport: String) {
        synchronized(lock) {
            remoteUp = true
            remoteTransport = transport
            pairingTokenUsed()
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

    fun onRemoteDown() {
        synchronized(lock) {
            remoteUp = false
            remoteTransport = "none"
            if (active == Side.REMOTE) switchTo(if (localUp) Side.LOCAL else Side.NONE)
            publish()
        }
    }

    fun onRemoteMessage(m: Message) {
        if (active == Side.REMOTE) { noteTraffic(); events.onMessage(m) }
    }

    fun onRemoteAudio(f: AudioFrame) {
        if (active == Side.REMOTE) events.onAudio(f)
    }

    /** A problem from either carrier: an expired pairing forgets the half-made pairing (room included). */
    fun problem(kind: String) {
        synchronized(lock) {
            if (kind == "pairing_expired") {
                clearPairing()
                localUp = false
                localTransport = "none"
                policy.onLocal(false, now())
                switchTo(Side.NONE)
            }
            events.onProblem(kind)
            publish()
        }
    }

    fun log(line: String) = events.log(line)

    // ------------------------------------------------------------------ public API (any thread)

    fun start() {
        synchronized(lock) {
            stopped = false
            ensureTicker()
        }
        tick()
    }

    fun stop() {
        synchronized(lock) {
            stopped = true
            ticker?.cancel(false); ticker = null
            switchTo(Side.NONE)
            publish()
        }
        remote.stop()
        local.stop()
    }

    /** A remote pairing was stored: forget the policy's history and start over from "no local link". */
    fun resetPolicyAndStart() {
        synchronized(lock) {
            policy = TransportPolicy()
            policy.onLocal(up = false, nowMs = now())
            policy.onRemoteAvailable(true)
            stopped = false
            ensureTicker()
        }
    }

    /** Forget the paired phone: no carrier stays active and the policy starts clean. */
    fun unpair() {
        synchronized(lock) {
            stopped = true
            ticker?.cancel(false); ticker = null
            policy = TransportPolicy()
            localUp = false
            localTransport = "none"
            switchTo(Side.NONE)
            publish()
        }
        remote.stop()
        local.stop()
    }

    fun appActive() {
        local.appActive()
        tick()
        remote.appActive()
    }

    fun networkChanged(available: Boolean) {
        networkUp = available
        tick()
        remote.networkChanged(available)
    }

    fun ping() {
        when (active) {
            Side.LOCAL -> local.ping()
            Side.REMOTE -> remote.ping()
            else -> Unit
        }
    }

    fun send(t: String, b: JSONObject = JSONObject(), expectReply: Boolean = false): Int {
        noteTraffic()
        return when (active) {
            Side.LOCAL -> local.send(t, b, expectReply)
            Side.REMOTE -> remote.send(t, b, expectReply)
            else -> 0
        }
    }

    fun sendAudio(f: AudioFrame): Boolean = when (active) {
        Side.LOCAL -> local.sendAudio(f)
        Side.REMOTE -> remote.sendAudio(f)
        else -> false
    }

    fun sendMessage(m: Message): Boolean = when (active) {
        Side.LOCAL -> local.sendMessage(m)
        Side.REMOTE -> remote.sendMessage(m)
        else -> false
    }

    // ------------------------------------------------------------------ policy

    /** One policy tick (every 2 s in production; the integration test calls it after moving its clock). */
    fun tick() {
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
            val hasRoom = configured()
            policy.onLocal(localUp, t)
            policy.onCall(callsActive())
            policy.onRemote(remoteUp || remote.isRunning)
            policy.onRemoteAvailable(hasRoom && networkUp)
            if (!isPaired()) {
                if (remote.isRunning) remote.stop()
                publish()
                return
            }
            if (hasRoom && policy.desired(t) == Carrier.REMOTE && !remote.isRunning) {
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
            if (!hasRoom && remote.isRunning) remote.stop()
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

    private fun noteTraffic() {
        lastTrafficAt = now()
    }

    private fun noteTrafficLocked() {
        lastTrafficAt = now()
    }

    /** Starts the local-first ticker once (a stopped link has none: the scheduler keeps running for the remote). */
    private fun ensureTicker() {
        if (!scheduleTicks) return
        if (ticker == null) {
            ticker = scheduler.scheduleWithFixedDelay({ tick() }, TICK_MS, TICK_MS, TimeUnit.MILLISECONDS)
        }
    }

    /** One state for the UI: connected wherever the session is, connecting while either link sets up, else searching. */
    private fun publish() {
        val l = local.state
        val r = remote.state
        val next = when {
            active == Side.LOCAL || active == Side.REMOTE -> BleCentral.State.CONNECTED
            !isPaired() -> if (l == BleCentral.State.OFF) BleCentral.State.OFF else BleCentral.State.UNPAIRED
            l == BleCentral.State.CONNECTING || l == BleCentral.State.HANDSHAKING -> l
            r == BleCentral.State.CONNECTING -> BleCentral.State.CONNECTING
            l == BleCentral.State.OFF && !configured() -> BleCentral.State.OFF
            else -> BleCentral.State.SEARCHING
        }
        if (published != next) {
            published = next
            events.onState(next)
        }
    }

    companion object {
        /** How often the local-first policy is checked (protocol/TRANSPORT.md: 10 s without local, 60 s quiet). */
        const val TICK_MS = 2_000L
    }
}
