package dev.synq.link

import dev.synq.protocol.Fingerprint
import dev.synq.protocol.Frame
import dev.synq.protocol.FrameDecoder
import dev.synq.protocol.Message
import dev.synq.protocol.frame
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509ExtendedTrustManager

/** TLS for the client role (PROTOCOL.md section 4). */
object Tls {
    const val ALPN = "synq/1"
    const val PROTOCOL = "TLSv1.3"

    /**
     * A context that presents [identity] and accepts only a host whose fingerprint is
     * [hostFingerprint]. Each connection should get a fresh context: nothing is then cached
     * between connections, so no session can be resumed.
     */
    fun context(identity: LocalIdentity, hostFingerprint: String): SSLContext =
        SSLContext.getInstance(PROTOCOL).apply {
            init(arrayOf(KeyManager(identity)), arrayOf(PinningTrustManager(hostFingerprint)), null)
        }

    /** Connects and completes the handshake. Throws [IOException] on any failure, including a wrong host key. */
    fun connect(context: SSLContext, address: InetSocketAddress, timeoutMs: Int = 10_000): SSLSocket {
        val raw = Socket()
        try {
            raw.tcpNoDelay = true
            raw.connect(address, timeoutMs)
            raw.soTimeout = timeoutMs
            val s = context.socketFactory.createSocket(raw, address.hostString, address.port, true) as SSLSocket
            s.sslParameters = s.sslParameters.apply {
                protocols = arrayOf(PROTOCOL)
                applicationProtocols = arrayOf(ALPN)
            }
            s.startHandshake()
            if (s.session.protocol != PROTOCOL || s.applicationProtocol != ALPN) {
                s.close()
                throw IOException("host did not negotiate $PROTOCOL / $ALPN")
            }
            return s
        } catch (e: Exception) {
            raw.close()
            throw e as? IOException ?: IOException(e)
        }
    }

    private class PinningTrustManager(private val pinned: String) : X509ExtendedTrustManager() {
        override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) {
            val fp = try { Fingerprint.of(chain[0]) } catch (e: IllegalArgumentException) { null }
            if (fp != pinned) throw CertificateException("host key does not match the paired host")
        }
        override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String, socket: Socket?) =
            checkServerTrusted(chain, authType)
        override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String, engine: SSLEngine?) =
            checkServerTrusted(chain, authType)
        override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) =
            throw CertificateException("client role only")
        override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String, socket: Socket?) =
            throw CertificateException("client role only")
        override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String, engine: SSLEngine?) =
            throw CertificateException("client role only")
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private class KeyManager(private val id: LocalIdentity) : X509ExtendedKeyManager() {
        private val alias = "synq"
        override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = alias
        override fun chooseEngineClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?) = alias
        override fun getCertificateChain(a: String?): Array<X509Certificate> = arrayOf(id.certificate)
        override fun getPrivateKey(a: String?): PrivateKey = id.privateKey
        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf(alias)
        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
        override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? = null
    }
}

/** Frames over a connected socket. [send] is thread-safe; [receive] is for one reader thread. */
class Channel(val socket: SSLSocket) : AutoCloseable {
    private val input: InputStream = socket.inputStream
    private val output: OutputStream = socket.outputStream
    private val decoder = FrameDecoder()
    private val buf = ByteArray(64 * 1024)

    /** Throws [IOException] if the connection is broken, or if the message is too large for one frame. */
    fun send(message: Message) {
        val bytes = try { message.frame().encoded() } catch (e: Exception) { throw MessageTooLarge(e) }
        synchronized(output) {
            output.write(bytes)
            output.flush()
        }
    }

    /**
     * Blocks until the next message. Messages that must be ignored (unknown frame type, unknown
     * or invalid message) are skipped. Throws [java.net.SocketTimeoutException] when the socket's
     * read timeout passes, [IOException] at end of stream or on an invalid frame.
     */
    fun receive(): Message {
        while (true) {
            val frame = try { decoder.next() } catch (e: Exception) { throw IOException("invalid frame", e) }
            if (frame != null) {
                if (frame.type != Frame.JSON_TYPE) continue
                return Message.decode(frame.payload) ?: continue
            }
            val n = input.read(buf)
            if (n < 0) throw IOException("connection closed")
            decoder.append(buf, 0, n)
        }
    }

    override fun close() {
        try { socket.close() } catch (_: IOException) {}
    }
}

/** The message doesn't fit in one frame (PROTOCOL.md section 5); nothing was sent, the channel is fine. */
class MessageTooLarge(cause: Throwable) : IOException("message too large", cause)
