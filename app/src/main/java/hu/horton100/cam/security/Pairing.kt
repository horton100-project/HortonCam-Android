package hu.horton100.cam.security

import android.content.Context
import android.net.Uri
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

data class PairedPc(val fingerprintHex: String, val name: String, val pairedAt: Long)

/** Egy beolvasott QR-kódból indított, legfeljebb 5 percig érvényes párosítás. */
class PendingPairing(
    val id: ByteArray,          // 8 bájt
    val pcFingerprint: ByteArray, // 32 bájt
    secret: ByteArray,          // 16 bájt
    val pcName: String,
    val expiresAt: Long,
) {
    private val secretCopy = secret.copyOf()
    val idHex: String get() = id.toHex()
    fun expired() = System.currentTimeMillis() > expiresAt

    private fun hmac(label: String, a: ByteArray, b: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secretCopy, "HmacSHA256"))
        mac.update(label.toByteArray(Charsets.US_ASCII))
        mac.update(id); mac.update(a); mac.update(b)
        return mac.doFinal()
    }

    /** A gép bizonyítéka: HMAC(s, "HCAM-PAIR-PC-v1" ‖ id ‖ fp_pc ‖ fp_phone) – állandó idejű összehasonlítás. */
    fun verifyPcProof(proof: ByteArray, phoneFp: ByteArray): Boolean =
        proof.size == 32 && MessageDigest.isEqual(proof, hmac("HCAM-PAIR-PC-v1", pcFingerprint, phoneFp))

    fun phoneProof(phoneFp: ByteArray): ByteArray = hmac("HCAM-PAIR-PHONE-v1", phoneFp, pcFingerprint)

    fun wipe() = secretCopy.fill(0)

    companion object {
        private const val TTL_MS = 5 * 60 * 1000L

        /** hcam://pair?v=1&id=..&pc=..&s=..&n=.. (base64url) – szigorú ellenőrzéssel. */
        fun fromQr(text: String): PendingPairing? {
            if (!text.startsWith("hcam://pair?") || text.length > 512) return null
            val uri = Uri.parse(text)
            if (uri.getQueryParameter("v") != "1") return null
            fun b64(name: String): ByteArray? = try {
                uri.getQueryParameter(name)?.let { Base64.decode(it, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP) }
            } catch (_: IllegalArgumentException) { null }
            val id = b64("id")?.takeIf { it.size == 8 } ?: return null
            val pc = b64("pc")?.takeIf { it.size == 32 } ?: return null
            val s = b64("s")?.takeIf { it.size == 16 } ?: return null
            val name = b64("n")?.toString(Charsets.UTF_8)
                ?.filter { it.isLetterOrDigit() || it in " -_." }?.take(40)?.ifBlank { null } ?: "OBS"
            return PendingPairing(id, pc, s, name, System.currentTimeMillis() + TTL_MS).also { s.fill(0) }
        }
    }
}

/** A párosított gépek listája (csak az ujjlenyomatok és nevek – nem titkos adat). */
object Pairing {
    private const val PREFS = "pairing"
    private const val KEY = "paired_pcs"

    val paired = MutableStateFlow<List<PairedPc>>(emptyList())
    val pending = MutableStateFlow<PendingPairing?>(null)

    fun load(ctx: Context) {
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, "[]") ?: "[]"
        paired.value = try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.getJSONObject(i)
                val fp = o.optString("fp")
                if (fp.hexToBytes()?.size == 32) PairedPc(fp, o.optString("name", "OBS"), o.optLong("at")) else null
            }
        } catch (_: Exception) { emptyList() }
    }

    private fun save(ctx: Context) {
        val arr = JSONArray()
        paired.value.forEach { arr.put(JSONObject().put("fp", it.fingerprintHex).put("name", it.name).put("at", it.pairedAt)) }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, arr.toString()).apply()
    }

    fun isPaired(fp: ByteArray): Boolean {
        val hex = fp.toHex()
        return paired.value.any { MessageDigest.isEqual(it.fingerprintHex.toByteArray(), hex.toByteArray()) }
    }

    fun add(ctx: Context, fp: ByteArray, name: String) {
        val hex = fp.toHex()
        paired.value = paired.value.filterNot { it.fingerprintHex == hex } + PairedPc(hex, name, System.currentTimeMillis())
        save(ctx)
    }

    fun remove(ctx: Context, fingerprintHex: String) {
        paired.value = paired.value.filterNot { it.fingerprintHex == fingerprintHex }
        save(ctx)
    }

    fun startPending(p: PendingPairing) {
        pending.value?.wipe()
        pending.value = p
    }

    fun clearPending() {
        pending.value?.wipe()
        pending.value = null
    }

    /** Az éppen érvényes párosítás (lejártat automatikusan törli). */
    fun activePending(): PendingPairing? {
        val p = pending.value ?: return null
        if (p.expired()) { clearPending(); return null }
        return p
    }
}
