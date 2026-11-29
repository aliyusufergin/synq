package dev.synq.app

import android.content.Context
import android.provider.Settings
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import dev.synq.link.LocalIdentity
import dev.synq.link.Pairing
import dev.synq.link.SelfSignedCertificate
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec

/** The phone's identity key lives in the Android Keystore and never leaves it. */
object DeviceKey {
    private const val ALIAS = "synq-identity"

    @Volatile private var cached: LocalIdentity? = null

    fun load(): LocalIdentity = cached ?: synchronized(this) { cached ?: create().also { cached = it } }

    private fun create(): LocalIdentity {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val entry = ks.getEntry(ALIAS, null) as? KeyStore.PrivateKeyEntry
        val (priv: PrivateKey, pub: PublicKey) = if (entry != null) {
            entry.privateKey to entry.certificate.publicKey
        } else {
            val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
            kpg.initialize(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    // NONE: the TLS stack hashes the handshake itself and asks the key to sign the digest.
                    .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_NONE)
                    .build(),
            )
            val kp = kpg.generateKeyPair()
            kp.private to kp.public
        }
        // The certificate is rebuilt on every launch; the fingerprint covers only the key.
        val cert = SelfSignedCertificate.create(pub) { tbs ->
            Signature.getInstance("SHA256withECDSA").run { initSign(priv); update(tbs); sign() }
        }
        return LocalIdentity(priv, cert)
    }
}

/** The paired Mac. v1 pairs with one host. */
class Store(context: Context) {
    private val prefs = context.getSharedPreferences("synq", Context.MODE_PRIVATE)

    /** Read-modify-write of the paired host, atomic with every other write. */
    fun updateHost(transform: (Pairing.Host?) -> Pairing.Host?) = synchronized(LOCK) {
        val old = host
        val new = transform(old)
        if (new != old) host = new
    }

    /**
     * Mark text from the Mac as sensitive (Android 13+): keyboards neither suggest nor keep it in
     * their clipboard history, and the "copied" preview hides it. synq can't tell a password from
     * other text, so it applies to all of it. Off by default.
     */
    var sensitiveClips: Boolean
        get() = prefs.getBoolean("clip.sensitive", false)
        set(v) { prefs.edit().putBoolean("clip.sensitive", v).apply() }

    /**
     * An address the user typed for reaching the Mac through their own VPN (an IP address such as
     * Tailscale's, optionally with ":port"). Always dialed alongside the remembered ones, never replaced by them.
     */
    var manualAddress: String?
        get() = prefs.getString("host.manual", null)
        set(v) { prefs.edit().apply { if (v.isNullOrBlank()) remove("host.manual") else putString("host.manual", v.trim()) }.apply() }

    /** The user paused synq: the service doesn't run, so nothing connects or retries. */
    var paused: Boolean
        get() = prefs.getBoolean("paused", false)
        set(v) { prefs.edit().putBoolean("paused", v).apply() }

    /** The user said they changed the phone maker's own battery setting (it can't be read). */
    var vendorStepDone: Boolean
        get() = prefs.getBoolean("setup.vendor", false)
        set(v) { prefs.edit().putBoolean("setup.vendor", v).apply() }

    var host: Pairing.Host?
        get() {
            val fp = prefs.getString("host.fp", null) ?: return null
            return Pairing.Host(
                fingerprint = fp,
                name = prefs.getString("host.name", null) ?: "Mac",
                addresses = prefs.getString("host.addresses", "")!!.split(",").filter { it.isNotEmpty() },
                port = prefs.getInt("host.port", 47474),
            )
        }
        set(h) = synchronized(LOCK) {
            prefs.edit().apply {
                if (h == null) {
                    remove("host.fp"); remove("host.name"); remove("host.addresses"); remove("host.port")
                } else {
                    putString("host.fp", h.fingerprint)
                    putString("host.name", h.name)
                    putString("host.addresses", h.addresses.joinToString(","))
                    putInt("host.port", h.port)
                }
            }.commit()
        }

    companion object {
        private val LOCK = Any()

        fun deviceName(context: Context): String =
            Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)
                ?: android.os.Build.MODEL
    }
}
