package dev.synq.protocol

import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.ECPublicKey
import java.util.Base64

object Base64Url {
    private val ALPHABET = Regex("^[A-Za-z0-9_-]*$")

    fun encode(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    /** Strict decode: only base64url characters, no padding. */
    fun decode(s: String): ByteArray? {
        if (!ALPHABET.matches(s) || s.length % 4 == 1) return null
        return try { Base64.getUrlDecoder().decode(s) } catch (e: IllegalArgumentException) { null }
    }
}

/** Device fingerprints, PROTOCOL.md section 2. */
object Fingerprint {
    /** base64url(SHA-256(SubjectPublicKeyInfo DER)) of a P-256 certificate. */
    fun ofCertificateDer(der: ByteArray): String {
        val cert = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(der)) as X509Certificate
        return of(cert)
    }

    /** DER prefix of every P-256 SubjectPublicKeyInfo (id-ecPublicKey, prime256v1, uncompressed point). */
    private val P256_SPKI_PREFIX = hex("3059301306072a8648ce3d020106082a8648ce3d03010703420004")

    /** Throws [IllegalArgumentException] for anything but a P-256 key. */
    fun of(cert: X509Certificate): String {
        val spki = cert.publicKey.encoded
        require(
            cert.publicKey is ECPublicKey && spki.size == P256_SPKI_PREFIX.size + 64 &&
                spki.copyOfRange(0, P256_SPKI_PREFIX.size).contentEquals(P256_SPKI_PREFIX),
        ) { "not a P-256 key" }
        return ofSpki(spki)
    }

    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    fun ofSpki(spki: ByteArray): String = Base64Url.encode(MessageDigest.getInstance("SHA-256").digest(spki))
}
