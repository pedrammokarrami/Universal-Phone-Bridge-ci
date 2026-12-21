package app.tether.link

import app.tether.remote.TurnConfig
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** `POST /v1/turn` is the only source of ICE servers; these are the shapes coturn's REST API returns. */
class TurnConfigTest {
    @Test fun turnAndStunUrlsWithCredentials() {
        val json = JSONObject(
            """{"urls":["turn:bridge.example.com:3478?transport=udp","turn:bridge.example.com:3478?transport=tcp",
               "stun:bridge.example.com:3478"],"username":"1735689600:AAECAwQFBgcICQoLDA0ODw",
               "password":"c2VjcmV0","ttlSeconds":3600}""",
        )
        val servers = TurnConfig.parse(json)
        assertEquals(3, servers.size)
        assertEquals("turn:bridge.example.com:3478?transport=udp", servers[0].url)
        assertEquals("1735689600:AAECAwQFBgcICQoLDA0ODw", servers[0].username)
        assertEquals("c2VjcmV0", servers[0].password)
        // STUN is unauthenticated: credentials on it would only be sent to a server that ignores them.
        assertNull(servers[2].username)
        assertNull(servers[2].password)
    }

    @Test fun missingOrForeignUrlsYieldNothing() {
        assertTrue(TurnConfig.parse(JSONObject("{}")).isEmpty())
        assertTrue(TurnConfig.parse(JSONObject("""{"urls":[]}""")).isEmpty())
        assertTrue(TurnConfig.parse(JSONObject("""{"urls":["https://example.com"]}""")).isEmpty())
        assertTrue(TurnConfig.parse(JSONObject("""{"urls":[""]}""")).isEmpty())
        // A TURN URL without credentials would only fail every allocation.
        assertTrue(TurnConfig.parse(JSONObject("""{"urls":["turn:example.com:3478"]}""")).isEmpty())
        assertTrue(TurnConfig.parse(JSONObject("""{"urls":["stun:example.com"],"username":"","password":""}""")).size == 1)
        val long = "turn:" + "a".repeat(TurnConfig.MAX_URL) + ":3478"
        assertTrue(TurnConfig.parse(JSONObject().put("urls", org.json.JSONArray().put(long))
            .put("username", "u").put("password", "p")).isEmpty())
    }
}
