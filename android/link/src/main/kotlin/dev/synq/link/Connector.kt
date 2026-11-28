package dev.synq.link

import dev.synq.protocol.Message
import java.io.IOException
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

/**
 * Keeps one control connection to the paired host alive (PROTOCOL.md section 7.1): connects,
 * exchanges hellos, answers the host's keepalive pings (and pings itself after a long silence),
 * and reconnects with backoff when the connection drops.
 */
class Connector(
    private val identity: LocalIdentity,
    private val hostFingerprint: String,
    /** Called before every attempt, so the app can supply fresh addresses (stored, discovered, typed). */
    private val addresses: () -> List<InetSocketAddress>,
    /**
     * Called when none of [addresses] worked: look for hosts on the network (DNS-SD). Any
     * address is fine to try, since TLS pins the host's key.
     */
    private val discover: () -> List<InetSocketAddress> = { emptyList() },
    private val deviceName: String,
    private val listener: Listener,
    private val pingIntervalMs: Long = 10 * 60_000L,
    private val pongTimeoutMs: Long = 30_000L,
    /** While the phone is awake; in deep sleep the app's watchdog alarm drives retries. */
    private val maxBackoffMs: Long = 120_000L,
) {
    interface Listener {
        /** The session is up. Send the current state (battery, notifications, ring) from here. */
        fun onConnected(hostName: String, address: InetSocketAddress)
        fun onMessage(message: Message)
        fun onDisconnected(reason: String)
        /** Diagnostics: failed attempts and why. No message contents. */
        fun onLog(line: String) {}
        /**
         * Something arrived. A sleeping phone is woken by the packet only briefly; the app can
         * hold the CPU for a moment here so the answer (e.g. a pong) goes out.
         */
        fun onReceived() {}
    }

    private val lock = ReentrantLock()
    private val wake = lock.newCondition()
    @Volatile private var running = false
    @Volatile private var channel: Channel? = null
    private var worker: Thread? = null
    private var kicked = false

    val isConnected: Boolean get() = channel != null

    /** Starts the worker. A Connector runs once: after [stop], create a new one. */
    fun start() = lock.withLock {
        check(worker == null) { "already started" }
        running = true
        worker = thread(name = "synq-connector", isDaemon = true) { loop() }
    }

    /** Stops reconnecting and closes the connection. Does not wait for the worker thread. */
    fun stop() {
        lock.withLock {
            running = false
            wake.signalAll()
        }
        closeAsync()
    }

    /**
     * The network changed: drop the current connection (its socket belongs to the old network)
     * and retry now instead of waiting out the backoff.
     */
    fun kick() {
        lock.withLock {
            kicked = true
            wake.signalAll()
        }
        closeAsync()
    }

    /**
     * Closing a TLS socket writes close_notify, which is network I/O; callers may be on Android's
     * main thread, where that throws. The reader thread then sees the socket closed.
     */
    private fun closeAsync() {
        val c = channel ?: return
        thread(name = "synq-close", isDaemon = true) { c.close() }
    }

    /** Sends on the control connection. Must not be called on Android's main thread. Returns false if there is none or it just broke. */
    fun send(message: Message): Boolean {
        val c = channel ?: return false
        return try { c.send(message); true } catch (e: IOException) { c.close(); false }
    }

    private fun loop() {
        var backoff = 1_000L
        while (running) {
            val c = connect()
            if (c != null && !running) c.close()
            if (c != null && running) {
                val started = System.currentTimeMillis()
                // Reset the backoff only after a session that lasted, so a host that accepts and
                // then drops at once is not retried every second.
                if (runSession(c) && System.currentTimeMillis() - started > 30_000) backoff = 1_000L
            }
            if (!running) break
            sleep(backoff)
            backoff = minOf(backoff * 2, maxBackoffMs)
        }
    }

    private fun connect(): Channel? {
        val tried = mutableSetOf<InetSocketAddress>()
        fun attempt(list: List<InetSocketAddress>): Channel? {
            for (a in list) {
                if (!running) return null
                if (!tried.add(a)) continue
                try {
                    return Channel(Tls.connect(Tls.context(identity, hostFingerprint), a, timeoutMs = 5_000))
                } catch (e: IOException) {
                    listener.onLog("connect $a: $e")
                }
            }
            return null
        }
        return attempt(addresses()) ?: if (running) attempt(discover()) else null
    }

    /** Runs one session. Returns true if the hellos were exchanged. */
    private fun runSession(c: Channel): Boolean {
        var reason = "closed"
        var established = false
        try {
            c.send(Message.Hello(1, deviceName, "android"))
            c.socket.soTimeout = 10_000
            val hello = c.receive()
            if (hello is Message.Error) throw IOException("host error: ${hello.code}")
            if (hello !is Message.Hello) throw IOException("expected hello")
            if (hello.v != 1L) {
                c.send(Message.Error("version"))
                throw IOException("host speaks v${hello.v}")
            }
            channel = c
            established = true
            listener.onConnected(hello.name, c.socket.remoteSocketAddress as InetSocketAddress)
            var pongDeadline = 0L  // nonzero while waiting for a pong
            var pingN = 0L
            while (running) {
                val wait = if (pongDeadline != 0L) pongDeadline - nowMs() else pingIntervalMs
                if (wait <= 0) throw IOException("no pong")
                c.socket.soTimeout = wait.toInt()
                val m = try {
                    c.receive().also { listener.onReceived() }
                } catch (e: SocketTimeoutException) {
                    if (pongDeadline != 0L) throw IOException("no pong")
                    c.send(Message.Ping(++pingN))
                    pongDeadline = nowMs() + pongTimeoutMs
                    continue
                }
                when (m) {
                    is Message.Ping -> c.send(Message.Pong(m.n))
                    is Message.Pong -> if (m.n == pingN) pongDeadline = 0L
                    is Message.Error -> throw IOException("host error: ${m.code}")
                    is Message.Hello -> {}
                    else -> listener.onMessage(m)
                }
            }
        } catch (e: IOException) {
            reason = e.message ?: e.javaClass.simpleName
            if (!established) listener.onLog("session setup failed: $e")
        } finally {
            channel = null
            c.close()
            if (established && running) listener.onDisconnected(reason)  // nothing after stop()
        }
        return established
    }

    private fun nowMs() = System.nanoTime() / 1_000_000

    private fun sleep(ms: Long) = lock.withLock {
        val deadline = System.nanoTime() + ms * 1_000_000
        while (running && !kicked) {
            val left = deadline - System.nanoTime()
            if (left <= 0) break
            wake.awaitNanos(left)
        }
        kicked = false
    }
}
