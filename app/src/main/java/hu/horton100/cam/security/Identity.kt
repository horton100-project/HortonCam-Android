package hu.horton100.cam.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.math.BigInteger
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager
import javax.security.auth.x500.X500Principal

/**
 * A telefon tartós TLS-identitása: ECDSA P-256 kulcs az Android Keystore-ban (nem exportálható),
 * önaláírt tanúsítvánnyal. Az azonosító a tanúsítvány SHA-256 ujjlenyomata.
 */
object Identity {
    private const val ALIAS = "hortoncam-identity"

    private val keyStore: KeyStore by lazy { KeyStore.getInstance("AndroidKeyStore").apply { load(null) } }

    @Synchronized
    fun ensure() {
        if (keyStore.containsAlias(ALIAS)) return
        val now = System.currentTimeMillis()
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256,
                KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
            .setCertificateSubject(X500Principal("CN=Horton Cam"))
            .setCertificateSerialNumber(BigInteger(64, SecureRandom()).abs())
            .setCertificateNotBefore(Date(now - 24L * 3600 * 1000))
            .setCertificateNotAfter(Date(now + 20L * 365 * 24 * 3600 * 1000))
            .build()
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
            initialize(spec)
            generateKeyPair()
        }
    }

    val certificate: X509Certificate
        get() { ensure(); return keyStore.getCertificate(ALIAS) as X509Certificate }

    private val privateKey: PrivateKey
        get() { ensure(); return keyStore.getKey(ALIAS, null) as PrivateKey }

    val fingerprint: ByteArray get() = sha256(certificate.encoded)

    /** A TXT rekordban hirdetett rövid azonosító: az ujjlenyomat első 8 bájtja hexában. */
    val shortId: String get() = fingerprint.copyOf(8).toHex()

    /** TLS 1.3 szerverkörnyezet; a kliens (OBS) tanúsítványát a megadott szabály ellenőrzi. */
    fun serverContext(acceptClient: (ByteArray) -> Boolean): SSLContext {
        val km = SingleKeyManager(privateKey, arrayOf(certificate))
        val tm = PinningTrustManager(acceptClient)
        return SSLContext.getInstance("TLSv1.3").apply { init(arrayOf(km), arrayOf(tm), SecureRandom()) }
    }

    private class SingleKeyManager(
        private val key: PrivateKey,
        private val chain: Array<X509Certificate>,
    ) : X509ExtendedKeyManager() {
        private fun pick(keyType: String?): String? =
            if (keyType == null || keyType.startsWith("EC")) ALIAS else null
        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf(ALIAS)
        override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = ALIAS
        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf(ALIAS)
        override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?) = pick(keyType)
        override fun chooseEngineServerAlias(keyType: String?, issuers: Array<out Principal>?, engine: SSLEngine?) = pick(keyType)
        override fun getCertificateChain(alias: String?) = chain
        override fun getPrivateKey(alias: String?) = key
    }

    private class PinningTrustManager(private val accept: (ByteArray) -> Boolean) : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            val leaf = chain?.firstOrNull() ?: throw CertificateException("Nincs kliens-tanúsítvány")
            if (!accept(sha256(leaf.encoded))) throw CertificateException("Nem párosított gép")
            leaf.checkValidity()
        }
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) =
            throw CertificateException("Ez a környezet csak szerver")
        override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
    }
}

fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

fun String.hexToBytes(): ByteArray? {
    if (length % 2 != 0) return null
    return try { ByteArray(length / 2) { substring(it * 2, it * 2 + 2).toInt(16).toByte() } }
    catch (_: NumberFormatException) { null }
}
