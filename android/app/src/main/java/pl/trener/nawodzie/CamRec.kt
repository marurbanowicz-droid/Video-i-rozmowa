package pl.trener.nawodzie

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.MeteringRectangle
import android.util.Range
import android.util.Size
import android.graphics.SurfaceTexture
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.core.CameraInfo
import android.net.Uri
import android.util.Log
import android.view.Surface
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.ZoomState
import androidx.camera.core.Preview
import androidx.camera.core.AspectRatio
import androidx.camera.core.CameraEffect
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.effects.OverlayEffect
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.Observer
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/**
 * Kamera (CameraX) z systemową stabilizacją Samsunga i automatycznym przełączaniem obiektywów przy zoomie.
 * Wideo nagrywane jest bez dźwięku, a dźwięk z mikrofonu rozmowy zapisywany równolegle i łączony po zakończeniu.
 *
 * Pliki robocze (rec_<czas>.mp4 / .pcm / .meta) leżą w pamięci aplikacji i są usuwane dopiero po udanym zapisie
 * w Galerii. Jeśli zapis się nie uda albo aplikacja zostanie zamknięta w trakcie, [recover] dokańcza go przy następnym uruchomieniu.
 */
object CamRec {
    private const val TAG = "CamRec"
    private var provider: ProcessCameraProvider? = null
    private var owner: LifecycleOwner? = null
    var camera: Camera? = null; private set
    private var preview: Preview? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var surfaceProvider: Preview.SurfaceProvider? = null
    private var rotation = Surface.ROTATION_0

    @Volatile var recording: Recording? = null; private set
    @Volatile private var stopAt = 0L
    /**
     * Czy klatki mają jeszcze trafiać do kodera filmu. Po zatrzymaniu aparat podaje ich jeszcze kilka, a koder może ich już nie odbierać –
     * wysyłanie mogłoby zablokować wątek, który rysuje też podgląd.
     */
    val filming: Boolean get() = recording != null && (stopAt == 0L || android.os.SystemClock.elapsedRealtime() - stopAt < 250)
    @Volatile var recStartedAt = 0L; private set
    /** Plik roboczy trwającego nagrania (do pomiaru, ile miejsca zajmuje minuta). */
    @Volatile var recFile: File? = null; private set
    private val saving = AtomicInteger(0)
    /** Trwa zapisywanie wcześniejszych nagrań w Galerii (w tle – nie blokuje kolejnego nagrania). */
    val muxing: Boolean get() = saving.get() > 0
    @Volatile var lastUri: Uri? = null
    var stabSupported = false; private set
    var stabActive = false; private set
    var onChange: (() -> Unit)? = null

    // ---------------- trzymanie zawodnika w kadrze (patrz Follow.kt) ----------------
    const val FOLLOW_OFF = 0; const val FOLLOW_ON = 1; const val FOLLOW_NONE = 2; const val FOLLOW_LOST = 3
    /**
     * Zawodnik na ekranie: miejsce od środka kadru (w prawo i w górę) i rozmiar, w jednostkach dłuższego boku kadru; [seen] – teraz widoczny,
     * [side] – ile zapasu kadru potrzeba, żeby był na środku (±1 – cały zapas; plus – telefon patrzy za bardzo w prawo).
     */
    class Mark(val x: Float, val y: Float, val w: Float, val h: Float, val seen: Boolean, val side: Float)
    @Volatile var mark: Mark? = null
    /** Zmiana stanu śledzenia (FOLLOW_…), na głównym wątku. */
    var onFollow: ((Int) -> Unit)? = null
    fun followEvent(e: Int) = onMain { onFollow?.invoke(e) }
    /** Działa w czasie nagrania w trybach, w których kadr stabilizuje aplikacja (SUPER, SUPER+H, HORYZONT). */
    val canFollow: Boolean get() = Prefs.follow && filming && superOn && engine?.canFollow() == true
    fun point(x: Double, y: Double, mm: Double, at: Long) { engine?.point(x, y, mm, at) }
    fun follow() { engine?.follow() }
    fun unfollow() { engine?.unfollow() }

    private var pendingRebind = false

    // ---------------- usypianie kamery ----------------
    // Kamera (a w trybach SUPER także przetwarzanie obrazu i żyroskop) nie pracuje, gdy ekranu trenera nie widać
    // i nic się nie nagrywa. Nagrywanie wymaga otwartego ekranu aplikacji (po 5 s bez ekranu kamera zasypia).
    @Volatile private var uiVisible = false
    @Volatile var sleeping = false; private set
    private var pendingStart: Context? = null
    private const val SLEEP_MS = 5_000L
    private val sleepR = Runnable {
        if (uiVisible || recording != null || pendingStart != null || sleeping) return@Runnable
        val p = provider ?: return@Runnable
        sleeping = true
        try { p.unbindAll() } catch (_: Exception) {}
        releaseStab()
        try { overlay?.close() } catch (_: Exception) {}; overlay = null
        camera = null; preview = null; videoCapture = null
        notifyChange()
    }
    private fun scheduleSleep() { mainHandler.removeCallbacks(sleepR); if (!uiVisible) mainHandler.postDelayed(sleepR, SLEEP_MS) }

    /** Ekran trenera widoczny / schowany. */
    fun setUiVisible(v: Boolean) = onMain {
        uiVisible = v
        mainHandler.removeCallbacks(sleepR)
        if (v) { if (sleeping) { sleeping = false; rebind() } } else scheduleSleep()
    }
    private var lastZoomKey = ""
    private var stabFx: List<StabEffect> = emptyList()
    private var engine: StabEngine? = null
    /** Orientacja ekranu (podgląd) i orientacja nagrania (zamrożona na czas nagrywania) – dla trybów Horyzont. */
    @Volatile var uiRotation = Surface.ROTATION_0; private set
    @Volatile var videoRotation = Surface.ROTATION_0; private set
    /** Opóźnienie obrazu w nagraniu (wyprzedzenie stabilizacji) – ustawiane przez [StabEngine]. */
    @Volatile var videoDelayMs = 0
    private var overlay: OverlayEffect? = null
    private val overlayThread by lazy { android.os.HandlerThread("watermark").apply { start() } }
    private val ovStamp by lazy { Stamp() }
    private val ovRect = android.graphics.RectF()
    private var ovCdLast: String? = null
    private val ovPaint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)
    /** Dane o czasie zakończonych nagrań – do zapisu pliku (klucz: nazwa robocza). */
    private val recTimes = java.util.concurrent.ConcurrentHashMap<String, RecTime>()
    private var recStartNs = 0L
    private var appCtx: Context? = null
    /** Aktualny zoom (czytany przez tryb Sport z innego wątku). */
    @Volatile var curZoom = 1f; private set
    val sportActive get() = stabFx.isNotEmpty()
    private fun releaseStab() { engine?.release(); engine = null; stabFx = emptyList() }
    private fun modeSuffix(m: String) = when (m) { "super" -> "_SUPER"; "superh" -> if (Prefs.stabHLock) "_HORYZONT" else "_SUPERH"; "eis" -> "_EIS"; else -> "" } +
        (if ((m == "super" || m == "superh") && Prefs.stabRawCal) "_KALIBRACJA" else "")

    // Zabezpieczenia: gdy telefon nie przyjmie większego obrazu z aparatu albo karta graficzna odmówi pracy, wracamy do prostszego układu.
    private var bigFailed = false
    private var stabFailed = false
    private var bindAt = 0L
    private val watchR = object : Runnable {
        override fun run() {
            val g = engine ?: return
            if (g.failed) {
                stabFailed = true
                Notifier.toast("Ten tryb stabilizacji jest niedostępny na tym telefonie – używam zwykłego obrazu")
                rebind(); return
            }
            if (g.lastFrameMs > 0) return                                      // obraz płynie
            if (!uiVisible) bindAt = android.os.SystemClock.elapsedRealtime()    // bez ekranu aparat może nie pracować
            if (android.os.SystemClock.elapsedRealtime() - bindAt < 4_000L) { mainHandler.postDelayed(this, 500); return }
            if (g.bigUsed) { Log.w(TAG, "brak obrazu przy dużym strumieniu"); bigFailed = true; rebind() }
        }
    }
    /** Silnik stabilizacji zgłasza serię błędów – sprawdzenie i ewentualny powrót do zwykłego obrazu. */
    fun engineTrouble() { mainHandler.post(watchR) }
    private val stateObs = Observer<CameraState> { st ->
        if (st.error?.code == CameraState.ERROR_STREAM_CONFIG && engine?.bigUsed == true && !bigFailed) {
            Log.w(TAG, "aparat nie przyjął dużego strumienia"); bigFailed = true; mainHandler.post { rebind() }
        }
    }
    private val zoomObs = Observer<ZoomState> { zs ->
        curZoom = zs.zoomRatio
        val k = "${zs.minZoomRatio}-${zs.maxZoomRatio}"
        if (k != lastZoomKey) { lastZoomKey = k; notifyChange() }
    }

    // ---------------- zoom wirtualny (tryby SUPER) ----------------
    // Użytkownik ustawia zoom „jak na głównym obiektywie” (E). Aplikacja dobiera zoom aparatu (cz) tak, żeby
    // zostawić zapas kadru co najmniej ok. 1,8× na stabilizację: najpierw obiektyw szeroki, przy zbliżeniu główny i tele.
    // W nagraniu aparat zostaje na własnym zoomie obiektywu, a resztę zbliżenia robi aplikacja – zapas jest wtedy kilka razy większy.
    private const val K_NOM = 1.8
    private const val K_MIN = 1.5
    private const val E_MAX = 20.0
    @Volatile var userZoom = 1f; private set
    @Volatile private var superOn = false
    private var zK = K_NOM   // zapas kadru przy danym zoomie (SUPER: 1,8; OIS z zoomem cyfrowym: 1)
    private var zR = 1.0; private var zCzMin = 1f; private var zCzMax = 1f
    private var eMin = 1f; private var eMax = 1f
    /** Opis, z którego obiektywu korzysta tryb SUPER (do komunikatu). */
    var superInfo = ""; private set
    /** Liczby klatek na sekundę obsługiwane przez aparat (stałe zakresy), np. [24, 30, 60]. */
    @Volatile var fpsOptions: List<Int> = emptyList(); private set
    /** Najwyższa liczba klatek przy rozdzielczości HD / FHD / UHD (z danych aparatu; 0 = nieznana). */
    @Volatile var fpsMaxByQuality: Map<String, Int> = emptyMap(); private set
    /** Telefon udostępnia aplikacjom stabilizację elektroniczną. */
    @Volatile var eisSupported = false; private set
    /** Największa rozdzielczość, jaką aparat udostępnia aplikacjom, np. "7680×4320". */
    @Volatile var maxSizeText = ""; private set
    @Volatile var fpsActive = 0; private set
    private var fpsFailed = false
    @Volatile private var curPw: PcmWriter? = null
    /** Obiektywy telefonu (null – nieznane: zoom aparatu dobierany zawsze ze stałym zapasem). */
    private var lenses: Lenses? = null
    /** Zoom, o który ostatnio poproszono aparat. */
    @Volatile var camZoom = 1f; private set
    private var easing = false
    private val czR = Runnable { stepCz() }

    private fun wantCz(): Float {
        val e = userZoom.toDouble(); val l = lenses; val g = engine
        val z = if (l != null && g != null && recording != null) l.camera(e, maxOf(g.streamLong, 1), filmLong(), K_NOM, zCzMax.toDouble()) else e / (zR * zK)
        return z.toFloat().coerceIn(zCzMin, zCzMax)
    }
    private fun filmLong(): Int { val w = Prefs.aspect == "16:9"; return when (Prefs.quality) { "HD" -> if (w) 1280 else 960; "UHD" -> if (w) 3840 else 4000; else -> if (w) 1920 else 1440 } }

    /** Zoom aparatu dla obecnego zoomu użytkownika. Przejście podgląd ↔ nagranie i zmiana obiektywu w nagraniu idą w kilku krokach, nie skokiem. */
    private fun stepCz() {
        mainHandler.removeCallbacks(czR)
        val t = wantCz(); val r = t / camZoom
        val n = if (!easing) t else if (r > 1.15f) camZoom * 1.15f else if (r < 1 / 1.15f) camZoom / 1.15f else t
        if (n == t) easing = recording != null
        if (n != camZoom) { camZoom = n; camera?.cameraControl?.setZoomRatio(n) }
        if (n == t || recording == null) applyMeter()
        if (n != t) mainHandler.postDelayed(czR, 33)
    }

    // ---------------- pomiar światła i ostrość ----------------
    // W nagraniu aparat daje cały obraz obiektywu, a film to jego środek. Pomiar światła i ostrość ograniczamy do środka,
    // żeby jasność i ostrość zawodnika były takie same jak na podglądzie przed nagraniem.
    private var meterNow = 1.0
    private var meterAt = 0L
    private val meterR = Runnable { applyMeter() }
    private fun applyMeter() {
        mainHandler.removeCallbacks(meterR)
        val cam = camera ?: return
        if (android.os.Build.VERSION.SDK_INT < 30) return
        val s = if (lenses != null && recording != null) (K_NOM * zR * camZoom / userZoom).coerceIn(0.06, 1.0) else 1.0
        val w = if (s > 0.85) 1.0 else s
        if (w == meterNow || (w < 1.0 && meterNow < 1.0 && Math.abs(w / meterNow - 1) < 0.12)) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (w < 1.0 && now - meterAt < 250) { mainHandler.postDelayed(meterR, 260); return }
        meterAt = now; meterNow = w
        try {
            val ctl = Camera2CameraControl.from(cam.cameraControl)
            if (w >= 1.0) { ctl.clearCaptureRequestOptions(); return }
            val ci = Camera2CameraInfo.from(cam.cameraInfo)
            val a = ci.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
            val dx = (a.width() * w / 2).toInt(); val dy = (a.height() * w / 2).toInt(); val cx = a.width() / 2; val cy = a.height() / 2
            val area = arrayOf(MeteringRectangle(Rect(cx - dx, cy - dy, cx + dx, cy + dy), MeteringRectangle.METERING_WEIGHT_MAX))
            val b = CaptureRequestOptions.Builder()
            if ((ci.getCameraCharacteristic(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0) > 0) b.setCaptureRequestOption(CaptureRequest.CONTROL_AE_REGIONS, area)
            if ((ci.getCameraCharacteristic(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0) > 0) b.setCaptureRequestOption(CaptureRequest.CONTROL_AF_REGIONS, area)
            ctl.setCaptureRequestOptions(b.build())
        } catch (e: Throwable) { Log.w(TAG, "meter", e) }
    }

    private fun readCaps(info: CameraInfo) {
        try {
            val r = info.supportedFrameRateRanges
            val fixed = r.filter { it.lower == it.upper }.map { it.upper }
            fpsOptions = (fixed.ifEmpty { r.map { it.upper } }).filter { it in 10..240 }.distinct().sorted()
        } catch (_: Throwable) {}
        eisSupported = try {
            Camera2CameraInfo.from(info).getCameraCharacteristic(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)?.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON) == true
        } catch (_: Throwable) { false }
        try {
            val map = Camera2CameraInfo.from(info).getCameraCharacteristic(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return
            val sizes = map.getOutputSizes(SurfaceTexture::class.java) ?: return
            val big = sizes.maxByOrNull { it.width.toLong() * it.height } ?: return
            maxSizeText = "${big.width}×${big.height}"
            fun maxFps(w: Int, h: Int): Int {
                val sz = sizes.filter { it.width >= w && it.height >= h }.minByOrNull { it.width.toLong() * it.height } ?: return 0
                val d = try { map.getOutputMinFrameDuration(SurfaceTexture::class.java, sz) } catch (_: Throwable) { 0L }
                return if (d > 0) Math.round(1e9 / d).toInt() else 0
            }
            fpsMaxByQuality = mapOf("HD" to maxFps(1280, 720), "FHD" to maxFps(1920, 1080), "UHD" to maxFps(3840, 2160))
        } catch (_: Throwable) {}
    }

    /** Opcje FPS do wyboru przy danej jakości (bez tych, których aparat nie da rady przy tej rozdzielczości). */
    fun fpsChoices(quality: String = Prefs.quality): List<Int> {
        val mx = fpsMaxByQuality[quality] ?: 0
        val opts = fpsOptions.ifEmpty { listOf(24, 30, 60) }
        return if (mx > 0) opts.filter { it <= mx + 1 } else opts
    }
    private var logHeader: List<String> = emptyList()

    /** Ogniskowe / dłuższy bok matrycy (aparat logiczny może podać kilka). */
    private fun fNorms(fl: FloatArray?, ps: android.util.SizeF?, pa: Size?, aa: Rect?): List<Double> {
        if (fl == null || fl.isEmpty() || ps == null) return emptyList()
        var w = maxOf(ps.width, ps.height).toDouble()
        if (pa != null && aa != null && pa.width > 0) w *= maxOf(aa.width(), aa.height()).toDouble() / maxOf(pa.width, pa.height)
        return fl.map { it / w }
    }
    /** Ogniskowa / dłuższy bok matrycy. Z kilku ogniskowych (aparat logiczny) wybiera najbliższą obiektywowi ~24 mm. */
    private fun fNormOf(info: CameraInfo, pickMin: Boolean): Double? = try {
        val c = Camera2CameraInfo.from(info)
        val cands = fNorms(c.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS), c.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE),
            c.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE), c.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)).filter { it in 0.25..1.5 }
        if (cands.isEmpty()) null else if (pickMin) cands.min() else cands.minBy { Math.abs(it - 0.694) }
    } catch (_: Throwable) { null }

    /**
     * Obiektywy aparatu logicznego: od jakiego zoomu działa każdy z nich. Null, gdy telefon tego nie podaje – wtedy zostaje stały zapas kadru.
     * Galaxy S24 FE: ogniskowe i czas odczytu zmierzone na nagraniach z wody (szeroki i tele); główny przyjęty tak samo jak szeroki.
     */
    private fun readLenses(ctx: Context, info: CameraInfo, fMain: Double, czMin: Float): Lenses? {
        val wide = czMin.toDouble()
        if (android.os.Build.MODEL.startsWith("SM-S721") && czMin < 0.9f) return Lenses(listOf(
            LensSpec("2", wide, 4000.0, 1.05, wide), LensSpec(null, 1.0, 4080.0, 1.05, 1.0), LensSpec("6", 3.3, 3264.0, 1.058, 3.09)))
        if (android.os.Build.VERSION.SDK_INT < 30) return null
        return try {
            val cm = ctx.getSystemService(CameraManager::class.java)
            val ids = cm.getCameraCharacteristics(Camera2CameraInfo.from(info).cameraId).physicalCameraIds
            val l = ArrayList<LensSpec>()
            for (id in ids) {
                val c = cm.getCameraCharacteristics(id); val aa = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                val f = fNorms(c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS), c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE),
                    c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE), aa).firstOrNull() ?: return null
                val px = (aa?.let { maxOf(it.width(), it.height()) } ?: 4000).coerceIn(2000, 4200).toDouble(); val r = f / fMain
                if (r < 0.85) l.add(LensSpec(id, wide, px, 1.0, wide)) else if (r > 1.5) l.add(LensSpec(id, r * 1.03, px, 1.0, r))
            }
            if (czMin < 0.9f && l.none { it.native < 0.9 }) return null          // szeroki działa, ale telefon go nie opisuje
            if (ids.isEmpty() && zoomRangeOf(info).second > 1.01f && czMin < 0.9f) return null
            l.add(LensSpec(null, 1.0, 4000.0, 1.0, 1.0))
            Lenses(l.sortedBy { it.native })
        } catch (_: Throwable) { null }
    }

    /** Rozmiary obrazu, które aparat umie podawać z wybraną liczbą klatek – kandydaci na większy obraz do filmu. */
    private fun bigSizes(info: CameraInfo, fps: Int): List<Size> = try {
        val map = Camera2CameraInfo.from(info).getCameraCharacteristic(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val limit = (1.03e9 / (if (fps > 0) fps else 30)).toLong()
        val all = map?.getOutputSizes(SurfaceTexture::class.java)
        if (map == null || all == null) emptyList() else all.filter { map.getOutputMinFrameDuration(SurfaceTexture::class.java, it) in 1L..limit }
    } catch (_: Throwable) { emptyList() }

    private fun zoomRangeOf(info: CameraInfo): Pair<Float, Float> = try {
        val c = Camera2CameraInfo.from(info)
        if (android.os.Build.VERSION.SDK_INT >= 30) c.getCameraCharacteristic(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.let { it.lower to it.upper }
            ?: (1f to 1f)
        else 1f to (c.getCameraCharacteristic(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f)
    } catch (_: Throwable) { 1f to 1f }
    /** Nazwy (bez rozszerzenia) plików roboczych, które są właśnie nagrywane lub zapisywane. */
    private val inUse: MutableSet<String> = Collections.synchronizedSet(HashSet())

    fun bind(ctx: Context, lifecycleOwner: LifecycleOwner) {
        owner = lifecycleOwner
        appCtx = ctx.applicationContext
        bigFailed = false; stabFailed = false
        val f = ProcessCameraProvider.getInstance(ctx)
        f.addListener({
            try { provider = f.get(); rebind() } catch (e: Exception) { Log.e(TAG, "camera", e); Notifier.toast("Nie udało się uruchomić kamery") }
        }, ContextCompat.getMainExecutor(ctx))
    }

    fun unbind() {
        mainHandler.removeCallbacks(sleepR); sleeping = false; pendingStart = null
        try { recording?.stop() } catch (_: Exception) {}
        provider?.unbindAll()
        releaseStab()
        try { overlay?.close() } catch (_: Exception) {}; overlay = null
        camera = null; preview = null; videoCapture = null; owner = null
        notifyChange()
    }

    /** Ponowne podpięcie kamery – po zmianie jakości lub stabilizacji (nie w trakcie nagrywania). */
    /** Nowa próba z wybraną liczbą klatek (po zmianie FPS lub jakości). */
    fun resetFps() { fpsFailed = false }

    fun rebind(): Unit = onMain {
        if (recording != null) { pendingRebind = true; return@onMain }
        val p = provider ?: return@onMain
        val o = owner ?: return@onMain
        sleeping = false
        try {
            p.unbindAll()
            releaseStab()
            try { overlay?.close() } catch (_: Exception) {}; overlay = null
            val wide = Prefs.aspect == "16:9"
            var sel = CameraSelector.DEFAULT_BACK_CAMERA
            var info = try { p.getCameraInfo(sel) } catch (_: Exception) { null }
            val prevStabOk = info != null && Preview.getPreviewCapabilities(info).isStabilizationSupported
            val vidStabOk = info != null && Recorder.getVideoCapabilities(info).isStabilizationSupported
            val mode = Prefs.stabMode
            val want = false
            val superMode = (mode == "super" || mode == "superh") && !stabFailed
            // OIS: obraz przez ten sam tor (bez korekty), żeby zoom cyfrowy mógł sięgać 20× – optyczna stabilizacja zostaje włączona
            val passMode = mode == "off" && !stabFailed
            lenses = null
            superOn = false; zK = K_NOM
            var fMain = 0.694; var lensR = 1.0; var czMin = 1f
            if (superMode && info != null) {
                fMain = fNormOf(info, false) ?: 0.694
                val rng = zoomRangeOf(info)
                var czMax = rng.second
                if (rng.first < 0.9f) {
                    czMin = rng.first; lensR = 1.0
                    superInfo = "obiektyw szeroki, przy zbliżeniu główny"
                } else {
                    // aparat logiczny nie udostępnia szerokiego obiektywu – szukamy osobnego aparatu szerokokątnego
                    val uw = try {
                        p.availableCameraInfos.filter { it.lensFacing == CameraSelector.LENS_FACING_BACK }
                            .mapNotNull { ci -> fNormOf(ci, true)?.let { ci to it } }.minByOrNull { it.second }
                    } catch (_: Throwable) { null }
                    if (uw != null && uw.second < fMain * 0.85) {
                        sel = uw.first.cameraSelector; info = uw.first
                        lensR = uw.second / fMain; czMin = 1f
                        czMax = minOf(zoomRangeOf(uw.first).second, (1.0 / lensR).toFloat())
                        superInfo = "osobny obiektyw szeroki (zoom do ok. 1,8×)"
                    } else {
                        czMin = 1f; lensR = 1.0
                        superInfo = "tylko obiektyw główny – szeroki jest niedostępny dla aplikacji"
                    }
                }
                val ctx0 = appCtx
                if (lensR > 0.999 && ctx0 != null) lenses = readLenses(ctx0, info, fMain, czMin)
                fMain *= Prefs.stabFScale
                zR = lensR; zCzMin = czMin
                eMin = (lensR * czMin * K_MIN).toFloat()
                // zoom do 20× niezależnie od zakresu sprzętowego: powyżej niego margines kadru k=e/cz po prostu rośnie
                eMax = E_MAX.toFloat().coerceAtLeast(eMin)
                zCzMax = (eMax / (lensR * K_NOM)).toFloat().coerceIn(czMin, czMax)
                logHeader = listOf("model=${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}", "sdk=${android.os.Build.VERSION.SDK_INT}",
                    "mode=$mode", "lens=$superInfo", "fMain=$fMain lensR=$lensR czMin=$czMin czMax=$czMax eMin=$eMin eMax=$eMax",
                    "sensorRotation=${info.sensorRotationDegrees} quality=${Prefs.quality} aspect=${Prefs.aspect}",
                    "timestampSource=" + (try { Camera2CameraInfo.from(info).getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) } catch (_: Throwable) { null }))
            } else if (passMode && info != null) {
                val rng = zoomRangeOf(info)
                czMin = rng.first; lensR = 1.0
                zK = 1.0; zR = 1.0; zCzMin = czMin
                eMin = czMin
                eMax = E_MAX.toFloat().coerceAtLeast(rng.second)
                zCzMax = rng.second
            }
            info?.let { readCaps(it) }
            val (q, br0) = when (Prefs.quality) {
                "HD" -> Quality.HD to 6_000_000
                "UHD" -> Quality.UHD to 40_000_000
                else -> Quality.FHD to 14_000_000
            }
            // liczba klatek: tylko jeśli aparat ją obsługuje przy tej jakości; po nieudanej próbie – automatycznie
            val fpsWant = Prefs.fps
            val fps = if (fpsWant > 0 && !fpsFailed && fpsWant in fpsChoices()) fpsWant else 0
            fpsActive = fps
            val br = if (fps > 30) (br0.toLong() * fps / 30).toInt() else br0
            val recorder = Recorder.Builder()
                .setQualitySelector(QualitySelector.from(q, FallbackStrategy.lowerQualityOrHigherThan(Quality.SD)))
                .setTargetVideoEncodingBitRate(br)
                .setAspectRatio(if (wide) AspectRatio.RATIO_16_9 else AspectRatio.RATIO_4_3)
                .build()
            // podgląd w tych samych proporcjach co nagranie – na ekranie widać dokładnie to, co trafi do filmu
            val pb = Preview.Builder().setTargetRotation(rotation).setResolutionSelector(ResolutionSelector.Builder()
                .setAspectRatioStrategy(if (wide) AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY else AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY).build())
            if (want && prevStabOk) pb.setPreviewStabilizationEnabled(true)
            val vb = VideoCapture.Builder(recorder).setTargetRotation(rotation)
            if (fps > 0) { pb.setTargetFrameRate(Range(fps, fps)); vb.setTargetFrameRate(Range(fps, fps)) }
            if (want && !prevStabOk && vidStabOk) vb.setVideoStabilizationEnabled(true)
            val glMode = superMode || (passMode && info != null)
            if (mode == "eis") {
                val modes = try { info?.let { Camera2CameraInfo.from(it).getCameraCharacteristic(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES) } } catch (_: Throwable) { null }
                if (modes?.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON) == true) try {
                    Camera2Interop.Extender(pb).setCaptureRequestOption(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON)
                    Camera2Interop.Extender(vb).setCaptureRequestOption(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON)
                } catch (e: Throwable) { Log.w(TAG, "eis", e) }
                else Notifier.toast("Ten telefon nie udostępnia aplikacjom stabilizacji elektronicznej – działa tylko optyczna")
            }
            if (glMode) {
              if (superMode) {
                // dane każdej klatki (czas naświetlania i odczytu matrycy, zoom) – potrzebne do dokładnej korekty
                try { Camera2Interop.Extender(pb).setSessionCaptureCallback(FrameMeta.callback) } catch (e: Throwable) { Log.w(TAG, "meta", e) }
                // Stabilizację liczy aplikacja z żyroskopu – optyczna musi być wyłączona, inaczej drgania byłyby korygowane dwa razy.
                try {
                    Camera2Interop.Extender(pb).setCaptureRequestOption(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF)
                    Camera2Interop.Extender(vb).setCaptureRequestOption(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF)
                } catch (e: Throwable) { Log.w(TAG, "ois off", e) }
              } else try { Camera2Interop.Extender(pb).setSessionCaptureCallback(FrameMeta.callback) } catch (e: Throwable) { Log.w(TAG, "meta", e) }
            }
            val pv = pb.build()
            pv.setSurfaceProvider(surfaceProvider)
            val vc = vb.build()
            stabSupported = prevStabOk || vidStabOk
            stabActive = want && stabSupported
            camera = if (glMode) {
                val ctx = appCtx ?: (o as Context)
                val sr = info?.sensorRotationDegrees ?: 90
                // bez danych o obiektywach: szeroki poniżej 1×, dalej główny, bez poprawek
                val ls = lenses ?: Lenses(if (czMin < 0.9f) listOf(LensSpec("", czMin.toDouble(), 4000.0, 1.0, czMin.toDouble()), LensSpec(null, 1.0, 4000.0, 1.0, 1.0)) else listOf(LensSpec(null, 1.0, 4000.0, 1.0, 1.0)))
                // film z większego obrazu niż sam film: przy zbliżeniu zostaje i zapas na stabilizację, i ostrość
                val big = if (lenses != null && !bigFailed && info != null) bigSizes(info, fps) else emptyList()
                fun newEngine() = StabEngine(ctx, mode, sr, fMain, lensR, ls, big, fps).also { engine = it }
                try {
                    // osobne efekty dla podglądu i nagrania: nagranie jest opóźnione (wyprzedzenie stabilizacji), podgląd nie
                    val g = newEngine()
                    val pe = StabEffect(CameraEffect.PREVIEW, g.port(CameraEffect.PREVIEW))
                    val ve = StabEffect(CameraEffect.VIDEO_CAPTURE, g.port(CameraEffect.VIDEO_CAPTURE))
                    stabFx = listOf(pe, ve)
                    val group = UseCaseGroup.Builder().addUseCase(pv).addUseCase(vc).addEffect(pe).addEffect(ve).build()
                    p.bindToLifecycle(o, sel, group).also { superOn = true }
                } catch (e: Exception) {
                    Log.w(TAG, "stab x2", e)
                    releaseStab(); p.unbindAll()
                    try {
                        val both = CameraEffect.PREVIEW or CameraEffect.VIDEO_CAPTURE
                        lenses = null       // jeden wspólny strumień wielkości filmu – zostaje stały zapas kadru
                        val eff = StabEffect(both, newEngine().port(both))
                        stabFx = listOf(eff)
                        val group = UseCaseGroup.Builder().addUseCase(pv).addUseCase(vc).addEffect(eff).build()
                        p.bindToLifecycle(o, sel, group).also { superOn = true }
                    } catch (e2: Exception) {
                        Log.e(TAG, "stab", e2)
                        releaseStab(); p.unbindAll()
                        Notifier.toast("Ten tryb stabilizacji jest niedostępny na tym telefonie – używam zwykłego obrazu")
                        p.bindToLifecycle(o, sel, pv, vc)
                    }
                }
            } else if (Prefs.watermark) {
                try {
                    val eff = makeWatermark()
                    val group = UseCaseGroup.Builder().addUseCase(pv).addUseCase(vc).addEffect(eff).build()
                    p.bindToLifecycle(o, sel, group).also { overlay = eff }
                } catch (e: Exception) {
                    Log.e(TAG, "watermark", e)
                    try { overlay?.close() } catch (_: Exception) {}; overlay = null
                    p.unbindAll()
                    p.bindToLifecycle(o, sel, pv, vc)
                }
            } else p.bindToLifecycle(o, sel, pv, vc)
            applyEv()
            lastZoomKey = ""
            camera?.cameraInfo?.zoomState?.observe(o, zoomObs)
            camera?.cameraInfo?.cameraState?.observe(o, stateObs)
            preview = pv; videoCapture = vc
            easing = false; camZoom = -1f
            meterNow = -1.0; applyMeter()       // obszar pomiaru z poprzedniego nagrania mógł zostać w aparacie
            if (superOn) setZoom(userZoom.coerceIn(eMin, eMax))
            bindAt = android.os.SystemClock.elapsedRealtime()
            mainHandler.removeCallbacks(watchR); if (engine != null) mainHandler.postDelayed(watchR, 500)
        } catch (e: Exception) {
            Log.e(TAG, "bind", e)
            if (fpsActive > 0 && !fpsFailed) {
                fpsFailed = true; fpsActive = 0
                Notifier.toast("${Prefs.fps} kl./s nie działa w tym ustawieniu – nagrywam z automatyczną liczbą klatek")
                mainHandler.post { rebind() }
                return@onMain
            }
            Notifier.toast("Błąd kamery: ${e.message}")
        }
        notifyChange()
        pendingStart?.let { c -> pendingStart = null; mainHandler.postDelayed({ if (recording == null) startRec(c) }, 400) }
        scheduleSleep()
    }

    /** Czas klatki (GPS) i odliczanie ostatniej minuty w górnych rogach obrazu (podgląd i nagranie) – tryb bez efektów GL. */
    private fun makeWatermark(): OverlayEffect {
        val eff = OverlayEffect(CameraEffect.PREVIEW or CameraEffect.VIDEO_CAPTURE, 0, android.os.Handler(overlayThread.looper)) { t -> Log.e(TAG, "overlay", t) }
        eff.setOnDrawListener { frame ->
            val c = frame.overlayCanvas
            c.drawColor(android.graphics.Color.TRANSPARENT, android.graphics.PorterDuff.Mode.CLEAR)
            val w = frame.size.width.toFloat(); val h = frame.size.height.toFloat()
            val rot = ((frame.rotationDegrees % 360) + 360) % 360
            c.save()
            when (rot) {   // rysujemy w układzie „jak widzi widz”, niezależnie od ułożenia matrycy
                90 -> { c.translate(0f, h); c.rotate(-90f) }
                180 -> { c.translate(w, h); c.rotate(180f) }
                270 -> { c.translate(w, 0f); c.rotate(90f) }
            }
            val uw = if (rot % 180 == 0) w else h; val uh = if (rot % 180 == 0) h else w
            // czas zrobienia klatki (nie chwila rysowania), lewy górny róg; odliczanie w prawym górnym
            val capNs = camToElapsedNs(frame.timestampNanos)
            FrameLog.add(frame.timestampNanos, capNs)
            val utc = GpsClock.utcMs(capNs)
            val st = ovStamp
            val mn = minOf(uw, uh); val m = mn * 0.02f
            st.drawTime(utc, GpsClock.gps)
            var th = mn * 0.036f
            ovRect.set(m, m, m + th * st.timeAspect, m + th)
            c.drawBitmap(st.timeBmp, null, ovRect, ovPaint)
            LastMinute.text(utc)?.let { cd ->
                if (cd != ovCdLast) { st.drawCountdown(cd); ovCdLast = cd }
                th = mn * 0.085f
                val rm = m
                ovRect.set(uw - rm - th * st.cdAspect, m, uw - rm, m + th)
                c.drawBitmap(st.cdBmp, null, ovRect, ovPaint)
            }
            c.restore()
            true
        }
        return eff
    }

    // ---------------- ekspozycja ----------------
    /** Krok korekty ekspozycji ≈ 1/3 EV (w jednostkach aparatu). */
    private fun evStep(): Int {
        val st = camera?.cameraInfo?.exposureState ?: return 1
        val s = st.exposureCompensationStep.toFloat()
        return if (s > 0f) Math.round(0.33f / s).coerceAtLeast(1) else 1
    }
    fun evSupported(): Boolean = camera?.cameraInfo?.exposureState?.isExposureCompensationSupported == true
    /** Stała korekta jasności (bez blokowania automatyki): dir = -1 ciemniej, +1 jaśniej, 0 = zerowanie. */
    fun nudgeEv(dir: Int) {
        val st = camera?.cameraInfo?.exposureState ?: return
        val r = st.exposureCompensationRange
        Prefs.evIndex = if (dir == 0) 0 else (Prefs.evIndex + dir * evStep()).coerceIn(r.lower, r.upper)
        applyEv(); notifyChange()
    }
    private fun applyEv() {
        val cam = camera ?: return
        val st = cam.cameraInfo.exposureState
        if (!st.isExposureCompensationSupported) return
        Prefs.evSuperDefault = 2 * evStep()
        val r = st.exposureCompensationRange
        try { cam.cameraControl.setExposureCompensationIndex(Prefs.evIndex.coerceIn(r.lower, r.upper)) } catch (_: Exception) {}
    }
    fun evLabel(): String {
        val s = camera?.cameraInfo?.exposureState?.exposureCompensationStep?.toFloat() ?: 0f
        val v = Prefs.evIndex * s
        return if (Prefs.evIndex == 0) "EV 0" else String.format(java.util.Locale.US, "EV %+.1f", v)
    }

    fun setSurface(sp: Preview.SurfaceProvider?) = onMain { surfaceProvider = sp; preview?.setSurfaceProvider(sp) }

    /** Orientacja telefonu. W trakcie nagrywania film zachowuje orientację z chwili startu; nowa wejdzie przy następnym nagraniu. */
    fun setRotation(r: Int) = onMain {
        rotation = r
        uiRotation = r
        if (recording == null) videoRotation = r
        preview?.targetRotation = r
        if (recording == null) videoCapture?.targetRotation = r
    }

    fun setZoom(ratio: Float) {
        if (superOn) {
            userZoom = ratio.coerceIn(eMin, eMax)
            stepCz()
        } else camera?.cameraControl?.setZoomRatio(ratio)
    }
    /** Zakres zoomu dla pokrętła. W trybach SUPER – ograniczony do wartości, przy których stabilizacja ma zapas kadru. */
    fun zoomRange(): Pair<Float, Float> {
        if (superOn) return eMin to eMax
        val z = camera?.cameraInfo?.zoomState?.value ?: return 1f to 1f
        return z.minZoomRatio to z.maxZoomRatio
    }
    fun zoomRatio(): Float = if (superOn) userZoom else camera?.cameraInfo?.zoomState?.value?.zoomRatio ?: 1f

    private fun notifyChange() = onMain { onChange?.invoke(); Engine.changed() }

    // ---------------- nagrywanie ----------------
    private fun recDir(app: Context) = File(app.filesDir, "rec").apply { mkdirs() }

    @SuppressLint("MissingPermission")
    fun startRec(ctx: Context): Boolean {
        val vc = videoCapture ?: run {
            Notifier.toast(if (sleeping) "Kamera śpi – otwórz ekran aplikacji, żeby nagrywać" else "Kamera nie jest gotowa"); return false
        }
        if (recording != null) return false
        val app = ctx.applicationContext
        GpsClock.start(app)
        val dir = recDir(app)
        val free = try { dir.usableSpace } catch (_: Exception) { Long.MAX_VALUE }
        if (free < 300L * 1024 * 1024) {
            Notifier.toast("Za mało wolnego miejsca w telefonie, żeby nagrywać (zostało ${fmtBytes(free)})"); return false
        }
        if (free < 3L * 1024 * 1024 * 1024) Notifier.toast("Mało miejsca w telefonie: ${fmtBytes(free)}. Zapis nagrania potrzebuje chwilowo dwa razy tyle miejsca, ile zajmuje film.")
        val started = System.currentTimeMillis()
        val base = "rec_$started"
        val vFile = File(dir, "$base.mp4")
        val pw = PcmWriter(File(dir, "$base.pcm"), File(dir, "$base.meta"))
        videoRotation = rotation
        // dopisek do nazwy, ustawienia obrazu i zegar – potrzebne przy zapisie, także po odzyskaniu przerwanego nagrania
        val key = listOf(Prefs.quality, Prefs.aspect, Prefs.fps, if (superOn) Prefs.stabMode else "bez-" + Prefs.stabMode, videoRotation).joinToString("_")
        val ns0 = android.os.SystemClock.elapsedRealtimeNanos()
        try { File(dir, "$base.info").writeText(listOf(modeSuffix(Prefs.stabMode), key, GpsClock.utcMs(ns0), ns0, GpsClock.gps, stabLabel()).joinToString(";")) } catch (_: Exception) {}
        if (Prefs.stabLog && superOn && Prefs.stabMode.startsWith("super")) StabLog.start(File(dir, "$base.gyro.csv"), logHeader + "video_started_ms=$started")
        val sink: (ByteArray, Int, Int) -> Unit = { data, sr, ch -> pw.write(data, sr, ch) }
        FilmVoice.filmStarted(started)
        inUse.add(base); recFile = vFile
        lenses?.start(FrameMeta.last?.phys)
        Motion.setFast(true)
        FrameLog.start(File(dir, "$base.pts"))
        recStartNs = android.os.SystemClock.elapsedRealtimeNanos()
        stopAt = 0L
        try {
            recording = vc.output.prepareRecording(app, FileOutputOptions.Builder(vFile).build())
                .start(ContextCompat.getMainExecutor(app)) { ev ->
                    when (ev) {
                        is VideoRecordEvent.Start -> { recStartedAt = System.currentTimeMillis(); recStartNs = android.os.SystemClock.elapsedRealtimeNanos(); pw.activate(); notifyChange() }
                        is VideoRecordEvent.Finalize -> {
                            if (Engine.pcmSink === sink) Engine.pcmSink = null
                            FilmVoice.filmStopped(started)
                            pw.close()
                            val (lp, lc) = FrameLog.stop()
                            val lmS = LastMinute.startUtc
                            val recEndUtc = GpsClock.nowUtc()
                            val recBegUtc = GpsClock.utcMs(recStartNs)
                            // odliczanie dołączamy, gdy jego czas (od 4 min przed startem) zachodzi na nagranie
                            val lmUse = lmS != 0L && lmS - 240_000L <= recEndUtc && lmS + LastMinute.HOLD_MS >= recBegUtc
                            recTimes[base] = RecTime(lp, lc, recStartNs, videoDelayMs,
                                if (lmUse) LastMinute.pressedUtc else 0L, if (lmUse) lmS else 0L,
                                if (lmUse) LastMinute.syncs.toList() else emptyList(), stabLabel())
                            StabLog.stop()
                            recording = null; recFile = null
                            Motion.setFast(false)
                            if (superOn) { easing = true; stepCz() }
                            // aparat nie podał ani jednej klatki do filmu: następna próba ze zwykłym rozmiarem obrazu
                            if (ev.error == VideoRecordEvent.Finalize.ERROR_NO_VALID_DATA && engine?.bigUsed == true && System.currentTimeMillis() - recStartedAt > 2_000) { bigFailed = true; pendingRebind = true }
                            videoRotation = rotation
                            // orientacja mogła się zmienić w trakcie nagrania – następne nagranie ma mieć aktualną
                            try { videoCapture?.targetRotation = rotation } catch (_: Exception) {}
                            if (pendingRebind) { pendingRebind = false; rebind() }
                            scheduleSleep()
                            if (!uiVisible) GpsClock.stop()       // nagranie skończone przy zgaszonym ekranie: GPS nie jest już potrzebny
                            if (ev.hasError()) Log.w(TAG, "finalize error ${ev.error}", ev.cause)
                            if (vFile.exists() && vFile.length() > 0) {
                                saving.incrementAndGet()
                                Thread { try { save(app, base, started, recovered = false) } finally { saving.decrementAndGet(); inUse.remove(base); notifyChange() } }.start()
                            } else {
                                Notifier.toast("Nagranie nie powiodło się"); cleanup(dir, base); inUse.remove(base)
                            }
                            notifyChange()
                        }
                        else -> {}
                    }
                }
        } catch (e: Exception) {
            Log.e(TAG, "start", e); inUse.remove(base); pw.close(); FilmVoice.filmStopped(started); FrameLog.stop(); cleanup(dir, base); Motion.setFast(false)
            Notifier.toast("Nie udało się rozpocząć nagrywania: ${e.message}"); return false
        }
        Engine.pcmSink = sink
        if (superOn) onMain { easing = true; stepCz() }
        recStartedAt = System.currentTimeMillis()
        // sygnał startu nie może trafić do nagrania: przez pierwsze 0,8 s zapisujemy ciszę (czas nagrania się nie zmienia)
        pw.muteUntil = android.os.SystemClock.elapsedRealtime() + 800
        curPw = pw
        Notifier.recCue(true)
        notifyChange()
        return true
    }

    /** Przy wyprzedzeniu stabilizacji obraz w nagraniu jest opóźniony – zatrzymujemy chwilę później, żeby nic nie uciąć. */
    fun stopRec() {
        val r = recording ?: return
        // sygnał końca też nie trafia do nagrania: od teraz cisza do zatrzymania
        curPw?.muteFrom = android.os.SystemClock.elapsedRealtime() + 50
        curPw = null
        Notifier.recCue(false)
        val end = Runnable { unfollow(); stopAt = android.os.SystemClock.elapsedRealtime(); try { r.stop() } catch (_: Exception) {} }
        val d = videoDelayMs
        if (d > 0) mainHandler.postDelayed(end, d + 150L) else end.run()
    }

    private fun stabLabel() = if (Prefs.stabMode == "superh" && Prefs.stabHLock) "horizon" else Prefs.stabMode

    private fun cleanup(dir: File, base: String) {
        for (ext in listOf("mp4", "pcm", "meta", "info", "pts", "aac.tmp", "gyro.csv", "m16", "clean", "v16", "mix")) try { File(dir, "$base.$ext").delete() } catch (_: Exception) {}
    }

    /** Droga dźwięku przez mikrofon i koder AAC (ms) – o tyle dźwięk jest w pliku później, niż wynika z chwili odebrania próbek. */
    private const val MIC_MS = 50L
    /** Przesunięcie początku dźwięku względem pierwszej klatki filmu (ms): dźwięk zaczyna się zapisywać 0,1–0,2 s przed nią. */
    private fun soundShift(sound0: Long, frame0: Long): Long {
        if (sound0 <= 0L || frame0 <= 0L) return 0L
        val d = (sound0 - frame0) / 1_000_000L - MIC_MS
        return if (d in -3000L..3000L) d else 0L
    }

    /** Zapis nagrania w Galerii: wideo + dźwięk. Pliki robocze znikają dopiero po udanym zapisie. Wywoływać z wątku w tle. */
    private fun save(app: Context, base: String, started: Long, recovered: Boolean, dir: File = recDir(app)) {
        val vFile = File(dir, "$base.mp4"); val pcm = File(dir, "$base.pcm"); val meta = File(dir, "$base.meta")
        var sr = 0; var ch = 1; var sound0 = 0L
        try { meta.readText().trim().split(",").let { sr = it[0].toInt(); ch = it[1].toInt(); sound0 = it.getOrNull(2)?.toLongOrNull() ?: 0L } } catch (_: Exception) {}
        val info = try { File(dir, "$base.info").readText().trim().split(";") } catch (_: Exception) { emptyList() }
        val suffix = info.getOrElse(0) { "" }; val key = info.getOrElse(1) { "" }
        val fileName = Muxer.fileName(started, suffix)
        val hm = java.text.SimpleDateFormat("dd.MM HH:mm", java.util.Locale.US).format(java.util.Date(started))
        var audioMissing = false
        // czas pierwszej klatki (GPS) i JSON – trafiają do pliku MP4 i obok niego
        var rt = recTimes.remove(base)
        var film: Rescue.Film? = null
        if (Muxer.isPlayable(vFile)) {
            if (rt != null) try {
                val (pts, dur, n) = RecTime.filePts(vFile)
                rt.build(fileName, pts, dur, n)
            } catch (e: Throwable) { Log.w(TAG, "time meta", e) }
        } else {
            // nagranie przerwane w trakcie (zamknięta aplikacja, wyłączony telefon): klatki są w pliku, brakuje ich spisu
            if (key.isNotEmpty() && !Rescue.hasPattern(app, key)) {
                Notifier.toast("Przerwane nagranie z $hm odzyskam po kolejnym filmie z tymi samymi ustawieniami"); return
            }
            film = try { if (key.isEmpty()) null else Rescue.open(app, vFile, key, File(dir, "$base.pts")) } catch (e: Throwable) { Log.e(TAG, "rescue", e); null }
            if (film == null) {
                cleanup(dir, base); Notifier.toast("Przerwanego nagrania z $hm nie udało się odzyskać"); return
            }
            val f = film; val utc0 = info.getOrNull(2)?.toLongOrNull(); val ns0 = info.getOrNull(3)?.toLongOrNull()
            if (utc0 != null && ns0 != null && f.logCap.isNotEmpty()) {
                rt = RecTime(f.logPts, f.logCap, ns0, 0, 0L, 0L, emptyList(), info.getOrElse(5) { "" })
                rt.build(fileName, f.pts, f.durUs, f.frames.size, f.skip, { c -> utc0 + (c - ns0) / 1_000_000L }, info.getOrNull(4) == "true")
            }
        }
        val tm = rt
        val stamp: ((java.io.FileDescriptor) -> Unit)? = if (tm != null && tm.firstUtc > 0 && Prefs.mp4Meta) { fd -> Mp4Stamp.apply(fd, tm.firstUtc, tm.json) } else null
        // wiatr wycisza się przed zapisem w Galerii; bez modelu albo przy błędzie film dostaje oryginał
        val wind = Prefs.filmWind; val m16 = File(dir, "$base.m16"); val clean = FilmSound.forFilm(pcm, sr, ch, m16, File(dir, "$base.clean"), wind)
        val v16 = File(dir, "$base.v16")
        if (recovered) FilmVoice.load() else FilmVoice.await(started, 8_000)
        val vo = FilmSound.voices(started, pcm, sr, ch, sound0, m16, v16)
        val track = FilmSound.withVoices(clean ?: pcm, sr, ch, v16, File(dir, "$base.mix"))
        val offMs = soundShift(sound0, tm?.firstCap ?: 0L) + Prefs.audioOffsetMs
        val uri: Uri? = try {
            // Pierwsza klatka filmu to zawsze pierwsza klatka po starcie – także przy wyprzedzeniu stabilizacji (film czeka wtedy na wypełnienie
            // bufora), więc dźwięku nie wolno przesuwać o to opóźnienie.
            Muxer.mux(app, vFile, track, sr, ch, offMs, started, suffix, stamp, film)
        } catch (e: Throwable) {
            Log.e(TAG, "mux", e)
            try {
                (if (film != null) Muxer.mux(app, vFile, pcm, 0, 1, 0L, started, suffix, stamp, film) else Muxer.saveVideoOnly(app, vFile, started, suffix, stamp)).also { audioMissing = true }
            } catch (e2: Throwable) { Log.e(TAG, "copy", e2); null }
        }
        val json = rt?.json
        if (uri != null && json != null) try {
            val tmp = File(dir, "$base.time.json"); tmp.writeText(json)
            VoiceNote.saveFile(app, fileName.removeSuffix(".mp4") + ".json", "application/json", tmp, audio = false, sub = "Czas nagrań")
            tmp.delete()
        } catch (e: Throwable) { Log.w(TAG, "json", e) }
        when {
            uri != null -> {
                val log = File(dir, "$base.gyro.csv")
                if (log.exists() && log.length() > 0) try {
                    val name = "trening_" + java.text.SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", java.util.Locale.US).format(java.util.Date(started)) + suffix + "_dane.csv"
                    if (VoiceNote.saveFile(app, name, "text/csv", log, audio = false, sub = "Kalibracja") != null)
                        Notifier.toast("Dane kalibracji: Dokumenty/TrenerNaWodzie/Kalibracja")
                } catch (e: Throwable) { Log.w(TAG, "log export", e) }
                if (film == null && key.isNotEmpty()) Rescue.remember(app, key, vFile, tm?.first ?: 0)
                if (!audioMissing) FilmSound.keep(started, pcm, sr, ch, m16, offMs, suffix, if (clean != null) wind else Wind.NONE, uri, tm?.firstUtc ?: 0L, json, sound0, v16, vo)
                cleanup(dir, base)
                lastUri = uri
                Notifier.toast(when {
                    audioMissing -> "Nie udało się dołączyć dźwięku – zapisano samo wideo"
                    film != null -> "Odzyskano przerwane nagranie z $hm – jest w Galerii"
                    recovered -> "Odzyskano nagranie z poprzedniej sesji – jest w Galerii"
                    clean == null && wind != Wind.NONE && sr > 0 -> "Zapisano w Galerii, ale bez wyciszania wiatru. Wyciszysz go w Ustawienia → Dźwięk nagrań."
                    FilmVoice.waiting(started).isNotEmpty() -> "Zapisano w Galerii. Głos dołączy po powrocie zasięgu: " + FilmVoice.waiting(started).joinToString(", ")
                    else -> "Zapisano w Galerii (Filmy/TrenerNaWodzie)"
                })
                // jest już opis obrazu dla tych ustawień – można odzyskać przerwane nagranie, które na niego czekało
                if (film == null && key.isNotEmpty()) mainHandler.post { recover(app, key) }
            }
            else -> Notifier.toast("Nie udało się zapisać nagrania w Galerii (brak miejsca?). Film jest bezpieczny w aplikacji – zwolnij miejsce i uruchom ją ponownie, a zapis zostanie dokończony.")
        }
    }

    /** Przy starcie aplikacji: dokańcza zapis nagrań, które zostały w plikach roboczych (przerwany zapis, brak miejsca). */
    fun recover(app: Context, only: String? = null) {
        val dirs = listOf(recDir(app), app.cacheDir)   // cacheDir: nagrania z wersji ≤ 1.5.0
        val jobs = ArrayList<Pair<File, String>>()
        for (d in dirs) {
            val files = d.listFiles() ?: continue
            for (f in files) {
                val n = f.name
                if (!n.startsWith("rec_")) continue
                val base = n.substringBefore('.')
                if (base in inUse) continue
                if (only != null && try { File(d, "$base.info").readText().split(";").getOrNull(1) } catch (_: Exception) { null } != only) continue
                if (n.endsWith(".mp4")) jobs.add(d to base)
                else if (!File(d, "$base.mp4").exists()) try { f.delete() } catch (_: Exception) {}   // osierocony dźwięk bez wideo
            }
        }
        if (jobs.isEmpty()) return
        jobs.forEach { inUse.add(it.second) }
        saving.incrementAndGet()
        Thread {
            try {
                for ((d, base) in jobs) {
                    val started = base.removePrefix("rec_").toLongOrNull() ?: System.currentTimeMillis()
                    try { save(app, base, started, recovered = true, dir = d) } catch (e: Throwable) { Log.e(TAG, "recover", e) }
                    inUse.remove(base)
                }
            } finally { saving.decrementAndGet(); notifyChange() }
        }.start()
    }

    /** Zapis surowego dźwięku (PCM 16 bit) z mikrofonu rozmowy; częstotliwość, liczba kanałów i chwila pierwszej próbki trafiają do pliku .meta. */
    class PcmWriter(val file: File, private val meta: File) {
        private val out = BufferedOutputStream(FileOutputStream(file), 1 shl 16)
        @Volatile private var active = false
        @Volatile private var closed = false
        @Volatile var sampleRate = 0; private set
        @Volatile var channels = 1; private set
        fun activate() { active = true }
        @Volatile var muteUntil = 0L
        @Volatile var muteFrom = Long.MAX_VALUE
        private var zeros = ByteArray(0)
        @Synchronized fun write(data: ByteArray, sr: Int, ch: Int) {
            if (!active || closed) return
            val now = android.os.SystemClock.elapsedRealtime()
            if (now < muteUntil || now >= muteFrom) {
                if (zeros.size < data.size) zeros = ByteArray(data.size)
                return writeRaw(zeros, data.size, sr, ch)
            }
            writeRaw(data, data.size, sr, ch)
        }
        private fun writeRaw(data: ByteArray, len: Int, sr: Int, ch: Int) {
            if (sampleRate == 0) {
                sampleRate = sr; channels = ch
                // próbki przychodzą po nagraniu całej porcji, więc jej początek jest o jej długość wcześniej
                val t0 = android.os.SystemClock.elapsedRealtimeNanos() - len / (2L * ch) * 1_000_000_000L / sr
                try { meta.writeText("$sr,$ch,$t0") } catch (_: Exception) {}
            }
            if (sr != sampleRate || ch != channels) return
            try { out.write(data, 0, len) } catch (_: Exception) {}
        }
        @Synchronized fun close() { if (closed) return; closed = true; try { out.flush(); out.close() } catch (_: Exception) {} }
    }
}
