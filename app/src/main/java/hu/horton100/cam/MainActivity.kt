package hu.horton100.cam

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.compose.ui.res.stringResource
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import android.content.Intent
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.TextButton
import androidx.compose.ui.Alignment
import hu.horton100.cam.security.Pairing
import hu.horton100.cam.service.ServiceState
import hu.horton100.cam.service.StreamService
import hu.horton100.cam.ui.theme.HortonCamTheme
import hu.horton100.cam.view.PreviewHub
import hu.horton100.cam.view.ViewSettings
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.WindowManager
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale

class MainActivity : ComponentActivity() {

    /** Elsötétített kijelző (az app fut, a kép közvetítése megy tovább). */
    private val dimmed = mutableStateOf(false)
    private var lastTouch = SystemClock.elapsedRealtime()
    private var swallowTouch = false
    private var resumed = false
    private val ticker = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            applyScreen()
            ticker.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        Pairing.load(this)
        ViewSettings.load(this)
        setContent {
            HortonCamTheme {
                Box(Modifier.fillMaxSize()) {
                    Scaffold(modifier = Modifier.fillMaxSize()) { inner ->
                        MainScreen(Modifier.padding(inner))
                    }
                    val screenLight by ViewSettings.screenLight.collectAsState()
                    if (screenLight) ScreenLightOverlay()
                    else if (dimmed.value) Box(Modifier.fillMaxSize().background(Color.Black))
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        lastTouch = SystemClock.elapsedRealtime()
        ticker.post(tick)
    }

    override fun onPause() {
        super.onPause()
        resumed = false
        ticker.removeCallbacks(tick)
        dimmed.value = false
        PreviewHub.wanted = false
        PreviewHub.clear()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setBrightness(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE)
    }

    /** Elsötétített kijelzőn az első érintés csak felébreszt, nem nyom meg gombot. */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        lastTouch = SystemClock.elapsedRealtime()
        if (ev.actionMasked == MotionEvent.ACTION_DOWN && dimmed.value) {
            swallowTouch = true
            dimmed.value = false
            applyScreen()
        }
        if (swallowTouch) {
            if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) swallowTouch = false
            return true
        }
        return super.dispatchTouchEvent(ev)
    }

    /** Kijelző: ébren tartás / elsötétítés 1 perc után / rendszer szerint – csak amíg megy a közvetítés. */
    private fun applyScreen() {
        val running = ServiceState.state.value.running
        val mode = ViewSettings.screenMode.value
        if (running && mode != ViewSettings.ScreenMode.SYSTEM) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        val light = ViewSettings.screenLight.value
        if (light) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (light || !running || mode != ViewSettings.ScreenMode.DIM) dimmed.value = false
        else if (SystemClock.elapsedRealtime() - lastTouch > 60_000) dimmed.value = true
        setBrightness(when {
            light -> 1f                                   // képernyő-fény: teljes fényerő
            dimmed.value -> 0f
            else -> WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        })
        PreviewHub.wanted = resumed && running && !dimmed.value
        if (!PreviewHub.wanted) PreviewHub.clear()
    }

    private fun setBrightness(value: Float) {
        val lp = window.attributes
        if (lp.screenBrightness != value) {
            lp.screenBrightness = value
            window.attributes = lp
        }
    }
}

/** Android 17-től a helyi hálózat eléréséhez is futásidejű engedély kell. */
private const val PERMISSION_LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"

private fun requiredPermissions(): Array<String> = buildList {
    add(Manifest.permission.CAMERA)
    if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
    if (Build.VERSION.SDK_INT >= 37) add(PERMISSION_LOCAL_NETWORK)
}.toTypedArray()

private fun hasRequired(ctx: android.content.Context): Boolean =
    ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED &&
        (Build.VERSION.SDK_INT < 37 ||
            ContextCompat.checkSelfPermission(ctx, PERMISSION_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED)

@Composable
fun MainScreen(modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val state by ServiceState.flow.collectAsState()
    var hasCamera by remember { mutableStateOf(hasRequired(ctx)) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { _ ->
        hasCamera = hasRequired(ctx)
        if (hasCamera) StreamService.start(ctx)
    }

    Column(
        modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineMedium)
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val stopped = stringResource(R.string.st_stopped)
                Text(stringResource(R.string.st_label, state.status.ifEmpty { stopped }), style = MaterialTheme.typography.titleMedium)
                if (state.address.isNotEmpty()) Text(stringResource(R.string.addr_label, state.address))
                if (state.detail.isNotEmpty()) Text(state.detail)
                if (state.thermal >= 0) {
                    val step = when (state.thermalStep) {
                        0 -> stringResource(R.string.th_full)
                        1 -> stringResource(R.string.th_1)
                        2 -> stringResource(R.string.th_2)
                        else -> stringResource(R.string.th_3)
                    }
                    Text(stringResource(R.string.th_label, state.thermal, step),
                        color = if (state.thermalStep > 0) MaterialTheme.colorScheme.error else Color.Unspecified)
                }
            }
        }

        if (state.running) PreviewCard(state.rotation)
        ViewControls()
        Spacer(Modifier.height(8.dp))
        if (!state.running) {
            Button(onClick = {
                if (hasCamera) StreamService.start(ctx) else launcher.launch(requiredPermissions())
            }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.btn_share)) }
            if (!hasCamera) Text(stringResource(R.string.perm_needed), style = MaterialTheme.typography.bodySmall)
        } else {
            OutlinedButton(onClick = { StreamService.stop(ctx) }, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.btn_stop))
            }
        }

        // ---- párosítás
        val paired by Pairing.paired.collectAsState()
        val pending by Pairing.pending.collectAsState()
        OutlinedButton(onClick = {
            if (hasCamera) ctx.startActivity(Intent(ctx, ScanActivity::class.java))
            else launcher.launch(requiredPermissions())
        }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.btn_pair)) }
        pending?.let { Text(stringResource(R.string.pair_pending, it.pcName), style = MaterialTheme.typography.bodySmall) }

        Text(stringResource(R.string.paired_title), style = MaterialTheme.typography.titleMedium)
        if (paired.isEmpty()) {
            Text(stringResource(R.string.paired_none),
                style = MaterialTheme.typography.bodySmall)
        }
        paired.forEach { pc ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(pc.name, style = MaterialTheme.typography.bodyLarge)
                    Text(pc.fingerprintHex.take(16).chunked(4).joinToString(" "), style = MaterialTheme.typography.bodySmall)
                }
                TextButton(onClick = { Pairing.remove(ctx, pc.fingerprintHex) }) { Text(stringResource(R.string.btn_remove)) }
            }
        }
    }
}

@Composable
private fun PreviewCard(rotation: Int) {
    val bmp by PreviewHub.frame.collectAsState()
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.preview_title), style = MaterialTheme.typography.titleSmall)
            val b = bmp
            if (b != null) {
                Image(
                    bitmap = b.asImageBitmap(),
                    contentDescription = stringResource(R.string.preview_desc),
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxWidth().height(240.dp),
                )
            } else {
                Text(stringResource(R.string.preview_none),
                    style = MaterialTheme.typography.bodySmall)
            }
            if (rotation >= 0) Text(stringResource(R.string.rotation_now, rotation), style = MaterialTheme.typography.bodySmall)
        }
    }
}

// A gombsorok (FlowRow) a kijelző szélességéhez igazodnak: ami nem fér ki, új sorba törik, nem kell oldalra görgetni.
@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun ViewControls() {
    val ctx = LocalContext.current
    val view by ViewSettings.view.collectAsState()
    val screen by ViewSettings.screenMode.collectAsState()

    val camSel by ViewSettings.camera.collectAsState()
    val cams = remember { hu.horton100.cam.camera.CameraCatalog.list(ctx) }
    val current = camSel?.takeIf { id -> cams.any { it.id == id } } ?: hu.horton100.cam.camera.CameraCatalog.defaultId(ctx)
    Text(stringResource(R.string.cam_title), style = MaterialTheme.typography.titleMedium)
    androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        cams.forEach { c ->
            FilterChip(selected = current == c.id, onClick = { ViewSettings.setCamera(ctx, c.id) },
                label = { Text(c.label) })
        }
    }
    // ---- fény
    val light by ViewSettings.light.collectAsState()
    val desc = cams.firstOrNull { it.id == current }
    val kind = desc?.lightKind ?: "none"
    Text(stringResource(R.string.light_title), style = MaterialTheme.typography.titleMedium)
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        FilterChip(selected = light.on, enabled = kind != "none",
            onClick = { ViewSettings.setLight(ctx, light.copy(on = !light.on)) },
            label = { Text(stringResource(if (light.on) R.string.light_on else R.string.light_off)) })
        Text(when (kind) {
            "led" -> stringResource(R.string.light_led)
            "screen" -> stringResource(R.string.light_screen)
            else -> stringResource(R.string.light_none)
        }, style = MaterialTheme.typography.bodySmall)
    }
    val maxLevel = desc?.torchMax ?: 1
    if (kind == "led" && maxLevel > 1) {
        val lvl = if (light.level in 1..maxLevel) light.level else maxLevel
        Text(stringResource(R.string.led_level, lvl, maxLevel), style = MaterialTheme.typography.bodySmall)
        androidx.compose.material3.Slider(
            value = lvl.toFloat(),
            onValueChange = { ViewSettings.setLight(ctx, light.copy(level = it.toInt().coerceIn(1, maxLevel))) },
            valueRange = 1f..maxLevel.toFloat(),
            steps = (maxLevel - 2).coerceAtLeast(0),
        )
    }

    // ---- kép (expozíció, zárak, fókusz, stabilizálás)
    val img by ViewSettings.image.collectAsState()
    val hasEv = desc != null && desc.evStep > 0f && desc.evMax > desc.evMin
    val anyImage = desc != null && (hasEv || desc.aeLock || desc.awbLock || desc.focusLock || desc.stabilization)
    if (anyImage && desc != null) {
        Text(stringResource(R.string.img_title), style = MaterialTheme.typography.titleMedium)
        if (hasEv) {
            // A kamera lépésközére kerekítve, EV tizedekben tárolva (kameraváltáskor is ugyanazt jelenti).
            val stepsMin = desc.evMin
            val stepsMax = desc.evMax
            val idx = Math.round(img.ev10 / 10f / desc.evStep).coerceIn(stepsMin, stepsMax)
            val ev = idx * desc.evStep
            Text(stringResource(R.string.img_ev, String.format(java.util.Locale.getDefault(), "%+.1f", ev)),
                style = MaterialTheme.typography.bodySmall)
            Row(verticalAlignment = Alignment.CenterVertically) {
                androidx.compose.material3.Slider(
                    value = idx.toFloat(),
                    onValueChange = { v ->
                        val i = Math.round(v).coerceIn(stepsMin, stepsMax)
                        ViewSettings.setImage(ctx, img.copy(ev10 = Math.round(i * desc.evStep * 10f)))
                    },
                    valueRange = stepsMin.toFloat()..stepsMax.toFloat(),
                    steps = (stepsMax - stepsMin - 1).coerceAtLeast(0),
                    modifier = Modifier.weight(1f),
                )
                androidx.compose.material3.TextButton(onClick = { ViewSettings.setImage(ctx, img.copy(ev10 = 0)) }) {
                    Text(stringResource(R.string.img_ev_reset))
                }
            }
        }
        androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (desc.aeLock) FilterChip(selected = img.aeLock, onClick = { ViewSettings.setImage(ctx, img.copy(aeLock = !img.aeLock)) },
                label = { Text(stringResource(R.string.img_ae_lock)) })
            if (desc.awbLock) FilterChip(selected = img.awbLock, onClick = { ViewSettings.setImage(ctx, img.copy(awbLock = !img.awbLock)) },
                label = { Text(stringResource(R.string.img_awb_lock)) })
            if (desc.focusLock) FilterChip(selected = img.focusLock, onClick = { ViewSettings.setImage(ctx, img.copy(focusLock = !img.focusLock)) },
                label = { Text(stringResource(R.string.img_focus_lock)) })
            if (desc.stabilization) FilterChip(selected = img.stabilization, onClick = { ViewSettings.setImage(ctx, img.copy(stabilization = !img.stabilization)) },
                label = { Text(stringResource(R.string.img_stab)) })
        }
        Text(stringResource(R.string.img_note), style = MaterialTheme.typography.bodySmall)
    }

    // ---- hang (alapból ki; az engedélyt csak bekapcsoláskor kérjük)
    val audioOn by ViewSettings.audio.collectAsState()
    val micLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            ViewSettings.setAudio(ctx, true)
            StreamService.refreshForeground(ctx)
        }
    }
    Text(stringResource(R.string.audio_title), style = MaterialTheme.typography.titleMedium)
    FilterChip(selected = audioOn, onClick = {
        when {
            audioOn -> ViewSettings.setAudio(ctx, false)
            StreamService.hasMicPermission(ctx) -> {
                ViewSettings.setAudio(ctx, true)
                StreamService.refreshForeground(ctx)
            }
            else -> micLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }, label = { Text(stringResource(if (audioOn) R.string.audio_on else R.string.audio_off)) })
    Text(stringResource(R.string.audio_note), style = MaterialTheme.typography.bodySmall)

    Text(stringResource(R.string.res_note),
        style = MaterialTheme.typography.bodySmall)

    Text(stringResource(R.string.orient_title), style = MaterialTheme.typography.titleMedium)
    androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf(ViewSettings.AUTO to stringResource(R.string.orient_auto), 0 to "0°", 90 to "90°", 180 to "180°", 270 to "270°").forEach { (m, label) ->
            FilterChip(selected = view.mode == m, onClick = { ViewSettings.setView(ctx, view.copy(mode = m)) },
                label = { Text(label) })
        }
    }
    androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        FilterChip(selected = view.flipH, onClick = { ViewSettings.setView(ctx, view.copy(flipH = !view.flipH)) },
            label = { Text(stringResource(R.string.flip_h)) })
        FilterChip(selected = view.flipV, onClick = { ViewSettings.setView(ctx, view.copy(flipV = !view.flipV)) },
            label = { Text(stringResource(R.string.flip_v)) })
    }
    Text(stringResource(R.string.orient_note),
        style = MaterialTheme.typography.bodySmall)

    Text(stringResource(R.string.screen_title), style = MaterialTheme.typography.titleMedium)
    androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf(
            ViewSettings.ScreenMode.DIM to stringResource(R.string.screen_dim),
            ViewSettings.ScreenMode.ALWAYS to stringResource(R.string.screen_always),
            ViewSettings.ScreenMode.SYSTEM to stringResource(R.string.screen_system),
        ).forEach { (m, label) ->
            FilterChip(selected = screen == m, onClick = { ViewSettings.setScreenMode(ctx, m) }, label = { Text(label) })
        }
    }
    Text(stringResource(R.string.screen_note),
        style = MaterialTheme.typography.bodySmall)
}

/** Előlapi kamerához: a kijelző teljes fényerővel fehéren világít. */
@Composable
private fun ScreenLightOverlay() {
    val ctx = LocalContext.current
    Box(Modifier.fillMaxSize().background(Color.White), contentAlignment = Alignment.BottomCenter) {
        TextButton(onClick = {
            ViewSettings.setLight(ctx, ViewSettings.light.value.copy(on = false))
        }, modifier = Modifier.padding(32.dp)) {
            Text(stringResource(R.string.screen_light_off), color = Color.Gray)
        }
    }
}
