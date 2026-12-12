package hu.horton100.cam

import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.NotFoundException
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import hu.horton100.cam.security.Pairing
import hu.horton100.cam.security.toHex
import hu.horton100.cam.security.PendingPairing
import hu.horton100.cam.service.StreamService
import hu.horton100.cam.ui.theme.HortonCamTheme
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Az OBS-forrás képén megjelenő párosító QR-kód beolvasása. */
class ScanActivity : ComponentActivity() {

    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private val done = AtomicBoolean(false)
    private var provider: ProcessCameraProvider? = null
    private val reader = MultiFormatReader().apply {
        setHints(mapOf(
            DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
            DecodeHintType.TRY_HARDER to true,
        ))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            HortonCamTheme {
                Box(Modifier.fillMaxSize()) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ctx -> PreviewView(ctx).also { startCamera(it) } },
                    )
                    Text(
                        "Irányítsd a kamerát az OBS-ben látható QR-kódra",
                        color = Color.White,
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.align(Alignment.BottomCenter).padding(32.dp),
                    )
                }
            }
        }
    }

    private fun startCamera(view: PreviewView) {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            val provider = providerFuture.get().also { this.provider = it }
            val preview = Preview.Builder().build().also { it.setSurfaceProvider(view.surfaceProvider) }
            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
            analysis.setAnalyzer(analysisExecutor) { image -> analyze(image) }
            try {
                provider.unbindAll()
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
            } catch (e: Exception) {
                Toast.makeText(this, "A kamera nem indítható (lehet, hogy épp közvetít): ${e.message}", Toast.LENGTH_LONG).show()
                finish()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun analyze(image: ImageProxy) {
        try {
            if (done.get()) return
            val plane = image.planes[0]
            val buf = plane.buffer
            val data = ByteArray(buf.remaining()).also { buf.get(it) }
            val source = PlanarYUVLuminanceSource(data, plane.rowStride, image.height, 0, 0,
                image.width, image.height, false)
            val text = try {
                reader.decodeWithState(BinaryBitmap(HybridBinarizer(source))).text
            } catch (_: NotFoundException) { null } finally { reader.reset() }
            if (text != null) onQr(text)
        } catch (_: Exception) {
        } finally {
            image.close()
        }
    }

    private fun onQr(text: String) {
        val p = PendingPairing.fromQr(text)
        runOnUiThread {
            if (p == null) {
                Toast.makeText(this, "Ez nem Horton Cam párosító kód", Toast.LENGTH_SHORT).show()
                return@runOnUiThread
            }
            if (!done.compareAndSet(false, true)) return@runOnUiThread
            // A kamerát azonnal elengedjük, hogy az OBS kapcsolódásakor a közvetítés megkaphassa.
            provider?.unbindAll()
            // Megerősítés: csak az a gép legyen párosítva, amelyiket a felhasználó tényleg látja.
            val shortFp = p.pcFingerprint.copyOf(4).toHex().chunked(4).joinToString(" ")
            android.app.AlertDialog.Builder(this)
                .setTitle("Párosítás ezzel a géppel?")
                .setMessage("Gép: ${p.pcName}\nAzonosító: $shortFp\n\nEgyezik az OBS-ben (a forrás tulajdonságainál és a naplóban) látható gépazonosítóval? " +
                    "Csak a saját gépeddel párosíts: utána az a gép bármikor elindíthatja a kamerát.")
                .setPositiveButton("Párosítás") { _, _ ->
                    Pairing.startPending(p)
                    StreamService.start(this)
                    Toast.makeText(this, "Párosítás: ${p.pcName} – várakozás az OBS-re…", Toast.LENGTH_LONG).show()
                    finish()
                }
                .setNegativeButton("Mégse") { _, _ -> p.wipe(); finish() }
                .setOnCancelListener { p.wipe(); finish() }
                .show()
        }
    }

    override fun onDestroy() {
        analysisExecutor.shutdown()
        super.onDestroy()
    }
}
