package app.tether.client.link

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import app.tether.client.ClientApp
import app.tether.client.calls.MicForeground.State

/**
 * Foreground service (connected device) that keeps the link to the Android phone up while the app is in the
 * background, like the iPhone's Bluetooth background mode. During a call it is also a phone-call and microphone
 * service (Android lets a background app use the microphone only then) and holds a partial wake lock.
 */
class LinkService : Service() {
    private val app get() = application as ClientApp
    private var wake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val token = intent?.getLongExtra(EXTRA_MIC_REQUEST, 0L) ?: 0L
        val current = token != 0L && app.audio.micForegroundRequestIsCurrent(token)
        if (current || !running) {
            val call = current && intent?.getBooleanExtra(EXTRA_CALL, false) == true
            val visibleRequest = call && intent?.getBooleanExtra(EXTRA_VISIBLE_REQUEST, false) == true
            if (!foreground(call, token, visibleRequest) && !running) {
                stopSelf(startId)
                return START_NOT_STICKY
            }
        }
        app.link.start()
        return START_STICKY
    }

    private fun foreground(call: Boolean, token: Long, visibleRequest: Boolean): Boolean {
        val notification = app.notifier.linkNotification()
        val connected = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        val typedCall = call && Build.VERSION.SDK_INT >= 30
        val callType = if (typedCall) connected or ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL else connected
        fun promote(type: Int): RuntimeException? = try {
            startForeground(NOTIFICATION_ID, notification, type)
            null
        } catch (e: RuntimeException) {
            e
        }

        var microphone = false
        if (typedCall) {
            if (!app.hasMicPermission()) {
                app.audio.completeMicForeground(token, State.PERMISSION_MISSING)
            } else if (Build.VERSION.SDK_INT < 34 && !visibleRequest) {
                // Android 11 through 13 can accept the type from the background but still deny mic access.
                app.audio.completeMicForeground(token, State.NEEDS_VISIBLE_ACTIVITY)
            } else {
                val failure = promote(callType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                microphone = failure == null
                app.audio.completeMicForeground(token, if (microphone) State.ACTIVE else State.PROMOTION_REJECTED,
                    failure?.javaClass?.simpleName)
            }
        } else if (call) {
            app.audio.completeMicForeground(token, State.LEGACY)
        }

        if (!microphone) {
            val failure = promote(callType)
            if (failure != null) {
                app.journal.add("foreground service promotion rejected: ${failure.javaClass.simpleName}")
                if (callType == connected || promote(connected) != null) return false
            }
        }
        running = true
        if (call && wake == null) wake = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tether:call").apply { setReferenceCounted(false); acquire(4 * 3600_000L) }
        if (!call) { wake?.release(); wake = null }
        return true
    }

    override fun onDestroy() {
        running = false
        app.audio.micServiceStopped()
        wake?.release(); wake = null
        super.onDestroy()
    }

    companion object {
        const val EXTRA_CALL = "call"
        private const val EXTRA_MIC_REQUEST = "micRequest"
        private const val EXTRA_VISIBLE_REQUEST = "micRequestedFromActivity"
        const val NOTIFICATION_ID = 1
        @Volatile var running = false; private set

        fun start(ctx: Context) {
            val app = ctx.applicationContext as ClientApp
            // The remote link needs no Bluetooth permission: a room configured from the QR code starts it as is.
            if (!app.hasLinkPermissions() && !app.remoteConfigured()) return
            runCatching { ctx.startForegroundService(Intent(ctx, LinkService::class.java)) }
                .onFailure { app.journal.add("link service not started: ${it.message}") }
        }

        fun callMode(ctx: Context, on: Boolean, visibleRequest: Boolean = false) {
            val app = ctx.applicationContext as ClientApp
            val token = if (on) app.audio.requestMicForeground(visibleRequest) ?: return else app.audio.endMicForeground()
            if (!app.hasLinkPermissions()) {
                if (on) app.audio.completeMicForeground(token, State.START_REJECTED, "Bluetooth permission missing")
                return
            }
            val intent = Intent(ctx, LinkService::class.java)
                .putExtra(EXTRA_CALL, on).putExtra(EXTRA_MIC_REQUEST, token)
                .putExtra(EXTRA_VISIBLE_REQUEST, visibleRequest)
            try {
                ctx.startForegroundService(intent)
            } catch (e: RuntimeException) {
                if (on) app.audio.completeMicForeground(token, State.START_REJECTED, e.javaClass.simpleName)
                else app.journal.add("call service mode not cleared: ${e.javaClass.simpleName}")
            }
        }
    }
}

/** After a reboot or an update: the link comes back without opening the app. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val app = context.applicationContext as ClientApp
        if (app.identity.isPaired) LinkService.start(context)
    }
}
