package dev.synq.link

import dev.synq.protocol.FileStreamSender
import dev.synq.protocol.Message
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.Random
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

/** File transfer (PROTOCOL.md section 8) between the Kotlin client and the Swift host. */
class FileTransferTest {
    private lateinit var host: TestHost
    private lateinit var downloads: File
    private lateinit var id: LocalIdentity
    private lateinit var connector: Connector
    private val messages = LinkedBlockingQueue<Message>()

    @BeforeEach fun setUp() {
        val path = System.getProperty("synq.testhost")
        assumeTrue(path != null, "synq.testhost not set; run scripts/test.sh")
        downloads = Files.createTempDirectory("synq-downloads").toFile()
        host = TestHost(path!!, mapOf("SYNQ_DOWNLOADS" to downloads.path))
        id = LocalIdentity.generate()
        Pairing.pair(host.openPairing(), id, "phone")
        host.expect("paired") { it.str("fp") == id.fingerprint }
        val connected = LinkedBlockingQueue<String>()
        connector = Connector(
            id, host.fingerprint, { listOf(address) }, deviceName = "phone",
            listener = object : Connector.Listener {
                override fun onConnected(hostName: String, address: InetSocketAddress) { connected.put("connected") }
                override fun onMessage(message: Message) { messages.put(message) }
                override fun onDisconnected(reason: String) {}
            },
        )
        connector.start()
        assertEquals("connected", connected.poll(10, TimeUnit.SECONDS))
        host.expect("connected") { it.str("fp") == id.fingerprint }
    }

    @AfterEach fun tearDown() {
        if (::connector.isInitialized) connector.stop()
        if (::host.isInitialized) host.close()
        if (::downloads.isInitialized) downloads.deleteRecursively()
    }

    private val address get() = InetSocketAddress("127.0.0.1", host.port)

    private fun bytes(n: Int) = ByteArray(n).also { Random(n.toLong()).nextBytes(it) }

    private fun nextMessage(): Message = messages.poll(10, TimeUnit.SECONDS) ?: fail("no message from the host")

    private fun push(name: String, data: ByteArray): Message.FileResult {
        val fid = FileTransfer.newId()
        assertTrue(connector.send(Message.FileOffer(fid, name, data.size.toLong())))
        FileTransfer.push(id, host.fingerprint, address, fid, data.size.toLong(), ByteArrayInputStream(data))
        val r = assertIs<Message.FileResult>(nextMessage())
        assertEquals(fid, r.id)
        return r
    }

    @Test fun pushedFileArrivesIntactInDownloads() {
        val data = bytes(3 * 1024 * 1024 + 17)
        assertTrue(push("photo.jpg", data).ok)
        val path = host.expect("fileReceived") { true }.str("path")
        assertEquals(File(downloads, "photo.jpg").canonicalPath, File(path).canonicalPath)
        assertContentEquals(data, File(path).readBytes())
    }

    @Test fun emptyFileWorks() {
        assertTrue(push("empty.txt", ByteArray(0)).ok)
        assertEquals(0, File(downloads, "empty.txt").length())
    }

    @Test fun namesCannotLeaveDownloadsNorReplaceFiles() {
        assertTrue(push("../../evil.txt", bytes(10)).ok)
        assertTrue(push("../../evil.txt", bytes(11)).ok)
        assertTrue(push("..\\.hidden", bytes(12)).ok)
        assertEquals(setOf("evil.txt", "evil (1).txt", "_hidden"), downloads.list()!!.toSet())
        assertEquals(10, File(downloads, "evil.txt").length())
        assertTrue(!File(downloads.parentFile.parentFile, "evil.txt").exists())
    }

    @Test fun aNameAtTheLengthLimitStillGetsANumberedCopy() {
        val name = "a".repeat(251) + ".txt"  // 255 bytes
        assertTrue(push(name, bytes(5)).ok)
        assertTrue(push(name, bytes(6)).ok)
        val names = downloads.list()!!.toList()
        assertEquals(2, names.size)
        assertTrue(names.all { it.toByteArray().size <= 255 && it.endsWith(".txt") }, names.toString())
    }

    @Test fun aFileLongerThanOfferedIsNotSentCutOff() {
        val fid = FileTransfer.newId()
        assertTrue(connector.send(Message.FileOffer(fid, "grown.bin", 1000)))
        assertFailsWith<FileTransfer.StreamException> {
            FileTransfer.push(id, host.fingerprint, address, fid, 1000, ByteArrayInputStream(bytes(1500)))
        }
        // No trailer went out, so the host can't take it as complete (it fails or expires).
        host.expectNone("fileReceived", 3_000)
        assertEquals(0, downloads.list()!!.size)
    }

    @Test fun aWrongHashIsRejectedAndLeavesNothing() {
        val data = bytes(100_000)
        val fid = FileTransfer.newId()
        connector.send(Message.FileOffer(fid, "bad.bin", data.size.toLong()))
        Channel(Tls.connect(Tls.context(id, host.fingerprint), address)).use { c ->
            c.send(Message.FileOpen(fid, Message.FileDirection.PUSH))
            c.socket.outputStream.write(data)
            c.socket.outputStream.write(FileStreamSender().apply { update(bytes(5)) }.trailer())
            c.socket.outputStream.flush()
            c.socket.soTimeout = 5_000
            assertFailsWith<IOException> { c.receive() }  // the host closes after checking
        }
        val r = assertIs<Message.FileResult>(nextMessage())
        assertEquals(false, r.ok)
        assertEquals("hash", r.reason)
        host.expect("fileFailed") { it.str("id") == fid }
        assertEquals(0, downloads.list()!!.size, "partial file left behind")
    }

    @Test fun aDataConnectionForAnUnknownIdIsClosed() {
        Channel(Tls.connect(Tls.context(id, host.fingerprint), address)).use { c ->
            c.send(Message.FileOpen(FileTransfer.newId(), Message.FileDirection.PUSH))
            c.socket.outputStream.write(bytes(1000))
            c.socket.soTimeout = 10_000
            val start = System.nanoTime()
            assertFailsWith<IOException> { c.receive() }  // closed by the host after its short wait
            assertTrue((System.nanoTime() - start) / 1e9 < 8)
        }
        assertEquals(0, downloads.list()!!.size)
    }

    @Test fun clientPullsAFileTheHostOffers() {
        val data = bytes(2 * 1024 * 1024 + 3)
        val src = File(downloads.parentFile, "synq-src-${System.nanoTime()}.bin").apply { writeBytes(data) }
        try {
            host.command("offer ${id.fingerprint} ${src.path}")
            val offer = assertIs<Message.FileOffer>(nextMessage())
            assertEquals(src.name, offer.name)
            assertEquals(data.size.toLong(), offer.size)
            val out = ByteArrayOutputStream()
            FileTransfer.pull(id, host.fingerprint, address, offer.id, offer.size, out)
            assertContentEquals(data, out.toByteArray())
            connector.send(Message.FileResult(offer.id, true))
            host.expect("fileSent") { it.str("id") == offer.id }
        } finally {
            src.delete()
        }
    }

    @Test fun anotherPairedClientCannotPullTheOffer() {
        val src = File(downloads.parentFile, "synq-src-${System.nanoTime()}.bin").apply { writeBytes(bytes(1000)) }
        try {
            host.command("offer ${id.fingerprint} ${src.path}")
            val offer = assertIs<Message.FileOffer>(nextMessage())
            val other = LocalIdentity.generate()
            Pairing.pair(host.openPairing(), other, "other phone")
            host.expect("paired") { it.str("fp") == other.fingerprint }
            assertFailsWith<FileTransfer.StreamException> {
                FileTransfer.pull(other, host.fingerprint, address, offer.id, offer.size, ByteArrayOutputStream())
            }
            // The rightful client can still get it.
            val out = ByteArrayOutputStream()
            FileTransfer.pull(id, host.fingerprint, address, offer.id, offer.size, out)
            assertEquals(1000, out.size())
        } finally {
            src.delete()
        }
    }

    @Test fun aTooLargeClipIsRefusedWithoutDroppingTheConnection() {
        assertEquals(false, connector.send(Message.Clip("x".repeat(1024 * 1024))))
        assertTrue(connector.isConnected)
        assertTrue(connector.send(Message.Clip("small")))
        host.expect("message") { it.toString().contains("small") }
    }

    @Test fun aTruncatedPushFailsCleanly() {
        val fid = FileTransfer.newId()
        connector.send(Message.FileOffer(fid, "cut.bin", 1_000_000))
        Channel(Tls.connect(Tls.context(id, host.fingerprint), address)).use { c ->
            c.send(Message.FileOpen(fid, Message.FileDirection.PUSH))
            c.socket.outputStream.write(bytes(1000))
            c.socket.outputStream.flush()
            // Let the host finish its side of the handshake and take the bytes; a connection that
            // dies earlier never reaches the transfer, which then just expires.
            Thread.sleep(500)
            // The JDK's SSLSocket.close() waits up to the read timeout for the peer's close_notify
            // before sending FIN (Android's Conscrypt does not); keep that short.
            c.socket.soTimeout = 200
        }
        host.expect("fileFailed") { it.str("id") == fid }
        assertEquals(0, downloads.list()!!.size)
    }
}
