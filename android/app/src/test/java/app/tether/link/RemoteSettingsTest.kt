package app.tether.link

import android.content.Context
import app.tether.TetherApp
import app.tether.core.PairingCode
import app.tether.core.remote.RemotePairing
import app.tether.remote.RemoteSettings
import app.tether.screens.ScreenRunner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment

/** The remote room settings on a real Android SharedPreferences (Robolectric). */
@RunWith(ScreenRunner::class)
class RemoteSettingsTest {
    private val app get() = RuntimeEnvironment.getApplication() as TetherApp
    private val settings get() = app.remoteSettings
    private val prefs get() = app.getSharedPreferences("remote", Context.MODE_PRIVATE)

    @Before fun clear() {
        settings.clear()
        prefs.edit().clear().commit()
    }

    @Test fun saveLoadUpdateExpiryAndClear() {
        assertNull(settings.load())
        val room = RemoteSettings.randomBase64(16)
        val secret = RemoteSettings.randomBase64(32)
        assertTrue(RemotePairing.validRoom(room))
        assertTrue(RemotePairing.validSecret(secret))
        val cfg = RemoteSettings.Config("https://bridge.example.com:8443", room, secret, 5000)
        settings.save(cfg)
        val loaded = settings.load()
        assertEquals("https://bridge.example.com:8443", loaded?.relay)
        assertEquals(room, loaded?.room)
        assertEquals(secret, loaded?.secret)
        assertEquals(5000L, loaded?.expiresAtMs)
        assertEquals(RemotePairing("https://bridge.example.com:8443", room, secret), loaded?.pairing)

        settings.updateExpiry(9000)
        assertEquals(9000L, settings.load()?.expiresAtMs)
        settings.updateExpiry(-1)
        assertEquals(9000L, settings.load()?.expiresAtMs)

        settings.clear()
        assertNull(settings.load())
    }

    @Test fun invalidOrDamagedSettingsAreIgnored() {
        prefs.edit().putString("config", "{not json").commit()
        assertNull(settings.load())

        prefs.edit().putString("config", org.json.JSONObject()
            .put("relay", "http://bridge.example.com")   // remote pairing requires https
            .put("room", "AAECAwQFBgcICQoLDA0ODw")
            .put("secret", "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8")
            .put("expiresAtMs", 10).toString()).commit()
        assertNull(settings.load())

        prefs.edit().putString("config", org.json.JSONObject()
            .put("relay", "https://bridge.example.com")
            .put("room", "bad")
            .put("secret", "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8")
            .put("expiresAtMs", 10).toString()).commit()
        assertNull(settings.load())
    }

    @Test fun thePairingLinkCarriesTheRemoteRoomAndOlderReadersStillParseIt() {
        val cfg = RemoteSettings.Config("https://bridge.example.com", "AAECAwQFBgcICQoLDA0ODw",
            "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8", 1000)
        settings.save(cfg)
        val remote = settings.load()!!.pairing!!
        assertNotNull(remote)
        val code = PairingCode(ByteArray(65) { 4 }, ByteArray(16) { it.toByte() }, "Phone")
        val link = RemotePairing.withRemote(code.link(), remote)
        assertNotNull(link)
        val parsed = RemotePairing.parse(link!!)
        assertEquals(remote, parsed)
        // The old Tether reader accepts the extended link and ignores the extra items.
        val old = PairingCode.parse(link)
        assertEquals("Phone", old?.deviceName)
        assertEquals(16, old?.token?.size)
    }
}
