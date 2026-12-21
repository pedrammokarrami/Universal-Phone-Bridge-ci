package app.tether.client

import app.tether.client.link.BleCentral
import app.tether.client.link.RemoteClient
import app.tether.core.AudioFrame
import app.tether.core.Kind
import app.tether.core.Message
import app.tether.core.P256
import app.tether.core.PeripheralHandshake
import app.tether.core.Proto
import app.tether.core.Record
import app.tether.core.RecordReader
import app.tether.core.SecureSession
import app.tether.core.T
import app.tether.core.remote.RtcSignal
import app.tether.remote.CarrierCallbacks
import app.tether.remote.CarrierFactory
import app.tether.remote.IceServerConfig
import app.tether.remote.RemoteApi
import app.tether.remote.RemoteCarrier
import app.tether.remote.RemoteSettings
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPair
import java.net.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * The Android client's remote link (protocol/REMOTE.md §5, client role) against a real local HTTP + WebSocket
 * server (MockWebServer): it joins the room as a client with the ticket in the Authorization header, pairs with
 * the pairing token of the QR code, carries the Tether handshake and sealed records over the relay, takes the
 * data channel the gateway decides (and falls back to the relay when the channel is lost or never decided),
 * backs off and reconnects with a fresh ticket, and reports an expired pairing code.
 *
 * The Android phone's end is [FakeGateway]: the shared core's PeripheralHandshake and SecureSession (the same
 * protocol implementation the phone app's Connection runs), so the records are really sealed and verified end
 * to end.
 */
class RemoteClientTest {
    private val room = "AAECAwQFBgcICQoLDA0ODw"
    private val secret = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"
    private val ticket = "A".repeat(43)
    private val ticket2 = "B".repeat(43)
    private val relayConfig = RemoteSettings.Config("https://bridge.example.com", room, secret, 0)

    private fun http(body: String) = MockResponse().setResponseCode(200)
        .setHeader("Content-Type", "application/json").setBody(body)

    private fun upgrade(listener: WebSocketListener) = MockResponse().withWebSocketUpgrade(listener)

    private fun joinOk(t: String = ticket) = http("{\"ticket\":\"$t\",\"expiresInMs\":60000,\"roomExpiresAtMs\":123}")

    private val turnOk = http("{\"urls\":[\"turn:127.0.0.1:3478\"],\"username\":\"u\",\"password\":\"p\",\"ttlSeconds\":3600}")

    private fun waitFor(timeoutMs: Long = 6_000, what: String, cond: () -> Boolean) {
        val until = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < until) {
            if (cond()) return
            Thread.sleep(10)
        }
        error("timed out waiting for $what")
    }

    private class Events {
        val states = CopyOnWriteArrayList<BleCentral.State>()
        val ups = LinkedBlockingQueue<String>()
        val downs = AtomicInteger(0)
        val messages = LinkedBlockingQueue<Message>()
        val audio = LinkedBlockingQueue<AudioFrame>()
        val problems = CopyOnWriteArrayList<String>()
        val logs = CopyOnWriteArrayList<String>()
        val allUps = CopyOnWriteArrayList<String>()
    }

    private fun remoteClient(
        config: () -> RemoteSettings.Config?,
        key: KeyPair,
        peerKey: () -> ByteArray?,
        pairingToken: () -> ByteArray? = { null },
        pairingDone: () -> Unit = {},
        expiry: (Long) -> Unit = {},
        events: Events,
        carriers: CarrierFactory? = null,
        now: () -> Long = { 1_000L },
    ): RemoteClient {
        val remoteEvents = object : RemoteClient.RemoteEvents {
            override fun onState(state: BleCentral.State) { events.states.add(state) }
            override fun onUp(transport: String) { events.ups.offer(transport); events.allUps.add(transport) }
            override fun onDown() { events.downs.incrementAndGet() }
            override fun onMessage(m: Message) { events.messages.offer(m) }
            override fun onAudio(f: AudioFrame) { events.audio.offer(f) }
            override fun onProblem(kind: String) { events.problems.add(kind) }
            override fun log(line: String) { events.logs.add(line) }
        }
        return RemoteClient(
            config = config,
            clientKey = { key },
            peerKey = peerKey,
            pairingToken = pairingToken,
            pairingDone = pairingDone,
            expiryChanged = expiry,
            events = remoteEvents,
            api = RemoteApi(OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build()),
            carriers = carriers,
            socketClient = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build(),
            now = now,
        )
    }

    @Test fun theRelayCarriesThePairingAndTheSealedRecords() {
        val server = MockWebServer()
        server.start()
        val relay = server.url("/").toString().trimEnd('/')
        val gateway = FakeGateway()
        val key = P256.generate()
        val clientKeyBytes = P256.encode(key.public)
        val pairingToken = ByteArray(16) { 7 }
        gateway.token = pairingToken
        val serverOpened = CountDownLatch(1)
        val ws = AtomicReference<WebSocket?>(null)
        gateway.write = { bytes -> ws.get()?.send(bytes.toByteString()) }
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                ws.set(webSocket)
                webSocket.send("{\"t\":\"hello\",\"role\":\"client\"}")
                webSocket.send("{\"t\":\"peer\",\"state\":\"joined\"}")
                serverOpened.countDown()
            }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) { gateway.received(bytes.toByteArray()) }
        }
        server.enqueue(joinOk())
        server.enqueue(upgrade(listener))

        val ev = Events()
        val token = AtomicReference<ByteArray?>(pairingToken)
        val expiries = CopyOnWriteArrayList<Long>()
        val remote = remoteClient(
            config = { relayConfig.copy(relay = relay) },
            key = key,
            peerKey = { P256.encode(gateway.static.public) },
            pairingToken = { token.get() },
            pairingDone = { token.set(null) },
            expiry = { expiries.add(it) },
            events = ev,
        )
        try {
            remote.start()
            assertTrue("the WebSocket did not open", serverOpened.await(5, TimeUnit.SECONDS))
            assertEquals("ws", ev.ups.poll(5, TimeUnit.SECONDS))
            assertEquals("ws", remote.transport)
            assertEquals("linked", remote.phase)
            assertEquals(BleCentral.State.CONNECTED, remote.state)
            assertTrue(remote.isUp)
            // The pairing token was used by the first HELLO: the phone paired this client's static key.
            assertNull("the pairing token is cleared after the session comes up", token.get())
            assertEquals(1, gateway.paired.size)
            assertArrayEquals(clientKeyBytes, gateway.paired[0])
            assertTrue("the first HELLO was a pairing HELLO", gateway.pairMode)
            assertTrue(expiries.contains(123L))

            // One control message there and back, sealed end to end.
            val id = remote.send(T.SMS_SEND, JSONObject().put("to", "+10000000001").put("body", "hello"), expectReply = true)
            assertTrue("the message was not sent", id > 0)
            waitFor(what = "the message on the phone") { gateway.got.any { it.t == T.SMS_SEND } }
            val got = gateway.got.last { it.t == T.SMS_SEND }
            assertEquals("hello", got.b.getString("body"))
            // The phone sends its call list as the session comes up; the answer to our request comes after it.
            waitFor(what = "the answer from the phone") { ev.messages.any { it.t == T.SMS_RESULT } }
            val answer = ev.messages.first { it.t == T.SMS_RESULT }
            assertEquals(T.SMS_RESULT, answer.t)
            assertEquals(id, answer.re)

            // One audio frame each way: sealed Tether audio records on the same relay.
            val frame = AudioFrame(AudioFrame.OPUS, 42, byteArrayOf(1, 2, 3, 4))
            assertTrue(remote.sendAudio(frame))
            waitFor(what = "the audio frame on the phone") { gateway.audio.isNotEmpty() }
            assertEquals(42, gateway.audio[0].seq)
            assertArrayEquals(byteArrayOf(1, 2, 3, 4), gateway.audio[0].payload)
            gateway.sendAudio(AudioFrame(AudioFrame.OPUS, 43, byteArrayOf(5, 6)))
            val heard = ev.audio.poll(5, TimeUnit.SECONDS)
            assertNotNull("no audio from the phone", heard)
            assertEquals(43, heard!!.seq)

            // The phone leaves: the session ends (the client is told), the WebSocket stays.
            ws.get()!!.send("{\"t\":\"peer\",\"state\":\"left\"}")
            waitFor(what = "the session to end") { ev.downs.get() == 1 && remote.phase == "waiting" && !remote.isUp }
            assertEquals("none", remote.transport)

            // The phone comes back with a new session: resume mode, no pairing token.
            gateway.reset()
            ws.get()!!.send("{\"t\":\"peer\",\"state\":\"joined\"}")
            assertEquals("ws", ev.ups.poll(5, TimeUnit.SECONDS))
            assertEquals("linked", remote.phase)
            // The client is up as soon as the phone's FIN arrives; the phone marks its own side up right after sending it.
            waitFor(what = "the phone's resume handshake") { gateway.up }
            assertTrue("the second HELLO was a resume HELLO", !gateway.pairMode)

            // The HTTP contract: join as a client, then the WebSocket with the ticket in a header.
            val join = server.takeRequest(2, TimeUnit.SECONDS)
            val socket = server.takeRequest(2, TimeUnit.SECONDS)
            assertEquals("/v1/rooms/join", join?.path)
            val body = join?.body?.readUtf8().orEmpty()
            assertTrue(body.contains("\"role\":\"client\""))
            assertTrue(body.contains("\"room\":\"$room\""))
            assertTrue(body.contains("\"secret\":\"$secret\""))
            assertEquals("/v1/ws", socket?.path)
            assertEquals("Bearer $ticket", socket?.getHeader("Authorization"))
        } finally {
            remote.stop()
            Thread.sleep(100)
            runCatching { server.shutdown() }
        }
    }

    @Test fun anUnknownDeviceBacksOffAndReconnectsWithAFreshTicket() {
        val server = MockWebServer()
        server.start()
        val relay = server.url("/").toString().trimEnd('/')
        val gateway = FakeGateway()
        val key = P256.generate()
        val clientKeyBytes = P256.encode(key.public)
        val opens = AtomicInteger(0)
        val times = CopyOnWriteArrayList<Long>()
        val ws = AtomicReference<WebSocket?>(null)
        gateway.write = { bytes -> ws.get()?.send(bytes.toByteString()) }
        fun listener(index: Int) = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                ws.set(webSocket)
                opens.incrementAndGet()
                times.add(System.currentTimeMillis())
                webSocket.send("{\"t\":\"hello\",\"role\":\"client\"}")
                webSocket.send("{\"t\":\"peer\",\"state\":\"joined\"}")
                if (index == 1) {
                    // The phone does not know this client yet: its HELLO gets REJECT 2 (unknown device).
                    gateway.paired.clear()
                } else {
                    gateway.paired.add(clientKeyBytes)
                }
            }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) { gateway.received(bytes.toByteArray()) }
        }
        server.enqueue(joinOk(ticket))
        server.enqueue(upgrade(listener(1)))
        server.enqueue(joinOk(ticket2))
        server.enqueue(upgrade(listener(2)))

        val ev = Events()
        val remote = remoteClient(
            config = { relayConfig.copy(relay = relay) },
            key = key,
            peerKey = { P256.encode(gateway.static.public) },
            events = ev,
        )
        try {
            remote.start()
            assertEquals("ws", ev.ups.poll(8, TimeUnit.SECONDS))
            assertEquals("linked", remote.phase)
            assertEquals("the client was told about the unknown device", listOf("unknown_device"), ev.problems.toList())
            assertEquals("two WebSocket connections", 2, opens.get())
            assertTrue("the retry backed off", times.size == 2 && times[1] - times[0] >= 900)

            // The join requests are the same, with a fresh ticket for the second connection.
            val join1 = server.takeRequest(2, TimeUnit.SECONDS)
            val ws1 = server.takeRequest(2, TimeUnit.SECONDS)
            val join2 = server.takeRequest(2, TimeUnit.SECONDS)
            val ws2 = server.takeRequest(2, TimeUnit.SECONDS)
            assertEquals("/v1/rooms/join", join1?.path)
            assertEquals("/v1/ws", ws1?.path)
            assertEquals("Bearer $ticket", ws1?.getHeader("Authorization"))
            assertEquals("/v1/rooms/join", join2?.path)
            assertEquals("/v1/ws", ws2?.path)
            assertEquals("Bearer $ticket2", ws2?.getHeader("Authorization"))
            assertTrue(ev.logs.any { it.contains("reconnecting in") })
        } finally {
            remote.stop()
            Thread.sleep(100)
            runCatching { server.shutdown() }
        }
    }

    @Test fun anExpiredPairingCodeIsReportedAndTheLinkStops() {
        val server = MockWebServer()
        server.start()
        val relay = server.url("/").toString().trimEnd('/')
        val gateway = FakeGateway()
        val key = P256.generate()
        val pairingToken = ByteArray(16) { 7 }
        // The phone's pairing window closed: its token is gone, so a pairing HELLO gets REJECT 3.
        gateway.token = null
        val ws = AtomicReference<WebSocket?>(null)
        gateway.write = { bytes -> ws.get()?.send(bytes.toByteString()) }
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                ws.set(webSocket)
                webSocket.send("{\"t\":\"hello\",\"role\":\"client\"}")
                webSocket.send("{\"t\":\"peer\",\"state\":\"joined\"}")
            }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) { gateway.received(bytes.toByteArray()) }
        }
        server.enqueue(joinOk())
        server.enqueue(upgrade(listener))

        val ev = Events()
        val remote = remoteClient(
            config = { relayConfig.copy(relay = relay) },
            key = key,
            peerKey = { P256.encode(gateway.static.public) },
            pairingToken = { pairingToken },
            events = ev,
        )
        try {
            remote.start()
            waitFor(what = "the pairing expiry") { ev.problems.contains("pairing_expired") }
            waitFor(what = "the remote link to stop") { !remote.isRunning && remote.phase == "off" }
            assertEquals(0, ev.downs.get())
            // No reconnect: the pairing is over until the user scans a new QR code.
            Thread.sleep(1_500)
            assertEquals("one join and one WebSocket only", 2, server.requestCount)
        } finally {
            remote.stop()
            Thread.sleep(100)
            runCatching { server.shutdown() }
        }
    }

    @Test fun aDataChannelLostMidSessionContinuesOnTheRelay() {
        val server = MockWebServer()
        server.start()
        val relay = server.url("/").toString().trimEnd('/')
        val gateway = FakeGateway()
        val key = P256.generate()
        gateway.paired.add(P256.encode(key.public))
        val opens = AtomicInteger(0)
        val ws = AtomicReference<WebSocket?>(null)
        val fake = FakeCarrier()
        val dcOpen = AtomicBoolean(false)
        gateway.write = { bytes ->
            if (dcOpen.get()) fake.callbacks.onMessage(bytes) else ws.get()?.send(bytes.toByteString())
        }
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                ws.set(webSocket)
                opens.incrementAndGet()
                webSocket.send("{\"t\":\"hello\",\"role\":\"client\"}")
                webSocket.send("{\"t\":\"peer\",\"state\":\"joined\"}")
            }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) { gateway.received(bytes.toByteArray()) }
        }
        server.enqueue(joinOk())
        server.enqueue(upgrade(listener))
        server.enqueue(turnOk)

        val ev = Events()
        val remote = remoteClient(
            config = { relayConfig.copy(relay = relay) },
            key = key,
            peerKey = { P256.encode(gateway.static.public) },
            events = ev,
            carriers = CarrierFactory { callbacks -> fake.bind(callbacks) },
        )
        try {
            remote.start()
            waitFor(what = "the WebRTC carrier to start") { fake.started }
            assertTrue("the client answers the gateway's offer", fake.offer == false)
            assertTrue("the client fetched TURN credentials", fake.ice.isNotEmpty())

            // The gateway's offer (SDP), then its data channel opens.
            val offer = RtcSignal(RtcSignal.Kind.OFFER, sdp = "v=0\r\no=- 1 2 IN IP4 127.0.0.1\r\n").encode()!!
            ws.get()!!.send(offer)
            waitFor(what = "the offer to reach the carrier") { fake.accepted.any { it.kind == RtcSignal.Kind.OFFER } }
            fake.callbacks.onOpen()

            // The gateway decides the data channel: the session's records move to it.
            val useDc = RtcSignal(RtcSignal.Kind.USE, path = RtcSignal.Path.DATACHANNEL).encode()!!
            dcOpen.set(true)
            fake.onSend = { bytes -> gateway.received(bytes); true }
            ws.get()!!.send(useDc)
            assertEquals("webrtc", ev.ups.poll(5, TimeUnit.SECONDS))
            assertEquals("webrtc", remote.transport)
            assertEquals("linked", remote.phase)
            remote.send(T.SMS_SEND, JSONObject().put("to", "+10000000001").put("body", "over the channel"), expectReply = false)
            waitFor(what = "the message on the channel") { gateway.got.any { it.t == T.SMS_SEND } }
            assertEquals("over the channel", gateway.got.last { it.t == T.SMS_SEND }.b.getString("body"))

            // The channel goes away mid-session: the session ends and a new HELLO follows on the relay.
            gateway.reset()
            dcOpen.set(false)
            fake.callbacks.onClosed("the data channel closed")
            assertEquals("ws", ev.ups.poll(5, TimeUnit.SECONDS))
            assertEquals("ws", remote.transport)
            assertEquals("linked", remote.phase)
            assertEquals(1, ev.downs.get())
            assertEquals(listOf("webrtc", "ws"), ev.allUps.toList())
            assertTrue("the lost carrier was closed", fake.closed)

            // Only one WebSocket was used: the relay never went away.
            assertEquals(1, opens.get())
        } finally {
            remote.stop()
            Thread.sleep(100)
            runCatching { server.shutdown() }
        }
    }

    @Test fun withoutADecisionTheRelayCarriesTheSessionAfterTheDeadline() {
        val server = MockWebServer()
        server.start()
        val relay = server.url("/").toString().trimEnd('/')
        val gateway = FakeGateway()
        val key = P256.generate()
        gateway.paired.add(P256.encode(key.public))
        val ws = AtomicReference<WebSocket?>(null)
        val fake = FakeCarrier()
        gateway.write = { bytes -> ws.get()?.send(bytes.toByteString()) }
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                ws.set(webSocket)
                webSocket.send("{\"t\":\"hello\",\"role\":\"client\"}")
                webSocket.send("{\"t\":\"peer\",\"state\":\"joined\"}")
            }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) { gateway.received(bytes.toByteArray()) }
        }
        server.enqueue(joinOk())
        server.enqueue(upgrade(listener))
        server.enqueue(turnOk)

        val ev = Events()
        val clock = AtomicLong(0)
        val remote = remoteClient(
            config = { relayConfig.copy(relay = relay) },
            key = key,
            peerKey = { P256.encode(gateway.static.public) },
            events = ev,
            carriers = CarrierFactory { callbacks -> fake.bind(callbacks) },
            now = { clock.get() },
        )
        try {
            remote.start()
            waitFor(what = "the WebRTC carrier to start") { fake.started }
            // The data channel opens, but the gateway never decides: the 4,000 ms deadline sends the session to the relay.
            fake.callbacks.onOpen()
            clock.set(RemoteClient.PATH_DEADLINE_MS + 1)
            assertEquals("ws", ev.ups.poll(10, TimeUnit.SECONDS))
            assertEquals("ws", remote.transport)
            assertEquals("linked", remote.phase)
            assertTrue("the unused data channel was closed", fake.closed)
            assertEquals(0, ev.downs.get())
        } finally {
            remote.stop()
            Thread.sleep(100)
            runCatching { server.shutdown() }
        }
    }
}

/** A WebRTC carrier the test drives: no native stack, the callbacks are called by the test. */
private class FakeCarrier : RemoteCarrier {
    override lateinit var callbacks: CarrierCallbacks
    @Volatile var started = false
    @Volatile var offer: Boolean? = null
    @Volatile var ice: List<IceServerConfig> = emptyList()
    @Volatile var closed = false
    @Volatile var onSend: (ByteArray) -> Boolean = { true }
    val accepted = CopyOnWriteArrayList<RtcSignal>()

    fun bind(c: CarrierCallbacks): RemoteCarrier { callbacks = c; return this }

    override val state: String get() = if (closed) "closed" else "open"

    override fun start(ice: List<IceServerConfig>, offer: Boolean) {
        this.ice = ice
        this.offer = offer
        started = true
    }

    override fun accept(signal: RtcSignal) { accepted.add(signal) }

    override fun send(bytes: ByteArray): Boolean = onSend(bytes)

    override fun restartIce() {}

    override fun close() {
        if (closed) return
        closed = true
    }
}

/**
 * The Android phone's end of a remote session for tests: the shared core's PeripheralHandshake and SecureSession,
 * the way the phone app's Connection runs them. A pairing HELLO needs [token]; a resume HELLO needs the client's
 * static key in [paired]. Records written come out through [write].
 */
private class FakeGateway(val static: KeyPair = P256.generate()) {
    val paired = CopyOnWriteArrayList<ByteArray>()
    @Volatile var token: ByteArray? = null
    @Volatile var pairMode = false
    @Volatile var peerKey: ByteArray? = null
    @Volatile var up = false; private set
    @Volatile var write: (ByteArray) -> Unit = {}
    val got = CopyOnWriteArrayList<Message>()
    val audio = CopyOnWriteArrayList<AudioFrame>()
    private var reader = RecordReader()
    private var hs: PeripheralHandshake? = null
    private var session: SecureSession? = null

    @Synchronized
    fun reset() {
        reader = RecordReader()
        hs = null
        session = null
        up = false
    }

    @Synchronized
    fun received(b: ByteArray) {
        reader.append(b)
        while (true) {
            val r = reader.next() ?: break
            handle(r)
        }
    }

    private fun send(r: Record) = write(r.encoded())

    private fun handle(r: Record) {
        if (hs == null) {
            val p = PeripheralHandshake(static.private)
            hs = p
            val reply = p.receiveHello(r, { k -> paired.any { it.contentEquals(k) } }) { token }
            send(reply)
            if (reply.kind == Kind.REJECT) {
                // The phone closes its Connection after a REJECT: the next HELLO starts a fresh handshake.
                hs = null
                return
            }
            peerKey = p.hello!!.staticKey
            pairMode = p.hello!!.mode == Proto.MODE_PAIR
            return
        }
        if (session == null) {
            val (s, fin) = hs!!.receiveFinish(r)
            session = s
            if (pairMode) {
                val k = peerKey!!
                paired.removeAll { it.contentEquals(k) }
                paired.add(k)
                token = null
            }
            send(fin)
            up = true
            sendMessage(T.CALL_LIST, JSONObject().put("calls", JSONArray()))
            return
        }
        val (ch, payload) = session!!.open(r)
        when (ch) {
            Proto.CH_CONTROL -> {
                val m = Message.parse(payload)
                got.add(m)
                when (m.t) {
                    T.PING -> sendMessage(T.PONG, JSONObject().put("ts", m.b.optLong("ts")), re = m.id)
                    T.SMS_SEND -> sendMessage(T.SMS_RESULT, JSONObject().put("ok", true).put("state", "sent"), re = m.id)
                }
            }
            Proto.CH_AUDIO -> AudioFrame.parse(payload)?.let { audio.add(it) }
        }
    }

    @Synchronized
    fun sendMessage(t: String, b: JSONObject = JSONObject(), re: Int? = null) {
        val s = session ?: return
        send(s.seal(Proto.CH_CONTROL, Message(t, b, null, re).toJson()))
    }

    @Synchronized
    fun sendAudio(f: AudioFrame) {
        val s = session ?: return
        send(s.seal(Proto.CH_AUDIO, f.encoded()))
    }
}
