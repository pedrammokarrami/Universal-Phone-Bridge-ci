package app.tether.screens

import app.tether.R
import app.tether.link.RemoteSettings
import app.tether.screens.PhoneFixture.app
import app.tether.screens.Screens.alert
import app.tether.screens.Screens.dialogTexts
import app.tether.screens.Screens.has
import app.tether.screens.Screens.idle
import app.tether.screens.Screens.tap
import app.tether.screens.Screens.texts
import app.tether.ui.PairActivity
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** The Pairing screen's remote card: turn remote on, see its state and actions, turn it off. */
@RunWith(ScreenRunner::class)
class RemotePairScreenTest {
    @Before fun setUp() {
        Screens.fresh()
        app.remoteSettings.clear()
        app.remote.stop()
    }

    @Test fun remoteCardOffersSetupThenShowsTheConfiguredRoomAndCanBeTurnedOff() {
        val off = PhoneFixture.open(PairActivity::class.java).get()
        assertTrue(texts(off).toString(), has(off, app.getString(R.string.remote_enable)))
        assertFalse(texts(off).toString(), has(off, app.getString(R.string.remote_renew)))

        app.remoteSettings.save(RemoteSettings.Config("https://bridge.example.com", "AAECAwQFBgcICQoLDA0ODw",
            "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8", System.currentTimeMillis() + 5 * 86_400_000L))
        val on = PhoneFixture.open(PairActivity::class.java).get()
        assertTrue(texts(on).toString(), has(on, app.getString(R.string.remote_on)))
        assertTrue(texts(on).toString(), has(on, app.getString(R.string.remote_expires_days, 4)))
        assertTrue(texts(on).toString(), has(on, app.getString(R.string.remote_renew)))
        assertTrue(texts(on).toString(), has(on, app.getString(R.string.remote_rotate)))
        assertTrue(texts(on).toString(), has(on, app.getString(R.string.remote_disable)))
        assertTrue(texts(on).toString(), has(on, app.getString(R.string.remote_qr_included)))
        // The legacy tether1: code is not offered with remote: it cannot carry the room items.
        assertFalse(texts(on).toString(), has(on, app.getString(R.string.ui_pair_old_app)))

        tap(on, app.getString(R.string.remote_disable))
        val dialog = alert()!!
        assertNotNull(dialog)
        assertTrue(dialogTexts(dialog).contains(app.getString(R.string.remote_disable_confirm)))
        dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        assertNull(app.remoteSettings.load())
        assertTrue(texts(on).toString(), has(on, app.getString(R.string.remote_enable)))
    }

    @Test fun badRelayShowsAUsefulMessage() {
        val pair = PhoneFixture.open(PairActivity::class.java).get()
        tap(pair, app.getString(R.string.remote_enable))
        val dialog = alert()!!
        assertNotNull(dialog)
        assertTrue(dialogTexts(dialog).contains(app.getString(R.string.remote_enable_help)))
    }
}
