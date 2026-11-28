package dev.synq.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import dev.synq.link.Connector
import dev.synq.protocol.Message
import java.net.InetSocketAddress

/** Observable link state for the UI. Read and changed on the main thread. */
object LinkState {
    var text: String = "Not paired"
        private set
    var connected = false
        private set
    private val listeners = mutableSetOf<() -> Unit>()

    fun observe(l: () -> Unit) { listeners += l; l() }
    fun forget(l: () -> Unit) { listeners -= l }
    fun set(text: String, connected: Boolean) {
        this.text = text
        this.connected = connected
        listeners.toList().forEach { it() }
    }
}

/**
 * Keeps the control connection to the paired Mac alive as a connectedDevice foreground
 * service. Runs while a Mac is paired.
 */
class SynqService : Service(), Connector.Listener {
    private val main = Handler(Looper.getMainLooper())
    private var connector: Connector? = null
    private var connectedTo: String? = null  // host fingerprint the connector pins
    private var foreground = false
    @Volatile private var destroyed = false
    private var hostName = "Mac"
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { connector?.kick() }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Connection", NotificationManager.IMPORTANCE_MIN).apply {
                description = "Shown while synq keeps the connection to your Mac"
                setShowBadge(false)
            },
        )
        try {
            startForeground(NOTIFICATION_ID, notification("Connecting…"), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } catch (e: Exception) {
            // E.g. ForegroundServiceStartNotAllowedException when the system restarts the
            // service in the background. Opening the app starts it again.
            Log.w(TAG, "cannot start in the foreground: $e")
            stopSelf()
            return
        }
        foreground = true
        getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(networkCallback)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val host = Store(this).host
        if (host == null || !foreground) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (host.fingerprint != connectedTo) {  // first start, or paired with another Mac
            connector?.stop()
            val identity = try { DeviceKey.load() } catch (e: Exception) {
                Log.e(TAG, "device key unavailable: $e")
                setState("Can't load this phone's key: ${e.message}", false)
                stopSelf()
                return START_NOT_STICKY
            }
            connectedTo = host.fingerprint
            hostName = host.name
            setState("Connecting to ${host.name}…", false)
            connector = Connector(
                identity = identity,
                hostFingerprint = host.fingerprint,
                addresses = { Store(this).host?.let { h -> h.addresses.map { InetSocketAddress(it, h.port) } } ?: emptyList() },
                deviceName = Store.deviceName(this),
                listener = this,
            ).also { it.start() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        destroyed = true
        if (foreground) getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(networkCallback)
        connector?.stop()
        connector = null
        main.post { LinkState.set(if (Store(this).host == null) "Not paired" else "Stopped", false) }
        super.onDestroy()
    }

    // Connector.Listener (called on the connector thread)

    override fun onConnected(hostName: String) {
        this.hostName = hostName
        setState("Connected to $hostName", true)
    }

    override fun onMessage(message: Message) {
        Log.d(TAG, "message ${message::class.simpleName}")  // features arrive in later steps
    }

    override fun onLog(line: String) {
        Log.i(TAG, line)
    }

    override fun onDisconnected(reason: String) {
        Log.i(TAG, "disconnected: $reason")
        setState("Connecting to $hostName…", false)
    }

    private fun setState(text: String, connected: Boolean) = main.post {
        if (destroyed) return@post
        LinkState.set(text, connected)
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(text))
    }

    private fun notification(text: String): Notification =
        Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle(text)
            .setOngoing(true)
            .setContentIntent(
                PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE),
            )
            .build()

    companion object {
        private const val TAG = "synq"
        private const val CHANNEL = "link"
        private const val NOTIFICATION_ID = 1

        fun start(context: Context) {
            context.startForegroundService(Intent(context, SynqService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, SynqService::class.java))
        }
    }
}

/** Starts the service after boot (once the user has unlocked) and after an app update. */
class BootReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (Store(context).host != null) SynqService.start(context)
    }
}
