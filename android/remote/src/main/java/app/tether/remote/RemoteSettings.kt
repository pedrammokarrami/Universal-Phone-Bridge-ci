package app.tether.remote

import android.content.Context
import android.util.Base64
import app.tether.core.remote.RemotePairing
import org.json.JSONObject
import java.security.SecureRandom

/**
 * The remote room of this phone (protocol/REMOTE.md §1): on the gateway (the Android phone) the room it
 * generated and registered; on the client the room it read from the phone's QR code. The room and secret
 * are long-lived; the secret is app-private and never logged. The server only keeps its SHA-256.
 */
class RemoteSettings(private val ctx: Context) {
    data class Config(
        val relay: String,
        val room: String,
        val secret: String,
        val expiresAtMs: Long,
    ) {
        val pairing: RemotePairing? get() = RemotePairing.normalizeRelay(relay)?.let { RemotePairing(it, room, secret) }

        fun json(): JSONObject = JSONObject().put("relay", relay).put("room", room).put("secret", secret)
            .put("expiresAtMs", expiresAtMs)

        override fun toString(): String = "RemoteSettings.Config(relay=$relay, room=$room, expiresAtMs=$expiresAtMs)"
    }

    private val prefs = ctx.getSharedPreferences("remote", Context.MODE_PRIVATE)

    fun load(): Config? {
        val raw = prefs.getString("config", null) ?: return null
        return try {
            val o = JSONObject(raw)
            val relay = RemotePairing.normalizeRelay(o.optString("relay")) ?: return null
            val room = o.optString("room")
            val secret = o.optString("secret")
            if (!RemotePairing.validRoom(room) || !RemotePairing.validSecret(secret)) return null
            Config(relay, room, secret, o.optLong("expiresAtMs"))
        } catch (e: Exception) {
            null
        }
    }

    fun save(config: Config) {
        prefs.edit().putString("config", config.json().toString()).apply()
    }

    fun clear() {
        prefs.edit().remove("config").apply()
    }

    fun updateExpiry(expiresAtMs: Long) {
        val current = load() ?: return
        if (expiresAtMs > 0) save(current.copy(expiresAtMs = expiresAtMs))
    }

    fun reload(): Config? = load()

    companion object {
        fun randomBase64(bytes: Int): String {
            val buf = ByteArray(bytes)
            SecureRandom().nextBytes(buf)
            return Base64.encodeToString(buf, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        }

        /** A normalized https relay origin (no path, query or credentials), as RemotePairing accepts it. */
        fun normalizeRelay(value: String): String? = RemotePairing.normalizeRelay(value)
    }
}
