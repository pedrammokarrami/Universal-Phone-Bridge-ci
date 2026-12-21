package app.tether.remote

import android.content.Context
import app.tether.core.remote.RtcSignal
import java.util.concurrent.Executor

/**
 * The WebRTC carrier of one remote session, behind a small interface: the apps' remote controllers
 * talk to this, never to the stack, so the path rules can be tested on the JVM with a fake carrier
 * and a device without the native library simply gets `null` and stays on the WebSocket relay.
 */
interface RemoteCarrier {
    /** The signaling the carrier wants relayed to the other peer (SDP, ICE). */
    val callbacks: CarrierCallbacks

    /** Creates the peer connection; `offer` is true only for the gateway. */
    fun start(ice: List<IceServerConfig>, offer: Boolean)
    fun accept(signal: RtcSignal)
    fun send(bytes: ByteArray): Boolean

    /** Renegotiates with new candidates after a network change. */
    fun restartIce()
    fun close()
    val state: String
}

/** What the carrier reports back to the gateway or the client. */
class CarrierCallbacks(
    val sendSignal: (String) -> Boolean,
    val onOpen: () -> Unit,
    val onMessage: (ByteArray) -> Unit,
    val onClosed: (String) -> Unit,
    val onFailed: (String) -> Unit,
    val onState: (String) -> Unit,
)

/** Creates a carrier, or null when this build/device has no usable WebRTC stack. */
fun interface CarrierFactory {
    fun create(callbacks: CarrierCallbacks): RemoteCarrier?
}

/** The production factory: the WebRTC stack from `io.github.webrtc-sdk`. */
class WebRtcCarrierFactory(
    context: Context,
    private val executor: Executor,
) : CarrierFactory {
    private val appContext = context.applicationContext

    override fun create(callbacks: CarrierCallbacks): RemoteCarrier? = try {
        RemoteRtc(appContext, callbacks, executor)
    } catch (t: Throwable) {
        // No native library on this ABI, or a stack that refuses to load: the session keeps the relay.
        callbacks.onState("webrtc unavailable: ${t.javaClass.simpleName}")
        null
    }
}
