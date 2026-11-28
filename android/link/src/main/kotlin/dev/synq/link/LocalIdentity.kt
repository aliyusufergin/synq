package dev.synq.link

import dev.synq.protocol.Fingerprint
import java.io.ByteArrayInputStream
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec

/** This device's key pair and self-signed certificate (PROTOCOL.md section 2). */
class LocalIdentity(val privateKey: PrivateKey, val certificate: X509Certificate) {
    val fingerprint: String = Fingerprint.of(certificate)

    companion object {
        /** A software key pair. The Android app uses an Android Keystore key instead. */
        fun generate(): LocalIdentity {
            val kp = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
                .generateKeyPair()
            val cert = SelfSignedCertificate.create(kp.public) { tbs ->
                Signature.getInstance("SHA256withECDSA").run { initSign(kp.private); update(tbs); sign() }
            }
            return LocalIdentity(kp.private, cert)
        }
    }
}

/** Minimal DER writer for the one certificate shape synq needs. Mirrors the Swift host's. */
object SelfSignedCertificate {
    private val ECDSA_WITH_SHA256 = bytes(0x06, 0x08, 0x2A, 0x86, 0x48, 0xCE, 0x3D, 0x04, 0x03, 0x02)
    private val COMMON_NAME = bytes(0x06, 0x03, 0x55, 0x04, 0x03)
    private val KEY_USAGE = bytes(0x06, 0x03, 0x55, 0x1D, 0x0F)

    /**
     * Builds a self-signed certificate for a P-256 [publicKey]. [sign] must return an
     * ECDSA-with-SHA256 DER signature over its input made with the matching private key.
     */
    fun create(publicKey: PublicKey, sign: (ByteArray) -> ByteArray): X509Certificate {
        val serial = ByteArray(16).also { SecureRandom().nextBytes(it) }
        serial[0] = ((serial[0].toInt() and 0x7F) or 0x01).toByte()
        val algorithm = tlv(0x30, ECDSA_WITH_SHA256)
        val name = tlv(0x30, tlv(0x31, tlv(0x30, COMMON_NAME + tlv(0x0C, "synq".toByteArray()))))
        // Validity carries no meaning in synq; fixed dates keep the encoding simple (UTCTime).
        val validity = tlv(0x30, tlv(0x17, "250101000000Z".toByteArray()) + tlv(0x17, "491231235959Z".toByteArray()))
        // KeyUsage critical digitalSignature: TLS stacks check it against the ECDSA signature.
        val ku = tlv(0x30, KEY_USAGE + bytes(0x01, 0x01, 0xFF) + tlv(0x04, bytes(0x03, 0x02, 0x07, 0x80)))
        val extensions = tlv(0xA3, tlv(0x30, ku))
        val tbs = tlv(
            0x30,
            tlv(0xA0, bytes(0x02, 0x01, 0x02)) + tlv(0x02, serial) + algorithm + name + validity + name +
                publicKey.encoded + extensions,
        )
        val der = tlv(0x30, tbs + algorithm + tlv(0x03, byteArrayOf(0) + sign(tbs)))
        return CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(der)) as X509Certificate
    }

    private fun bytes(vararg b: Int) = ByteArray(b.size) { b[it].toByte() }

    private fun tlv(tag: Int, value: ByteArray): ByteArray {
        val n = value.size
        val length = when {
            n < 0x80 -> bytes(n)
            n <= 0xFF -> bytes(0x81, n)
            else -> bytes(0x82, n shr 8, n and 0xFF)
        }
        return bytes(tag) + length + value
    }
}
