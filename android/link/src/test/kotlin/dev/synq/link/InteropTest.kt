package dev.synq.link

import dev.synq.protocol.Message
import dev.synq.protocol.PairingUri
import dev.synq.protocol.toJson
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/** The Kotlin client against the Swift host (apple/SynqKit synq-testhost), over real TLS on localhost. */
class InteropTest {
    private lateinit var host: TestHost

    @BeforeEach fun startHost() {
        val path = System.getProperty("synq.testhost")
        assumeTrue(path != null, "synq.testhost not set; run scripts/test.sh")
        host = TestHost(path!!)
    }

    @AfterEach fun stopHost() {
        if (::host.isInitialized) host.close()
    }

    private fun pairNew(): Pair<LocalIdentity, Pairing.Host> {
        val id = LocalIdentity.generate()
        val paired = Pairing.pair(host.openPairing(), id, "phone")
        host.expect("paired") { it.str("fp") == id.fingerprint }
        host.expect("pairing") { !it.bool("open") }
        return id to paired
    }

    private fun rawConnect(id: LocalIdentity, fp: String = host.fingerprint) =
        Channel(Tls.connect(Tls.context(id, fp), InetSocketAddress("127.0.0.1", host.port)))

    @Test fun pairThenSessionBothWays() {
        val (id, paired) = pairNew()
        assertEquals("testhost", paired.name)
        assertEquals(host.fingerprint, paired.fingerprint)

        val events = LinkedBlockingQueue<Any>()
        val connector = connector(id, events)
        connector.start()
        try {
            assertEquals("connected:testhost", events.poll(10, TimeUnit.SECONDS))
            val ev = host.expect("connected") { it.str("fp") == id.fingerprint }
            assertEquals("phone", ev.str("name"))
            assertEquals("android", ev.str("platform"))

            // Client -> host.
            assertTrue(connector.send(Message.Battery(57, true)))
            val m = host.expect("message") { it.str("fp") == id.fingerprint }
            assertEquals(Message.Battery(57, true).toJson(), m.getValue("msg").jsonObject)

            // Host -> client.
            host.command("send ${id.fingerprint} {\"t\":\"ring\",\"on\":true}")
            host.expect("sent") { it.bool("ok") }
            assertEquals(Message.Ring(true), events.poll(10, TimeUnit.SECONDS))
        } finally {
            connector.stop()
        }
        host.expect("disconnected") { it.str("fp") == id.fingerprint }
    }

    @Test fun keepalivePingsAreAnswered() {
        val (id, _) = pairNew()
        val events = LinkedBlockingQueue<Any>()
        val connector = connector(id, events, pingIntervalMs = 300, pongTimeoutMs = 2_000)
        connector.start()
        try {
            assertEquals("connected:testhost", events.poll(10, TimeUnit.SECONDS))
            // Several ping rounds; a missing pong would drop the session.
            assertNull(events.poll(3, TimeUnit.SECONDS))
            assertTrue(connector.isConnected)
        } finally {
            connector.stop()
        }
    }

    @Test fun hostPingsASilentClientAndDropsItWithoutPong() {
        host.close()
        host = TestHost(System.getProperty("synq.testhost"), mapOf("SYNQ_KEEPALIVE" to "1"))
        val (id, _) = pairNew()

        // A client that answers pings (the Connector) stays connected through many rounds.
        val events = LinkedBlockingQueue<Any>()
        val connector = connector(id, events)
        connector.start()
        try {
            assertEquals("connected:testhost", events.poll(10, TimeUnit.SECONDS))
            assertNull(events.poll(4, TimeUnit.SECONDS))
            assertTrue(connector.isConnected)
        } finally {
            connector.stop()
        }

        // A client that goes silent is pinged, then dropped.
        rawConnect(id).use { c ->
            c.send(Message.Hello(1, "phone", "android"))
            assertIs<Message.Hello>(c.receive())
            c.socket.soTimeout = 10_000
            assertEquals(Message.Ping(1), c.receive())
            val start = System.nanoTime()
            assertFailsWith<IOException> { c.receive() }
            assertTrue((System.nanoTime() - start) / 1e9 < 3, "dropped late")
        }
    }

    @Test fun fallsBackToDiscoveredAddresses() {
        val (id, _) = pairNew()
        val events = LinkedBlockingQueue<Any>()
        val stale = java.net.ServerSocket(0).use { InetSocketAddress("127.0.0.1", it.localPort) }  // nothing listens
        var discovered: InetSocketAddress? = null
        val connector = Connector(
            id, host.fingerprint, { listOf(stale) }, { listOf(InetSocketAddress("127.0.0.1", host.port)) }, "phone",
            object : Connector.Listener {
                override fun onConnected(hostName: String, address: InetSocketAddress) { discovered = address; events.put("connected") }
                override fun onMessage(message: Message) {}
                override fun onDisconnected(reason: String) {}
            },
        )
        connector.start()
        try {
            assertEquals("connected", events.poll(10, TimeUnit.SECONDS))
            assertEquals(host.port, discovered!!.port)
        } finally {
            connector.stop()
        }
    }

    @Test fun aSilentAddressDoesNotDelayTheGoodOne() {
        val (id, _) = pairNew()
        val events = LinkedBlockingQueue<Any>()
        // Accepts TCP but never answers the TLS handshake: a sequential dialer would wait 5 s here.
        java.net.ServerSocket(0).use { silent ->
            val silentAddr = InetSocketAddress("127.0.0.1", silent.localPort)
            val connector = Connector(
                id, host.fingerprint, { listOf(silentAddr, InetSocketAddress("127.0.0.1", host.port)) }, deviceName = "phone",
                listener = object : Connector.Listener {
                    override fun onConnected(hostName: String, address: InetSocketAddress) { events.put("connected") }
                    override fun onMessage(message: Message) {}
                    override fun onDisconnected(reason: String) {}
                },
            )
            val start = System.nanoTime()
            connector.start()
            try {
                assertEquals("connected", events.poll(10, TimeUnit.SECONDS))
                assertTrue((System.nanoTime() - start) / 1e9 < 2, "waited for the silent address")
            } finally {
                connector.stop()
            }
        }
    }

    @Test fun searchesAgainWhenTheHostVanishesFromItsAddress() {
        val (id, _) = pairNew()
        val events = LinkedBlockingQueue<Any>()
        val real = InetSocketAddress("127.0.0.1", host.port)
        val stale = java.net.ServerSocket(0).use { InetSocketAddress("127.0.0.1", it.localPort) }
        val moved = java.util.concurrent.atomic.AtomicBoolean(false)  // after the first session the stored address no longer works
        val connector = Connector(
            id, host.fingerprint, { listOf(if (moved.get()) stale else real) }, { events.put("discover"); listOf(real) }, "phone",
            object : Connector.Listener {
                override fun onConnected(hostName: String, address: InetSocketAddress) { events.put("connected") }
                override fun onMessage(message: Message) {}
                override fun onDisconnected(reason: String) { events.put("disconnected") }
            },
            maxBackoffMs = 1_000,
        )
        connector.start()
        try {
            assertEquals("connected", events.poll(10, TimeUnit.SECONDS))
            host.expect("connected") { it.str("fp") == id.fingerprint }
            moved.set(true)
            host.command("drop ${id.fingerprint}")
            assertEquals("disconnected", events.poll(10, TimeUnit.SECONDS))
            assertEquals("discover", events.poll(10, TimeUnit.SECONDS))
            assertEquals("connected", events.poll(10, TimeUnit.SECONDS))
        } finally {
            connector.stop()
        }
    }

    @Test fun noAttemptsWithoutAUsableNetwork() {
        val (id, _) = pairNew()
        val events = LinkedBlockingQueue<Any>()
        val usable = java.util.concurrent.atomic.AtomicBoolean(false)
        val connector = Connector(
            id, host.fingerprint, { listOf(InetSocketAddress("127.0.0.1", host.port)) }, deviceName = "phone",
            listener = object : Connector.Listener {
                override fun onConnected(hostName: String, address: InetSocketAddress) { events.put("connected") }
                override fun onMessage(message: Message) {}
                override fun onDisconnected(reason: String) {}
                override fun onLog(line: String) { events.put(line) }
            },
            networkUsable = { usable.get() },
        )
        connector.start()
        try {
            assertEquals("waiting for network", events.poll(5, TimeUnit.SECONDS))
            assertNull(events.poll(1500, TimeUnit.MILLISECONDS), "tried without a network")
            usable.set(true)
            connector.kick()
            assertEquals("connected", events.poll(10, TimeUnit.SECONDS))
        } finally {
            connector.stop()
        }
    }

    @Test fun reconnectsAfterTheHostDropsIt() {
        val (id, _) = pairNew()
        val events = LinkedBlockingQueue<Any>()
        val connector = connector(id, events)
        connector.start()
        try {
            assertEquals("connected:testhost", events.poll(10, TimeUnit.SECONDS))
            host.expect("connected") { it.str("fp") == id.fingerprint }
            host.command("drop ${id.fingerprint}")
            assertEquals("disconnected", events.poll(10, TimeUnit.SECONDS))
            assertEquals("connected:testhost", events.poll(10, TimeUnit.SECONDS))
            host.expect("connected") { it.str("fp") == id.fingerprint }
        } finally {
            connector.stop()
        }
    }

    @Test fun newControlConnectionReplacesTheOld() {
        val (id, _) = pairNew()
        val first = rawConnect(id)
        first.send(Message.Hello(1, "phone", "android"))
        assertIs<Message.Hello>(first.receive())
        host.expect("connected") { true }

        val second = rawConnect(id)
        second.send(Message.Hello(1, "phone", "android"))
        assertIs<Message.Hello>(second.receive())
        host.expect("connected") { true }

        // The host closed the first one, and did not report a disconnect for it.
        first.socket.soTimeout = 5_000
        assertFailsWith<IOException> { first.receive() }
        host.expectNone("disconnected", 500)
        second.close()
        host.expect("disconnected") { it.str("fp") == id.fingerprint }
    }

    @Test fun messagesBeforeHelloAreAnOrderError() {
        val (id, _) = pairNew()
        rawConnect(id).use { c ->
            c.send(Message.Battery(10, false))
            assertEquals(Message.Error("order"), c.receive())
            assertFailsWith<IOException> { c.receive() }
        }
        host.expectNone("message", 300)
    }

    @Test fun wrongTokenThreeTimesClosesPairing() {
        val uri = host.openPairing()
        val bad = uri.copy(token = "AAAAAAAAAAAAAAAAAAAAAA")
        repeat(3) {
            val e = assertFailsWith<Pairing.PairingException> { Pairing.pair(bad, LocalIdentity.generate(), "x") }
            assertTrue(e.message!!.contains("refused"), e.message)
        }
        host.expect("pairing") { !it.bool("open") }
        // Even the right token no longer works: the unknown client is refused in the handshake.
        assertFailsWith<IOException> { Pairing.pair(uri, LocalIdentity.generate(), "x") }
        host.expectNone("paired", 300)
    }

    @Test fun unknownClientIsRefusedWhenPairingIsClosed() {
        val (paired, _) = pairNew()
        assertFailsWith<IOException> { rawConnect(LocalIdentity.generate()).use { it.receive() } }
        // The paired client still gets in.
        rawConnect(paired).use { c ->
            c.send(Message.Hello(1, "phone", "android"))
            assertIs<Message.Hello>(c.receive())
        }
    }

    @Test fun closingPairingCutsUnpairedConnections() {
        val uri = host.openPairing()
        val stranger = rawConnect(LocalIdentity.generate())  // admitted while the QR is shown
        host.command("close")
        host.expect("pairing") { !it.bool("open") }
        stranger.socket.soTimeout = 5_000
        // The token from a photographed QR is useless now.
        try { stranger.send(Message.PairRequest(uri.token, "x", "android")) } catch (_: IOException) {}
        assertFailsWith<IOException> { stranger.receive() }
        host.expectNone("paired", 300)
    }

    @Test fun pairingConnectionMustSpeakWithinTenSeconds() {
        host.openPairing()
        val stranger = rawConnect(LocalIdentity.generate())
        stranger.socket.soTimeout = 15_000
        val start = System.nanoTime()
        assertFailsWith<IOException> { stranger.receive() }
        val seconds = (System.nanoTime() - start) / 1e9
        assertTrue(seconds in 8.0..13.0, "closed after $seconds s")
    }

    @Test fun wrongHostKeyIsRefusedByTheClient() {
        val uri = host.openPairing()
        val other = LocalIdentity.generate().fingerprint
        assertFailsWith<Pairing.PairingException> { Pairing.pair(uri.copy(fingerprint = other), LocalIdentity.generate(), "x") }
        host.expectNone("paired", 300)
    }

    @Test fun unpairedClientCannotResumeItsOldSession() {
        val (id, _) = pairNew()
        // One context for both connections, so the client offers to resume the first session.
        val ctx = Tls.context(id, host.fingerprint)
        Channel(Tls.connect(ctx, InetSocketAddress("127.0.0.1", host.port))).use { c ->
            c.send(Message.Hello(1, "phone", "android"))
            assertIs<Message.Hello>(c.receive())
        }
        host.command("unpair ${id.fingerprint}")
        Thread.sleep(200)
        assertFailsWith<IOException> {
            Channel(Tls.connect(ctx, InetSocketAddress("127.0.0.1", host.port))).use {
                it.send(Message.Hello(1, "phone", "android"))
                it.receive()
            }
        }
    }

    @Test fun phoneUnpairTellsTheHost() {
        val (id, _) = pairNew()
        val events = LinkedBlockingQueue<Any>()
        val connector = connector(id, events)
        connector.start()
        assertEquals("connected:testhost", events.poll(10, TimeUnit.SECONDS))
        host.expect("connected") { it.str("fp") == id.fingerprint }
        assertTrue(connector.unpair())
        host.expect("unpaired") { it.str("fp") == id.fingerprint }
        host.expect("disconnected") { it.str("fp") == id.fingerprint }
        assertNull(events.poll(500, TimeUnit.MILLISECONDS))  // stopped: no disconnect report, no reconnect
        // The host forgot it: a new connection is refused.
        assertFailsWith<IOException> {
            rawConnect(id).use { it.send(Message.Hello(1, "phone", "android")); it.receive() }
        }
    }

    @Test fun hostUnpairTellsThePhoneAndItStops() {
        val (id, _) = pairNew()
        val events = LinkedBlockingQueue<Any>()
        val connector = connector(id, events)
        connector.start()
        try {
            assertEquals("connected:testhost", events.poll(10, TimeUnit.SECONDS))
            host.expect("connected") { it.str("fp") == id.fingerprint }
            host.command("unpair ${id.fingerprint}")
            host.expect("disconnected") { it.str("fp") == id.fingerprint }
            assertEquals("unpaired", events.poll(10, TimeUnit.SECONDS))
            assertNull(events.poll(2, TimeUnit.SECONDS))  // no disconnect report, no reconnect attempts
            assertTrue(!connector.isConnected)
        } finally {
            connector.stop()
        }
    }

    @Test fun keyTheHostStillKnowsCanPairAgain() {
        val (id, _) = pairNew()  // the phone forgot the host, the host kept the phone
        val again = Pairing.pair(host.openPairing(), id, "phone")
        assertEquals(host.fingerprint, again.fingerprint)
        host.expect("paired") { it.str("fp") == id.fingerprint }
        val events = LinkedBlockingQueue<Any>()
        val connector = connector(id, events)
        connector.start()
        try {
            assertEquals("connected:testhost", events.poll(10, TimeUnit.SECONDS))
        } finally {
            connector.stop()
        }
    }

    @Test fun knownKeyCannotPairWhilePairingIsClosed() {
        val (id, _) = pairNew()
        val reply = runCatching {
            rawConnect(id).use { it.send(Message.PairRequest("AAAA", "phone", "android")); it.receive() }
        }.getOrNull()
        assertTrue(reply == null || reply is Message.Error, "got $reply")
        host.expectNone("paired", 300)
    }

    @Test fun unpairWhileOfflineReportsNotSent() {
        val (id, _) = pairNew()
        val connector = connector(id, LinkedBlockingQueue())
        assertTrue(!connector.unpair())
        host.expectNone("unpaired", 300)
    }

    private fun connector(id: LocalIdentity, events: LinkedBlockingQueue<Any>, pingIntervalMs: Long = 600_000,
                          pongTimeoutMs: Long = 30_000) =
        Connector(
            id, host.fingerprint, { listOf(InetSocketAddress("127.0.0.1", host.port)) }, deviceName = "phone",
            listener = object : Connector.Listener {
                override fun onConnected(hostName: String, address: InetSocketAddress) { events.put("connected:$hostName") }
                override fun onMessage(message: Message) { events.put(message) }
                override fun onDisconnected(reason: String) { events.put("disconnected") }
                override fun onUnpaired() { events.put("unpaired") }
            },
            pingIntervalMs = pingIntervalMs, pongTimeoutMs = pongTimeoutMs, maxBackoffMs = 1_000,
        )
}

internal fun JsonObject.str(k: String) = getValue(k).jsonPrimitive.content
internal fun JsonObject.bool(k: String) = getValue(k).jsonPrimitive.boolean

/** Runs synq-testhost and reads its JSON event lines. */
/** Set SYNQ_HOSTLOG=<file> to keep the host's stderr. */
internal class TestHost(path: String, env: Map<String, String> = emptyMap()) : AutoCloseable {
    private val process = ProcessBuilder(path).redirectError(ProcessBuilder.Redirect.appendTo(java.io.File(System.getenv("SYNQ_HOSTLOG") ?: "/dev/null")))
        .also { it.environment().putAll(env) }.start()
    private val stdin = process.outputStream.bufferedWriter()
    private val events = LinkedBlockingQueue<JsonObject>()
    val port: Int
    val fingerprint: String

    init {
        thread(isDaemon = true) {
            process.inputStream.bufferedReader().forEachLine { events.put(Json.parseToJsonElement(it).jsonObject) }
        }
        val l = expect("listening") { true }
        port = l.getValue("port").jsonPrimitive.int
        fingerprint = l.str("fp")
    }

    fun command(line: String) {
        stdin.write(line + "\n")
        stdin.flush()
    }

    fun openPairing(): PairingUri {
        command("pair")  // the host reports {"ev":"pairing","open":true} first, then the URI
        return PairingUri.parse(expect("uri") { true }.str("uri"))
    }

    /** Waits for the next event named [ev] that matches; events in between are dropped. */
    fun expect(ev: String, timeoutMs: Long = 10_000, match: (JsonObject) -> Boolean): JsonObject {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val left = deadline - System.currentTimeMillis()
            val e = events.poll(maxOf(left, 0), TimeUnit.MILLISECONDS) ?: fail("no '$ev' event within $timeoutMs ms")
            if (e.str("ev") == ev && match(e)) return e
            if (e.str("ev") == "failed") fail("host failed: $e")
        }
    }

    /** Asserts that no event named [ev] arrives within [ms]. */
    fun expectNone(ev: String, ms: Long) {
        val deadline = System.currentTimeMillis() + ms
        while (true) {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) return
            val e = events.poll(left, TimeUnit.MILLISECONDS) ?: return
            if (e.str("ev") == ev) fail("unexpected event $e")
        }
    }

    override fun close() {
        try { command("quit") } catch (_: IOException) {}
        if (!process.waitFor(3, TimeUnit.SECONDS)) process.destroyForcibly()
    }
}

