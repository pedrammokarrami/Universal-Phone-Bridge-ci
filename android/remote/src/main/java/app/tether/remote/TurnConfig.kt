package app.tether.remote

import org.json.JSONObject

/** One STUN/TURN server as `/v1/turn` describes it, free of any WebRTC type so it can be tested on the JVM. */
data class IceServerConfig(val url: String, val username: String? = null, val password: String? = null)

/**
 * The TURN/STUN credentials of `POST /v1/turn` (protocol/REMOTE.md §2). coturn's REST API style:
 * one username/password pair for every URL, valid for `ttlSeconds`. The server keeps only the
 * shared secret, and TURN relays packets it cannot read.
 */
object TurnConfig {
    /** Empty when the answer carries no usable URL (then the session stays on the relay). */
    fun parse(json: JSONObject): List<IceServerConfig> {
        val urls = json.optJSONArray("urls") ?: return emptyList()
        val username = json.optString("username").ifEmpty { null }
        val password = json.optString("password").ifEmpty { null }
        val out = ArrayList<IceServerConfig>(urls.length())
        for (i in 0 until urls.length()) {
            val url = urls.optString(i).trim()
            if (url.isEmpty() || url.length > MAX_URL) continue
            val scheme = url.substringBefore(':', "").lowercase()
            if (scheme != "turn" && scheme != "turns" && scheme != "stun" && scheme != "stuns") continue
            // STUN needs no credentials; TURN without them would only produce failing allocations.
            val auth = if (scheme.startsWith("turn") && (username == null || password == null)) continue else true
            if (!auth) continue
            out.add(IceServerConfig(url, if (scheme.startsWith("turn")) username else null,
                if (scheme.startsWith("turn")) password else null))
        }
        return out
    }

    /** A long but sane ICE URL limit (the server builds these from its own configuration). */
    const val MAX_URL = 512
}
