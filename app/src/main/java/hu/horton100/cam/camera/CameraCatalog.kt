package hu.horton100.cam.camera

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.MediaCodec
import kotlin.math.atan
import kotlin.math.roundToInt

/** A telefon kamerái emberi címkével (hátlapi/előlapi, látószög, max. felbontás). */
data class CameraDesc(
    val id: String,
    val facing: String,      // "back" | "front" | "external"
    val maxWidth: Int,
    val maxHeight: Int,
    val fovDeg: Int,         // vízszintes látószög, 0 = ismeretlen
    val fps: List<Int>,
    val sizes: List<String>,
    /** Van-e LED (csak hátlapi kameráknál szokott). */
    val hasFlash: Boolean = false,
    /** LED fényerő-fokozatok száma (1 = csak be/ki; Android 15+ és telefonfüggő). */
    val torchMax: Int = 1,
    /** „Előlapi” / „Hátlapi” / „Külső” a telefon nyelvén (a listázáskor töltjük ki). */
    val sideName: String = facing,
) {
    /** Milyen fény adható ehhez a kamerához: "led", "screen" (kijelző), vagy "none". */
    val lightKind: String
        get() = when {
            hasFlash -> "led"
            facing == "front" -> "screen"
            else -> "none"
        }

    val label: String
        get() {
            val side = sideName
            val res = when (maxWidth) {
                3840 -> "4K"
                2560 -> "1440p"
                1920 -> "Full HD"
                else -> "${maxWidth}x$maxHeight"
            }
            val fov = if (fovDeg > 0) " $fovDeg°" else ""
            return "$side$fov · $res"
        }
}

object CameraCatalog {
    @Volatile private var cache: List<CameraDesc>? = null

    fun list(ctx: Context): List<CameraDesc> {
        cache?.let { return it }
        val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val result = cm.cameraIdList.mapNotNull { id ->
            try {
                val ch = cm.getCameraCharacteristics(id)
                val facing = when (ch.get(CameraCharacteristics.LENS_FACING)) {
                    CameraCharacteristics.LENS_FACING_FRONT -> "front"
                    CameraCharacteristics.LENS_FACING_BACK -> "back"
                    else -> "external"
                }
                val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return@mapNotNull null
                val sizes = (map.getOutputSizes(MediaCodec::class.java) ?: emptyArray())
                    .filter { it.width * 9 == it.height * 16 && it.width >= 1280 && it.width <= CameraStreamer.MAX_AUTO_WIDTH }
                    .sortedByDescending { it.width }
                val max = sizes.firstOrNull() ?: return@mapNotNull null
                val focal = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 0f
                val sensorW = ch.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)?.width ?: 0f
                val fov = if (focal > 0f && sensorW > 0f)
                    Math.toDegrees(2.0 * atan(sensorW / (2.0 * focal))).roundToInt() else 0
                val fps = ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                    ?.filter { it.lower == it.upper }?.map { it.upper }?.distinct()?.sorted() ?: emptyList()
                val flash = ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                val torchMax = if (flash && android.os.Build.VERSION.SDK_INT >= 35)
                    (ch.get(CameraCharacteristics.FLASH_TORCH_STRENGTH_MAX_LEVEL) ?: 1).coerceAtLeast(1) else 1
                val side = ctx.getString(when (facing) {
                    "front" -> hu.horton100.cam.R.string.cam_front
                    "back" -> hu.horton100.cam.R.string.cam_back
                    else -> hu.horton100.cam.R.string.cam_external
                })
                CameraDesc(id, facing, max.width, max.height, fov, fps, sizes.map { "${it.width}x${it.height}" }, flash, torchMax, side)
            } catch (_: Exception) { null }
        }
        cache = result
        return result
    }

    /** Alapértelmezett: az első hátlapi kamera (általában a fő kamera). */
    fun defaultId(ctx: Context): String =
        list(ctx).firstOrNull { it.facing == "back" }?.id ?: list(ctx).firstOrNull()?.id ?: "0"

    fun exists(ctx: Context, id: String): Boolean = list(ctx).any { it.id == id }

    fun get(ctx: Context, id: String): CameraDesc? = list(ctx).firstOrNull { it.id == id }
}
