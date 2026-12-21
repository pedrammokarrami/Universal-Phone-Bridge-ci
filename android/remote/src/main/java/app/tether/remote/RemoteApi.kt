package app.tether.remote

import app.tether.core.remote.RemoteHttp
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/** The signaling server's HTTP API (protocol/REMOTE.md §2). The secret is sent over TLS and never logged. */
class RemoteApi(private val client: OkHttpClient = defaultClient()) {
    class ApiException(val status: Int, message: String) : IOException(message)

    data class Join(val ticket: String, val roomExpiresAtMs: Long?)

    fun register(relay: String, room: String, secret: String, gatewayName: String): Long? =
        RemoteHttp.parseExpiresAt(post(relay, "/v1/rooms", RemoteHttp.registerBody(room, secret, gatewayName).toString()))

    fun renew(relay: String, room: String, secret: String): Long? =
        RemoteHttp.parseExpiresAt(post(relay, "/v1/rooms/renew", RemoteHttp.secretBody(room, secret).toString()))

    fun rotate(relay: String, room: String, secret: String, newSecret: String): Long? =
        RemoteHttp.parseExpiresAt(post(relay, "/v1/rooms/rotate", RemoteHttp.rotateBody(room, secret, newSecret).toString()))

    fun pushToken(relay: String, room: String, secret: String, token: String): Long? =
        RemoteHttp.parseExpiresAt(post(relay, "/v1/rooms/push", RemoteHttp.pushBody(room, secret, "client", token).toString()))

    fun join(relay: String, room: String, secret: String, role: String): Join {
        val text = post(relay, "/v1/rooms/join", RemoteHttp.joinBody(room, secret, role).toString())
        val ticket = RemoteHttp.parseTicket(text) ?: throw IOException("the server returned no ticket")
        return Join(ticket, RemoteHttp.parseExpiresAt(text))
    }

    fun turn(relay: String, room: String, secret: String): JSONObject {
        val text = post(relay, "/v1/turn", RemoteHttp.secretBody(room, secret).toString())
        return JSONObject(text)
    }

    private fun post(relay: String, path: String, json: String): String {
        val request = Request.Builder()
            .url(relay.trimEnd('/') + path)
            .header("Content-Type", "application/json")
            .post(json.toRequestBody(JSON))
            .build()
        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                val message = RemoteHttp.parseError(body)
                    ?: if (response.code == 401) "Room or secret not accepted" else "Server error (${response.code})"
                throw ApiException(response.code, message)
            }
            return body
        }
    }

    companion object {
        private val JSON = "application/json; charset=utf-8".toMediaType()

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .build()

        /** A gateway name shown in the client's device list (no secret, never empty). */
        fun gatewayName(deviceName: String?): String =
            deviceName?.trim()?.take(64)?.map { if (it.code < 0x20 || it.code == 0x7f) ' ' else it }?.joinToString("")
                ?.trim()?.ifEmpty { null } ?: "Android phone"
    }
}
