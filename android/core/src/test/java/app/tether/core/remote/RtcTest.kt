package app.tether.core.remote

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RtcTest {
    /** A frame of exactly the shape the apps exchange, without a long escaped literal. */
    private fun offerFrame(sdpChars: Int): String = JSONObject()
        .put("t", "rtc").put("v", 1).put("kind", "offer").put("sdp", "x".repeat(sdpChars))
        .toString()

    @Test
    fun offerRoundTrip() {
        val sdp = "v=0\r\no=- 1 2 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\nm=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n"
        val text = RtcSignal(RtcSignal.Kind.OFFER, sdp = sdp).encode()
        assertNotNull(text)
        val parsed = RtcSignal.parse(text!!)
        assertEquals(RtcSignal.Kind.OFFER, parsed?.kind)
        assertEquals(sdp, parsed?.sdp)
        assertNull(parsed?.path)
        assertEquals("rtc", JSONObject(text).getString("t"))
        assertEquals(1, JSONObject(text).getInt("v"))
    }

    @Test
    fun iceAndDecisionRoundTrip() {
        val ice = RtcSignal(RtcSignal.Kind.ICE, candidate = "candidate:1 1 udp 1 10.0.0.1 5000 typ host", sdpMid = "0", sdpMLineIndex = 0)
        val back = RtcSignal.parse(ice.encode()!!)
        assertEquals(RtcSignal.Kind.ICE, back?.kind)
        assertEquals("0", back?.sdpMid)
        assertEquals(0, back?.sdpMLineIndex)

        // A mid-less candidate (some stacks emit those) is still valid.
        assertNotNull(RtcSignal.parse(RtcSignal(RtcSignal.Kind.ICE, candidate = "candidate:2 1 tcp 1 1.2.3.4 9 typ host").encode()!!))

        val use = RtcSignal(RtcSignal.Kind.USE, path = RtcSignal.Path.DATACHANNEL)
        assertEquals(RtcSignal.Path.DATACHANNEL, RtcSignal.parse(use.encode()!!)?.path)
        assertEquals(
            RtcSignal.Path.WEBSOCKET,
            RtcSignal.parse(RtcSignal(RtcSignal.Kind.USE, path = RtcSignal.Path.WEBSOCKET).encode()!!)?.path,
        )
        assertNull(RtcSignal(RtcSignal.Kind.USE).encode())
        assertNull(RtcSignal.parse(JSONObject().put("t", "rtc").put("v", 1)
            .put("kind", "use").put("path", "carrier-pigeon").toString()))
    }

    @Test
    fun rejectsForeignBrokenAndOversizedMessages() {
        assertNull(RtcSignal.parse(JSONObject().put("t", "hello").put("role", "client").toString()))
        assertNull(RtcSignal.parse(JSONObject().put("t", "peer").put("state", "joined").toString()))
        assertNull(RtcSignal.parse("not json"))
        assertNull(RtcSignal.parse(JSONObject().put("t", "rtc").put("kind", "offer").put("sdp", "x").toString()))
        assertNull(RtcSignal.parse(JSONObject().put("t", "rtc").put("v", 2).put("kind", "offer").put("sdp", "x").toString()))
        assertNull(RtcSignal.parse(JSONObject().put("t", "rtc").put("v", 1).put("kind", "telepathy").toString()))
        assertNull(RtcSignal.parse(JSONObject().put("t", "rtc").put("v", 1).put("kind", "offer").toString()))
        assertNull(RtcSignal.parse(offerFrame(RtcSignal.MAX_SDP + 1)))
        assertNull(RtcSignal.parse(JSONObject().put("t", "rtc").put("v", 1)
            .put("kind", "ice").put("candidate", "").toString()))
        assertNull(RtcSignal(RtcSignal.Kind.ICE, candidate = "x".repeat(RtcSignal.MAX_CANDIDATE + 1)).encode())
        assertNull(RtcSignal(RtcSignal.Kind.OFFER, sdp = "x".repeat(RtcSignal.MAX_SDP + 1)).encode())
        // A text frame the server would refuse (16 KiB) is refused before it reaches the socket.
        assertNull(RtcSignal.parse(offerFrame(RtcSignal.MAX_TEXT)))
    }

    @Test
    fun gatewayUsesTheDataChannelWhenItOpens() {
        val policy = RtcPathPolicy(RtcPathPolicy.Role.GATEWAY, deadlineMs = 4_000)
        assertEquals(RtcPathPolicy.Path.WEBSOCKET, policy.path(nowMs = 0)) // nothing started: no session
        policy.onPeerJoined(nowMs = 1_000)
        assertEquals(RtcPathPolicy.Path.PENDING, policy.path(nowMs = 2_000))
        assertNull(policy.announcement(nowMs = 2_000))
        policy.onDataChannelOpen(nowMs = 1_800)
        assertEquals(RtcPathPolicy.Path.DATACHANNEL, policy.path(nowMs = 1_900))
        assertEquals(RtcSignal.Path.DATACHANNEL, policy.announcement(nowMs = 1_900))
        assertNull(policy.announcement(nowMs = 2_000))                   // announced once
        assertTrue(policy.dataChannelOpen)
    }

    @Test
    fun gatewayFallsBackWhenTheDataChannelNeverOpens() {
        val policy = RtcPathPolicy(RtcPathPolicy.Role.GATEWAY, deadlineMs = 4_000)
        policy.onPeerJoined(nowMs = 0)
        assertEquals(RtcPathPolicy.Path.PENDING, policy.path(nowMs = 3_999))
        // The gateway's own deadline announces the WebSocket path, so the client does not have to guess.
        assertEquals(RtcSignal.Path.WEBSOCKET, policy.announcement(nowMs = 4_000))
        assertEquals(RtcPathPolicy.Path.WEBSOCKET, policy.path(nowMs = 4_000))
    }

    @Test
    fun gatewayFallsBackWhenNegotiationFails() {
        val policy = RtcPathPolicy(RtcPathPolicy.Role.GATEWAY, deadlineMs = 4_000)
        policy.onPeerJoined(nowMs = 0)
        policy.onDataChannelFailed(nowMs = 500)
        assertEquals(RtcPathPolicy.Path.WEBSOCKET, policy.path(nowMs = 600))
        assertEquals(RtcSignal.Path.WEBSOCKET, policy.announcement(nowMs = 600))
        assertTrue(policy.dataChannelFailed)
        assertFalse(policy.dataChannelOpen)
    }

    @Test
    fun clientObeysTheGatewaysDecisionAndNeverItsOwnChannel() {
        val policy = RtcPathPolicy(RtcPathPolicy.Role.CLIENT, deadlineMs = 4_000)
        policy.onPeerJoined(nowMs = 0)
        policy.onDataChannelOpen(nowMs = 700)
        // The channel being open is not a decision: the gateway announces which carrier is used.
        assertEquals(RtcPathPolicy.Path.PENDING, policy.path(nowMs = 900))
        assertNull(policy.announcement(nowMs = 900))                     // a client never announces
        policy.onDecision(RtcSignal.Path.DATACHANNEL, nowMs = 1_000)
        assertEquals(RtcPathPolicy.Path.DATACHANNEL, policy.path(nowMs = 1_000))
    }

    @Test
    fun clientFallsBackAtTheDeadlineAndIgnoresALateDecision() {
        val policy = RtcPathPolicy(RtcPathPolicy.Role.CLIENT, deadlineMs = 4_000)
        policy.onPeerJoined(nowMs = 0)
        assertEquals(RtcPathPolicy.Path.PENDING, policy.path(nowMs = 3_999))
        assertEquals(RtcPathPolicy.Path.WEBSOCKET, policy.path(nowMs = 4_000))
        // A late `use dc` cannot move a session whose sealed records already went over the WebSocket.
        policy.onDecision(RtcSignal.Path.DATACHANNEL, nowMs = 4_100)
        assertEquals(RtcPathPolicy.Path.WEBSOCKET, policy.path(nowMs = 4_100))
    }

    @Test
    fun aLateDataChannelDoesNotMoveASessionThatAlreadyFellBack() {
        val policy = RtcPathPolicy(RtcPathPolicy.Role.GATEWAY, deadlineMs = 4_000)
        policy.onPeerJoined(nowMs = 0)
        policy.onDataChannelFailed(nowMs = 100)
        assertEquals(RtcPathPolicy.Path.WEBSOCKET, policy.path(nowMs = 200))
        policy.onDataChannelOpen(nowMs = 300)                            // arrives too late
        assertEquals(RtcPathPolicy.Path.WEBSOCKET, policy.path(nowMs = 400))
        assertTrue(policy.dataChannelOpen)
    }

    @Test
    fun noCarrierUsesTheRelayAtOnce() {
        val client = RtcPathPolicy(RtcPathPolicy.Role.CLIENT, deadlineMs = 4_000)
        client.onPeerJoined(nowMs = 0)
        client.noCarrier()
        assertEquals(RtcPathPolicy.Path.WEBSOCKET, client.path(nowMs = 10))
        assertTrue(client.dataChannelFailed)

        val gateway = RtcPathPolicy(RtcPathPolicy.Role.GATEWAY, deadlineMs = 4_000)
        gateway.onPeerJoined(nowMs = 0)
        gateway.noCarrier()
        assertEquals(RtcSignal.Path.WEBSOCKET, gateway.announcement(nowMs = 10))
    }

    @Test
    fun aNewPeerStartsAFreshDecision() {
        val policy = RtcPathPolicy(RtcPathPolicy.Role.GATEWAY, deadlineMs = 4_000)
        policy.onPeerJoined(nowMs = 0)
        policy.onDataChannelFailed(nowMs = 100)
        assertEquals(RtcPathPolicy.Path.WEBSOCKET, policy.path(nowMs = 200))
        policy.onPeerJoined(nowMs = 60_000)
        assertEquals(RtcPathPolicy.Path.PENDING, policy.path(nowMs = 60_100))
        assertFalse(policy.dataChannelFailed)
        policy.reset()
        assertEquals(RtcPathPolicy.Path.WEBSOCKET, policy.path(nowMs = 60_200))
    }
}
