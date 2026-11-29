package dev.synq.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.BatteryManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.app.AlarmManager
import android.util.Log
import dev.synq.link.Connector
import dev.synq.protocol.Message
import java.net.InetSocketAddress
import java.util.concurrent.Executors

/** Whether a VPN network on this phone has a specific (non-default) route covering [address]. */
@Suppress("DEPRECATION")  // allNetworks: a VPN isn't always the default network
fun routedThroughVpn(context: Context, address: java.net.InetAddress): Boolean = try {
    val cm = context.getSystemService(ConnectivityManager::class.java)
    cm.allNetworks.any { n ->
        cm.getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true &&
            cm.getLinkProperties(n)?.routes?.any { !it.isDefaultRoute && it.matches(address) } == true
    }
} catch (e: Exception) { false }

/** Observable link state for the UI. Read and changed on the main thread. */
object LinkState {
    var text: String = "Not paired"
        private set
    var connected = false
        private set
    /** While connected: the Mac's address. Whether it goes through a VPN is decided when shown (see [routedThroughVpn]). */
    var address: java.net.InetAddress? = null
        private set
    /** SystemClock.elapsedRealtime() of the last change of [text]. */
    var since = 0L
        private set
    private val listeners = mutableSetOf<() -> Unit>()

    fun observe(l: () -> Unit) { listeners += l; l() }
    fun forget(l: () -> Unit) { listeners -= l }
    fun set(text: String, connected: Boolean, address: java.net.InetAddress? = null) {
        if (text != this.text) since = android.os.SystemClock.elapsedRealtime()
        this.text = text
        this.connected = connected
        this.address = address
        changed()
    }

    /** Networks changed: a VPN's routes may have appeared or gone (Tailscale rebuilds its VPN on every network change). */
    fun changed() = listeners.toList().forEach { it() }
}

/**
 * Keeps the control connection to the paired Mac alive as a connectedDevice foreground
 * service. Runs while a Mac is paired.
 */
class SynqService : Service(), Connector.Listener {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var connector: Connector? = null  // read by network callbacks on their own thread
    @Volatile private var connectedTo: String? = null  // host fingerprint the connector pins
    @Volatile private var lastReceived = 0L  // SystemClock.elapsedRealtime(), counts deep sleep
    private var foreground = false
    @Volatile private var destroyed = false
    private var hostName = "Mac"
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            EventLog.add("network available")
            // Keep the CPU up for the reconnect attempt.
            connector?.kick(hold = { retryLock.acquire(30_000) })
        }
    }
    /**
     * Networks the Mac could be on: any Wi-Fi, Ethernet or VPN (Tailscale), also when it is not
     * the default (a LAN without internet). Tracked from the callbacks themselves, since
     * `activeNetwork` can lag behind them.
     */
    private val usable = java.util.Collections.synchronizedSet(mutableSetOf<Network>())
    private val usableCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            usable += network
            val c = connector
            if (c != null && !c.isConnected) c.kick(hold = { retryLock.acquire(30_000) })
        }
        override fun onLost(network: Network) { usable -= network; main.post { LinkState.changed() } }
        override fun onLinkPropertiesChanged(network: Network, lp: android.net.LinkProperties) { main.post { LinkState.changed() } }
    }
    /** Sends off the main thread (socket I/O is not allowed there), in order. */
    private val io = Executors.newSingleThreadExecutor()
    private fun sendAsync(m: Message) {
        try { io.execute { connector?.send(m) } } catch (_: java.util.concurrent.RejectedExecutionException) {}  // service stopping
    }

    private val ringer by lazy { Ringer(this) { on -> sendAsync(Message.Ring(on)) } }
    @Volatile private var identity: dev.synq.link.LocalIdentity? = null
    private val transfers by lazy { Transfers(this, { identity }, { connectedTo }, { connector }) }

    @Volatile private var battery: Message.Battery? = null
    /** ACTION_BATTERY_CHANGED fires for voltage and temperature too; only level and charging go out. */
    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val b = batteryOf(intent) ?: return
            if (b != battery) {
                battery = b
                sendAsync(b)
            }
        }
    }

    private fun batteryOf(intent: Intent): Message.Battery? {
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        if (level < 0 || scale <= 0) return null
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        return Message.Battery((level * 100 / scale).coerceIn(0, 100), charging)
    }

    /** The user is looking at the phone: reconnect now rather than at the next watchdog alarm. */
    private val screenOn = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            connector?.let { checkHealth(it, rediscover = true) }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        EventLog.init(this)
        EventLog.add("service start")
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
        getSystemService(ConnectivityManager::class.java).run {
            registerDefaultNetworkCallback(networkCallback)
            registerNetworkCallback(
                NetworkRequest.Builder()
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                    .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                    .build(),
                usableCallback,
            )
        }
        registerReceiver(screenOn, IntentFilter(Intent.ACTION_SCREEN_ON))
        NotifListener.sink = { m -> sendAsync(m) }
        registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.let { battery = batteryOf(it) }
        ringer.restoreVolume()  // a ring cut short by a crash or kill
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_UNPAIR) {  // the host is already deleted from the Store
            val c = connector
            connector = null
            connectedTo = null
            try {
                io.execute {
                    EventLog.add(if (c?.unpair() == true) "unpaired, the Mac was told" else "unpaired, the Mac was not reachable")
                    main.post { stopSelf(startId) }  // not a service started again since (re-paired)
                }
            } catch (_: java.util.concurrent.RejectedExecutionException) { stopSelf(startId) }
            return START_NOT_STICKY
        }
        val host = Store(this).host
        if (host == null || !foreground || Store(this).paused) {
            stopSelf()
            return START_NOT_STICKY
        }
        watchdog(true)
        if (intent?.action == ACTION_STOP_RING) {
            ringer.stop()
            return START_STICKY
        }
        if (intent?.action == ACTION_SHARE) {
            val clip = intent.clipData
            if (clip != null) transfers.sendFiles((0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri })
            intent.getStringExtra(Intent.EXTRA_TEXT)?.let { transfers.sendText(it, asClip = intent.getBooleanExtra(EXTRA_AS_CLIP, false)) }
            // Then fall through: the connector is already running, or gets started below.
        }
        val c = connector
        if (intent?.action == ACTION_WATCHDOG && c != null && host.fingerprint == connectedTo) {
            checkHealth(c)
            return START_STICKY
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
            this.identity = identity
            hostName = host.name
            setState("Connecting to ${host.name}…", false)
            connector = Connector(
                identity = identity,
                hostFingerprint = host.fingerprint,
                addresses = { addresses() },
                discover = { Discovery.find(this).also { EventLog.add("discovered ${it.size} host(s)") } },
                deviceName = Store.deviceName(this),
                listener = this,
                networkUsable = ::networkUsable,
            ).also { it.start() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        destroyed = true
        EventLog.add("service stop")
        watchdog(false)
        if (foreground) {
            getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(networkCallback)
            getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(usableCallback)
            unregisterReceiver(screenOn)
            NotifListener.sink = null
            unregisterReceiver(batteryReceiver)
            ringer.stop()
        }
        // The connector first: a message arriving now must not reach a stopped executor.
        connector?.stop()
        connector = null
        io.shutdown()
        transfers.shutdown()
        main.post { LinkState.set(Store(this).let { if (it.host == null) "Not paired" else if (it.paused) "Paused" else "Stopped" }, false) }
        super.onDestroy()
    }

    // Connector.Listener (called on the connector thread)

    override fun onConnected(hostName: String, address: InetSocketAddress) {
        this.hostName = hostName
        EventLog.add("connected ${address.address?.hostAddress}")
        lastReceived = SystemClock.elapsedRealtime()
        rememberAddress(address)
        if (retryLock.isHeld) retryLock.release()
        setState("Connected to $hostName", true, address.address)
        // The state the host expects after the hellos (PROTOCOL.md 7.1). This runs on the
        // connector thread before it reads, so these go out before anything else.
        battery?.let { connector?.send(it) }
        if (ringer.ringing) connector?.send(Message.Ring(true))
        NotifListener.instance?.snapshot()?.forEach { connector?.send(it) }
    }

    /** Remembered addresses, then the one the user typed (IP literals only, so no DNS lookup). */
    private fun addresses(): List<InetSocketAddress> {
        val store = Store(this)
        val h = store.host ?: return emptyList()
        val manual = store.manualAddress?.let { parseAddress(it, h.port) }
        return (h.addresses.map { InetSocketAddress(it, h.port) } + listOfNotNull(manual)).distinct()
    }

    /** Puts the address that worked first, so a Mac whose IP changed is found directly next time. */
    private fun rememberAddress(address: InetSocketAddress) {
        val ip = address.address?.hostAddress ?: return
        val pinned = connectedTo
        Store(this).updateHost { h ->
            if (h == null || h.fingerprint != pinned) h  // unpaired or re-paired meanwhile: leave it
            else h.copy(addresses = (listOf(ip) + h.addresses.filter { it != ip }).take(4), port = address.port)
        }
    }

    override fun onMessage(message: Message) {
        when (message) {
            is Message.Ring -> main.post { if (message.on) ringer.start() else ringer.stop() }
            is Message.NotifDismiss -> NotifListener.instance?.dismiss(message.key)
            else -> if (!transfers.onMessage(message)) Log.d(TAG, "message ${message::class.simpleName}")  // features arrive in later steps
        }
    }

    override fun onLog(line: String) = EventLog.add(line)

    override fun onUnpaired() {
        EventLog.add("unpaired by the Mac")
        val pinned = connectedTo
        Store(this).updateHost { h -> if (h?.fingerprint == pinned) null else h }
        main.post {
            LinkState.set("Not paired", false)
            stopSelf()
        }
    }

    override fun onDisconnected(reason: String) {
        EventLog.add("disconnected: $reason")
        setState("Connecting to $hostName…", false)
    }

    override fun onWaiting() {
        if (retryLock.isHeld) retryLock.release()
    }

    /**
     * The Mac can only be reached over Wi-Fi or Ethernet, or through a VPN such as Tailscale.
     * Without one there is nothing to try (e.g. realme cuts Wi-Fi at night, or mobile data only).
     */
    private fun networkUsable(): Boolean = usable.isNotEmpty()

    override fun onReceived() {
        lastReceived = SystemClock.elapsedRealtime()
        receiveLock.acquire(3_000)  // let the reply go out before the CPU sleeps again
    }

    private fun wakeLock(tag: String) = getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, tag).apply { setReferenceCounted(false) }
    private val receiveLock by lazy { wakeLock("synq:receive") }
    private val retryLock by lazy { wakeLock("synq:retry") }

    /**
     * Runs on the watchdog alarm. In deep sleep neither the Connector's backoff nor its read
     * timeout advances (their clock stops), so without this a dead session (the Mac rebooted,
     * slept or changed IP) would look alive for hours, and a failed reconnect would not be retried.
     */
    private fun checkHealth(c: Connector, rediscover: Boolean = false) {
        val silent = SystemClock.elapsedRealtime() - lastReceived
        val why = if (rediscover) "screen on" else "watchdog"
        when {
            !c.isConnected -> if (networkUsable()) EventLog.add("$why: retry") else return
            // The host pings after 5 min of silence (PROTOCOL.md 7.1); longer means it is gone.
            silent > STALE_MS -> EventLog.add("$why: silent for ${silent / 1000} s, reconnecting")
            else -> return probe(c, why)
        }
        c.kick(rediscover, hold = { retryLock.acquire(30_000) })
    }

    /**
     * The session looks fine, but a host that went away while the phone slept may not have been
     * heard (PROTOCOL.md 7.1): ping it. A closed host answers with a reset at once; one that
     * vanished doesn't answer, and the session is replaced after [PROBE_TIMEOUT_MS].
     */
    private fun probe(c: Connector, why: String) {
        val sent = SystemClock.elapsedRealtime()
        io.execute { c.probe() }
        main.postDelayed({
            if (connector === c && c.isConnected && lastReceived < sent) {
                EventLog.add("$why: no answer to ping, reconnecting")
                c.kick(true, hold = { retryLock.acquire(30_000) })
            }
        }, PROBE_TIMEOUT_MS)
    }

    /** An alarm every ~10 min that also fires in Doze, armed for as long as the service runs. */
    private fun watchdog(on: Boolean) {
        val am = getSystemService(AlarmManager::class.java)
        val pi = PendingIntent.getService(
            this, 1, Intent(this, SynqService::class.java).setAction(ACTION_WATCHDOG),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        am.cancel(pi)
        if (on) am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + WATCHDOG_MS, pi)
    }

    private fun setState(text: String, connected: Boolean, address: java.net.InetAddress? = null) = main.post {
        if (destroyed) return@post
        LinkState.set(text, connected, address)
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(text))
    }

    private fun notification(text: String): Notification =
        Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_synq)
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
        private const val ACTION_WATCHDOG = "dev.synq.app.WATCHDOG"
        const val ACTION_STOP_RING = "dev.synq.app.STOP_RING"
        private const val ACTION_UNPAIR = "dev.synq.app.UNPAIR"
        /**
         * "ip", "ip:port", "[v6]:port" or a bare IPv6 address; null otherwise. IP literals only:
         * a name lookup on every attempt would delay connecting on the home Wi-Fi.
         */
        fun parseAddress(text: String, defaultPort: Int): InetSocketAddress? {
            val t = text.trim()
            val (host, port) = when {
                t.startsWith("[") -> t.substringAfter('[').substringBefore(']') to t.substringAfter("]:", "").toIntOrNull()
                t.count { it == ':' } == 1 -> t.substringBefore(':') to t.substringAfter(':').toIntOrNull()
                else -> t to null
            }
            val literal = host.matches(Regex("""\d{1,3}(\.\d{1,3}){3}""")) || (host.contains(':') && host.all { it.isLetterOrDigit() || it == ':' || it == '.' || it == '%' })
            if (!literal || port != null && port !in 1..65535) return null
            return try { InetSocketAddress(host, port ?: defaultPort) } catch (e: Exception) { null }
        }

        const val ACTION_SHARE = "dev.synq.app.SHARE"
        /** With [ACTION_SHARE] text: always send as `clip`, even a link. */
        const val EXTRA_AS_CLIP = "dev.synq.app.AS_CLIP"
        private const val WATCHDOG_MS = 10 * 60_000L
        private const val STALE_MS = 7 * 60_000L
        private const val PROBE_TIMEOUT_MS = 30_000L

        /** Starts the service unless the user paused synq. */
        fun start(context: Context) {
            if (Store(context).paused) return
            context.startForegroundService(Intent(context, SynqService::class.java))
        }

        /** Pause (stop connecting, drop the notification) or resume. */
        fun setPaused(context: Context, paused: Boolean) {
            val store = Store(context)
            store.paused = paused
            if (paused) stop(context) else {
                store.host?.let { LinkState.set("Connecting to ${it.name}…", false) }  // until the service reports
                start(context)
            }
        }

        /** Call after deleting the host from the Store: tells the Mac if connected, then stops. */
        fun unpair(context: Context) {
            context.startService(Intent(context, SynqService::class.java).setAction(ACTION_UNPAIR))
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
