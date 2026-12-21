package app.tether.client.screens

import app.tether.client.link.BleCentral
import app.tether.client.screens.ClientFixture.app
import app.tether.core.PairingCode
import app.tether.core.remote.RemotePairing
import app.tether.remote.RemoteSettings
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The client's single link (local Bluetooth + remote room): the pairing QR code decides. With remote items
 * (`relay`, `room`, `secret`) the room is stored and the remote link starts at once; a local-only code clears
 * any earlier room; unpairing forgets both.
 */
@RunWith(ScreenRunner::class)
class ClientLinkTest {
    private val room = "AAECAwQFBgcICQoLDA0ODw"
    private val secret = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"

    // Port 9 refuses at once: the test never touches the network.
    private val remote = RemotePairing("https://127.0.0.1:9", room, secret)

    private fun waitFor(timeoutMs: Long = 6_000, what: String, cond: () -> Boolean) {
        val until = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < until) {
            if (cond()) return
            Thread.sleep(10)
        }
        error("timed out waiting for $what")
    }

    @Test fun aRemotePairingStoresTheRoomAndStartsTheRemoteLink() {
        Screens.fresh()
        val code = PairingCode(ByteArray(65) { 4 }, ByteArray(16) { 1 }, "Test phone")
        app.pair(code, remote)
        Screens.idle()
        val cfg = app.remoteSettings.load()
        assertNotNull("the remote room is stored", cfg)
        assertEquals("https://127.0.0.1:9", cfg!!.relay)
        assertEquals(room, cfg.room)
        assertEquals(secret, cfg.secret)
        assertArrayEquals(code.peripheralKey, app.identity.peerKey)
        assertEquals("Test phone", app.identity.peerName)
        assertArrayEquals("the pairing token is kept until the session comes up", code.token, app.identity.pendingToken)
        assertTrue(app.remoteConfigured())
        waitFor(what = "the remote link to run") { app.link.remote.isRunning }
        // No Bluetooth permission in this test: the local link is not started and the UI state stays paired.
        assertTrue(app.link.remote.state == BleCentral.State.CONNECTING || app.link.remote.state == BleCentral.State.SEARCHING)
        assertFalse(app.link.isConnected)

        app.unpair()
        Screens.idle()
        waitFor(what = "the remote link to stop") { !app.link.remote.isRunning || app.link.remote.phase == "off" }
        assertNull(app.remoteSettings.load())
        assertNull(app.identity.peerKey)
        assertNull(app.identity.pendingToken)
        assertFalse(app.identity.isPaired)
        assertTrue(app.link.state == BleCentral.State.UNPAIRED || app.link.state == BleCentral.State.OFF)
    }

    @Test fun aLocalOnlyPairingClearsAnyEarlierRoom() {
        Screens.fresh()
        val first = PairingCode(ByteArray(65) { 4 }, ByteArray(16) { 1 }, "Phone A")
        app.pair(first, remote)
        Screens.idle()
        waitFor(what = "the remote room") { app.remoteSettings.load() != null }
        waitFor(what = "the remote link to run") { app.link.remote.isRunning }

        // The phone shows a local pairing window (no remote items): the old room is cleared.
        val second = PairingCode(ByteArray(65) { 9 }, ByteArray(16) { 2 }, "Phone B")
        app.pair(second, null)
        Screens.idle()
        assertNull("a local pairing clears the remote room", app.remoteSettings.load())
        assertArrayEquals(second.peripheralKey, app.identity.peerKey)
        assertEquals("Phone B", app.identity.peerName)
        assertNull("the local pairing keeps no remote token", app.identity.pendingToken)
        waitFor(what = "the remote link to stop") { !app.link.remote.isRunning || app.link.remote.phase == "off" }

        app.unpair()
        Screens.idle()
        assertNull(app.identity.peerKey)
    }

    @Test fun aBrokenRemoteLinkLeavesTheLinkUnpaired() {
        Screens.fresh()
        app.identity.peerKey = ByteArray(65) { 4 }
        app.identity.peerName = "Test phone"
        // A remote room with a bad secret: load() rejects it, so no remote link runs.
        app.remoteSettings.save(RemoteSettings.Config("https://127.0.0.1:9", room, "bad", 0))
        assertNull(app.remoteSettings.load())
        app.changed()
        Screens.idle()
        assertTrue(app.identity.isPaired)
        assertFalse(app.link.isConnected)
    }
}
