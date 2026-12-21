package app.tether.client

import app.tether.client.link.BleCentral
import app.tether.client.link.CentralSession
import app.tether.client.link.LinkCarrier
import app.tether.client.link.LinkEvents
import app.tether.client.link.LinkSwitch
import app.tether.client.link.SessionListener
import app.tether.core.AudioFrame
import app.tether.core.Message
import app.tether.core.P256
import app.tether.core.T
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPair
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Transport switching with two real Tether sessions (real handshake and sealed records over in-memory wires):
 * the production [LinkSwitch] is driven by a local carrier and a remote carrier, each running a [CentralSession]
 * against its own [FakePhone]. Not a policy-only test: every switch moves real records, sends go only to the
 * active session, and a carrier that is replaced is really stopped (no two active sessions at once).
 */
class TransportSwitchIntegrationTest {
    private class Events : LinkEvents {
        val ups = CopyOnWriteArrayList<String>()
        val order = CopyOnWriteArrayList<String>()
        val downs = AtomicInteger(0)
        val messages = CopyOnWriteArrayList<Message>()
        val audio = CopyOnWriteArrayList<AudioFrame>()
        val states = CopyOnWriteArrayList<BleCentral.State>()
        val problems = CopyOnWriteArrayList<String>()
        val logs = CopyOnWriteArrayList<String>()
        override fun onState(s: BleCentral.State) { states.add(s) }
        override fun onUp(transport: String) { ups.add(transport); order.add("up:$transport") }
        override fun onDown() { downs.incrementAndGet(); order.add("down") }
        override fun onMessage(m: Message) { messages.add(m) }
        override fun onAudio(f: AudioFrame) { audio.add(f) }
        override fun onProblem(kind: String) { problems.add(kind) }
        override fun log(line: String) { logs.add(line) }
        fun answeredSms() = messages.any { it.t == T.SMS_RESULT }
    }

    /** One carrier backed by a real [CentralSession] over a [Wire] to a fake phone, reporting like BleCentral. */
    private class TestCarrier(
        override val transport: String,
        val phone: FakePhone,
        val key: KeyPair = P256.generate(),
    ) : LinkCarrier {
        var onUp: (String) -> Unit = {}
        var onDown: () -> Unit = {}
        var onMessage: (Message) -> Unit = {}
        var onAudio: (AudioFrame) -> Unit = {}
        var onState: (BleCentral.State) -> Unit = {}
        @Volatile override var state: BleCentral.State = BleCentral.State.UNPAIRED; private set
        @Volatile override var isRunning: Boolean = false; private set
        @Volatile private var wire: Wire? = null
        @Volatile private var session: CentralSession? = null
        private var reportedUp = false
        var starts = 0; private set
        var stops = 0; private set

        override val isUp: Boolean get() = session?.isUp == true
        override val roundTripMs: Int? get() = session?.roundTripMs

        override fun start() {
            if (isRunning) return
            isRunning = true
            starts++
            setState(BleCentral.State.CONNECTING)
            val w = Wire()
            wire = w
            phone.attach(w)
            val s = CentralSession(key, P256.encode(phone.static.public), null, w.clientPipe, object : SessionListener {
                override fun onUp(s: CentralSession) {
                    if (session !== s) return
                    setState(BleCentral.State.CONNECTED)
                    if (!reportedUp) { reportedUp = true; onUp(transport) }
                }

                override fun onMessage(s: CentralSession, m: Message) { if (session === s) onMessage(m) }

                override fun onAudio(s: CentralSession, f: AudioFrame) { if (session === s) onAudio(f) }

                override fun onRejected(s: CentralSession, reason: Int) {}

                override fun onFailed(s: CentralSession, reason: String) {
                    if (session !== s) return
                    down()
                }
            })
            w.client = s
            session = s
            s.start()
            w.pump()
        }

        private fun setState(s: BleCentral.State) {
            state = s
            onState(s)
        }

        private fun down() {
            val was = reportedUp
            reportedUp = false
            session = null
            isRunning = false
            setState(BleCentral.State.SEARCHING)
            if (was) onDown()
        }

        override fun stop() {
            stops++
            val w = wire
            wire = null
            val s = session
            if (w != null) w.cut()          // the session fails through the listener, once
            if (reportedUp) down()
            runCatching { s?.close("stopped") }
            isRunning = false
        }

        override fun restart() { stop(); start() }
        override fun appActive() {}
        override fun ping() { session?.takeIf { it.isUp }?.ping() }

        override fun send(t: String, b: JSONObject, expectReply: Boolean): Int =
            session?.takeIf { it.isUp }?.send(t, b, expectReply) ?: 0

        override fun sendAudio(f: AudioFrame): Boolean = session?.takeIf { it.isUp }?.sendAudio(f) ?: false

        override fun sendMessage(m: Message): Boolean = session?.takeIf { it.isUp }?.sendMessage(m) ?: false

        /** The phone's records move (one pump of the in-memory wire). */
        fun pump() { wire?.pump() }

        /** The carrier drops mid-session (Bluetooth lost, socket lost). */
        fun drop() {
            val w = wire
            wire = null
            w?.cut()
            if (reportedUp) down()
            runCatching { session?.close("dropped") }
            session = null
            isRunning = false
        }
    }

    private class Rig {
        val localPhone = FakePhone()
        val remotePhone = FakePhone()
        val localKey = P256.generate()
        val remoteKey = P256.generate()
        val local = TestCarrier("l2cap", localPhone, localKey)
        val remote = TestCarrier("webrtc", remotePhone, remoteKey)
        val events = Events()
        val clock = AtomicLong(1_000L)
        var paired = true
        var configured = true
        var call = false
        val cleared = AtomicInteger(0)
        val switcher = LinkSwitch(
            local = local,
            remote = remote,
            events = events,
            isPaired = { paired },
            configured = { configured },
            clearPairing = { paired = false; configured = false; cleared.incrementAndGet() },
            callsActive = { call },
            scheduler = Executors.newSingleThreadScheduledExecutor { r -> Thread(r).apply { isDaemon = true } },
            now = { clock.get() },
            scheduleTicks = false,
        )

        init {
            localPhone.paired.add(P256.encode(localKey.public))
            remotePhone.paired.add(P256.encode(remoteKey.public))
            local.onUp = { switcher.onLocalUp(it) }
            local.onDown = { switcher.onLocalDown() }
            local.onMessage = { switcher.onLocalMessage(it) }
            local.onAudio = { switcher.onLocalAudio(it) }
            local.onState = { switcher.onStateChanged() }
            remote.onUp = { switcher.onRemoteUp(it) }
            remote.onDown = { switcher.onRemoteDown() }
            remote.onMessage = { switcher.onRemoteMessage(it) }
            remote.onAudio = { switcher.onRemoteAudio(it) }
            remote.onState = { switcher.onStateChanged() }
        }

        /** Sends a text request through the switch, pumps both wires, and returns whether a phone got it. */
        fun sendProbe(body: String): Boolean {
            switcher.send(T.SMS_SEND, JSONObject().put("to", "+10000000001").put("body", body), expectReply = true)
            local.pump()
            remote.pump()
            return localPhone.got.any { it.t == T.SMS_SEND && it.b.optString("body") == body } ||
                remotePhone.got.any { it.t == T.SMS_SEND && it.b.optString("body") == body }
        }

        fun advanceAndTick(ms: Long) {
            clock.addAndGet(ms)
            switcher.tick()
        }
    }

    /** One up and one down alternate; the app can never see two ups in a row or a down without an up. */
    private fun assertAlternating(events: Events) {
        var up = false
        for (e in events.order) {
            if (e == "down") {
                assertTrue("down without an up before it: ${events.order}", up)
                up = false
            } else {
                assertFalse("two ups in a row: ${events.order}", up)
                up = true
            }
        }
        assertEquals(events.ups.size, events.downs.get() + if (up) 1 else 0)
    }

    @Test fun localIsPreferredThenRemoteTakesOverAfterTenSecondsAndLocalReplacesIt() {
        val r = Rig()
        r.switcher.start()
        // No local link yet: the policy waits 10 s before it asks for the remote link.
        r.switcher.tick()
        assertEquals(0, r.remote.starts)
        r.advanceAndTick(9_000)
        assertEquals("remote must wait 10 s", 0, r.remote.starts)
        r.advanceAndTick(1_000)
        assertEquals("remote starts after 10 s without local", 1, r.remote.starts)
        assertEquals(LinkSwitch.Side.REMOTE, r.switcher.active)
        assertEquals(listOf("webrtc"), r.events.ups.toList())
        assertTrue(r.switcher.isConnected)
        assertEquals(BleCentral.State.CONNECTED, r.switcher.state)

        // Records go to the active carrier's real session (and back through it).
        assertTrue("the remote phone did not get the text", r.sendProbe("over-remote"))
        assertFalse("the idle local phone must not see it", r.localPhone.got.any { it.t == T.SMS_SEND })
        assertTrue("no answer came back over the remote session", r.events.answeredSms())
        val audio = AudioFrame(AudioFrame.OPUS, 7, byteArrayOf(1, 2, 3))
        assertTrue(r.switcher.sendAudio(audio))
        r.remote.pump()
        assertEquals(7, r.remotePhone.audioIn.first().seq)

        // Bluetooth comes back: local replaces the remote session at once; the remote carrier is stopped.
        r.local.start()
        assertEquals(LinkSwitch.Side.LOCAL, r.switcher.active)
        assertEquals(1, r.remote.stops)
        assertFalse("the replaced remote session must be closed", r.remote.isUp)
        assertFalse("the replaced remote carrier must not run", r.remote.isRunning)
        assertEquals(listOf("up:webrtc", "down", "up:l2cap"), r.events.order.toList())
        assertTrue("the local phone did not get the text", r.sendProbe("over-local"))
        assertFalse(r.remotePhone.got.any { it.t == T.SMS_SEND && it.b.optString("body") == "over-local" })
        assertTrue(r.events.answeredSms())

        // Bluetooth goes: the session ends, the app sees one down, and remote takes over again after 10 s.
        r.local.drop()
        assertEquals(LinkSwitch.Side.NONE, r.switcher.active)
        assertFalse(r.switcher.isConnected)
        assertEquals(2, r.events.downs.get())
        r.switcher.tick()
        assertEquals("remote waits 10 s after local is gone", 1, r.remote.starts)
        r.advanceAndTick(10_000)
        assertEquals("a new remote session", 2, r.remote.starts)
        assertEquals(LinkSwitch.Side.REMOTE, r.switcher.active)
        assertEquals(listOf("up:webrtc", "down", "up:l2cap", "down", "up:webrtc"), r.events.order.toList())
        assertTrue(r.sendProbe("over-remote-again"))
        assertAlternating(r.events)
    }

    @Test fun aCallKeepsTheRemoteCarrierUntilItEnds() {
        val r = Rig()
        r.switcher.start()
        r.advanceAndTick(10_000)
        assertEquals(LinkSwitch.Side.REMOTE, r.switcher.active)
        r.call = true

        // Bluetooth returns during a remote call: the call keeps its carrier.
        r.local.start()
        assertEquals(LinkSwitch.Side.REMOTE, r.switcher.active)
        assertEquals("the remote carrier must stay for the call", 0, r.remote.stops)
        assertTrue(r.remote.isUp)
        assertTrue(r.sendProbe("during-call-remote"))
        assertFalse(r.localPhone.got.any { it.t == T.SMS_SEND })
        // Records from the local session (up but not active) are dropped: no duplicate delivery.
        r.localPhone.sendAudio(AudioFrame(AudioFrame.OPUS, 99, byteArrayOf(9)))
        r.local.pump()
        assertTrue("audio from the inactive local session must be dropped", r.events.audio.isEmpty())

        // The call ends: local replaces remote within one policy tick.
        r.call = false
        r.switcher.tick()
        assertEquals(LinkSwitch.Side.LOCAL, r.switcher.active)
        assertEquals(1, r.remote.stops)
        assertFalse(r.remote.isUp)
        assertEquals(listOf("up:webrtc", "down", "up:l2cap"), r.events.order.toList())
        assertTrue(r.sendProbe("after-call-local"))
        assertAlternating(r.events)
    }

    @Test fun remoteLossRecoversOnANewRemoteSessionAndLocalTakesOverWhenPresent() {
        val r = Rig()
        r.switcher.start()
        r.advanceAndTick(10_000)
        assertEquals(LinkSwitch.Side.REMOTE, r.switcher.active)

        // The remote session fails (socket lost): the app sees one down; the next tick reconnects.
        r.remote.drop()
        assertEquals(LinkSwitch.Side.NONE, r.switcher.active)
        assertFalse(r.switcher.isConnected)
        assertEquals(1, r.events.downs.get())
        r.switcher.tick()
        assertEquals("remote reconnects at once", 2, r.remote.starts)
        assertEquals(LinkSwitch.Side.REMOTE, r.switcher.active)
        assertTrue(r.sendProbe("after-remote-loss"))
        assertEquals(listOf("up:webrtc", "down", "up:webrtc"), r.events.order.toList())
        assertAlternating(r.events)

        // Local is up during a call, and the remote session dies: local takes over without a gap.
        r.call = true
        r.local.start()
        assertEquals(LinkSwitch.Side.REMOTE, r.switcher.active)
        r.remote.drop()
        assertEquals(LinkSwitch.Side.LOCAL, r.switcher.active)
        assertEquals(listOf("up:webrtc", "down", "up:webrtc", "down", "up:l2cap"), r.events.order.toList())
        assertTrue(r.sendProbe("local-after-remote-loss"))
        assertFalse(r.remotePhone.got.any { it.t == T.SMS_SEND && it.b.optString("body") == "local-after-remote-loss" })
        assertAlternating(r.events)
    }

    @Test fun unpairAndStopCleanUpBothSessionsAndDropLateRecords() {
        val r = Rig()
        r.switcher.start()
        r.advanceAndTick(10_000)
        assertEquals(LinkSwitch.Side.REMOTE, r.switcher.active)
        r.call = true
        r.local.start()

        // Stopping the link ends the active session once and stops both carriers (no session left open).
        r.switcher.stop()
        assertEquals(LinkSwitch.Side.NONE, r.switcher.active)
        assertFalse(r.switcher.isConnected)
        assertFalse(r.remote.isUp)
        assertFalse(r.local.isUp)
        assertTrue(r.remote.stops >= 1)
        assertTrue(r.local.stops >= 1)
        assertEquals(1, r.events.downs.get())
        // Late records after the switch is stopped are dropped and sends return 0.
        val messagesBefore = r.events.messages.size
        val audioBefore = r.events.audio.size
        r.switcher.onRemoteMessage(Message(T.PONG, JSONObject()))
        r.switcher.onLocalAudio(AudioFrame(AudioFrame.OPUS, 1, byteArrayOf(1)))
        assertEquals(0, r.switcher.send(T.PING, JSONObject(), false))
        assertFalse(r.switcher.sendAudio(AudioFrame(AudioFrame.OPUS, 2, byteArrayOf(2))))
        assertEquals(messagesBefore, r.events.messages.size)
        assertEquals(audioBefore, r.events.audio.size)

        // Unpair forgets the phone: both carriers stop, the policy resets and nothing restarts. (ClientLink
        // clears the room and the key next to this; the test does the same on its flags.)
        r.switcher.start()
        r.advanceAndTick(10_000)
        assertTrue(r.switcher.isConnected)
        r.switcher.unpair()
        r.paired = false
        r.configured = false
        assertEquals(LinkSwitch.Side.NONE, r.switcher.active)
        assertFalse(r.remote.isUp)
        assertFalse(r.local.isUp)
        r.advanceAndTick(30_000)
        assertFalse("no carrier after unpair", r.switcher.isConnected)
        assertAlternating(r.events)
    }

    @Test fun anExpiredPairingClearsThePairingAndTheActiveCarrier() {
        val r = Rig()
        r.switcher.start()
        r.advanceAndTick(10_000)
        assertEquals(LinkSwitch.Side.REMOTE, r.switcher.active)
        r.switcher.problem("pairing_expired")
        assertEquals(1, r.cleared.get())
        assertFalse(r.paired)
        assertFalse(r.configured)
        assertEquals(LinkSwitch.Side.NONE, r.switcher.active)
        assertEquals(listOf("pairing_expired"), r.events.problems.toList())
        assertEquals(1, r.events.downs.get())
        r.advanceAndTick(30_000)
        assertEquals(LinkSwitch.Side.NONE, r.switcher.active)
        assertFalse(r.switcher.isConnected)
        assertEquals(BleCentral.State.UNPAIRED, r.switcher.state)
        assertAlternating(r.events)
    }
}
