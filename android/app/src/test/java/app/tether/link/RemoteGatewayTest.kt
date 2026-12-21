package app.tether.link

import app.tether.remote.CarrierCallbacks
import app.tether.remote.CarrierFactory
import app.tether.remote.IceServerConfig
import app.tether.remote.RemoteApi
import app.tether.remote.RemoteCarrier
import app.tether.remote.RemoteSettings
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * The Android gateway against a real local HTTP + WebSocket server (MockWebServer): it joins the room,
 * keeps the WebSocket, turns each peer joined into a Transport for the Tether connection and carries
 * one record per binary frame in both directions.
 */
class RemoteGatewayTest {
    private val room = "AAECAwQFBgcICQoLDA0ODw"
    private val secret = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"
    private val ticket = "A".repeat(43)

    private fun http(body: String) = MockResponse().setResponseCode(200)
        .setHeader("Content-Type", "application/json").setBody(body)

    private fun upgrade(listener: WebSocketListener) = MockResponse().withWebSocketUpgrade(listener)

    private fun config(relay: String) = RemoteSettings.Config(relay, room, secret, 0)

    @Test fun gatewayRelaysRecordsAndReplacesTheSessionOnPeerChange() {
        val server = MockWebServer()
        server.start()
        val relay = server.url("/").toString().trimEnd('/')
        val serverOpened = CountDownLatch(1)
        val fromGateway = LinkedBlockingQueue<ByteArray>()
        val serverSocket = java.util.concurrent.atomic.AtomicReference<WebSocket?>(null)
        val serverListener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                serverSocket.set(webSocket)
                serverOpened.countDown()
                webSocket.send("{\"t\":\"hello\",\"role\":\"gateway\"}")
                webSocket.send("{\"t\":\"peer\",\"state\":\"joined\"}")
            }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                fromGateway.offer(bytes.toByteArray())
            }
        }
        server.enqueue(http("{\"ok\":true,\"expiresAtMs\":111}"))
        server.enqueue(http("{\"ticket\":\"$ticket\",\"expiresInMs\":60000,\"roomExpiresAtMs\":222}"))
        server.enqueue(upgrade(serverListener))

        val transports = LinkedBlockingQueue<Transport>()
        val expiries = CopyOnWriteArrayList<Long>()
        val gateway = RemoteGateway(
            deliverTransport = { transports.offer(it) },
            config = { config(relay) },
            expiryChanged = { expiries.add(it) },
        )
        try {
            gateway.start()
            assertTrue("WebSocket did not open", serverOpened.await(5, TimeUnit.SECONDS))
            val first = transports.poll(5, TimeUnit.SECONDS) ?: error("no Transport on peer joined")
            assertEquals("remote", first.label)
            assertEquals("remote:$room", first.address)

            val received = LinkedBlockingQueue<ByteArray>()
            val closed = CountDownLatch(1)
            first.start({ bytes, n -> received.offer(bytes.copyOf(n)) }, { closed.countDown() })

            serverSocket.get()!!.send(byteArrayOf(1, 2, 3).toByteString())
            assertArrayEquals(byteArrayOf(1, 2, 3), received.poll(5, TimeUnit.SECONDS))

            first.write(byteArrayOf(9, 8, 7))
            assertArrayEquals(byteArrayOf(9, 8, 7), fromGateway.poll(5, TimeUnit.SECONDS))

            // The peer leaves: the Transport closes and the gateway waits on the same WebSocket.
            serverSocket.get()!!.send("{\"t\":\"peer\",\"state\":\"left\"}")
            assertTrue("Transport did not close", closed.await(5, TimeUnit.SECONDS))
            waitFor { gateway.state == "waiting" }

            // A new iPhone joins: a new Transport, never the closed one.
            serverSocket.get()!!.send("{\"t\":\"peer\",\"state\":\"joined\"}")
            val second = transports.poll(5, TimeUnit.SECONDS) ?: error("no second Transport")
            assertTrue(second !== first)
            assertEquals("linked", gateway.state)

            // The server's three requests: renew, join, then the WebSocket with the ticket.
            val renew = server.takeRequest(2, TimeUnit.SECONDS)
            val join = server.takeRequest(2, TimeUnit.SECONDS)
            val ws = server.takeRequest(2, TimeUnit.SECONDS)
            assertEquals("/v1/rooms/renew", renew?.path)
            assertEquals("/v1/rooms/join", join?.path)
            assertEquals("/v1/ws", ws?.path)
            assertEquals("Bearer $ticket", ws?.getHeader("Authorization"))
            val joinBody = join?.body?.readUtf8().orEmpty()
            assertTrue(joinBody.contains("\"role\":\"gateway\""))
            assertTrue(joinBody.contains("\"room\":\"$room\""))
            assertTrue(expiries.contains(111L) && expiries.contains(222L))
        } finally {
            gateway.stop()
            Thread.sleep(100)
            runCatching { server.shutdown() }
        }
    }

    @Test fun reconnectNowTakesAFreshTicketAndSession() {
        val server = MockWebServer()
        server.start()
        val relay = server.url("/").toString().trimEnd('/')
        val opened = CountDownLatch(1)
        val sockets = LinkedBlockingQueue<WebSocket>()
        fun listener(ready: CountDownLatch) = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                sockets.offer(webSocket)
                ready.countDown()
                webSocket.send("{\"t\":\"peer\",\"state\":\"joined\"}")
            }
        }
        server.enqueue(http("{\"ok\":true,\"expiresAtMs\":1}"))
        server.enqueue(http("{\"ticket\":\"$ticket\",\"expiresInMs\":60000,\"roomExpiresAtMs\":2}"))
        server.enqueue(upgrade(listener(opened)))
        val transports = LinkedBlockingQueue<Transport>()
        val gateway = RemoteGateway(
            deliverTransport = { transports.offer(it) },
            config = { config(relay) },
        )
        try {
            gateway.start()
            assertTrue(opened.await(5, TimeUnit.SECONDS))
            assertNotNull(transports.poll(5, TimeUnit.SECONDS))

            val reopened = CountDownLatch(1)
            server.enqueue(http("{\"ok\":true,\"expiresAtMs\":3}"))
            server.enqueue(http("{\"ticket\":\"$ticket\",\"expiresInMs\":60000,\"roomExpiresAtMs\":4}"))
            server.enqueue(upgrade(listener(reopened)))
            gateway.networkChanged(true)
            gateway.reconnectNow()
            assertTrue("no fresh WebSocket after reconnect", reopened.await(5, TimeUnit.SECONDS))
            assertNotNull(transports.poll(5, TimeUnit.SECONDS))
            assertEquals("linked", gateway.state)
        } finally {
            gateway.stop()
            Thread.sleep(100)
            runCatching { server.shutdown() }
        }
    }

    @Test fun theDataChannelCarriesTheSessionAndTheClientIsTold() {
        val server = MockWebServer()
        server.start()
        val relay = server.url("/").toString().trimEnd('/')
        val opened = CountDownLatch(1)
        val texts = LinkedBlockingQueue<String>()
        val fromGateway = LinkedBlockingQueue<ByteArray>()
        val serverSocket = java.util.concurrent.atomic.AtomicReference<WebSocket?>(null)
        val serverListener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                serverSocket.set(webSocket)
                opened.countDown()
                webSocket.send("{\"t\":\"peer\",\"state\":\"joined\"}")
            }
            override fun onMessage(webSocket: WebSocket, text: String) { texts.offer(text) }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) { fromGateway.offer(bytes.toByteArray()) }
        }
        server.enqueue(http("{\"ok\":true,\"expiresAtMs\":1}"))
        server.enqueue(http("{\"ticket\":\"$ticket\",\"expiresInMs\":60000,\"roomExpiresAtMs\":2}"))
        server.enqueue(upgrade(serverListener))
        // The credentials answer comes only when the gateway negotiates, which is after the WebSocket is up.
        server.enqueue(http("""{"urls":["turn:example.com:3478"],"username":"u","password":"p","ttlSeconds":3600}"""))

        val transports = LinkedBlockingQueue<Transport>()
        val carriers = LinkedBlockingQueue<FakeCarrier>()
        val factory = CarrierFactory { callbacks -> FakeCarrier(callbacks).also { carriers.offer(it) } }
        val gateway = RemoteGateway(
            deliverTransport = { transports.offer(it) },
            config = { config(relay) },
            carriers = factory,
        )
        try {
            gateway.start()
            assertTrue(opened.await(5, TimeUnit.SECONDS))
            val carrier = carriers.poll(5, TimeUnit.SECONDS) ?: error("no carrier was offered")
            // The factory hands the carrier over before the gateway calls start() on it.
            waitFor { carrier.offered }
            assertTrue("the gateway must offer", carrier.offered)
            assertEquals(1, carrier.ice.size)

            // The channel opens: the gateway announces `use dc` and hands the session to WebRTC.
            carrier.openChannel()
            val transport = transports.poll(5, TimeUnit.SECONDS) ?: error("no Transport for the data channel")
            assertEquals("webrtc", transport.label)
            assertTrue(gateway.path == "webrtc")
            val announcement = texts.poll(5, TimeUnit.SECONDS) ?: error("no use decision")
            assertEquals("dc", app.tether.core.remote.RtcSignal.parse(announcement)?.path?.wire)

            val received = LinkedBlockingQueue<ByteArray>()
            transport.start({ bytes, n -> received.offer(bytes.copyOf(n)) }, {})
            carrier.deliver(byteArrayOf(4, 5, 6))
            assertArrayEquals(byteArrayOf(4, 5, 6), received.poll(5, TimeUnit.SECONDS))
            transport.write(byteArrayOf(7, 8))
            assertArrayEquals(byteArrayOf(7, 8), carrier.sent.poll(5, TimeUnit.SECONDS))
            // The relay never sees a record of a session that runs on the data channel.
            assertNull(fromGateway.poll(200, TimeUnit.MILLISECONDS))

            // A network change renegotiates instead of dropping the session.
            gateway.networkChanged(true)
            assertTrue("no ICE restart", carrier.restarts.poll(5, TimeUnit.SECONDS) != null)
            assertEquals("linked", gateway.state)
        } finally {
            gateway.stop()
            Thread.sleep(100)
            runCatching { server.shutdown() }
        }
    }

    @Test fun aCarrierThatFailsLeavesTheSessionOnTheRelay() {
        val server = MockWebServer()
        server.start()
        val relay = server.url("/").toString().trimEnd('/')
        val opened = CountDownLatch(1)
        val texts = LinkedBlockingQueue<String>()
        val serverListener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                opened.countDown()
                webSocket.send("{\"t\":\"peer\",\"state\":\"joined\"}")
            }
            override fun onMessage(webSocket: WebSocket, text: String) { texts.offer(text) }
        }
        server.enqueue(http("{\"ok\":true,\"expiresAtMs\":1}"))
        server.enqueue(http("{\"ticket\":\"$ticket\",\"expiresInMs\":60000,\"roomExpiresAtMs\":2}"))
        server.enqueue(upgrade(serverListener))
        server.enqueue(http("""{"urls":["turn:example.com:3478"],"username":"u","password":"p"}"""))

        val transports = LinkedBlockingQueue<Transport>()
        val carriers = LinkedBlockingQueue<FakeCarrier>()
        val gateway = RemoteGateway(
            deliverTransport = { transports.offer(it) },
            config = { config(relay) },
            carriers = { callbacks -> FakeCarrier(callbacks).also { carriers.offer(it) } },
        )
        try {
            gateway.start()
            assertTrue(opened.await(5, TimeUnit.SECONDS))
            val carrier = carriers.poll(5, TimeUnit.SECONDS) ?: error("no carrier was offered")
            carrier.fail("ICE failed")
            val transport = transports.poll(5, TimeUnit.SECONDS) ?: error("no fallback Transport")
            assertEquals("remote", transport.label)
            assertEquals("ws", gateway.path)
            val announcement = texts.poll(5, TimeUnit.SECONDS) ?: error("no use decision")
            assertEquals("ws", app.tether.core.remote.RtcSignal.parse(announcement)?.path?.wire)
        } finally {
            gateway.stop()
            Thread.sleep(100)
            runCatching { server.shutdown() }
        }
    }

    @Test fun wsUrlUsesSecureSocketForHttpsAndPlainForTests() {
        assertEquals("wss://bridge.example.com:443/v1/ws", RemoteGateway.wsUrl("https://bridge.example.com:443", "/v1/ws"))
        assertEquals("ws://127.0.0.1:8080/v1/ws", RemoteGateway.wsUrl("http://127.0.0.1:8080/", "/v1/ws"))
        assertEquals("Tether phone", RemoteApi.gatewayName("Tether phone"))
        assertEquals("Android phone", RemoteApi.gatewayName("   "))
        assertTrue(RemoteApi.gatewayName("a\nb").none { it.code < 0x20 })
    }

    private fun waitFor(ms: Long = 3000, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            if (condition()) return
            Thread.sleep(10)
        }
        assertTrue("condition not reached", condition())
    }

    /**
     * A carrier that behaves like the WebRTC one without the native stack: it records what the
     * gateway asks for, and the test decides when the channel opens or the negotiation fails.
     * This tests the gateway's decision wiring; the real stack is exercised on a device, and the
     * shared rules in `:core` are tested on their own.
     */
    private class FakeCarrier(override val callbacks: CarrierCallbacks) : RemoteCarrier {
        val ice = ArrayList<IceServerConfig>()
        val sent = LinkedBlockingQueue<ByteArray>()
        val restarts = LinkedBlockingQueue<Boolean>()
        @Volatile var offered = false
        @Volatile override var state: String = "new"

        override fun start(ice: List<IceServerConfig>, offer: Boolean) {
            this.ice.addAll(ice)
            offered = offer
            state = "offering"
        }

        override fun accept(signal: app.tether.core.remote.RtcSignal) = Unit
        override fun send(bytes: ByteArray): Boolean {
            sent.offer(bytes)
            return true
        }

        override fun restartIce() {
            restarts.offer(true)
        }

        override fun close() {
            state = "closed"
        }

        fun openChannel() {
            state = "open"
            callbacks.onOpen()
        }

        fun fail(why: String) {
            state = "failed"
            callbacks.onFailed(why)
        }

        fun deliver(bytes: ByteArray) = callbacks.onMessage(bytes)
    }
}
