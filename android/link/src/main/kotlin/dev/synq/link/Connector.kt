package dev.synq.link

import dev.synq.protocol.Message
import java.io.IOException
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.LinkedBlockingQueue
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
    /**
     * Whether there is a network the host could be on. While false, no attempts are made at all;
     * the app calls [kick] when a network appears.
     */
    private val networkUsable: () -> Boolean = { true },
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
        /** An attempt is over and the Connector is about to wait; the app can let the CPU sleep. */
        fun onWaiting() {}
        /**
         * The host unpaired this phone (PROTOCOL.md section 6). The Connector has stopped; the app
         * must delete the stored host.
         */
        fun onUnpaired() {}
    }

    private val lock = ReentrantLock()
    private val wake = lock.newCondition()
    @Volatile private var running = false
    @Volatile private var channel: Channel? = null
    private var worker: Thread? = null
    private var kicked = false
    /** Run discovery on the next attempt if the stored addresses fail (start, network change, screen on). */
    @Volatile private var rediscover = true

    val isConnected: Boolean get() = channel != null

    /** The host's address on the current session; data connections go there too. */
    val address: InetSocketAddress? get() = channel?.socket?.remoteSocketAddress as? InetSocketAddress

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
     * and retry now instead of waiting out the backoff. [rediscover] also allows a DNS-SD search
     * if the stored addresses fail; periodic retries pass false, since with the screen off
     * multicast is filtered and the search only costs time awake. [hold] runs under the
     * Connector's lock before the kick is seen.
     */
    fun kick(rediscover: Boolean = true, hold: () -> Unit = {}) {
        lock.withLock {
            hold()  // e.g. take a wakelock, ordered against onWaiting() so it cannot be released at once
            if (rediscover) this.rediscover = true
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
        return try { c.send(message); true } catch (e: MessageTooLarge) { false } catch (e: IOException) { c.close(); false }
    }

    /**
     * This phone unpaired the host: tells it with `unpair` if a session is up (so the host
     * forgets this phone too), then stops like [stop]. Off the main thread. Returns whether the
     * message went out; if not, the host keeps this phone until its user removes it.
     */
    fun unpair(): Boolean {
        // Send first: stopping first could let the reader leave its loop and close the channel
        // before the message goes out. The host closes only after it reads the message, a round
        // trip later, so the reader still sees running == false and reports nothing.
        val c = channel
        val sent = c != null && send(Message.Unpair)
        lock.withLock {
            running = false
            wake.signalAll()
        }
        c?.close()
        return sent
    }

    /**
     * Pings the host now. A host that closed the connection while this phone slept (its FIN can be
     * lost to Wi-Fi power saving) answers with a reset, which ends the session at once and starts
     * a reconnect. The pong is ignored. Off the main thread.
     */
    fun probe() { send(Message.Ping(0)) }

    private fun loop() {
        var backoff = 1_000L
        var offline = false
        while (running) {
            if (!networkUsable()) {
                if (!offline) listener.onLog("waiting for network")
                offline = true
                sleep(FOREVER)
                backoff = 1_000L
                continue
            }
            offline = false
            val c = connect()
            if (c != null && !running) c.close()
            if (c != null && running) {
                val started = System.currentTimeMillis()
                // Reset the backoff only after a session that lasted, so a host that accepts and
                // then drops at once is not retried every second.
                if (runSession(c)) {
                    // The host may be back under a new address (reboot, new DHCP lease): allow one
                    // search per outage.
                    rediscover = true
                    if (System.currentTimeMillis() - started > 30_000) backoff = 1_000L
                }
            }
            if (!running) break
            backoff = if (sleep(backoff)) 1_000L else minOf(backoff * 2, maxBackoffMs)
        }
    }

    private fun connect(): Channel? {
        val stored = addresses().distinct()
        race(stored)?.let { rediscover = false; return it }
        if (!running || !rediscover) return null
        rediscover = false
        return race(discover().distinct() - stored.toSet())
    }

    /**
     * Tries all [list] at once and returns the first that completes the handshake, so a dead
     * address (an old IP, an unreachable IPv6 one) costs no extra time awake. Late winners are
     * closed before any hello, so the host never sees them as a session.
     */
    private fun race(list: List<InetSocketAddress>): Channel? {
        if (list.isEmpty() || !running) return null
        val results = LinkedBlockingQueue<Result<Channel>>()
        val failures = java.util.concurrent.ConcurrentLinkedQueue<String>()
        for (a in list) {
            thread(name = "synq-dial", isDaemon = true) {
                results.put(
                    runCatching { Channel(Tls.connect(Tls.context(identity, hostFingerprint), a, timeoutMs = CONNECT_TIMEOUT_MS)) }
                        .onFailure { e -> failures.add("connect $a: $e") },
                )
            }
        }
        var left = list.size
        while (left > 0) {
            val r = results.take()
            left--
            val c = r.getOrNull() ?: continue
            if (left > 0) {
                val rest = left
                thread(name = "synq-dial-drain", isDaemon = true) { repeat(rest) { results.take().getOrNull()?.close() } }
            }
            return c
        }
        failures.forEach(listener::onLog)  // only when all failed: a loser after a win is no news
        return null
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
                    is Message.Unpair -> {
                        running = false  // no onDisconnected, no reconnect
                        listener.onUnpaired()
                    }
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

    /** Waits [ms] (or until [kick]/[stop]). Returns true if it was kicked. */
    private fun sleep(ms: Long): Boolean {
        return lock.withLock {
            if (running && !kicked) listener.onWaiting()
            val deadline = System.nanoTime() + ms * 1_000_000
            while (running && !kicked) {
                if (ms == FOREVER) { wake.await(); continue }
                val left = deadline - System.nanoTime()
                if (left <= 0) break
                wake.awaitNanos(left)
            }
            kicked.also { kicked = false }
        }
    }

    private companion object {
        const val FOREVER = -1L
        const val CONNECT_TIMEOUT_MS = 5_000
    }
}
