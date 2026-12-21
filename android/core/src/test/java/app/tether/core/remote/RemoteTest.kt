package app.tether.core.remote

import app.tether.core.Bytes
import app.tether.core.PairingCode
import app.tether.core.P256
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Remote pairing, auth and local-first policy, held to protocol/remote-vectors.json. */
class RemoteTest {
    private val vectors: JSONObject by lazy {
        val stream = javaClass.getResourceAsStream("/remote-vectors.json")
            ?: error("remote-vectors.json is not on the test classpath")
        stream.use { JSONObject(String(it.readBytes(), Charsets.UTF_8)) }
    }

    @Test fun remotePairingLinkRoundTrip() {
        val room = vectors.getString("room")
        val secret = vectors.getString("secret")
        val remoteLink = vectors.getString("remoteLink")
        val baseLink = vectors.getString("pairLink")

        val parsed = RemotePairing.parse(remoteLink)
        assertNotNull(parsed)
        val remote = parsed!!
        assertEquals("https://bridge.example.com:8443", remote.relay)
        assertEquals(room, remote.room)
        assertEquals(secret, remote.secret)
        assertTrue(RemotePairing.validRoom(room))
        assertTrue(RemotePairing.validSecret(secret))

        // The existing Tether reader still accepts the extended link and ignores the extra items.
        val extended = PairingCode.parse(remoteLink)
        val base = PairingCode.parse(baseLink)
        assertNotNull(extended)
        assertNotNull(base)
        val baseCode = base!!
        val extendedCode = extended!!
        assertArrayEquals(baseCode.peripheralKey, extendedCode.peripheralKey)
        assertArrayEquals(baseCode.token, extendedCode.token)
        assertEquals(baseCode.deviceName, extendedCode.deviceName)

        // Building the extended link from the base link gives the vector back.
        assertEquals(remoteLink, RemotePairing.withRemote(baseLink, remote))
        // A link that already carries remote items is not extended twice.
        assertNull(RemotePairing.withRemote(remoteLink, remote))
        // A local-only link has no remote items.
        assertNull(RemotePairing.parse(baseLink))
        assertNull(RemotePairing.withRemote("tether1:abc", remote))
    }

    @Test fun relayUrlRulesAndEncoding() {
        val relay = vectors.getString("relay")
        val relayWithPort = vectors.getString("relayWithPort")
        assertEquals(relay, RemotePairing.normalizeRelay(relay))
        assertEquals(relay, RemotePairing.normalizeRelay("$relay/"))
        assertEquals(relay, RemotePairing.normalizeRelay("  HTTPS://BRIDGE.EXAMPLE.COM/  "))
        assertEquals(relayWithPort, RemotePairing.normalizeRelay(relayWithPort))
        assertEquals(relayWithPort, RemotePairing.normalizeRelay("$relayWithPort/"))
        assertNull(RemotePairing.normalizeRelay(""))
        assertNull(RemotePairing.normalizeRelay("https://" + "a".repeat(300) + ".com"))

        val invalid = vectors.getJSONArray("invalidRelays")
        for (index in 0 until invalid.length()) {
            assertNull("relay accepted: ${invalid.getString(index)}", RemotePairing.normalizeRelay(invalid.getString(index)))
        }

        val encoded = vectors.getString("relayEncoded")
        assertEquals(encoded, RemotePairing.percentEncode(relayWithPort))
        assertEquals(relayWithPort, RemotePairing.percentDecode(encoded))
        assertEquals("AZaz09-._~", RemotePairing.percentDecode(RemotePairing.percentEncode("AZaz09-._~")))
        assertEquals("a+b", RemotePairing.percentDecode("a+b"))
        assertEquals("\u0641\u0627\u0631\u0633\u06cc", RemotePairing.percentDecode(RemotePairing.percentEncode("\u0641\u0627\u0631\u0633\u06cc")))
        assertNull(RemotePairing.percentDecode("bad%2"))
        assertNull(RemotePairing.percentDecode("bad%ZZ"))
        assertNull(RemotePairing.percentDecode("%C3%28"))
    }

    @Test fun roomSecretAndPushValidation() {
        val room = vectors.getString("room")
        val secret = vectors.getString("secret")
        val invalidRooms = vectors.getJSONArray("invalidRooms")
        for (index in 0 until invalidRooms.length()) {
            assertFalse("room accepted: ${invalidRooms.getString(index)}", RemotePairing.validRoom(invalidRooms.getString(index)))
        }
        val invalidSecrets = vectors.getJSONArray("invalidSecrets")
        for (index in 0 until invalidSecrets.length()) {
            assertFalse("secret accepted: ${invalidSecrets.getString(index)}", RemotePairing.validSecret(invalidSecrets.getString(index)))
        }

        val push = vectors.getString("pushToken")
        assertTrue(RemoteAuth.validPushToken(push))
        assertTrue(RemoteAuth.validPushToken(push.uppercase()))
        val invalidPush = vectors.getJSONArray("invalidPushTokens")
        for (index in 0 until invalidPush.length()) {
            assertFalse("push token accepted: ${invalidPush.getString(index)}", RemoteAuth.validPushToken(invalidPush.getString(index)))
        }

        // The server stores SHA-256 of the decoded 32 secret bytes.
        val hash = RemoteAuth.secretHash(secret)
        assertNotNull(hash)
        val hashBytes = hash!!
        assertEquals(32, hashBytes.size)
        assertEquals(vectors.getString("secretHashHex"), Bytes.hex(hashBytes))
        assertEquals(vectors.getString("secretHashHex"), RemoteAuth.secretHashHex(secret))
        assertNull(RemoteAuth.secretHash("short"))
        assertNull(RemoteAuth.secretHashHex(room))

        // The parsed link keeps the same secret and hash.
        val parsed = RemotePairing.parse(vectors.getString("remoteLink"))!!
        assertEquals(Bytes.hex(P256.sha256(Bytes.unb64url(parsed.secret))), vectors.getString("secretHashHex"))
    }

    @Test fun parseRejectsBrokenExtraItems() {
        val base = vectors.getString("pairLink")
        val room = vectors.getString("room")
        val secret = vectors.getString("secret")
        val relay = "https%3A%2F%2Fbridge.example.com"

        // Missing one of the three items.
        assertNull(RemotePairing.parse("$base&relay=$relay&room=$room"))
        assertNull(RemotePairing.parse("$base&relay=$relay&secret=$secret"))
        assertNull(RemotePairing.parse("$base&room=$room&secret=$secret"))
        // An invalid room, secret or relay.
        assertNull(RemotePairing.parse("$base&relay=$relay&room=bad&secret=$secret"))
        assertNull(RemotePairing.parse("$base&relay=$relay&room=$room&secret=bad"))
        assertNull(RemotePairing.parse("$base&relay=http%3A%2F%2Fbridge.example.com&room=$room&secret=$secret"))
        // A duplicated item or a bad escape.
        assertNull(RemotePairing.parse("$base&relay=$relay&relay=$relay&room=$room&secret=$secret"))
        assertNull(RemotePairing.parse("$base&relay=%ZZ&room=$room&secret=$secret"))
        // An unknown query item is still allowed (Tether ignores other items).
        assertNotNull(RemotePairing.parse("$base&x=1&relay=$relay&room=$room&secret=$secret"))
    }

    @Test fun localFirstRemoteAfterTenSecondsAndQuietClose() {
        val policy = TransportPolicy()
        assertEquals(Carrier.NONE, policy.desired(0))
        policy.onLocal(false, 1_000)
        policy.onRemoteAvailable(true)
        assertEquals(Carrier.NONE, policy.desired(10_999))
        assertEquals(Carrier.REMOTE, policy.desired(11_000))

        // Local comes back: local wins at once.
        policy.onLocal(true, 12_000)
        policy.onRemote(true)
        policy.onTraffic(12_000)
        assertEquals(Carrier.LOCAL, policy.desired(12_000))
        assertFalse(policy.shouldCloseRemote(71_999))
        assertTrue(policy.shouldCloseRemote(72_000))
        assertTrue(policy.isLocalConnected)
        assertTrue(policy.isRemoteConnected)

        // Without a local link the remote is never closed for being quiet.
        policy.onLocal(false, 80_000)
        assertFalse(policy.shouldCloseRemote(200_000))
        assertEquals(Carrier.NONE, policy.desired(80_001))
        assertEquals(Carrier.REMOTE, policy.desired(90_000))
    }

    @Test fun activeCallKeepsItsTransport() {
        val policy = TransportPolicy()
        policy.onLocal(false, 0)
        policy.onRemoteAvailable(true)
        policy.onRemote(true)
        policy.onTraffic(0)
        policy.onCall(true)
        assertEquals(Carrier.REMOTE, policy.desired(10_000))

        // Local returns during the call: it is preferred for new sessions, but the
        // remote link carrying the call is not closed until the call ends and is quiet.
        policy.onLocal(true, 20_000)
        policy.onTraffic(20_000)
        assertEquals(Carrier.LOCAL, policy.desired(20_000))
        assertFalse(policy.shouldCloseRemote(200_000))
        policy.onCall(false)
        policy.onTraffic(200_000)
        assertFalse(policy.shouldCloseRemote(259_999))
        assertTrue(policy.shouldCloseRemote(260_000))
    }

    @Test fun serverEventsAndHttpContracts() {
        assertEquals(RemoteEvent.Hello("client"), RemoteEvent.parse("{\"t\":\"hello\",\"role\":\"client\"}"))
        assertEquals(RemoteEvent.Peer("joined"), RemoteEvent.parse("{\"t\":\"peer\",\"state\":\"joined\"}"))
        assertEquals(RemoteEvent.Peer("left"), RemoteEvent.parse("{\"t\":\"peer\",\"state\":\"left\"}"))
        assertEquals(RemoteEvent.Wake(true, null), RemoteEvent.parse("{\"t\":\"wake\",\"pushed\":true}"))
        assertEquals(RemoteEvent.Wake(false, "client online"), RemoteEvent.parse("{\"t\":\"wake\",\"pushed\":false,\"reason\":\"client online\"}"))
        assertEquals(RemoteEvent.Pong, RemoteEvent.parse("{\"t\":\"pong\"}"))
        assertNull(RemoteEvent.parse("not json"))
        assertEquals(RemoteEvent.Opaque("{\"t\":\"offer\"}"), RemoteEvent.parse("{\"t\":\"offer\"}"))

        val room = vectors.getString("room")
        val secret = vectors.getString("secret")
        val join = RemoteHttp.joinBody(room, secret, "gateway")
        assertEquals("gateway", join.getString("role"))
        assertEquals(secret, join.getString("secret"))
        assertEquals("new", RemoteHttp.rotateBody(room, secret, "new").getString("newSecret"))

        val ticket = "A".repeat(43)
        assertEquals(ticket, RemoteHttp.parseTicket("{\"ticket\":\"$ticket\",\"expiresInMs\":60000,\"roomExpiresAtMs\":123}"))
        assertNull(RemoteHttp.parseTicket("{\"ticket\":\"short\"}"))
        assertNull(RemoteHttp.parseTicket("not json"))
        assertEquals(123L, RemoteHttp.parseExpiresAt("{\"roomExpiresAtMs\":123}"))
        assertEquals(456L, RemoteHttp.parseExpiresAt("{\"expiresAtMs\":456}"))
        assertNull(RemoteHttp.parseExpiresAt("{\"ok\":true}"))
        assertEquals("wrong room or secret", RemoteHttp.parseError("{\"error\":\"wrong room or secret\"}"))
        assertNull(RemoteHttp.parseError("{}"))
    }

    @Test fun unavailableRemoteAndRepeatedEvents() {
        val policy = TransportPolicy()
        policy.onLocal(false, 0)
        policy.onRemoteAvailable(false)
        assertEquals(Carrier.NONE, policy.desired(30_000))
        policy.onRemoteAvailable(true)
        assertEquals(Carrier.REMOTE, policy.desired(30_000))
        policy.onRemote(true)
        policy.onRemoteAvailable(false)
        assertFalse(policy.isRemoteConnected)
        assertEquals(Carrier.NONE, policy.desired(30_000))

        // The local link comes back and goes away again: the grace restarts.
        policy.onLocal(true, 99_000)
        policy.onLocal(false, 100_000)
        policy.onLocal(false, 102_000)
        policy.onRemoteAvailable(true)
        assertEquals(Carrier.NONE, policy.desired(109_999))
        assertEquals(Carrier.REMOTE, policy.desired(110_000))
    }
}
