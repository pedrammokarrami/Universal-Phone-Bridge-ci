package app.tether.link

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
}
