package dev.synq.link

import dev.synq.protocol.FileStreamReceiver
import dev.synq.protocol.FileStreamSender
import dev.synq.protocol.Message
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.security.SecureRandom
import java.util.Base64

/**
 * Data connections (PROTOCOL.md section 8). The `file.offer` and `file.result` messages go on
 * the control connection; these functions only move the bytes. Blocking; call off the main thread.
 */
object FileTransfer {
    private const val BUFFER = 256 * 1024
    /** A data connection with nothing moving for this long fails. */
    private const val IDLE_TIMEOUT_MS = 30_000

    fun newId(): String {
        val b = ByteArray(16).also { SecureRandom().nextBytes(it) }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b)
    }

    /** Thrown when the stream itself is wrong (hash, size); other failures are plain [IOException]s. */
    class StreamException(val reason: String) : IOException(reason)

    /**
     * Sends [size] bytes from [input] for offer [id]: opens a data connection, writes the file
     * and its hash, then waits for the host to close the connection. Whether the host accepted
     * the file arrives as `file.result` on the control connection.
     */
    fun push(
        identity: LocalIdentity, hostFingerprint: String, address: InetSocketAddress,
        id: String, size: Long, input: InputStream, progress: (Long) -> Unit = {}, cancelled: () -> Boolean = { false },
    ) {
        Channel(Tls.connect(Tls.context(identity, hostFingerprint), address)).use { c ->
            c.socket.soTimeout = IDLE_TIMEOUT_MS
            c.send(Message.FileOpen(id, Message.FileDirection.PUSH))
            val out = c.socket.outputStream
            val sender = FileStreamSender()
            val buf = ByteArray(BUFFER)
            var sent = 0L
            while (sent < size) {
                if (cancelled()) throw IOException("cancelled")
                val n = input.read(buf, 0, minOf(buf.size.toLong(), size - sent).toInt())
                if (n < 0) throw StreamException("file shorter than offered")
                out.write(buf, 0, n)
                sender.update(buf, 0, n)
                sent += n
                progress(sent)
            }
            // A file that is longer than offered (still being written, a wrong size from its
            // provider) would arrive cut off but hash-correct; refuse it instead.
            if (input.read() >= 0) {
                c.socket.soTimeout = 1_000  // the JDK's close waits that long for the peer's close_notify
                throw StreamException("file longer than offered")
            }
            out.write(sender.trailer())
            out.flush()
            // The host closes once it has checked the file; reading until then makes sure the
            // last bytes are not lost by closing first.
            try {
                while (c.socket.inputStream.read(buf) >= 0) {}
            } catch (_: IOException) {}
        }
    }

    /**
     * Receives offer [id] of [size] bytes into [output]: opens a data connection, reads the file
     * and checks its hash. Throws [StreamException] on a wrong hash or size, in which case
     * [output] holds garbage and must be discarded. The caller then sends `file.result`.
     */
    fun pull(
        identity: LocalIdentity, hostFingerprint: String, address: InetSocketAddress,
        id: String, size: Long, output: OutputStream, progress: (Long) -> Unit = {}, cancelled: () -> Boolean = { false },
    ) {
        Channel(Tls.connect(Tls.context(identity, hostFingerprint), address)).use { c ->
            c.socket.soTimeout = IDLE_TIMEOUT_MS
            c.send(Message.FileOpen(id, Message.FileDirection.PULL))
            val input = c.socket.inputStream
            val receiver = FileStreamReceiver(size)
            val buf = ByteArray(BUFFER)
            while (!receiver.isComplete) {
                if (cancelled()) throw IOException("cancelled")
                val n = input.read(buf)
                if (n < 0) break
                val fileBytes = try {
                    receiver.consume(buf, 0, n)
                } catch (e: FileStreamReceiver.StreamException) {
                    throw StreamException(if (e.kind == FileStreamReceiver.StreamException.Kind.HASH_MISMATCH) "hash" else "size")
                }
                output.write(fileBytes)
                progress(receiver.received)
            }
            try { receiver.finish() } catch (e: FileStreamReceiver.StreamException) { throw StreamException("truncated") }
            output.flush()
        }
    }
}
