package app.tether.client.link

import android.content.Context
import app.tether.core.AudioFrame
import app.tether.core.Message
import app.tether.core.PairingCode
import app.tether.core.remote.RemotePairing
import app.tether.core.remote.TransportPolicy
import app.tether.remote.CarrierFactory
import app.tether.remote.RemoteApi
import app.tether.remote.RemoteSettings
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService

/**
 * The Android client's link: the local Bluetooth LE link ([ble]) and the remote link over the internet ([remote]).
 *
 * Local is always preferred (protocol/TRANSPORT.md "Priority", the iPhone's rules in [TransportPolicy]): remote starts
 * once no local link has been present for 10 s, never ends during a call, and closes once the local link is back.
 * Both links run the same Tether session ([CentralSession]) over their own pipe: the app sees one link, one transport
 * and one state, so SMS, calls, call audio and extensions work the same over either carrier.
 *
 * The switching itself lives in [LinkSwitch], which routes events, sends and the policy tick for both carriers.
 * A pairing QR code that carries the remote items (`relay`, `room`, `secret`, protocol/REMOTE.md §1) also stores the
 * room and starts the remote link at once; a local pairing (no remote items) clears any earlier room.
 */
class ClientLink(
    ctx: Context,
    private val identity: Identity,
    private val settings: RemoteSettings,
    private val events: LinkEvents,
    api: RemoteApi = RemoteApi(),
    carriers: CarrierFactory? = null,
    private val bleAllowed: () -> Boolean = { true },
    callsActive: () -> Boolean = { false },
    private val scheduler: ScheduledExecutorService = defaultScheduler(),
    now: () -> Long = { System.currentTimeMillis() },
) {
    /** Runs the local link; the remote link is told to reconnect to the room when it is the one in use. */
    private val localEvents: LinkEvents = object : LinkEvents {
        override fun onState(s: BleCentral.State) { switcher.onStateChanged() }
        override fun onUp(transport: String) { switcher.onLocalUp(transport) }
        override fun onDown() { switcher.onLocalDown() }
        override fun onMessage(m: Message) { switcher.onLocalMessage(m) }
        override fun onAudio(f: AudioFrame) { switcher.onLocalAudio(f) }
        override fun onProblem(kind: String) { switcher.problem(kind) }
        override fun log(line: String) { events.log(line) }
    }

    private val remoteEvents: RemoteClient.RemoteEvents = object : RemoteClient.RemoteEvents {
        override fun onState(state: BleCentral.State) { switcher.onStateChanged() }
        override fun onUp(transport: String) { switcher.onRemoteUp(transport) }
        override fun onDown() { switcher.onRemoteDown() }
        override fun onMessage(m: Message) { switcher.onRemoteMessage(m) }
        override fun onAudio(f: AudioFrame) { switcher.onRemoteAudio(f) }
        override fun onProblem(kind: String) { switcher.problem(kind) }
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

    /** The local Bluetooth link as the switch drives it (BleCentral keeps its own pairing and permissions). */
    private val localCarrier: LinkCarrier = object : LinkCarrier {
        override val state: BleCentral.State get() = ble.state
        override val isUp: Boolean get() = ble.isConnected
        override val isRunning: Boolean get() = ble.state != BleCentral.State.OFF && ble.state != BleCentral.State.UNPAIRED
        override val transport: String get() = ble.transport
        override val roundTripMs: Int? get() = ble.roundTripMs
        override fun start() { if (bleAllowed()) ble.start() }
        override fun stop() {}
        override fun restart() { if (bleAllowed()) ble.start() }
        override fun appActive() { if (bleAllowed()) ble.appActive() }
        override fun ping() { ble.ping() }
        override fun send(t: String, b: JSONObject, expectReply: Boolean): Int = ble.send(t, b, expectReply)
        override fun sendAudio(f: AudioFrame): Boolean = ble.sendAudio(f)
        override fun sendMessage(m: Message): Boolean = ble.sendMessage(m)
    }

    private val switcher: LinkSwitch = LinkSwitch(
        local = localCarrier,
        remote = remote,
        events = events,
        isPaired = { identity.isPaired },
        configured = { settings.load() != null },
        clearPairing = {
            identity.peerKey = null
            identity.peerName = null
            identity.pendingToken = null
            settings.clear()
        },
        pairingTokenUsed = { if (identity.pendingToken != null) identity.pendingToken = null },
        callsActive = callsActive,
        scheduler = scheduler,
        now = now,
    )

    val isConnected get() = switcher.isConnected
    val isPaired get() = identity.isPaired
    val roundTripMs: Int? get() = switcher.roundTripMs
    /** What the client's UI shows: one state for both links. */
    val state: BleCentral.State get() = switcher.state

    // ------------------------------------------------------------------ public API (any thread)

    fun start() {
        if (bleAllowed()) ble.start()
        switcher.start()
    }

    fun stop() = switcher.stop()

    fun appActive() = switcher.appActive()

    fun networkChanged(available: Boolean) = switcher.networkChanged(available)

    fun setHighPriority(on: Boolean) = ble.setHighPriority(on)

    fun ping() = switcher.ping()

    fun send(t: String, b: JSONObject = JSONObject(), expectReply: Boolean = false): Int = switcher.send(t, b, expectReply)

    fun sendAudio(f: AudioFrame): Boolean = switcher.sendAudio(f)

    fun sendMessage(m: Message): Boolean = switcher.sendMessage(m)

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
                switcher.resetPolicyAndStart()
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
        switcher.onStateChanged()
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
        switcher.unpair()
    }

    companion object {
        fun defaultScheduler(): ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "tether-client-link").apply { isDaemon = true }
        }
    }
}
