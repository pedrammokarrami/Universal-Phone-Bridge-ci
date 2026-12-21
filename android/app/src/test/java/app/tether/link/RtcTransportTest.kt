package app.tether.link

import app.tether.core.remote.RtcSignal
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The data channel as a Tether Transport: the frames the server and the Tether layer see. The
 * WebRTC stack itself is not involved here (it needs a device); its contract — one record per
 * binary message, in order — is what this holds to.
 */
class RtcTransportTest {
    private class Carrier : RemoteCarrier {
        val sent = CopyOnWriteArrayList<ByteArray>()
        var open = true
        override val callbacks = CarrierCallbacks({ true }, {}, {}, {}, {}, {})
        override val state = "open"
        override fun start(ice: List<IceServerConfig>, offer: Boolean) = Unit
        override fun accept(signal: RtcSignal) = Unit
        override fun send(bytes: ByteArray): Boolean {
            if (!open) return false
            sent.add(bytes)
            return true
        }
        override fun restartIce() = Unit
        override fun close() { open = false }
    }

    @Test fun recordsBeforeTheConnectionAttachesAreHeldThenReplayed() {
        val transport = RtcTransport(Carrier(), "webrtc:room") {}
        // The gateway's HELLO crosses the channel before Hub.onTransport attached a reader.
        transport.received(byteArrayOf(1, 2))
        transport.received(byteArrayOf(3))

        val seen = ArrayList<ByteArray>()
        val closed = ArrayList<Boolean>()
        transport.start({ bytes, n -> seen.add(bytes.copyOf(n)) }, { closed.add(true) })
        assertEquals(2, seen.size)
        assertArrayEquals(byteArrayOf(1, 2), seen[0])
        assertArrayEquals(byteArrayOf(3), seen[1])
        assertTrue(closed.isEmpty())

        transport.received(byteArrayOf(4))
        assertEquals(3, seen.size)
        assertArrayEquals(byteArrayOf(4), seen[2])
    }

    @Test fun aClosedTransportDropsLateRecordsAndEndsOnce() {
        val transport = RtcTransport(Carrier(), "webrtc:room") {}
        var ended = 0
        val seen = ArrayList<ByteArray>()
        transport.start({ bytes, n -> seen.add(bytes.copyOf(n)) }, { ended += 1 })

        val carrier = Carrier()
        val other = RtcTransport(carrier, "webrtc:room") { ended += 1 }
        other.start({ _, _ -> }, {})
        other.close()
        other.close()                       // idempotent: one close, one finished
        assertEquals(1, ended)
        other.received(byteArrayOf(9))      // dropped: nothing reads a closed pipe
        assertEquals(0, seen.size)

        transport.close()
        assertEquals(1, ended)
    }

    @Test fun aFailedSendEndsTheSessionInsteadOfLosingARecord() {
        val carrier = Carrier()
        val transport = RtcTransport(carrier, "webrtc:room") {}
        transport.start({ _, _ -> }, {})
        transport.write(byteArrayOf(7))
        assertArrayEquals(byteArrayOf(7), carrier.sent.single())

        carrier.open = false
        val failure = runCatching { transport.write(byteArrayOf(8)) }.exceptionOrNull()
        assertTrue("a refused record must break the pipe, not vanish", failure is IOException)

        // After close, a write is refused for the same reason: the Tether layer sees a dead pipe.
        transport.close()
        assertTrue(runCatching { transport.write(byteArrayOf(9)) }.exceptionOrNull() is IOException)
    }
}
