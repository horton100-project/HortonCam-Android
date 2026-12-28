package hu.horton100.cam.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import android.view.OrientationEventListener
import hu.horton100.cam.view.PreviewHub
import hu.horton100.cam.view.ViewSettings
import hu.horton100.cam.BuildConfig
import hu.horton100.cam.MainActivity
import hu.horton100.cam.R
import hu.horton100.cam.camera.CameraStreamer
import hu.horton100.cam.camera.EncodedSink
import hu.horton100.cam.camera.StreamConfig
import hu.horton100.cam.net.Frame
import hu.horton100.cam.net.FrameReader
import hu.horton100.cam.net.FrameWriter
import hu.horton100.cam.net.Msg
import hu.horton100.cam.security.Identity
import hu.horton100.cam.security.Pairing
import hu.horton100.cam.security.toHex
import hu.horton100.cam.security.hexToBytes
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.net.InetAddress
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Az UI-nak mutatott állapot. */
data class UiState(
    val running: Boolean = false,
    val address: String = "",
    /** Üres = leállítva (a felület a saját nyelvén írja ki). */
    val status: String = "",
    /** Indítási hiba történt (a szolgáltatás leállt). */
    val error: Boolean = false,
    val detail: String = "",
    /** Android hőállapot (0–6), -1 = nincs adat. */
    val thermal: Int = -1,
    /** Hővédelmi lépcső: 0 = teljes minőség, 1 = 24 FPS, 2 = 1080p, 3 = szünet (hűl). */
    val thermalStep: Int = 0,
    /** A ténylegesen alkalmazott forgatás (fok), ha fut a közvetítés. */
    val rotation: Int = -1,
)

object ServiceState {
    val state = MutableStateFlow(UiState())
    val flow: StateFlow<UiState> get() = state
}

/**
 * Előtérben futó szolgáltatás: TLS 1.3 szerver + mDNS hirdetés + kamera közvetítés.
 * Csak párosított (QR-kóddal hitelesített) gép kapcsolódhat – docs/PROTOKOLL.md.
 */
class StreamService : Service() {

    companion object {
        const val PORT = 47110
        const val SERVICE_TYPE = "_hortoncam._tcp"
        private const val CHANNEL_ID = "stream"
        private const val NOTIF_ID = 1
        private const val TAG = "HortonCam/Service"
        private const val ACTION_STOP = "hu.horton100.cam.STOP"
        private const val ACTION_REFRESH_FGS = "hu.horton100.cam.REFRESH_FGS"
        /** Egyszerre ennyi még nem hitelesített kapcsolat lehet (a helyi hálózatról jövő elárasztás ellen). */
        private const val MAX_PREAUTH = 8
        /** Ebből egy címről legfeljebb ennyi: egyetlen gép ne foglalhassa le az összes helyet. */
        private const val MAX_PREAUTH_PER_IP = 2
        /** A TLS-kézfogás teljes időkorlátja (lassú, „csepegtetett” kapcsolat ellen). */
        private const val HANDSHAKE_DEADLINE_MS = 5000L

        fun start(ctx: Context) {
            ctx.startForegroundService(Intent(ctx, StreamService::class.java))
        }
        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, StreamService::class.java))
        }
        /** A mikrofon-engedély megadása után (az app előtérben van): a szolgáltatás a mikrofont is használhatja. */
        fun refreshForeground(ctx: Context) {
            ctx.startService(Intent(ctx, StreamService::class.java).setAction(ACTION_REFRESH_FGS))
        }
        fun hasMicPermission(ctx: Context): Boolean =
            androidx.core.content.ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.RECORD_AUDIO) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var serverPort = PORT
    private var watcherThread: Thread? = null
    private var acceptThread: Thread? = null
    @Volatile private var currentSession: ClientSession? = null
    private var nsdManager: NsdManager? = null
    private var nsdListener: NsdManager.RegistrationListener? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var orientationListener: OrientationEventListener? = null
    private val preAuth = AtomicInteger(0)
    private val preAuthByIp = ConcurrentHashMap<String, Int>()
    private val sessionLock = Any()
    private val watchdog = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "HortonCam-watchdog").apply { isDaemon = true } }
    /** Véletlen szolgáltatásnév indításonként (a hálózaton ne látszódjon a telefon típusa). */
    private val serviceName = "HortonCam-" + ByteArray(3).also { java.security.SecureRandom().nextBytes(it) }.toHex()
    @Volatile private var registeredTxt: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            Log.i(TAG, "Leállítás az értesítésből")
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_REFRESH_FGS) {
            if (running.get()) startAsForeground()
            else stopSelf(startId)   // nem fut: nem indítjuk el emiatt
            return START_NOT_STICKY
        }
        if (running.get()) {
            // Pl. új QR-kód beolvasása után: a hirdetést frissítjük (párosítási mód).
            refreshNsd()
            return START_NOT_STICKY
        }
        startAsForeground()
        Pairing.load(this)
        ViewSettings.load(this)
        running.set(true)
        try {
            acquireLocks()
            startOrientation()
            startServer()
        } catch (e: Exception) {
            // Ne omoljon össze az app: jelezzük a hibát, és leállunk.
            Log.e(TAG, "Indítási hiba", e)
            running.set(false)
            releaseLocks()
            ServiceState.state.value = UiState(status = getString(R.string.st_error, "${e.javaClass.simpleName}: ${e.message}"), error = true)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        val hadError = ServiceState.state.value.error
        running.set(false)
        currentSession?.close()
        try { serverSocket?.close() } catch (_: Exception) {}
        acceptThread?.join(1000)
        watcherThread?.interrupt()
        unregisterNsd()
        watchdog.shutdownNow()
        orientationListener?.disable()
        orientationListener = null
        releaseLocks()
        if (!hadError) ServiceState.state.value = UiState()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ szerver

    private fun startServer() {
        // Csak a párosított gépet, vagy az épp beolvasott QR-kódban szereplő gépet engedjük be.
        val ctx = Identity.serverContext { fp ->
            Pairing.isPaired(fp) || (Pairing.activePending()?.pcFingerprint?.contentEquals(fp) == true)
        }
        val ss = ctx.serverSocketFactory.createServerSocket() as SSLServerSocket
        ss.reuseAddress = true
        ss.needClientAuth = true
        ss.enabledProtocols = arrayOf("TLSv1.3")
        // Csak IPv4-en figyelünk; a kapcsolatokat ráadásul csak a Wi-Fi hálózatról fogadjuk el (allowedPeer).
        ss.bind(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(0, 0, 0, 0)), PORT))
        serverSocket = ss
        serverPort = ss.localPort
        registerNsd(ss.localPort)
        startPendingWatcher()
        update(running = true, address = "${localIp()}:${ss.localPort}", status = getString(R.string.st_waiting))
        acceptThread = Thread({
            while (running.get()) {
                val sock = try { ss.accept() } catch (e: Exception) { break }
                if (!allowedPeer(sock)) {
                    try { sock.close() } catch (_: Exception) {}
                    continue
                }
                val ip = sock.inetAddress?.hostAddress ?: ""
                if ((preAuthByIp.merge(ip, 1, Int::plus) ?: 1) > MAX_PREAUTH_PER_IP) {
                    releasePreAuthIp(ip)
                    try { sock.close() } catch (_: Exception) {}
                    continue
                }
                if (preAuth.incrementAndGet() > MAX_PREAUTH) {
                    preAuth.decrementAndGet()
                    releasePreAuthIp(ip)
                    try { sock.close() } catch (_: Exception) {}
                    continue
                }
                Thread({ handleConnection(sock as SSLSocket) }, "HortonCam-conn").start()
            }
        }, "HortonCam-accept").also { it.start() }
    }

    private fun releasePreAuthIp(ip: String) {
        preAuthByIp.computeIfPresent(ip) { _, n -> if (n <= 1) null else n - 1 }
    }

    /** Csak a Wi-Fi (vagy Ethernet) hálózat helyi címére, helyi IPv4-címről érkező kapcsolat (mobilnet/VPN/hotspot nem). */
    private fun allowedPeer(sock: Socket): Boolean {
        val remote = sock.inetAddress
        if (remote !is Inet4Address || !(remote.isSiteLocalAddress || remote.isLinkLocalAddress)) return false
        val cm = getSystemService(ConnectivityManager::class.java) ?: return false
        @Suppress("DEPRECATION")
        val local = cm.allNetworks.filter { n ->
            val caps = cm.getNetworkCapabilities(n)
            caps != null && (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }.flatMap { cm.getLinkProperties(it)?.linkAddresses?.map { a -> a.address } ?: emptyList() }
        return local.any { it == sock.localAddress }
    }

    /** TLS-kézfogás időkorláttal; a kamera „helyét” csak hitelesítés után foglalja el a kapcsolat. */
    private fun handleConnection(sock: SSLSocket) {
        // Semmilyen kapcsolathiba nem állíthatja le az appot (egy elkapatlan kivétel a szálon az egész appot bezárná).
        try {
            handleConnectionInner(sock)
        } catch (e: Throwable) {
            Log.w(TAG, "Kapcsolat hiba: ${e.javaClass.simpleName}: ${e.message}")
            try { sock.close() } catch (_: Exception) {}
        }
    }

    private fun handleConnectionInner(sock: SSLSocket) {
        val authed = AtomicBoolean(false)
        val timer = watchdog.schedule({
            if (!authed.get()) try { sock.close() } catch (_: Exception) {}
        }, HANDSHAKE_DEADLINE_MS, TimeUnit.MILLISECONDS)
        val peerFp: ByteArray = try {
            sock.soTimeout = HANDSHAKE_DEADLINE_MS.toInt()
            sock.startHandshake()
            val fp = hu.horton100.cam.security.sha256(sock.session.peerCertificates[0].encoded)
            authed.set(true)
            fp
        } catch (e: Exception) {
            try { sock.close() } catch (_: Exception) {}
            return
        } finally {
            timer.cancel(false)
            preAuth.decrementAndGet()
            releasePreAuthIp(sock.inetAddress?.hostAddress ?: "")
        }

        // Párosítás vagy közvetítés? A gép első üzenete dönti el (a gép mindkét esetben azonnal küld):
        // PAIR_PROOF = párosítás, minden más = közvetítés. Így egy már párosított gép újrapárosítása
        // nem bontja a futó közvetítést, és nem kell előbb törölni a gépet a telefonon.
        val reader = FrameReader(sock.getInputStream())
        val first: Frame? = try {
            sock.soTimeout = 10_000
            reader.read()
        } catch (_: Exception) { null }
        if (first == null) {
            try { sock.close() } catch (_: Exception) {}
            return
        }
        if (first.type == Msg.PAIR_PROOF) {
            try { runPairing(sock, peerFp, first) } finally { try { sock.close() } catch (_: Exception) {} }
            return
        }
        if (!Pairing.isPaired(peerFp)) {
            // Nem párosított gép (a TrustManager csak a függő párosítás miatt engedte be), de nem párosít.
            try { sock.close() } catch (_: Exception) {}
            return
        }

        // Ugyanaz a gép kapcsolódik újra (pl. az OBS újraindította a forrást): a régi kapcsolatot lezárjuk.
        // Más gép: csak akkor veheti át a kamerát, ha a mostani pihen (készenlét), az új pedig nem –
        // aki épp közvetít, attól senki nem veszi el; a pihenő gép nem veheti át egy másiktól.
        val newIdle = first.type == Msg.HELLO &&
            (try { JSONObject(String(first.payload)).optBoolean("pause", false) } catch (_: Exception) { false })
        var takeOver: ClientSession? = null
        var busy = false
        synchronized(sessionLock) {
            val old = currentSession
            if (old != null && !old.peerFp.contentEquals(peerFp)) {
                if (old.isIdle && !newIdle) takeOver = old else busy = true
            } else {
                old?.close()
            }
        }
        if (busy) {
            // Udvariasan jelezzük a gépnek, hogy foglalt (csendben újrapróbálja, amíg fel nem szabadul).
            try {
                FrameWriter(sock.getOutputStream()).write(Msg.BYE, 0,
                    JSONObject().put("code", "busy").put("message", "A kamerát most egy másik gép használja").toString().toByteArray())
            } catch (_: Exception) {}
            try { sock.close() } catch (_: Exception) {}
            return
        }
        takeOver?.let {
            Log.i(TAG, "A(z) ${it.pcName} készenlétben van: a kamerát átveszi egy másik gép")
            it.closeWithBye("taken", "Egy másik program átvette a kamerát")
        }
        var waited = 0
        while (currentSession != null && waited < 3000) { Thread.sleep(50); waited += 50 }
        val session = ClientSession(sock, peerFp, reader, first)
        synchronized(sessionLock) {
            if (currentSession != null) { try { sock.close() } catch (_: Exception) {}; return }
            currentSession = session
        }
        try { session.run() } finally {
            synchronized(sessionLock) { if (currentSession === session) currentSession = null }
            if (running.get()) update(status = getString(R.string.st_waiting), detail = "")
        }
    }

    /** QR-kódos párosítás a TLS-kapcsolaton belül (PROTOKOLL.md 3. pont). */
    private fun runPairing(sock: SSLSocket, peerFp: ByteArray, f: Frame) {
        val p = Pairing.activePending()
        if (p == null || !p.pcFingerprint.contentEquals(peerFp)) return
        sock.soTimeout = 10_000
        val writer = FrameWriter(sock.getOutputStream())
        update(status = getString(R.string.st_pairing, p.pcName))
        val phoneFp = Identity.fingerprint
        if (f.type != Msg.PAIR_PROOF || !p.verifyPcProof(f.payload, phoneFp)) {
            Log.w(TAG, "Párosítás elutasítva: hibás bizonyíték")
            Pairing.clearPending()
            refreshNsd()
            update(status = getString(R.string.st_pair_failed))
            return
        }
        val name = JSONObject().put("name", deviceName()).toString().toByteArray()
        writer.write(Msg.PAIR_OK, 0, p.phoneProof(phoneFp) + name)
        Pairing.add(this, peerFp, p.pcName)
        Pairing.clearPending()
        refreshNsd()
        update(status = getString(R.string.st_paired, p.pcName))
        Log.i(TAG, "Sikeres párosítás: ${p.pcName}")
    }

    private inner class ClientSession(
        private val socket: SSLSocket,
        val peerFp: ByteArray,
        private val reader: FrameReader,
        private val firstFrame: Frame,
    ) : EncodedSink, hu.horton100.cam.audio.AudioSink {
        private val writer = FrameWriter(socket.getOutputStream())
        private val streamer = CameraStreamer(this@StreamService, this)
        private val audio = hu.horton100.cam.audio.AudioStreamer(this)
        /** A gépes program kéri-e a hangot (CONFIG "audio"; a régiek nem kérik). */
        @Volatile private var pcWantsAudio = false
        private val queue = ArrayBlockingQueue<OutFrame>(60)
        private val closed = AtomicBoolean(false)
        private val dropped = AtomicLong(0)
        @Volatile private var waitingForKey = false
        private var senderThread: Thread? = null
        private var statusThread: Thread? = null

        // Hővédelem (a lépcsők: docs/TERV.md). cfgLock védi: baseConfig, thermalStep, coolSince, a streamer indítását.
        private val cfgLock = Any()
        private var baseConfig: StreamConfig? = null
        @Volatile private var thermalStep = 0
        /** Készenlét: a gépen most senki nem nézi a képet (pl. egy app sem használja a virtuális kamerát). */
        @Volatile private var idlePaused = false
        private var coolSince = 0L
        @Volatile private var lastSentView: String? = null
        private var lastTorch: String? = null
        @Volatile var pcName: String = "OBS"
        @Volatile private var sensorOri = 90
        @Volatile private var front = false

        private inner class OutFrame(val type: Int, val flags: Int, val ptsUs: Long?, val data: ByteArray)

        fun run() {
            val peer = socket.inetAddress.hostAddress ?: "?"
            Log.i(TAG, "Kapcsolat: $peer")
            try {
                socket.tcpNoDelay = true
                socket.sendBufferSize = 1024 * 1024
                socket.soTimeout = 15_000   // a gép 2 mp-enként pingel
                val pcName = Pairing.paired.value.firstOrNull { it.fingerprintHex == peerFp.toHex() }?.name ?: peer
                this.pcName = pcName
                update(status = getString(R.string.st_connected, pcName))
                startSender()
                sendJson(Msg.HELLO, JSONObject().apply {
                    put("pv", Msg.PROTOCOL_VERSION)
                    put("app", BuildConfig.VERSION_NAME)
                    put("name", deviceName())
                    put("id", Identity.shortId)
                    put("cameras", streamer.describeCameras())
                })
                // A gép első üzenete (általában HELLO) már beolvasva: a kapcsolat típusát ez döntötte el.
                if (handle(firstFrame)) {
                    while (!closed.get()) {
                        val f = reader.read() ?: break
                        if (!handle(f)) break
                    }
                }
            } catch (e: Exception) {
                if (!closed.get()) Log.w(TAG, "Kapcsolat megszakadt: ${e.message}")
            } finally {
                close()
            }
        }

        private fun handle(f: Frame): Boolean {
            when (f.type) {
                Msg.HELLO -> Log.i(TAG, "OBS: ${String(f.payload)}")
                Msg.CONFIG -> applyConfig(JSONObject(String(f.payload)))
                Msg.PING -> queueOut(OutFrame(Msg.PONG, 0, null, f.payload), droppable = false)
                Msg.CONTROL -> {
                    val c = JSONObject(String(f.payload))
                    if (c.optBoolean("keyframe")) streamer.requestKeyFrame()
                    if (c.has("pause")) setIdle(c.optBoolean("pause"))
                    c.optString("camera", "").takeIf { it.isNotEmpty() }?.let { id ->
                        if (hu.horton100.cam.camera.CameraCatalog.exists(this@StreamService, id)) {
                            ViewSettings.setCamera(this@StreamService, id)
                            Log.i(TAG, "OBS kamerát váltott: $id")
                        }
                    }
                    // Képbeállítás a gépről (Horton Cam Desktop 0.3+); a hiányzó kulcs a mostani értéken marad.
                    c.optJSONObject("image")?.let { im ->
                        val cur = ViewSettings.image.value
                        val next = ViewSettings.ImageSettings(
                            ev10 = if (im.has("ev10")) im.optInt("ev10", cur.ev10).coerceIn(-40, 40) else cur.ev10,
                            aeLock = if (im.has("aeLock")) im.optBoolean("aeLock") else cur.aeLock,
                            awbLock = if (im.has("awbLock")) im.optBoolean("awbLock") else cur.awbLock,
                            focusLock = if (im.has("focusLock")) im.optBoolean("focusLock") else cur.focusLock,
                            stabilization = if (im.has("stab")) im.optBoolean("stab") else cur.stabilization,
                        )
                        ViewSettings.setImage(this@StreamService, next)
                        Log.i(TAG, "Gép: kép – expozíció ${next.ev10 / 10.0} EV, zár ${next.aeLock}/${next.awbLock}/${next.focusLock}, stabilizálás ${next.stabilization}")
                    }
                    c.optJSONObject("view")?.let { v ->
                        if (v.has("light")) {
                            ViewSettings.setLight(this@StreamService,
                                ViewSettings.Light(v.optBoolean("light"), v.optInt("lightLevel", 0)))
                            Log.i(TAG, "OBS: fény ${if (v.optBoolean("light")) "be" else "ki"}, szint ${v.optInt("lightLevel", 0)}")
                        }
                        val mode = v.optInt("mode", ViewSettings.AUTO)
                        if (mode in ViewSettings.VALID_MODES) {
                            ViewSettings.setView(this@StreamService,
                                ViewSettings.View(mode, v.optBoolean("flipH"), v.optBoolean("flipV")))
                            Log.i(TAG, "OBS beállította a képirányt: $mode, tükrözés ${v.optBoolean("flipH")}/${v.optBoolean("flipV")}")
                        }
                    }
                }
                Msg.BYE -> return false
                else -> {} // ismeretlen: figyelmen kívül (előre kompatibilitás)
            }
            return true
        }

        private fun applyConfig(j: JSONObject) {
            // A kamerát a telefon tárolja (az appból és az OBS-ből is váltható); régi plugin még küldheti.
            j.optString("camera", "").takeIf { it.isNotEmpty() }?.let { ViewSettings.setCamera(this@StreamService, it) }
            val w = j.optInt("width", 0)
            val h = j.optInt("height", 0)
            val max = w <= 0 || h <= 0
            val req = StreamConfig(
                cameraId = ViewSettings.currentCamera(this@StreamService),
                width = if (max) 0 else w.coerceIn(320, 7680),
                height = if (max) 0 else h.coerceIn(240, 4320),
                fps = j.optInt("fps", 30).coerceIn(1, 60),
                codec = if (j.optString("codec", "h265") == "h264") "h264" else "h265",
                bitrate = j.optInt("bitrate", 20_000_000).coerceIn(1_000_000, 100_000_000),
            )
            pcWantsAudio = j.optBoolean("audio", false)
            synchronized(cfgLock) {
                baseConfig = req
                idlePaused = j.optBoolean("pause", false)
                restartStream()
            }
            startStatus()
        }

        /** A gép kéri: készenlét (kamera + enkóder áll, a kapcsolat marad) vagy folytatás. */
        private fun setIdle(pause: Boolean) {
            synchronized(cfgLock) {
                if (pause == idlePaused) return
                idlePaused = pause
                Log.i(TAG, if (pause) "Készenlét: a gépen senki nem nézi a képet" else "Készenlét vége: a kamera indul")
                if (baseConfig != null) restartStream()
            }
        }

        /** A kért beállítás a hővédelmi lépcső szerint csökkentve. */
        private fun derive(base: StreamConfig, step: Int): StreamConfig {
            if (step <= 0) return base
            val fps = minOf(base.fps, 24)
            var cfg = base.copy(fps = fps, bitrate = (base.bitrate.toLong() * fps / base.fps).toInt())
            if (step >= 2 && (cfg.width <= 0 || cfg.width > 1920)) {
                cfg = cfg.copy(width = 1920, height = 1080, bitrate = minOf(cfg.bitrate, 10_000_000))
            }
            return cfg
        }

        /** (Újra)indítja a kamerát a jelenlegi lépcsővel. Csak cfgLock alatt hívható. */
        private fun restartStream() {
            val base = baseConfig ?: return
            streamer.stop()
            queue.clear()
            if (thermalStep >= 3) {
                // Vészfék: a kamera és az enkóder áll, amíg a telefon le nem hűl.
                Log.w(TAG, "Hővédelem: közvetítés szüneteltetve, a telefon hűl")
                sendJson(Msg.STATUS, JSONObject().put("paused", true).put("thermalStep", thermalStep))
                update(detail = getString(R.string.det_thermal_pause))
                setNotification(getString(R.string.ntf_thermal, pcName))
                return
            }
            if (idlePaused) {
                // Készenlét: a kamera és az enkóder áll (nem melegszik, nem merül), a kapcsolat megmarad.
                sendJson(Msg.STATUS, JSONObject().put("idle", true))
                update(detail = getString(R.string.det_standby))
                setNotification(getString(R.string.ntf_standby, pcName))
                return
            }
            val req = derive(base, thermalStep)
            try {
                val actual = try {
                    streamer.start(req)
                } catch (e: Exception) {
                    // Pl. a QR-olvasó épp most engedte el a kamerát: egyszer újrapróbáljuk.
                    Log.w(TAG, "Kamera indítás sikertelen, újrapróbálom: ${e.message}")
                    streamer.stop()
                    Thread.sleep(800)
                    streamer.start(req)
                }
                sensorOri = streamer.sensorOrientation
                front = streamer.frontFacing
                waitingForKey = false
                sendJson(Msg.CONFIG_ACK, JSONObject().apply {
                    put("ok", true)
                    put("camera", actual.cameraId)
                    put("width", actual.width)
                    put("height", actual.height)
                    put("fps", actual.fps)
                    put("codec", actual.codec)
                    put("bitrate", actual.bitrate)
                    put("encoder", streamer.encoderName)
                    put("thermalStep", thermalStep)
                })
                setNotification(getString(R.string.ntf_live, pcName))
                val note = if (thermalStep > 0) getString(R.string.det_thermal_note) else ""
                update(detail = "${actual.width}x${actual.height} ${actual.fps} FPS ${actual.codec.uppercase()} ${actual.bitrate / 1_000_000} Mbps$note")
                lastSentView = null   // az OBS azonnal kapja meg a képirányt is
            } catch (e: Exception) {
                Log.e(TAG, "Indítás sikertelen", e)
                update(detail = getString(R.string.det_start_failed, e.message ?: e.javaClass.simpleName))
                sendJson(Msg.CONFIG_ACK, JSONObject().put("ok", false).put("error", e.message ?: "ismeretlen hiba"))
            }
        }

        /** Másodpercenként: hőállapot alapján lépcső le (azonnal) vagy fel (2 perc hűvösebb állapot után). */
        private fun thermalCheck(status: Int) {
            val target = when {
                status >= 4 -> 3        // kritikus: szünet
                status == 3 -> 2        // súlyos: 1080p
                status == 2 -> 1        // mérsékelt: 24 FPS
                else -> 0
            }
            synchronized(cfgLock) {
                if (baseConfig == null) return
                val now = System.currentTimeMillis()
                when {
                    target > thermalStep -> {
                        Log.w(TAG, "Hővédelem: hőállapot $status → lépcső $thermalStep → $target")
                        thermalStep = target
                        coolSince = 0
                        restartStream()
                    }
                    target < thermalStep -> {
                        if (coolSince == 0L) coolSince = now
                        else if (now - coolSince >= 120_000) {
                            thermalStep -= 1
                            coolSince = now
                            Log.i(TAG, "Hővédelem: lehűlt (hőállapot $status) → lépcső $thermalStep")
                            restartStream()
                        }
                    }
                    else -> coolSince = 0
                }
            }
        }

        /** Az appban (vagy az OBS-ből) másik kamerát választottak: újraindítjuk vele a közvetítést. */
        private fun checkCamera() {
            val want = ViewSettings.currentCamera(this@StreamService)
            synchronized(cfgLock) {
                val base = baseConfig ?: return
                if (base.cameraId == want) return
                Log.i(TAG, "Kameraváltás: ${base.cameraId} → $want")
                baseConfig = base.copy(cameraId = want)
                restartStream()
            }
        }

        /** Ha változott a képirány (beállítás vagy a telefon helyzete), azonnal szólunk az OBS-nek. */
        private fun pushViewIfChanged() {
            checkCamera()
            val v = ViewSettings.view.value
            val rot = ViewSettings.effectiveRotation(v, sensorOri, front, ViewSettings.deviceOrientation.value)
            PreviewHub.rotation = rot
            PreviewHub.flipH = v.flipH
            PreviewHub.flipV = v.flipV
            val camId = baseConfig?.cameraId ?: ViewSettings.currentCamera(this@StreamService)
            val desc = hu.horton100.cam.camera.CameraCatalog.get(this@StreamService, camId)
            val light = ViewSettings.light.value
            val kind = desc?.lightKind ?: "none"
            val maxLevel = desc?.torchMax ?: 1
            val level = if (light.level in 1..maxLevel) light.level else maxLevel
            val streaming = thermalStep < 3 && !closed.get()
            // LED: csak ha hátlapi kamera és van LED; a szint 0 = legerősebb.
            val torchKey = "${kind == "led" && light.on && streaming}/$level"
            if (torchKey != lastTorch) {
                lastTorch = torchKey
                streamer.setTorch(kind == "led" && light.on && streaming, if (maxLevel > 1) level else 0)
            }
            ViewSettings.screenLight.value = kind == "screen" && light.on && streaming
            // Hang: ha a felhasználó bekapcsolta, a gép kéri, van engedély, és épp megy a kép.
            val wantAudio = pcWantsAudio && ViewSettings.audio.value && hasMicPermission(this@StreamService) &&
                streaming && !idlePaused && baseConfig != null
            if (wantAudio != audio.isRunning) {
                if (wantAudio) {
                    if (!audio.start()) Log.w(TAG, "A hang nem indult el")
                } else audio.stop()
            }
            // Képbeállítások: csak azt küldjük a kamerára, amit az adott kamera tud.
            val img = ViewSettings.image.value
            val evIndex = if (desc != null && desc.evStep > 0f)
                Math.round(img.ev10 / 10f / desc.evStep).coerceIn(desc.evMin, desc.evMax) else 0
            streamer.setImage(hu.horton100.cam.camera.ImageControl(
                evIndex = evIndex,
                aeLock = img.aeLock && desc?.aeLock == true,
                awbLock = img.awbLock && desc?.awbLock == true,
                focusLock = img.focusLock && desc?.focusLock == true,
                stabilization = img.stabilization && desc?.stabilization == true,
            ))
            val j = JSONObject().put("mode", v.mode).put("rot", rot).put("flipH", v.flipH).put("flipV", v.flipV)
                .put("camera", camId)
                .put("light", light.on).put("lightKind", kind).put("lightLevel", level).put("lightMax", maxLevel)
            // Képbeállítások és a kamera képességei a gépnek (a régi gépes program figyelmen kívül hagyja).
            val caps = JSONObject()
                .put("evMin10", if (desc != null && desc.evStep > 0f) Math.round(desc.evMin * desc.evStep * 10f) else 0)
                .put("evMax10", if (desc != null && desc.evStep > 0f) Math.round(desc.evMax * desc.evStep * 10f) else 0)
                .put("evStep100", if (desc != null) Math.round(desc.evStep * 100f) else 0)
                .put("aeLock", desc?.aeLock == true).put("awbLock", desc?.awbLock == true)
                .put("focusLock", desc?.focusLock == true).put("stab", desc?.stabilization == true)
            val ij = JSONObject()
                .put("ev10", if (desc != null && desc.evStep > 0f) Math.round(evIndex * desc.evStep * 10f) else 0)
                .put("aeLock", img.aeLock).put("awbLock", img.awbLock)
                .put("focusLock", img.focusLock).put("stab", img.stabilization)
                .put("caps", caps)
            val s = j.toString() + ij.toString()
            if (s != lastSentView) {
                lastSentView = s
                sendJson(Msg.STATUS, JSONObject().put("view", j).put("image", ij))
                update(rotation = rot)
            }
        }

        // ---- AudioSink (hang szál)

        override fun onAudioConfig(asc: ByteArray) {
            queueOut(OutFrame(Msg.AUDIO_CONFIG, 0, null, asc), droppable = false)
        }

        override fun onAudioFrame(data: ByteArray, length: Int, ptsUs: Long) {
            queueOut(OutFrame(Msg.AUDIO_FRAME, 0, ptsUs, data.copyOf(length)), droppable = true)
        }

        // ---- EncodedSink (enkóder szál)

        override fun onCodecConfig(data: ByteArray, length: Int) {
            queueOut(OutFrame(Msg.VIDEO_CONFIG, 0, null, data.copyOf(length)), droppable = false)
        }

        override fun onFrame(data: ByteArray, length: Int, ptsUs: Long, keyFrame: Boolean) {
            if (waitingForKey && !keyFrame) { dropped.incrementAndGet(); return }
            val ok = queueOut(OutFrame(Msg.VIDEO_FRAME, if (keyFrame) Msg.FLAG_KEYFRAME else 0, ptsUs, data.copyOf(length)), droppable = true)
            if (ok) {
                waitingForKey = false
            } else {
                // A hálózat nem bírja: eldobjuk a kockákat a következő kulcskockáig.
                dropped.incrementAndGet()
                waitingForKey = true
                streamer.requestKeyFrame()
            }
        }

        override fun onError(message: String) {
            Log.e(TAG, message)
            try { sendJson(Msg.BYE, JSONObject().put("code", "error").put("message", message)) } catch (_: Exception) {}
            close()
        }

        // ---- küldés

        private fun queueOut(f: OutFrame, droppable: Boolean): Boolean {
            if (closed.get()) return false
            return if (droppable) queue.offer(f) else {
                if (!queue.offer(f, 2, TimeUnit.SECONDS)) { close(); false } else true
            }
        }

        private fun sendJson(type: Int, j: JSONObject) {
            queueOut(OutFrame(type, 0, null, j.toString().toByteArray()), droppable = false)
        }

        private fun startSender() {
            senderThread = Thread({
                try {
                    while (!closed.get()) {
                        val f = queue.poll(200, TimeUnit.MILLISECONDS) ?: continue
                        if (f.ptsUs != null) writer.writeTimed(f.type, f.flags, f.ptsUs, f.data, 0, f.data.size)
                        else writer.write(f.type, f.flags, f.data)
                    }
                } catch (e: Exception) {
                    if (!closed.get()) Log.w(TAG, "Küldési hiba: ${e.message}")
                    close()
                }
            }, "HortonCam-sender").also { it.start() }
        }

        private fun startStatus() {
            if (statusThread != null) return
            statusThread = Thread({
                var lastFrames = streamer.framesOut
                var lastBytes = streamer.bytesOut
                var tick = 0
                try {
                    while (!closed.get()) {
                        Thread.sleep(250)
                        pushViewIfChanged()
                        if (++tick % 4 != 0) continue
                        // A párosítást közben törölték a telefonon: a kapcsolat azonnal megszakad.
                        if (!Pairing.isPaired(peerFp)) {
                            Log.i(TAG, "A gép párosítása törölve – kapcsolat bontva")
                            try { sendJson(Msg.BYE, JSONObject().put("code", "unpaired").put("message", "A párosítást törölték a telefonon")) } catch (_: Exception) {}
                            close()
                            break
                        }
                        val thermal = thermalStatus()
                        thermalCheck(thermal)
                        val frames = streamer.framesOut
                        val bytes = streamer.bytesOut
                        val fps = (frames - lastFrames).coerceAtLeast(0)
                        val kbps = ((bytes - lastBytes) * 8 / 1000).coerceAtLeast(0)
                        lastFrames = frames; lastBytes = bytes
                        val battery = batteryInfo()
                        sendJson(Msg.STATUS, JSONObject().apply {
                            put("fps", fps)
                            put("kbps", kbps)
                            put("dropped", dropped.get())
                            put("battery", battery.first)
                            put("charging", battery.second)
                            put("tempC", battery.third)
                            put("thermal", thermal)
                            put("thermalStep", thermalStep)
                            put("paused", thermalStep >= 3)
                            put("idle", idlePaused)
                        })
                        update(thermal = thermal, thermalStep = thermalStep)
                    }
                } catch (_: InterruptedException) {}
            }, "HortonCam-status").also { it.start() }
        }

        /** Készenlétben van-e (a gépen senki nem nézi a képet): ilyenkor egy másik gép átveheti a kamerát. */
        val isIdle: Boolean get() = idlePaused

        /** BYE (ok megjelölésével), majd bontás; a BYE kimenését rövid ideig megvárjuk. */
        fun closeWithBye(code: String, message: String) {
            try { sendJson(Msg.BYE, JSONObject().put("code", code).put("message", message)) } catch (_: Exception) {}
            val t0 = System.currentTimeMillis()
            while (queue.isNotEmpty() && System.currentTimeMillis() - t0 < 500) Thread.sleep(20)
            Thread.sleep(50)
            close()
        }

        fun close() {
            if (closed.getAndSet(true)) return
            audio.stop()
            synchronized(cfgLock) { streamer.stop() }
            update(thermal = -1, thermalStep = 0, rotation = -1)
            if (running.get()) setNotification(getString(R.string.ntf_waiting))
            ViewSettings.screenLight.value = false
            try { socket.close() } catch (_: Exception) {}
            senderThread?.interrupt()
            statusThread?.interrupt()
        }
    }

    // ------------------------------------------------------------------ mDNS

    /**
     * Napi azonosítók a párosított gépekhez (PROTOKOLL.md 2. pont): SHA-256("HCAM-TAG-v1" ‖ telefon ‖ gép ‖ "ÉÉÉÉHHNN" UTC)
     * első 8 bájtja. Kívülről nem köthető a telefonhoz, és naponta változik – nem követhető hálózatok/napok között.
     */
    private fun dayTags(): String {
        val fmt = SimpleDateFormat("yyyyMMdd", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        val day = fmt.format(Date()).toByteArray(Charsets.US_ASCII)
        val phone = Identity.fingerprint
        return Pairing.paired.value.take(12).mapNotNull { pc ->
            val pcFp = pc.fingerprintHex.hexToBytes() ?: return@mapNotNull null
            val md = MessageDigest.getInstance("SHA-256")
            md.update("HCAM-TAG-v1".toByteArray(Charsets.US_ASCII))
            md.update(phone); md.update(pcFp); md.update(day)
            md.digest().copyOf(8).toHex()
        }.joinToString("")
    }

    private fun currentTxt(): String = dayTags() + "|" + (Pairing.activePending()?.idHex ?: "")

    private fun registerNsd(port: Int) {
        val pending = Pairing.activePending()
        val tags = dayTags()
        registeredTxt = tags + "|" + (pending?.idHex ?: "")
        val info = NsdServiceInfo().apply {
            serviceName = this@StreamService.serviceName
            serviceType = SERVICE_TYPE
            setPort(port)
            setAttribute("pv", Msg.PROTOCOL_VERSION.toString())
            if (tags.isNotEmpty()) setAttribute("t", tags)
            if (pending != null) setAttribute("pr", pending.idHex)
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(i: NsdServiceInfo) { Log.i(TAG, "mDNS: ${i.serviceName}") }
            override fun onRegistrationFailed(i: NsdServiceInfo, code: Int) { Log.w(TAG, "mDNS hiba: $code") }
            override fun onServiceUnregistered(i: NsdServiceInfo) {}
            override fun onUnregistrationFailed(i: NsdServiceInfo, code: Int) {}
        }
        nsdManager = getSystemService(Context.NSD_SERVICE) as NsdManager
        nsdListener = listener
        nsdManager?.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
    }

    @Synchronized
    private fun refreshNsd() {
        if (!running.get()) return
        unregisterNsd()
        registerNsd(serverPort)
    }

    /** A lejárt párosítást törli, és frissíti a hirdetést. */
    private fun startPendingWatcher() {
        watcherThread = Thread({
            try {
                while (running.get()) {
                    Thread.sleep(5000)
                    val p = Pairing.pending.value
                    if (p != null && p.expired()) { Pairing.clearPending(); refreshNsd() }
                    // Új nap (UTC), új vagy törölt párosítás: frissítjük a hirdetett azonosítókat.
                    else if (currentTxt() != registeredTxt) refreshNsd()
                }
            } catch (_: InterruptedException) {}
        }, "HortonCam-pairwatch").also { it.start() }
    }

    private fun unregisterNsd() {
        val l = nsdListener ?: return
        try { nsdManager?.unregisterService(l) } catch (_: Exception) {}
        nsdListener = null
    }

    // ------------------------------------------------------------------ segédek

    /** Az értesítés mindig mutatja, mi történik (ÉLŐ közvetítés / várakozás), és van benne Leállítás gomb. */
    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1,
            Intent(this, StreamService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, getString(R.string.ntf_stop), stop).build())
            .build()
    }

    @Synchronized
    private fun setNotification(text: String) {
        if (!running.get()) return
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text))
    }

    private fun startAsForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, getString(R.string.ntf_channel), NotificationManager.IMPORTANCE_LOW))
        // Mikrofon típus csak engedéllyel (különben az Android 14+ leállítaná a szolgáltatást); hang nélkül is működik.
        val mic = hasMicPermission(this)
        val types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or (if (mic) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0)
        try {
            startForeground(NOTIF_ID, buildNotification(getString(R.string.ntf_waiting)), types)
        } catch (e: Exception) {
            Log.w(TAG, "Előtérszolgáltatás mikrofonnal nem indult, csak kamerával: ${e.message}")
            startForeground(NOTIF_ID, buildNotification(getString(R.string.ntf_waiting)), ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
        }
    }

    /** A telefon helyzete (álló/fekvő/fejjel lefelé) – az automatikus képirányhoz. */
    private fun startOrientation() {
        orientationListener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(degrees: Int) {
                if (degrees == ORIENTATION_UNKNOWN) return   // pl. az asztalon fekszik: marad a régi
                val cur = ViewSettings.deviceOrientation.value
                val next = ViewSettings.snapOrientation(cur, degrees)
                if (next != cur) ViewSettings.deviceOrientation.value = next
            }
        }.also { if (it.canDetectOrientation()) it.enable() }
    }

    private fun acquireLocks() {
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "HortonCam:wifi").also { it.acquire() }
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HortonCam:stream").also { it.acquire() }
    }

    private fun releaseLocks() {
        try { wifiLock?.release() } catch (_: Exception) {}
        try { wakeLock?.release() } catch (_: Exception) {}
        wifiLock = null; wakeLock = null
    }

    @Synchronized
    private fun update(
        running: Boolean? = null, address: String? = null, status: String? = null, detail: String? = null,
        thermal: Int? = null, thermalStep: Int? = null, rotation: Int? = null,
    ) {
        val s = ServiceState.state.value
        ServiceState.state.value = s.copy(
            running = running ?: s.running,
            address = address ?: s.address,
            status = status ?: s.status,
            detail = detail ?: s.detail,
            thermal = thermal ?: s.thermal,
            thermalStep = thermalStep ?: s.thermalStep,
            rotation = rotation ?: s.rotation,
        )
    }

    private fun deviceName(): String = "${Build.MANUFACTURER} ${Build.MODEL}".trim()


    private fun batteryInfo(): Triple<Int, Boolean, Double> {
        val i = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = i?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = i?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val plugged = (i?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        val temp = (i?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10.0
        return Triple(if (scale > 0) level * 100 / scale else -1, plugged, temp)
    }

    private fun thermalStatus(): Int =
        (getSystemService(Context.POWER_SERVICE) as PowerManager).currentThermalStatus

    private fun localIp(): String =
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
            ?.hostAddress ?: "?"
}
