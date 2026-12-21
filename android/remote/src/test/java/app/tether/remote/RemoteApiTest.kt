package app.tether.remote

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The shared remote module's signaling HTTP API against a real local server (MockWebServer, protocol/REMOTE.md §2):
 * the join, register and TURN bodies, the ticket and expiry parsing, and the server's error messages.
 */
class RemoteApiTest {
    private val room = "AAECAwQFBgcICQoLDA0ODw"
    private val secret = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"
    private val ticket = "A".repeat(43)

    private fun json(status: Int, body: String) = MockResponse().setResponseCode(status)
        .setHeader("Content-Type", "application/json").setBody(body)

    @Test fun joinSendsTheRoomSecretAndRole() {
        val server = MockWebServer()
        server.start()
        val relay = server.url("/").toString().trimEnd('/')
        server.enqueue(json(200, "{\"ticket\":\"$ticket\",\"expiresInMs\":60000,\"roomExpiresAtMs\":123}"))
        try {
            val join = RemoteApi().join(relay, room, secret, "client")
            assertEquals(ticket, join.ticket)
            assertEquals(123L, join.roomExpiresAtMs)
            val request = server.takeRequest()
            assertEquals("/v1/rooms/join", request?.path)
            assertEquals("application/json; charset=utf-8", request?.getHeader("Content-Type"))
            val body = JSONObject(request?.body?.readUtf8().orEmpty())
            assertEquals(room, body.getString("room"))
            assertEquals(secret, body.getString("secret"))
            assertEquals("client", body.getString("role"))
        } finally {
            runCatching { server.shutdown() }
        }
    }

    @Test fun registerAndRotateCarryTheGatewayNameAndTheNewSecret() {
        val server = MockWebServer()
        server.start()
        val relay = server.url("/").toString().trimEnd('/')
        val newSecret = "BBECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"
        server.enqueue(json(201, "{\"ok\":true,\"expiresAtMs\":555}"))
        server.enqueue(json(200, "{\"ok\":true,\"expiresAtMs\":777}"))
        try {
            val api = RemoteApi()
            assertEquals(555L, api.register(relay, room, secret, "Pixel phone"))
            assertEquals(777L, api.rotate(relay, room, secret, newSecret))
            val register = server.takeRequest()
            assertEquals("/v1/rooms", register?.path)
            val rbody = JSONObject(register?.body?.readUtf8().orEmpty())
            assertEquals("Pixel phone", rbody.getString("gatewayName"))
            assertEquals(room, rbody.getString("room"))
            val rotate = server.takeRequest()
            assertEquals("/v1/rooms/rotate", rotate?.path)
            val tbody = JSONObject(rotate?.body?.readUtf8().orEmpty())
            assertEquals(secret, tbody.getString("secret"))
            assertEquals(newSecret, tbody.getString("newSecret"))
        } finally {
            runCatching { server.shutdown() }
        }
    }

    @Test fun turnAnswersAreParsedAndStunGetsNoCredentials() {
        val server = MockWebServer()
        server.start()
        val relay = server.url("/").toString().trimEnd('/')
        server.enqueue(json(200, "{\"urls\":[\"turn:203.0.113.5:3478?transport=udp\",\"stun:203.0.113.5:3478\"]," +
            "\"username\":\"1700000000:$room\",\"password\":\"cGFzcw==\",\"ttlSeconds\":3600}"))
        try {
            val answer = RemoteApi().turn(relay, room, secret)
            val servers = TurnConfig.parse(answer)
            assertEquals(2, servers.size)
            assertEquals("turn:203.0.113.5:3478?transport=udp", servers[0].url)
            assertEquals("1700000000:$room", servers[0].username)
            assertEquals("cGFzcw==", servers[0].password)
            assertEquals("stun:203.0.113.5:3478", servers[1].url)
            assertNull("STUN takes no credentials", servers[1].username)
            assertNull(servers[1].password)
            val request = server.takeRequest()
            assertEquals("/v1/turn", request?.path)
        } finally {
            runCatching { server.shutdown() }
        }
    }

    @Test fun anErrorAnswerCarriesTheServersMessageAndTheStatus() {
        val server = MockWebServer()
        server.start()
        val relay = server.url("/").toString().trimEnd('/')
        server.enqueue(json(401, "{\"error\":\"wrong room or secret\"}"))
        server.enqueue(json(401, ""))
        server.enqueue(json(503, ""))
        try {
            val api = RemoteApi()
            try {
                api.join(relay, room, secret, "client")
                error("no exception")
            } catch (e: RemoteApi.ApiException) {
                assertEquals(401, e.status)
                assertEquals("wrong room or secret", e.message)
            }
            try {
                api.renew(relay, room, secret)
                error("no exception")
            } catch (e: RemoteApi.ApiException) {
                assertEquals(401, e.status)
                assertEquals("Room or secret not accepted", e.message)
            }
            try {
                api.register(relay, room, secret, "Phone")
                error("no exception")
            } catch (e: RemoteApi.ApiException) {
                assertEquals(503, e.status)
                assertTrue(e.message!!.contains("503"))
            }
        } finally {
            runCatching { server.shutdown() }
        }
    }

    @Test fun turnConfigDropsBadUrlsAndTurnWithoutCredentials() {
        assertTrue(TurnConfig.parse(JSONObject()).isEmpty())
        val parsed = TurnConfig.parse(JSONObject()
            .put("urls", org.json.JSONArray().put("turn:203.0.113.5:3478").put("stun:203.0.113.5:3478"))
            .put("username", "u"))
        assertEquals("TURN without a password is dropped", 1, parsed.size)
        assertEquals("stun:203.0.113.5:3478", parsed[0].url)
        assertTrue(TurnConfig.parse(JSONObject()
            .put("urls", org.json.JSONArray().put("http://not-ice.example").put("turn:" + "x".repeat(TurnConfig.MAX_URL + 1)))
            .put("username", "u").put("password", "p")).isEmpty())
    }
}
