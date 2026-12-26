package hu.horton100.cam.view

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.Image
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * A kép iránya (forgatás + tükrözés) és a kijelző viselkedése.
 * A telefon a „gazda”: az OBS és az app is ide írja a változtatást, a telefon visszajelzi az OBS-nek.
 */
object ViewSettings {
    const val AUTO = -1
    val VALID_MODES = setOf(AUTO, 0, 90, 180, 270)

    /** mode: AUTO vagy rögzített forgatás (fok, a kamera nyers képéhez képest, óramutató szerint). */
    data class View(val mode: Int = AUTO, val flipH: Boolean = false, val flipV: Boolean = false)

    enum class ScreenMode { DIM, ALWAYS, SYSTEM }

    val view = MutableStateFlow(View())
    val screenMode = MutableStateFlow(ScreenMode.DIM)

    /** Fény: LED (hátlapi kamera) vagy a kijelző fehér fénye (előlapi). level 0 = legerősebb. */
    data class Light(val on: Boolean = false, val level: Int = 0)
    val light = MutableStateFlow(Light())

    /**
     * Képbeállítások. ev: expozíciókorrekció EV-ben, tizedekben (pl. 7 = +0,7 EV) – így kameraváltáskor is
     * ugyanazt jelenti; a kamera lépésközére kerekítve kerül a kamerára.
     */
    data class ImageSettings(
        val ev10: Int = 0,
        val aeLock: Boolean = false,
        val awbLock: Boolean = false,
        val focusLock: Boolean = false,
        val stabilization: Boolean = false,
    )
    val image = MutableStateFlow(ImageSettings())

    /** A telefon mikrofonjának hangja is menjen-e a gépnek (alapból ki; csak az azt kérő gépes program kapja). */
    val audio = MutableStateFlow(false)

    /** Az app teljes képernyős fehér fényt mutasson-e (előlapi kamera + fény bekapcsolva + megy a kép). */
    val screenLight = MutableStateFlow(false)

    /** A kiválasztott kamera azonosítója (null = alapértelmezett, az első hátlapi). */
    val camera = MutableStateFlow<String?>(null)

    /** A telefon érzékelt helyzete (0/90/180/270), a helyzetérzékelő alapján. */
    val deviceOrientation = MutableStateFlow(0)

    private const val PREFS = "view"
    @Volatile private var loaded = false

    fun load(ctx: Context) {
        if (loaded) return
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val mode = p.getInt("mode", AUTO).let { if (it in VALID_MODES) it else AUTO }
        view.value = View(mode, p.getBoolean("flipH", false), p.getBoolean("flipV", false))
        camera.value = p.getString("camera", null)
        light.value = Light(p.getBoolean("light", false), p.getInt("lightLevel", 0).coerceAtLeast(0))
        image.value = ImageSettings(p.getInt("ev10", 0).coerceIn(-40, 40), p.getBoolean("aeLock", false),
            p.getBoolean("awbLock", false), p.getBoolean("focusLock", false), p.getBoolean("stab", false))
        audio.value = p.getBoolean("audio", false)
        screenMode.value = runCatching { ScreenMode.valueOf(p.getString("screen", "DIM")!!) }.getOrDefault(ScreenMode.DIM)
        loaded = true
    }

    fun setView(ctx: Context, v: View) {
        if (v.mode !in VALID_MODES) return
        view.value = v
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt("mode", v.mode).putBoolean("flipH", v.flipH).putBoolean("flipV", v.flipV).apply()
    }

    fun setLight(ctx: Context, l: Light) {
        val v = l.copy(level = l.level.coerceIn(0, 100))
        light.value = v
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("light", v.on).putInt("lightLevel", v.level).apply()
    }

    fun setImage(ctx: Context, i: ImageSettings) {
        val v = i.copy(ev10 = i.ev10.coerceIn(-40, 40))
        image.value = v
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt("ev10", v.ev10).putBoolean("aeLock", v.aeLock).putBoolean("awbLock", v.awbLock)
            .putBoolean("focusLock", v.focusLock).putBoolean("stab", v.stabilization).apply()
    }

    fun setAudio(ctx: Context, on: Boolean) {
        audio.value = on
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("audio", on).apply()
    }

    fun setCamera(ctx: Context, id: String) {
        if (!hu.horton100.cam.camera.CameraCatalog.exists(ctx, id)) return
        camera.value = id
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("camera", id).apply()
    }

    fun currentCamera(ctx: Context): String =
        camera.value?.takeIf { hu.horton100.cam.camera.CameraCatalog.exists(ctx, it) }
            ?: hu.horton100.cam.camera.CameraCatalog.defaultId(ctx)

    fun setScreenMode(ctx: Context, m: ScreenMode) {
        screenMode.value = m
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("screen", m.name).apply()
    }

    /** A tényleges forgatás a kamera nyers képéhez képest (óramutató szerint). */
    fun effectiveRotation(v: View, sensorOrientation: Int, frontFacing: Boolean, device: Int): Int =
        if (v.mode != AUTO) v.mode
        else if (frontFacing) (sensorOrientation - device + 360) % 360
        else (sensorOrientation + device) % 360

    /** Helyzetérzékelő szög → 0/90/180/270, hiszterézissel (nem ugrál a határon). */
    fun snapOrientation(current: Int, degrees: Int): Int {
        val diff = ((degrees - current + 540) % 360) - 180
        if (kotlin.math.abs(diff) <= 60) return current
        return ((degrees + 45) / 90 * 90) % 360
    }
}

/**
 * Kis élőkép az appnak: ugyanúgy forgatva/tükrözve, ahogy az OBS-ben megjelenik.
 * Fontos: a kamera képkockáját azonnal vissza kell adni, különben a kamera az egész
 * közvetítést lelassítja (a 4K is megvárja a lassú előnézetet). Ezért csak gyorsan
 * kimásoljuk a nyers adatot, és külön szálon, fél felbontásban alakítjuk képpé.
 */
object PreviewHub {
    @Volatile var wanted = false
    @Volatile var rotation = 0
    @Volatile var flipH = false
    @Volatile var flipV = false

    val frame = MutableStateFlow<Bitmap?>(null)
    @Volatile private var last = 0L
    private val busy = java.util.concurrent.atomic.AtomicBoolean(false)
    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "HortonCam-preview").apply { priority = Thread.MIN_PRIORITY; isDaemon = true }
    }

    private class Raw(
        val w: Int, val h: Int,
        val y: ByteArray, val yRow: Int, val yPix: Int,
        val u: ByteArray, val v: ByteArray, val uvRow: Int, val uvPix: Int,
    )

    /** A kamera szálán hívódik; a képet a hívó azonnal lezárja – itt csak másolunk. */
    fun onImage(img: Image) {
        if (!wanted) return
        val now = SystemClock.elapsedRealtime()
        if (now - last < 100) return        // 10 kép/mp bőven elég az ellenőrzéshez
        if (!busy.compareAndSet(false, true)) return   // az előző még készül: ezt kihagyjuk
        last = now
        val raw = try {
            val p = img.planes
            Raw(img.width, img.height,
                copy(p[0].buffer), p[0].rowStride, p[0].pixelStride,
                copy(p[1].buffer), copy(p[2].buffer), p[1].rowStride, p[1].pixelStride)
        } catch (e: Exception) { busy.set(false); return }
        worker.execute {
            try {
                val src = convert(raw)
                val m = Matrix().apply {
                    postRotate(rotation.toFloat())
                    postScale(if (flipH) -1f else 1f, if (flipV) -1f else 1f)
                }
                if (wanted) frame.value = Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
            } catch (_: Exception) {
            } finally { busy.set(false) }
        }
    }

    fun clear() { frame.value = null }

    private fun copy(b: java.nio.ByteBuffer): ByteArray {
        val d = b.duplicate()
        d.rewind()
        return ByteArray(d.remaining()).also { d.get(it) }
    }

    /** YUV → RGB fél felbontásban (pl. 640x360 → 320x180): kevés CPU, a telefon kijelzőjén bőven elég. */
    private fun convert(r: Raw): Bitmap {
        val w = r.w / 2
        val h = r.h / 2
        val out = IntArray(w * h)
        for (j in 0 until h) {
            val yo = (j * 2) * r.yRow
            val uvo = j * r.uvRow
            for (i in 0 until w) {
                val yi = yo + (i * 2) * r.yPix
                val ci = uvo + i * r.uvPix
                if (yi >= r.y.size || ci >= r.u.size || ci >= r.v.size) continue
                val y = r.y[yi].toInt() and 0xff
                val u = (r.u[ci].toInt() and 0xff) - 128
                val v = (r.v[ci].toInt() and 0xff) - 128
                val rr = (y + 1.402f * v).toInt().coerceIn(0, 255)
                val g = (y - 0.344f * u - 0.714f * v).toInt().coerceIn(0, 255)
                val b = (y + 1.772f * u).toInt().coerceIn(0, 255)
                out[j * w + i] = (0xff shl 24) or (rr shl 16) or (g shl 8) or b
            }
        }
        return Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
    }
}
