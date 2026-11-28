package dev.synq.app

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Looks for synq hosts on the local network (DNS-SD `_synq._tcp`, PROTOCOL.md section 3).
 * Used only when the stored addresses fail, so multicast traffic stays rare. Results grant
 * nothing: the connection still pins the paired host's key.
 */
object Discovery {
    private const val TYPE = "_synq._tcp"
    private const val MAX = 6
    private val executor = Executors.newSingleThreadExecutor()

    /** Blocks up to [timeoutMs] and returns the addresses found (empty on any failure). */
    fun find(context: Context, timeoutMs: Long = 3_000): List<InetSocketAddress> {
        val nsd = context.getSystemService(NsdManager::class.java)
        val lock = ReentrantLock()
        val changed = lock.newCondition()
        val found = mutableListOf<InetSocketAddress>()
        val callbacks = mutableListOf<NsdManager.ServiceInfoCallback>()
        var failed = false

        fun add(addrs: List<InetSocketAddress>) = lock.withLock {
            // Answers are unauthenticated; a few are enough and a flood must not stall connecting.
            addrs.filter { it !in found }.take(MAX - found.size).let { found += it }
            changed.signalAll()
        }

        fun resolve(info: NsdServiceInfo) {
            if (Build.VERSION.SDK_INT >= 34) {
                val cb = object : NsdManager.ServiceInfoCallback {
                    override fun onServiceUpdated(s: NsdServiceInfo) {
                        add(s.hostAddresses.map { InetSocketAddress(it, s.port) })
                        try { nsd.unregisterServiceInfoCallback(this) } catch (_: Exception) {}
                    }
                    override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {}
                    override fun onServiceLost() {}
                    override fun onServiceInfoCallbackUnregistered() {}
                }
                try {
                    nsd.registerServiceInfoCallback(info, executor, cb)
                    lock.withLock { callbacks += cb }
                } catch (_: Exception) {}
            } else {
                @Suppress("DEPRECATION")
                nsd.resolveService(info, object : NsdManager.ResolveListener {
                    override fun onServiceResolved(s: NsdServiceInfo) {
                        @Suppress("DEPRECATION")
                        s.host?.let { add(listOf(InetSocketAddress(it, s.port))) }
                    }
                    override fun onResolveFailed(s: NsdServiceInfo, errorCode: Int) {}
                })
            }
        }

        val listener = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(info: NsdServiceInfo) = resolve(info)
            override fun onServiceLost(info: NsdServiceInfo) {}
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                lock.withLock { failed = true; changed.signalAll() }
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }
        try {
            nsd.discoverServices(TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (_: Exception) {
            return emptyList()
        }
        try {
            lock.withLock {
                // Wait for the first answer, then a little longer in case there are several hosts.
                var deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
                while (!failed && found.size < MAX) {
                    val left = deadline - System.nanoTime()
                    if (left <= 0) break
                    val before = found.size
                    changed.awaitNanos(left)
                    if (before == 0 && found.isNotEmpty()) {
                        deadline = minOf(deadline, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(300))
                    }
                }
                return found.toList()
            }
        } finally {
            try { nsd.stopServiceDiscovery(listener) } catch (_: Exception) {}
            if (Build.VERSION.SDK_INT >= 34) {
                for (cb in lock.withLock { callbacks.toList() }) {
                    try { nsd.unregisterServiceInfoCallback(cb) } catch (_: Exception) {}
                }
            }
        }
    }
}
