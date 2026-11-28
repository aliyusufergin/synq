package dev.synq.link

import dev.synq.protocol.Message
import dev.synq.protocol.PairingUri
import java.io.IOException
import java.net.InetSocketAddress

/** Client side of PROTOCOL.md section 6. */
object Pairing {
    /** A paired host: what the client stores. */
    data class Host(val fingerprint: String, val name: String, val addresses: List<String>, val port: Int)

    class PairingException(message: String, cause: Throwable? = null) : IOException(message, cause)

    /**
     * Connects to the host from [uri], pinning its fingerprint, and pairs with the token.
     * Tries each address in the URI in order. Returns the host to store, with the address that
     * worked first.
     */
    fun pair(uri: PairingUri, identity: LocalIdentity, deviceName: String, platform: String = "android"): Host {
        var last: Exception? = null
        for (h in uri.hosts) {
            val channel = try {
                Channel(Tls.connect(Tls.context(identity, uri.fingerprint), InetSocketAddress(h, uri.port)))
            } catch (e: IOException) {
                last = e
                continue
            }
            channel.use {
                it.send(Message.PairRequest(uri.token, deviceName, platform))
                return when (val reply = it.receive()) {
                    is Message.PairOk -> Host(uri.fingerprint, reply.name, listOf(h) + uri.hosts.filter { a -> a != h }, uri.port)
                    is Message.PairFail -> throw PairingException("pairing refused: ${reply.reason ?: "no reason"}")
                    else -> throw PairingException("unexpected reply")
                }
            }
            // The connection is closed after pairing; the Connector opens the control connection.
        }
        throw PairingException("could not reach the host", last)
    }
}
