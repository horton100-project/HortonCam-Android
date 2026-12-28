package hu.horton100.cam.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.media.ImageReader
import hu.horton100.cam.view.PreviewHub
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

data class StreamConfig(
    val cameraId: String,
    val width: Int,
    val height: Int,
    val fps: Int,
    val codec: String,      // "h265" vagy "h264"
    val bitrate: Int,       // bit/s
)

/**
 * A kamerára küldött képbeállítás, már a kamera képességeire szűrve.
 * evIndex: expozíciókorrekció a kamera saját lépéseiben (CONTROL_AE_COMPENSATION_STEP).
 */
data class ImageControl(
    val evIndex: Int = 0,
    val aeLock: Boolean = false,
    val awbLock: Boolean = false,
    val focusLock: Boolean = false,
    val stabilization: Boolean = false,
)

/** Kimenő kódolt adat fogadója (a hálózati réteg). */
interface EncodedSink {
    fun onCodecConfig(data: ByteArray, length: Int)
    fun onFrame(data: ByteArray, length: Int, ptsUs: Long, keyFrame: Boolean)
    fun onError(message: String)
}

/**
 * Camera2 → hardveres MediaCodec enkóder (felület-bemenet).
 * A tesztekből tanult szabály: KEY_FRAME_RATE = a valós kamera-FPS (nem 60),
 * különben a Qualcomm enkóder 1080p fölött elutasítja a beállítást.
 */
class CameraStreamer(private val context: Context, private val sink: EncodedSink) {

    companion object {
        /** „Maximum” felbontásnál ennél szélesebbet nem kérünk (4 telefon × 8K nem férne el a Wi-Fin). */
        const val MAX_AUTO_WIDTH = 3840
    }

    private val tag = "HortonCam/Streamer"
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var encoderThread: Thread? = null
    private var codec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var previewReader: ImageReader? = null
    private val running = AtomicBoolean(false)

    /** A kamera érzékelőjének elforgatása (fok) – az automatikus képirányhoz. */
    @Volatile var sensorOrientation = 90
        private set
    @Volatile var frontFacing = false
        private set
    // LED (zseblámpa) a közvetítés alatt; a következő kameraindításkor is megmarad.
    @Volatile private var torchOn = false
    @Volatile private var torchLevel = 0          // 0 = a legerősebb
    private var requestBuilder: CaptureRequest.Builder? = null
    // Képbeállítások (expozíció, fehéregyensúly, fókusz, stabilizálás); a következő kameraindításkor is megmaradnak.
    @Volatile private var imageCtl = ImageControl()
    // Fókuszrögzítés az autofókusz saját zárjával (AF trigger, folyamatos videó módban): minden autofókuszos
    // kamerán működik, kézi szenzorvezérlés nélkül is (pl. a Samsung „LIMITED” kamerái). A zárat csak akkor
    // kérjük, amikor az autofókusz épp nem keres – így az aktuális éles állapot marad meg.
    @Volatile private var focusLocked = false
    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            if (!imageCtl.focusLock || focusLocked) return
            val af = result.get(CaptureResult.CONTROL_AF_STATE) ?: return
            if (af == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED || af == CaptureResult.CONTROL_AF_STATE_PASSIVE_UNFOCUSED) {
                focusLocked = true
                sendAfTrigger(CaptureRequest.CONTROL_AF_TRIGGER_START)
            }
        }
    }

    /** Van-e kis előnézeti kép az appnak (nem minden kamera tudja a 4K mellett). */
    @Volatile var previewAvailable = false
        private set

    var activeConfig: StreamConfig? = null
        private set
    var encoderName: String = ""
        private set

    @Volatile var framesOut = 0L
        private set
    @Volatile var bytesOut = 0L
        private set

    /** Elindítja a kamerát és az enkódert; visszaadja a ténylegesen használt beállítást.
     *  width/height = 0: a kamera legnagyobb 16:9-es mérete, amit a hardveres enkóder is tud (max. 4K). */
    @SuppressLint("MissingPermission")
    fun start(requested: StreamConfig): StreamConfig {
        check(!running.get()) { "Már fut" }
        val chars = cameraManager.getCameraCharacteristics(requested.cameraId)
        sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        frontFacing = chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
        val fps = pickFps(chars, requested.fps)
        val sizes = if (requested.width <= 0 || requested.height <= 0) {
            outputSizes(chars).filter { it.width * 9 == it.height * 16 && it.width <= MAX_AUTO_WIDTH }
                .sortedByDescending { it.width }.take(4).ifEmpty { listOf(Size(1920, 1080)) }
        } else listOf(pickSize(chars, requested.width, requested.height))

        // Visszalépés: méretenként H.265 → H.264, végül 1080p H.264.
        val attempts = buildList {
            for (size in sizes) {
                add(requested.copy(width = size.width, height = size.height, fps = fps))
                if (requested.codec == "h265") add(requested.copy(width = size.width, height = size.height, fps = fps, codec = "h264"))
            }
            if (sizes.first().width > 1920) add(requested.copy(width = 1920, height = 1080, fps = fps, codec = "h264"))
            // Sok MediaTek enkóder csak 16-tal osztható méretet fogad el, az 1080 pedig nem ilyen: ilyenkor a kamera
            // másik 16:9-es, 16-tal osztható mérete jön (előbb a kicsit nagyobb, aztán a kisebb). A gép átméretezi.
            for (size in alignedAlternatives(chars, sizes.last())) {
                add(requested.copy(width = size.width, height = size.height, fps = fps))
                if (requested.codec == "h265") add(requested.copy(width = size.width, height = size.height, fps = fps, codec = "h264"))
            }
        }
        var lastError: Exception? = null
        val reasons = LinkedHashSet<String>()
        for (cfg in attempts.distinct()) {
            try {
                configureEncoder(cfg)
                activeConfig = cfg
                break
            } catch (e: Exception) {
                Log.w(tag, "Enkóder beállítás sikertelen: $cfg", e)
                lastError = e
                reasons += "${cfg.width}x${cfg.height}@${cfg.fps} ${cfg.codec}: ${e.message ?: e.javaClass.simpleName}"
                releaseEncoder()
            }
        }
        val cfg = activeConfig ?: throw IllegalStateException(
            "Nincs használható enkóder (${reasons.joinToString("; ").take(600)})", lastError)

        running.set(true)
        startEncoderOutputLoop()
        openCamera(cfg, pickPreviewSize(chars))
        return cfg
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        try { session?.close() } catch (_: Exception) {}
        session = null
        requestBuilder = null
        focusLocked = false
        try { camera?.close() } catch (_: Exception) {}
        camera = null
        try { previewReader?.close() } catch (_: Exception) {}
        previewReader = null
        previewAvailable = false
        PreviewHub.clear()
        try { codec?.signalEndOfInputStream() } catch (_: Exception) {}
        encoderThread?.join(1000)
        encoderThread = null
        releaseEncoder()
        cameraThread?.quitSafely()
        cameraThread = null
        cameraHandler = null
        activeConfig = null
    }

    /** LED be/ki és fényerő (level 0 = legerősebb). A futó kamerán azonnal érvényes. */
    fun setTorch(on: Boolean, level: Int) {
        torchOn = on
        torchLevel = level
        reapply()
    }

    /** Képbeállítások (expozíció, zárak, fókusz, stabilizálás). A futó kamerán azonnal érvényes. */
    fun setImage(c: ImageControl) {
        if (c == imageCtl) return
        val unlock = imageCtl.focusLock && !c.focusLock
        imageCtl = c
        if (unlock && focusLocked) {
            focusLocked = false
            sendAfTrigger(CaptureRequest.CONTROL_AF_TRIGGER_CANCEL)   // vissza a folyamatos autofókuszra
        }
        reapply()
    }

    /** Egyszeri autofókusz-parancs (zárás / feloldás); az ismétlődő kérésben a trigger mindig IDLE marad. */
    private fun sendAfTrigger(trigger: Int) {
        val h = cameraHandler ?: return
        h.post {
            val s = session ?: return@post
            val b = requestBuilder ?: return@post
            try {
                b.set(CaptureRequest.CONTROL_AF_TRIGGER, trigger)
                s.capture(b.build(), null, h)
            } catch (e: Exception) {
                Log.w(tag, "Fókusz-parancs sikertelen", e)
                if (trigger == CaptureRequest.CONTROL_AF_TRIGGER_START) focusLocked = false
            } finally {
                b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
            }
        }
    }

    /** Az összes beállítás újraküldése a futó kamerának (a kamera szálán). */
    private fun reapply() {
        val h = cameraHandler ?: return
        h.post {
            val s = session ?: return@post
            val b = requestBuilder ?: return@post
            try {
                applyTorch(b)
                applyImage(b)
                s.setRepeatingRequest(b.build(), captureCallback, h)
            } catch (e: Exception) {
                Log.w(tag, "Kamera beállítás sikertelen", e)
            }
        }
    }

    private fun applyImage(b: CaptureRequest.Builder) {
        val c = imageCtl
        b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, c.evIndex)
        b.set(CaptureRequest.CONTROL_AE_LOCK, c.aeLock)
        b.set(CaptureRequest.CONTROL_AWB_LOCK, c.awbLock)
        b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
            if (c.stabilization) CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
            else CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
        // A fókusz mindig folyamatos videó módban fut; a rögzítést az AF trigger végzi (sendAfTrigger).
        b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
        b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
    }

    private fun applyTorch(b: CaptureRequest.Builder) {
        b.set(CaptureRequest.FLASH_MODE,
            if (torchOn) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF)
        if (android.os.Build.VERSION.SDK_INT >= 35 && torchOn && torchLevel > 0) {
            b.set(CaptureRequest.FLASH_STRENGTH_LEVEL, torchLevel)
        }
    }

    fun requestKeyFrame() {
        val c = codec ?: return
        try {
            c.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
        } catch (e: Exception) {
            Log.w(tag, "Kulcskocka kérés sikertelen", e)
        }
    }

    // ---------------------------------------------------------------- enkóder

    private fun configureEncoder(cfg: StreamConfig) {
        val mime = if (cfg.codec == "h265") MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
        val format = MediaFormat.createVideoFormat(mime, cfg.width, cfg.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, cfg.bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, cfg.fps)          // a lényeg: nem 60!
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            setInteger(MediaFormat.KEY_PRIORITY, 0)                  // valós idejű
            setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
        }
        val name = findHardwareEncoder(mime, cfg)
            ?: throw IllegalStateException("Nincs hardveres $mime enkóder ehhez: ${cfg.width}x${cfg.height}@${cfg.fps}")
        val c = MediaCodec.createByCodecName(name)
        try {
            c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            inputSurface = c.createInputSurface()
            c.start()
        } catch (e: Exception) {
            c.release()
            throw e
        }
        codec = c
        encoderName = name
        Log.i(tag, "Enkóder: $name, ${cfg.width}x${cfg.height}@${cfg.fps}, ${cfg.codec}, ${cfg.bitrate / 1_000_000} Mbps")
    }

    private fun findHardwareEncoder(mime: String, cfg: StreamConfig): String? {
        // Csak a tesztváltozatban: 16-os igazítást váró (MediaTek) enkóder utánzása:
        // adb shell setprop log.tag.HortonCam16 DEBUG   (vissza: ... INFO)
        if (hu.horton100.cam.BuildConfig.DEBUG && Log.isLoggable("HortonCam16", Log.DEBUG) &&
            (cfg.width % 16 != 0 || cfg.height % 16 != 0)) return null
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        for (info in list.codecInfos) {
            if (!info.isEncoder || !info.isHardwareAccelerated) continue
            if (info.supportedTypes.none { it.equals(mime, ignoreCase = true) }) continue
            val caps = info.getCapabilitiesForType(mime).videoCapabilities ?: continue
            if (caps.areSizeAndRateSupported(cfg.width, cfg.height, cfg.fps.toDouble())) return info.name
        }
        return null
    }

    private fun startEncoderOutputLoop() {
        val c = codec ?: return
        encoderThread = Thread({
            val info = MediaCodec.BufferInfo()
            var buf = ByteArray(1024 * 1024)
            try {
                while (true) {
                    val index = c.dequeueOutputBuffer(info, 100_000)
                    if (index < 0) {
                        if (!running.get()) break
                        continue
                    }
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                        c.releaseOutputBuffer(index, false)
                        break
                    }
                    val bb = c.getOutputBuffer(index)
                    if (bb != null && info.size > 0) {
                        if (buf.size < info.size) buf = ByteArray(info.size + 256 * 1024)
                        bb.position(info.offset)
                        bb.get(buf, 0, info.size)
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                            sink.onCodecConfig(buf, info.size)
                        } else {
                            framesOut++
                            bytesOut += info.size
                            sink.onFrame(buf, info.size, info.presentationTimeUs,
                                info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0)
                        }
                    }
                    c.releaseOutputBuffer(index, false)
                }
            } catch (e: Exception) {
                if (running.get()) sink.onError("Enkóder hiba: ${e.message}")
            }
        }, "HortonCam-encoder").also { it.start() }
    }

    private fun releaseEncoder() {
        try { codec?.stop() } catch (_: Exception) {}
        try { codec?.release() } catch (_: Exception) {}
        codec = null
        try { inputSurface?.release() } catch (_: Exception) {}
        inputSurface = null
    }

    // ---------------------------------------------------------------- kamera

    @SuppressLint("MissingPermission")
    private fun openCamera(cfg: StreamConfig, previewSize: Size?) {
        val thread = HandlerThread("HortonCam-camera").also { it.start() }
        cameraThread = thread
        val handler = Handler(thread.looper)
        cameraHandler = handler
        if (previewSize != null) {
            previewReader = ImageReader.newInstance(previewSize.width, previewSize.height, ImageFormat.YUV_420_888, 4).apply {
                setOnImageAvailableListener({ r ->
                    val img = try { r.acquireLatestImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
                    try { PreviewHub.onImage(img) } catch (e: Exception) {
                        Log.w(tag, "Előnézet hiba", e)
                    } finally { img.close() }
                }, handler)
            }
        }
        cameraManager.openCamera(cfg.cameraId, object : CameraDevice.StateCallback() {
            override fun onOpened(device: CameraDevice) {
                if (!running.get()) { device.close(); return }
                camera = device
                createSession(device, cfg, handler, previewReader != null)
            }
            override fun onDisconnected(device: CameraDevice) {
                device.close()
                if (running.get()) sink.onError("A kamerát elvette egy másik alkalmazás")
            }
            override fun onError(device: CameraDevice, error: Int) {
                device.close()
                if (running.get()) sink.onError("Kamera hiba: $error")
            }
        }, handler)
    }

    private fun createSession(device: CameraDevice, cfg: StreamConfig, handler: Handler, withPreview: Boolean) {
        val surface = inputSurface ?: return
        val preview = if (withPreview) previewReader?.surface else null
        val executor = Executor { handler.post(it) }
        val outputs = buildList {
            add(OutputConfiguration(surface))
            if (preview != null) add(OutputConfiguration(preview))
        }
        val sessionConfig = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR,
            outputs,
            executor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (!running.get()) { s.close(); return }
                    session = s
                    previewAvailable = preview != null
                    try {
                        val req = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                            addTarget(surface)
                            if (preview != null) addTarget(preview)
                            set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(cfg.fps, cfg.fps))
                            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                        }
                        requestBuilder = req
                        applyTorch(req)
                        applyImage(req)
                        s.setRepeatingRequest(req.build(), captureCallback, handler)
                    } catch (e: Exception) {
                        sink.onError("Kamera indítás sikertelen: ${e.message}")
                    }
                }
                override fun onConfigureFailed(s: CameraCaptureSession) {
                    if (preview != null && running.get()) {
                        // A kamera nem tudja a 4K mellé az előnézetet: előnézet nélkül indulunk.
                        Log.w(tag, "Előnézet nem támogatott ezzel a beállítással, nélküle indulok")
                        createSession(device, cfg, handler, false)
                        return
                    }
                    sink.onError("A kamera nem fogadta el a beállítást")
                }
            })
        device.createCaptureSession(sessionConfig)
    }

    // ---------------------------------------------------------------- képességek

    private fun outputSizes(chars: CameraCharacteristics): List<Size> {
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return emptyList()
        return map.getOutputSizes(MediaCodec::class.java)?.toList() ?: emptyList()
    }

    /** Kis 16:9-es YUV méret az előnézethez (kb. 640 széles), vagy null. */
    private fun pickPreviewSize(chars: CameraCharacteristics): Size? {
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
        val sizes = map.getOutputSizes(ImageFormat.YUV_420_888)?.filter { it.width * 9 == it.height * 16 } ?: return null
        return sizes.filter { it.width in 480..960 }.minByOrNull { it.width }
            ?: sizes.filter { it.width >= 320 }.minByOrNull { it.width }
    }

    /** A kért méret, ha a kamera tudja; különben a legnagyobb, nem nagyobb 16:9 méret. */
    private fun pickSize(chars: CameraCharacteristics, w: Int, h: Int): Size {
        val sizes = outputSizes(chars)
        sizes.firstOrNull { it.width == w && it.height == h }?.let { return it }
        return sizes.filter { it.width * 9 == it.height * 16 && it.width <= w }
            .maxByOrNull { it.width } ?: Size(1920, 1080)
    }

    /** 16:9-es, mindkét irányban 16-tal osztható kameraméretek: a kértnél nagyobbak növekvő (max. 2560), majd a kisebbek csökkenő sorrendben. */
    private fun alignedAlternatives(chars: CameraCharacteristics, wanted: Size): List<Size> {
        val ok = outputSizes(chars).filter {
            it.width * 9 == it.height * 16 && it.width % 16 == 0 && it.height % 16 == 0 && it.width in 1280..2560
        }
        return ok.filter { it.width > wanted.width }.sortedBy { it.width } +
            ok.filter { it.width <= wanted.width }.sortedByDescending { it.width }
    }

    private fun pickFps(chars: CameraCharacteristics, fps: Int): Int {
        val ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: return 30
        return if (ranges.any { it.lower == fps && it.upper == fps }) fps
        else ranges.filter { it.lower == it.upper && it.upper <= fps }.maxOfOrNull { it.upper } ?: 30
    }

    /** A HELLO üzenet képességlistája (a választólistához az OBS-ben). */
    fun describeCameras(): JSONArray {
        val arr = JSONArray()
        for (c in CameraCatalog.list(context)) {
            arr.put(JSONObject().apply {
                put("id", c.id)
                put("facing", c.facing)
                put("label", c.label)
                put("fov", c.fovDeg)
                put("sizes", JSONArray(c.sizes))
                put("fps", JSONArray(c.fps))
                put("light", c.lightKind)
                put("torchMax", c.torchMax)
            })
        }
        return arr
    }
}
