package pl.trener.nawodzie

import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLES30
import android.opengl.GLUtils
import android.opengl.Matrix
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Surface
import androidx.camera.core.CameraEffect
import androidx.camera.core.SurfaceOutput
import androidx.camera.core.SurfaceProcessor
import androidx.camera.core.SurfaceRequest
import androidx.core.util.Consumer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.Locale
import java.util.concurrent.Executor
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign
import kotlin.math.sqrt

/*
 * Stabilizacja obrazu liczona przez aplikację (tryby SUPER, SUPER+H i HORYZONT). Matematyka toru kamery jest w StabPath.kt.
 *
 *  - [Motion]: orientacja telefonu z żyroskopu (do 500 Hz); pion z długiej średniej przyspieszeń.
 *  - [FrameMeta]: dla każdej klatki czas naświetlania, czas odczytu matrycy, rzeczywisty zoom i obiektyw (z aparatu).
 *  - [StabEngine]: przetwarzanie w OpenGL (jeden wątek dla podglądu i nagrania) – wirtualna kamera z dużym zapasem kadru,
 *    obrót 3D osobno dla 9 pasów klatki (korekta „galaretki”), nagranie z wyprzedzeniem, podgląd w trakcie nagrania z tego samego obrazu.
 *  - trzymanie zawodnika w kadrze: silnik przygotowuje małe wycinki obrazu, a szuka w nich osobny wątek (Follow.kt).
 *  - [StabLog]: opcjonalny zapis danych do kalibracji.
 */

// ======================================================================================
// Orientacja telefonu (wspólna dla podglądu i nagrania)
// ======================================================================================
object Motion : SensorEventListener {
    private const val N = 4096                 // kilka sekund historii także przy 500 Hz
    private const val TAG = "Motion"
    private val lock = Any()
    private var users = 0
    private var thread: HandlerThread? = null
    private var sm: SensorManager? = null
    private val att = Attitude()

    private val hTs = LongArray(N); private val hQ = Array(N) { DoubleArray(4) }
    private val hW = Array(N) { DoubleArray(3) }  // prędkość kątowa w chwili próbki
    // rzeczywista częstotliwość żyroskopu (do zapisu danych)
    @Volatile var gyroHz = 0.0; private set
    private var rateN = 0; private var rateT0 = 0L
    private var head = 0; private var count = 0

    fun acquire(ctx: Context) {
        synchronized(lock) {
            users++
            if (users > 1) return
            count = 0; head = 0; att.reset()
            val t = HandlerThread("motion").apply { start() }; thread = t
            val m = ctx.applicationContext.getSystemService(SensorManager::class.java); sm = m
            val h = Handler(t.looper)
            try { m.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { m.registerListener(this, it, 10_000, h) } } catch (e: Exception) { Log.e(TAG, "acc", e) }
            // w czasie nagrywania najwyższa częstotliwość żyroskopu (uprawnienie HIGH_SAMPLING_RATE_SENSORS), poza nim 50 Hz
            try { m.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let { m.registerListener(this, it, gyroDelay(), h) } } catch (e: Exception) { Log.e(TAG, "gyro", e) }
        }
    }

    @Volatile private var fast = false
    private fun gyroDelay() = if (fast) SensorManager.SENSOR_DELAY_FASTEST else 20_000
    /** Pełna częstotliwość żyroskopu tylko w czasie nagrywania; poprawka pionu wchodzi wtedy tak wolno, że nie widać jej w obrazie. */
    fun setFast(on: Boolean) {
        synchronized(lock) {
            if (fast == on) return
            fast = on
            att.hold = on
            val m = sm ?: return; val t = thread ?: return
            try {
                val g = m.getDefaultSensor(Sensor.TYPE_GYROSCOPE) ?: return
                m.unregisterListener(this, g)
                m.registerListener(this, g, gyroDelay(), Handler(t.looper))
                rateN = 0
            } catch (e: Exception) { Log.e(TAG, "gyro rate", e) }
        }
    }

    fun release() {
        synchronized(lock) {
            users--
            if (users > 0) return
            users = 0
            try { sm?.unregisterListener(this) } catch (_: Exception) {}
            thread?.quitSafely(); thread = null; sm = null; att.reset()
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    override fun onSensorChanged(e: SensorEvent) {
        synchronized(lock) {
            if (StabLog.active) StabLog.line((if (e.sensor.type == Sensor.TYPE_ACCELEROMETER) "a," else "g,") + "${e.timestamp},${e.values[0]},${e.values[1]},${e.values[2]}\n")
            val x = e.values[0].toDouble(); val y = e.values[1].toDouble(); val z = e.values[2].toDouble()
            if (e.sensor.type == Sensor.TYPE_ACCELEROMETER) { att.acc(e.timestamp, x, y, z); return }
            if (e.sensor.type != Sensor.TYPE_GYROSCOPE) return
            val ts = e.timestamp
            if (rateN == 0) rateT0 = ts
            if (++rateN >= 200) { if (ts > rateT0) gyroHz = (rateN - 1) * 1e9 / (ts - rateT0); rateN = 0 }
            if (!att.gyro(ts, x, y, z)) return
            hTs[head] = ts
            for (i in 0..3) hQ[head][i] = att.q[i]
            for (i in 0..2) hW[head][i] = att.w[i]
            head = (head + 1) % N; if (count < N) count++
        }
    }

    /** Orientacja w chwili [ts] (czas czujników). Zwraca false, gdy brak danych. */
    fun at(ts: Long, outQ: DoubleArray): Boolean {
        synchronized(lock) {
            if (count == 0) return false
            val first = (head - count + N) % N
            // ostatnia próbka nie późniejsza niż ts
            var lo = 0; var hi = count - 1
            if (ts <= hTs[first]) { copy(first, outQ); return true }
            if (ts >= hTs[(first + hi) % N]) { copy((first + hi) % N, outQ); return true }
            while (hi - lo > 1) { val m = (lo + hi) / 2; if (hTs[(first + m) % N] <= ts) lo = m else hi = m }
            val j = (first + lo) % N; val i = (first + lo + 1) % N
            // między próbkami: prędkość zmienia się liniowo → kąt rośnie kwadratowo (dokładniej niż prosta interpolacja)
            val tau = (ts - hTs[j]) / 1e9; val dsp = (hTs[i] - hTs[j]) / 1e9
            val wa = hW[j]; val wb = hW[i]
            val c2 = if (dsp > 0) tau * tau / (2 * dsp) else 0.0
            val r = qMul(hQ[j], qExp(wa[0] * tau + (wb[0] - wa[0]) * c2, wa[1] * tau + (wb[1] - wa[1]) * c2, wa[2] * tau + (wb[2] - wa[2]) * c2))
            qNorm(r)
            for (c in 0..3) outQ[c] = r[c]
            return true
        }
    }

    /** Czy historia sięga chwili [ts]. */
    fun has(ts: Long): Boolean = synchronized(lock) { count > 0 && ts >= hTs[(head - count + N) % N] }

    /** Średnia wysokość, na którą telefon patrzył tuż przed chwilą [ts] (rad) – od niej zaczyna się stała wysokość horyzontu. */
    fun meanElev(ts: Long): Double? {
        val q = DoubleArray(4); var s = 0.0; var w = 0.0
        for (k in 0..30) {
            val t = ts - k * 50_000_000L
            synchronized(lock) { if (count == 0 || t < hTs[(head - count + N) % N]) return if (w > 0) s / w else null }
            if (!at(t, q)) break
            val a = k * 0.05 / 0.7; val g = exp(-0.5 * a * a)
            s += g * elevOf(qToM(q)); w += g
        }
        return if (w > 0) s / w else null
    }

    private fun copy(i: Int, outQ: DoubleArray) { for (c in 0..3) outQ[c] = hQ[i][c] }
}

/** Macierz: układ telefonu → układ obrazu z matrycy (x w prawo, y w dół, z w głąb sceny). */
private fun deviceToBuf(sensorRotation: Int): DoubleArray {
    val k = ((((sensorRotation % 360) + 360) % 360) / 90)
    fun f(d: DoubleArray): DoubleArray {
        var x = d[0]; var y = -d[1]; val z = -d[2]          // obraz „pionowy” (jak na ekranie w pozycji naturalnej)
        repeat(k) { val nx = y; val ny = -x; x = nx; y = ny }   // cofnięcie obrotu matrycy
        return doubleArrayOf(x, y, z)
    }
    val c0 = f(doubleArrayOf(1.0, 0.0, 0.0)); val c1 = f(doubleArrayOf(0.0, 1.0, 0.0)); val c2 = f(doubleArrayOf(0.0, 0.0, 1.0))
    return doubleArrayOf(c0[0], c1[0], c2[0], c0[1], c1[1], c2[1], c0[2], c1[2], c2[2])
}

// ======================================================================================
// Dane klatek z aparatu: czas naświetlania, czas odczytu matrycy, zoom (z CaptureResult)
// ======================================================================================
object FrameMeta {
    private const val N = 64
    private val lock = Any()
    private val ts = LongArray(N); private val exp = LongArray(N); private val skew = LongArray(N)
    private val zoom = FloatArray(N); private val phys = arrayOfNulls<String>(N)
    private var head = 0
    /** [exact] – dane dokładnie tej klatki (a nie ostatnie znane). */
    class M(val exp: Long, val skew: Long, val zoom: Float, val phys: String?, val exact: Boolean)
    @Volatile var last: M? = null; private set

    val callback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
            val t = res.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
            val e = res.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
            val k = res.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW) ?: 0L
            val z = if (Build.VERSION.SDK_INT >= 30) (res.get(CaptureResult.CONTROL_ZOOM_RATIO) ?: 0f) else 0f
            val p = if (Build.VERSION.SDK_INT >= 29) res.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID) else null
            synchronized(lock) { ts[head] = t; exp[head] = e; skew[head] = k; zoom[head] = z; phys[head] = p; head = (head + 1) % N }
            last = M(e, k, z, p, false)
        }
    }

    /** Dane klatki o danym czasie (dokładnie tej samej); gdy jeszcze nie dotarły – ostatnie znane. */
    fun find(t: Long): M? {
        synchronized(lock) {
            var best = -1; var bd = 1_500_000L
            for (i in 0 until N) { if (ts[i] == 0L) continue; val d = abs(ts[i] - t); if (d < bd) { bd = d; best = i } }
            if (best >= 0) return M(exp[best], skew[best], zoom[best], phys[best], true)
        }
        return last
    }
}

// ======================================================================================
// Zapis danych kalibracji (opcjonalny): żyroskop, akcelerometr i czasy klatek
// ======================================================================================
object StabLog {
    private val lock = Any()
    private var w: java.io.Writer? = null
    @Volatile var active = false; private set
    @Volatile var session = 0; private set

    fun start(f: java.io.File, header: List<String>) {
        synchronized(lock) {
            close()
            try {
                val o = java.io.BufferedWriter(java.io.FileWriter(f), 1 shl 16)
                header.forEach { o.write("# $it\n") }
                o.write("# g,t_ns,wx,wy,wz (rad/s) | a,t_ns,ax,ay,az (m/s2) | f,src_ts,out_pts,exp_ns,skew_ns,zoom,user_zoom,crop,phys\n")
                w = o; session++; active = true
            } catch (e: Exception) { Log.w("StabLog", "start", e) }
        }
    }
    fun line(s: String) { if (!active) return; synchronized(lock) { try { w?.write(s) } catch (_: Exception) {} } }
    fun stop() { synchronized(lock) { close() } }
    private fun close() { active = false; try { w?.flush(); w?.close() } catch (_: Exception) {}; w = null }
}

// ======================================================================================
// Efekt CameraX
// ======================================================================================
class StabEffect(targets: Int, val port: StabEngine.Port) :
    CameraEffect(targets, port.executor, port,
        Consumer<Throwable> { t -> Log.e("StabEffect", "error", t); Notifier.toast("Stabilizacja: błąd (${t.message})") })

/**
 * Stabilizacja SUPER (odpowiednik Super Steady): wirtualna kamera wycinająca kadr z dużym zapasem,
 * obrót 3D liczony z żyroskopu osobno dla 9 pasów klatki (korekta odczytu matrycy linia po linii),
 * tor kamery wygładzany z wyprzedzeniem (nagranie opóźnione o ok. 0,3–0,5 s, podgląd bez opóźnienia).
 *
 * Podgląd i nagranie mają osobne strumienie z aparatu ([Port]), ale wspólny wątek i kontekst OpenGL: w trakcie nagrania ekran
 * rysowany jest z większego obrazu przeznaczonego do filmu, więc przy dużym zoomie pozostaje ostry.
 *
 * [fMain] – ogniskowa obiektywu głównego / dłuższy bok kadru (zoom 1×),
 * [lensR] – ogniskowa używanego aparatu względem głównego (1 dla aparatu logicznego, ok. 0,6 dla osobnego szerokiego),
 * [bigSizes] – rozmiary obrazu, o które można poprosić aparat zamiast rozmiaru filmu (puste = zawsze rozmiar filmu),
 * [fps] – ustawiona liczba klatek na sekundę (0 = automatyczna).
 */
class StabEngine(ctx: Context, mode: String, sensorRotation: Int, private val fMain: Double, private val lensR: Double,
                 private val lenses: Lenses, private val bigSizes: List<Size>, private val fps: Int) {
    companion object {
        private const val TAG = "StabEngine"
        private const val NB = 9
        private const val GRID = 40                 // siatka przekształcenia: 40 × 40 pól
        private const val SCREEN_FC = 0.8           // Hz – podgląd reaguje na prowadzenie telefonu szybciej niż film
        private fun fb(a: FloatArray): FloatBuffer =
            ByteBuffer.allocateDirect(a.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(a); position(0) }
        private val QUAD = fb(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
        private val QUAD_TEX = fb(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))
        private val I4 = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
        private val I3D = doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0)

        // przekształcenie liczone w wierzchołkach gęstej siatki – między nimi obraz zmienia się praktycznie liniowo
        private const val VS_WARP = """
attribute vec2 aC;
uniform mat4 uPre;
uniform mat4 uPost;
uniform mat3 uH[9];
uniform float uRs;
uniform vec3 uRv;
varying vec2 vQ;
varying vec2 vT;
vec2 pr(mat3 h, vec3 c) { vec3 v = h * c; return v.xy / v.z; }
void main() {
    gl_Position = vec4(aC * 2.0 - 1.0, 0.0, 1.0);
    vec3 c = vec3((uPre * vec4(aC, 0.0, 1.0)).xy, 1.0);
    vec2 q = pr(uH[4], c);
    if (uRs != 0.0) {
        float x = clamp(dot(vec3(q, 1.0), uRv), 0.0, 1.0) * 8.0;
        vec2 r = q;
        for (int k = 0; k < 8; k++) {
            float a = x - float(k);
            if (a >= 0.0 && a <= 1.0) { r = mix(pr(uH[k], c), pr(uH[k + 1], c), a); }
        }
        q = r;
    }
    vQ = q;
    vT = (uPost * vec4(q, 0.0, 1.0)).xy;
}"""
        private const val PREC = """
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
"""
        // uMode: 0 – zwykłe próbkowanie, 1 – pomniejszanie (średnia z 4 punktów), 2 – powiększanie (Catmull-Rom, ostrzej niż liniowo)
        private const val FS_PICK = """
varying vec2 vQ;
varying vec2 vT;
uniform vec2 uSz;
uniform vec2 uDx;
uniform vec2 uDy;
uniform float uMode;
T pick(vec2 t) {
    if (uMode < 0.5) return tap(t);
    if (uMode < 1.5) {
        vec2 a = (uDx + uDy) * 0.25;
        vec2 b = (uDx - uDy) * 0.25;
        return (tap(t + a) + tap(t - a) + tap(t + b) + tap(t - b)) * 0.25;
    }
    vec2 s = t * uSz;
    vec2 b0 = floor(s - 0.5) + 0.5;
    vec2 f = s - b0;
    vec2 w0 = f * (-0.5 + f * (1.0 - 0.5 * f));
    vec2 w1 = 1.0 + f * f * (-2.5 + 1.5 * f);
    vec2 w2 = f * (0.5 + f * (2.0 - 1.5 * f));
    vec2 w3 = f * f * (-0.5 + 0.5 * f);
    vec2 w12 = w1 + w2;
    vec2 p0 = (b0 - 1.0) / uSz;
    vec2 p3 = (b0 + 2.0) / uSz;
    vec2 pm = (b0 + w2 / w12) / uSz;
    float a = w12.x * w0.y;
    float b = w0.x * w12.y;
    float c = w12.x * w12.y;
    float d = w3.x * w12.y;
    float e = w12.x * w3.y;
    return (tap(vec2(pm.x, p0.y)) * a + tap(vec2(p0.x, pm.y)) * b + tap(pm) * c + tap(vec2(p3.x, pm.y)) * d + tap(vec2(pm.x, p3.y)) * e) / (a + b + c + d + e);
}
void main() {
    float inb = step(-0.002, vQ.x) * step(vQ.x, 1.002) * step(-0.002, vQ.y) * step(vQ.y, 1.002);
    gl_FragColor = vec4(rgb(vT) * inb, 1.0);
}"""
        private const val RGB = "#define T vec3\nvec3 tap(vec2 t) { return texture2D(sTex, t).rgb; }\nvec3 pick(vec2 t);\nvec3 rgb(vec2 t) { return pick(t); }"
        private const val FS_OES = "#extension GL_OES_EGL_image_external : require\n$PREC\nuniform samplerExternalOES sTex;\n$RGB\n$FS_PICK"
        private const val FS_2D = "$PREC\nuniform sampler2D sTex;\n$RGB\n$FS_PICK"
        // bufor oszczędny: jasność w pełnej rozdzielczości, kolor w połowie (tak jak w obrazie z aparatu) – 1,5 bajta na piksel zamiast 4
        private const val FS_YC = """$PREC
uniform sampler2D sTex;
uniform sampler2D sCol;
#define T float
float tap(vec2 t) { return texture2D(sTex, t).r; }
float pick(vec2 t);
vec3 rgb(vec2 t) {
    float y = pick(t);
    vec2 c = texture2D(sCol, t).rg - 0.50196;
    return vec3(y + 1.5748 * c.y, y - 0.1873 * c.x - 0.4681 * c.y, y + 1.8556 * c.x);
}
$FS_PICK"""
        // wycinek do śledzenia zawodnika: jasność i kolor wprost (zakres jak w filmie), poza obrazem powtórzony brzeg
        private val FS_LOOK = FS_YC.replace("vec3(y + 1.5748 * c.y, y - 0.1873 * c.x - 0.4681 * c.y, y + 1.8556 * c.x)", "vec3(0.0627 + 0.8588 * y, 0.50196 + 0.8784 * c)").replace(" * inb", "")
        private const val VS_COPY = """
attribute vec4 aPosition;
attribute vec4 aTexCoord;
uniform mat4 uPost;
varying vec2 vT;
void main() { gl_Position = aPosition; vT = (uPost * aTexCoord).xy; }"""
        private const val COPY = "#extension GL_OES_EGL_image_external : require\n$PREC\nuniform samplerExternalOES sTex;\nvarying vec2 vT;\n"
        private const val FS_COPY = "$COPY void main() { gl_FragColor = texture2D(sTex, vT); }"
        private const val FS_COPY_Y = "$COPY void main() { gl_FragColor = vec4(dot(texture2D(sTex, vT).rgb, vec3(0.2126, 0.7152, 0.0722)), 0.0, 0.0, 1.0); }"
        private const val FS_COPY_C = "$COPY void main() { vec3 c = texture2D(sTex, vT).rgb; float y = dot(c, vec3(0.2126, 0.7152, 0.0722)); gl_FragColor = vec4((c.b - y) / 1.8556 + 0.50196, (c.r - y) / 1.5748 + 0.50196, 0.0, 1.0); }"
        private const val VS_TXT = """
attribute vec4 aPosition;
attribute vec2 aTexCoord;
varying vec2 vT;
void main() { gl_Position = aPosition; vT = aTexCoord; }"""
        private const val FS_TXT = """
precision mediump float;
uniform sampler2D sTex;
varying vec2 vT;
void main() { gl_FragColor = texture2D(sTex, vT); }"""
    }

    private val app = ctx.applicationContext
    private val thread = HandlerThread("stab-gl").apply { start() }
    private val handler = Handler(thread.looper)
    // Po zamknięciu silnika jego wątek już nie działa, a aparat oddaje obraz dopiero po chwili – sprzątanie wykonuje się wtedy od razu,
    // na wątku CameraX. Bez tego po każdej zmianie trybu zostawałoby w pamięci ok. 100 MB klatek z aparatu.
    private val executor = Executor { if (!handler.post(it)) it.run() }

    private val horizon = mode == "superh"
    private val hLock = horizon && Prefs.stabHLock             // stała wysokość horyzontu
    // tryb OIS: bez korekty, tylko zoom cyfrowy powyżej zakresu aparatu (do 20×) i napis z datą
    private val pass = mode == "off"
    private val sensorRot = sensorRotation
    private val rawCal = Prefs.stabRawCal                      // kalibracja: nagranie bez korekty (ten sam obiektyw i kadr)
    private val sigma = Prefs.stabSmooth                       // siła wygładzania toru
    // Przesunięcie czasu obrazu względem żyroskopu (Galaxy S24 FE): nagrania kalibracyjne i z wody z 20.11 dają 1,3–2,5 ms → +2,0 ms.
    // Poprawki ogniskowej dla poszczególnych obiektywów są w danych obiektywów (CamRec.readLenses).
    private val offsetNs = Prefs.stabTimeMs * 1_000_000L + (if (Build.MODEL.startsWith("SM-S721")) 2_000_000L else 0L)
    private val rsDir = Prefs.stabRs
    private val invert = Prefs.stabInvert

    /** Dłuższy bok obrazu z aparatu przeznaczonego do filmu (px); 0 – jeszcze nieznany. */
    @Volatile var streamLong = 0; private set
    /** Aparat dostał prośbę o obraz większy niż film. */
    @Volatile var bigUsed = false; private set
    /** Chwila ostatniej klatki z aparatu (elapsedRealtime, ms); 0 – jeszcze żadnej. */
    @Volatile var lastFrameMs = 0L; private set
    /** Karta graficzna odmówiła – trzeba wrócić do zwykłego obrazu z aparatu. */
    @Volatile var failed = false; private set

    // ---- GL ----
    private class Prog(val id: Int) {
        fun u(n: String) = GLES20.glGetUniformLocation(id, n)
        val aC = GLES20.glGetAttribLocation(id, "aC")
        val uPre = u("uPre"); val uPost = u("uPost"); val uH = u("uH"); val uRs = u("uRs"); val uRv = u("uRv")
        val uSz = u("uSz"); val uDx = u("uDx"); val uDy = u("uDy"); val uMode = u("uMode"); val sTex = u("sTex"); val sCol = u("sCol")
    }
    private class Copy(val id: Int) {
        val pos = GLES20.glGetAttribLocation(id, "aPosition"); val tex = GLES20.glGetAttribLocation(id, "aTexCoord")
        val post = GLES20.glGetUniformLocation(id, "uPost")
    }
    private var dpy: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var ctxEgl: EGLContext = EGL14.EGL_NO_CONTEXT
    private var cfg: EGLConfig? = null
    private var pbuf: EGLSurface = EGL14.EGL_NO_SURFACE
    private var es3 = false
    private var progOes: Prog? = null; private var prog2d: Prog? = null; private var progYc: Prog? = null
    private var copyRgb: Copy? = null; private var copyY: Copy? = null; private var copyC: Copy? = null
    private var progTxt = 0; private var txtPos = 0; private var txtTex = 0
    private val gridBuf = IntArray(2); private var gridN = 0
    private var released = false

    /** Skąd rysowany jest obraz: [kind] 0 – prosto z aparatu, 1 – bufor RGB, 2 – bufor jasność + kolor. */
    private class Src(val kind: Int, val tex: Int, val col: Int, val post: FloatArray, val w: Int, val h: Int)
    internal class Out(val es: EGLSurface) { val outM = FloatArray(16); val pre = FloatArray(16); var lastPts = 0L }

    // =========================================================================
    // Strumienie CameraX
    // =========================================================================
    /** Obraz z aparatu i jego odbiorcy (ekran, film) dla jednego efektu CameraX. */
    inner class Port(targets: Int) : SurfaceProcessor {
        val executor: Executor = this@StabEngine.executor
        internal val video = targets and CameraEffect.VIDEO_CAPTURE != 0
        internal val screen = targets and CameraEffect.PREVIEW != 0
        internal var texOes = 0
        internal var st: SurfaceTexture? = null
        internal var inW = 1920; internal var inH = 1080
        // Układ obrazu wejściowego. Macierz SurfaceTexture może już zawierać obrót matrycy (wtedy obraz jest „pionowy”
        // jak telefon w pozycji naturalnej) – wykrywamy to z macierzy przy pierwszej klatce.
        internal var swap = false; internal var geoInit = false
        internal var imgW = 1440; internal var imgH = 1080
        internal var b = deviceToBuf(sensorRot); internal var bT = mT(b)
        internal val stM = FloatArray(16); internal val stInv = FloatArray(16)
        internal val outputs = LinkedHashMap<SurfaceOutput, Out>()
        private val waiting = HashSet<SurfaceOutput>()

        override fun onInputSurface(request: SurfaceRequest) {
            if (released) { request.willNotProvideSurface(); return }
            val asked = request.resolution
            val size = if (video && !screen) bigFor(asked) else asked
            inW = size.width; inH = size.height; geoInit = false
            if (video) { dropRing(); ringTried = false; streamLong = max(inW, inH); bigUsed = size != asked }
            val tex = SurfaceTexture(texOes)
            tex.setDefaultBufferSize(size.width, size.height)
            val surface = Surface(tex)
            tex.setOnFrameAvailableListener({ onFrame(this) }, handler)
            st = tex
            request.provideSurface(surface, executor) { surface.release(); tex.release(); if (st === tex) st = null }
        }

        override fun onOutputSurface(out: SurfaceOutput) {
            if (released) { out.close(); return }
            waiting.add(out)
            val surface = out.getSurface(executor) { ev ->
                if (ev.eventCode == SurfaceOutput.Event.EVENT_REQUEST_CLOSE) {
                    waiting.remove(out)
                    outputs.remove(out)?.let { if (!released) { EGL14.eglMakeCurrent(dpy, pbuf, pbuf, ctxEgl); EGL14.eglDestroySurface(dpy, it.es) } }
                    out.close()
                }
            }
            attach(out, surface, 10)
        }

        /** Podłącza wyjście (ekran albo koder filmu). Gdy trzyma je jeszcze poprzedni silnik, próbuje ponownie co 50 ms. */
        private fun attach(out: SurfaceOutput, surface: Surface, tries: Int) {
            if (released || out !in waiting) return
            val es = try { EGL14.eglCreateWindowSurface(dpy, cfg, surface, intArrayOf(EGL14.EGL_NONE), 0) } catch (e: Exception) { Log.w(TAG, "window", e); null }   // ekran zdążył zniknąć
            if (es == null || es == EGL14.EGL_NO_SURFACE) {
                val err = EGL14.eglGetError()
                if (tries > 0) handler.postDelayed({ attach(out, surface, tries - 1) }, 50) else Log.e(TAG, "eglCreateWindowSurface $err")
                return
            }
            waiting.remove(out)
            // ekran nie może wstrzymywać wspólnego wątku (a z nim filmu): klatka, której nie zdąży pokazać, przepada
            if (screen && !video) { EGL14.eglMakeCurrent(dpy, es, es, ctxEgl); EGL14.eglSwapInterval(dpy, 0) }
            outputs[out] = Out(es)
        }

        /** Orientacja, dla której liczony jest poziom: w filmie zamrożona na czas nagrania, na ekranie bieżąca. */
        internal fun rotation() = if (video && !screen) CamRec.videoRotation else CamRec.uiRotation
    }

    private var screenPort: Port? = null
    fun port(targets: Int): Port {
        val p = Port(targets)
        if (p.screen && !p.video) screenPort = p
        ports.add(p)
        handler.post { if (ctxEgl != EGL14.EGL_NO_CONTEXT && p.texOes == 0) p.texOes = newOes() }
        return p
    }
    private val ports = java.util.concurrent.CopyOnWriteArrayList<Port>()

    /** Największy obraz o tych samych proporcjach, który aparat umie podać (do ok. 12 Mpx); gdy nie ma większego – zamówiony. */
    private fun bigFor(asked: Size): Size {
        val long = max(asked.width, asked.height); val ar = long.toDouble() / min(asked.width, asked.height)
        val c = bigSizes.filter { it.width in (long * 13 / 10)..4200 && abs(it.width.toDouble() / it.height / ar - 1) < 0.01 }.maxByOrNull { it.width } ?: return asked
        return if (asked.width >= asked.height) c else Size(c.height, c.width)
    }

    // ---- bufor opóźnienia (tylko nagranie) ----
    private var ringTex = IntArray(0); private var ringCol = IntArray(0)
    private var ringTs = LongArray(0)          // czas klatki z aparatu (surowy)
    private var ringTc = LongArray(0)          // ten sam czas w skali czujników
    private var ringE = FloatArray(0)          // zoom wirtualny w chwili klatki
    private var ringSmp = arrayOfNulls<PathSample>(0)
    private var ringStart = 0; private var ringCount = 0
    private var ringFbo = 0
    private var ringOk = false; private var ringTried = false
    private var lookNs = 0L; private var slackNs = 0L

    // ---- tor kamery ----
    private val path = PathSmoother(PathSmoother.cutoff(sigma))        // film
    private val screen = PathSmoother(SCREEN_FC)                       // podgląd w trakcie nagrania
    private val lock = HorizonLock()
    /** Miejsce, w którym stoi kadr: w bok (kurs liczony bez przeskoku przy ±180°) i w pionie. */
    private val standS = Prefs.stabStand
    private val standY = Anchor(standS); private val standE = Anchor(standS)
    private var course = 0.0
    private fun stand(t: Double, m: DoubleArray, mH: Double, mV: Double): DoubleArray? {
        if (standS <= 0) return null
        course += wrap(yawOf(m) - course)
        return doubleArrayOf(standY.next(t, course, mH), standE.next(t, elevOf(m), mV))
    }
    private val qTmp = DoubleArray(4)
    private var lastTc = 0L
    private var lastVideoMs = 0L
    private var lastScreenTs = 0L; private var lastScreenMs = 0L
    private var screenOk = true
    private var lastLam = 0.0
    private var logSession = -1

    // ---- trzymanie zawodnika w kadrze ----
    /** Obraz pokazany na ekranie: chwila (uptime, ms), klatka, kierunek wirtualnej kamery, ogniskowa / dłuższy bok kadru. */
    private class Shown(val at: Long, val ts: Long, val v: DoubleArray, val f: Double, val rot: Int)
    /** Wskazany zawodnik: [first] – wycinek z chwili dotknięcia; [st] – ostatni wynik (czas, kurs, wysokość, prędkości, skala). */
    private class Chase(val first: Look, val f: Found, var fed: Long) {
        val look = Look(Tracker.W, Tracker.H); val bytes = ByteArray(Tracker.W * Tracker.H * 4)
        val st = doubleArrayOf(first.t, f.yaw, f.elev, 0.0, 0.0, first.s)
        var sync = 0L; var busy = false; var tracker: Tracker? = null; var held = false; var id = 0
        @Volatile var seen = true; @Volatile var size = 1.0
    }
    private val shown = ArrayDeque<Shown>()
    private val aim = Aim(); private val ao = DoubleArray(5)
    private var aimOn = false                                          // kadr trzyma zawodnika albo właśnie od niego wraca
    private var pick: Chase? = null; private var picked = false        // obiekt pod palcem (czeka, czy nie będzie drugiego dotknięcia)
    private var chase: Chase? = null
    private var progLook: Prog? = null
    private var lookTex = 0; private var lookFbo = 0; private var lookPbo = 0
    private val calcThread = lazy { HandlerThread("follow").apply { start() } }
    private val calc by lazy { Handler(calcThread.value.looper) }
    private val feeder = Runnable { try { feed() } catch (e: Exception) { Log.e(TAG, "follow", e); letGo(CamRec.FOLLOW_LOST) } }

    // ---- czas i odliczanie wpalane w obraz (tylko film; na ekranie pokazuje je interfejs) ----
    private val stamp = if (Prefs.watermark) Stamp() else null
    // tekstury napisów po 3 na zmianę: nowy napis nie czeka, aż karta graficzna skończy rysować poprzednią klatkę
    private val timeTex = IntArray(3); private val cdTex = IntArray(3)
    private var tI = 0; private var cI = 0; private var cdOn = false; private var cdLast: String? = null
    private val timeUp = BooleanArray(3); private val cdUp = BooleanArray(3)
    private val txtBuf = ByteBuffer.allocateDirect(16 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

    init {
        Motion.acquire(app)
        handler.post { try { initGl() } catch (e: Exception) { Log.e(TAG, "gl", e); failed = true } }
    }

    // =========================================================================
    // EGL / GL
    // =========================================================================
    private fun makeContext(ver: Int): Boolean {
        val attrs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, if (ver >= 3) EGLExt.EGL_OPENGL_ES3_BIT_KHR else EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            0x3142 /* EGL_RECORDABLE_ANDROID */, 1, EGL14.EGL_NONE)
        val cfgs = arrayOfNulls<EGLConfig>(1); val n = IntArray(1)
        if (!EGL14.eglChooseConfig(dpy, attrs, 0, cfgs, 0, 1, n, 0) || n[0] == 0) return false
        val c = EGL14.eglCreateContext(dpy, cfgs[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, ver, EGL14.EGL_NONE), 0)
        if (c == null || c == EGL14.EGL_NO_CONTEXT) { EGL14.eglGetError(); return false }
        cfg = cfgs[0]; ctxEgl = c
        return true
    }

    private fun initGl() {
        dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val ver = IntArray(2); EGL14.eglInitialize(dpy, ver, 0, ver, 1)
        es3 = makeContext(3)
        if (!es3 && !makeContext(2)) throw IllegalStateException("EGL")
        pbuf = EGL14.eglCreatePbufferSurface(dpy, cfg, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        EGL14.eglMakeCurrent(dpy, pbuf, pbuf, ctxEgl)
        makeGrid()
        progOes = Prog(link(VS_WARP, FS_OES))
        if (!pass) {
            if (es3) { progYc = Prog(link(VS_WARP, FS_YC)); copyY = Copy(link(VS_COPY, FS_COPY_Y)); copyC = Copy(link(VS_COPY, FS_COPY_C)); progLook = Prog(link(VS_WARP, FS_LOOK)) }
            else { prog2d = Prog(link(VS_WARP, FS_2D)); copyRgb = Copy(link(VS_COPY, FS_COPY)) }
        }
        if (stamp != null) {
            progTxt = link(VS_TXT, FS_TXT)
            txtPos = GLES20.glGetAttribLocation(progTxt, "aPosition"); txtTex = GLES20.glGetAttribLocation(progTxt, "aTexCoord")
        }
        for (p in ports) if (p.texOes == 0) p.texOes = newOes()
    }

    private fun newOes(): Int {
        EGL14.eglMakeCurrent(dpy, pbuf, pbuf, ctxEgl)
        val t = IntArray(1); GLES20.glGenTextures(1, t, 0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, t[0])
        texParams(GLES11Ext.GL_TEXTURE_EXTERNAL_OES)
        return t[0]
    }

    private fun makeGrid() {
        val v = FloatArray((GRID + 1) * (GRID + 1) * 2); val ix = ShortArray(GRID * GRID * 6)
        var k = 0
        for (y in 0..GRID) for (x in 0..GRID) { v[k++] = x.toFloat() / GRID; v[k++] = y.toFloat() / GRID }
        k = 0
        for (y in 0 until GRID) for (x in 0 until GRID) {
            val a = y * (GRID + 1) + x; val b = a + 1; val c = a + GRID + 1; val d = c + 1
            for (i in intArrayOf(a, b, c, c, b, d)) ix[k++] = i.toShort()
        }
        gridN = ix.size
        GLES20.glGenBuffers(2, gridBuf, 0)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, gridBuf[0])
        GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, v.size * 4, fb(v), GLES20.GL_STATIC_DRAW)
        GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, gridBuf[1])
        val sb = ByteBuffer.allocateDirect(ix.size * 2).order(ByteOrder.nativeOrder()).asShortBuffer().apply { put(ix); position(0) }
        GLES20.glBufferData(GLES20.GL_ELEMENT_ARRAY_BUFFER, ix.size * 2, sb, GLES20.GL_STATIC_DRAW)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0); GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, 0)
    }

    private fun texParams(target: Int) {
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    }

    private fun compile(type: Int, src: String): Int {
        val s = GLES20.glCreateShader(type); GLES20.glShaderSource(s, src.trim()); GLES20.glCompileShader(s)
        val ok = IntArray(1); GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) throw IllegalStateException("shader: " + GLES20.glGetShaderInfoLog(s))
        return s
    }
    private fun link(vs: String, fs: String): Int {
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, compile(GLES20.GL_VERTEX_SHADER, vs)); GLES20.glAttachShader(p, compile(GLES20.GL_FRAGMENT_SHADER, fs)); GLES20.glLinkProgram(p)
        val ok = IntArray(1); GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) throw IllegalStateException("link: " + GLES20.glGetProgramInfoLog(p))
        return p
    }

    /** Czas klatki w skali zegara czujników (część telefonów podaje czas klatek w innej skali). */
    private fun sensorTime(ts: Long): Long {
        val now = SystemClock.elapsedRealtimeNanos()
        if (abs(ts - now) < 2_000_000_000L) return ts
        val mono = System.nanoTime()
        if (abs(ts - mono) < 2_000_000_000L) return ts + (now - mono)
        return ts
    }

    // =========================================================================
    // Dane klatki: czasy pasów (odczyt linia po linii), ogniskowa, przycięcie
    // =========================================================================
    private class Fd(val tb: LongArray, val tMid: Long, val fN: Double, val f: Double, val k: Double,
                     val exp: Long, val skew: Long, val cz: Double, val e: Float, val phys: String?)

    private fun frameData(p: Port, tC: Long, e: Float, m: FrameMeta.M?): Fd {
        val exp = m?.exp?.takeIf { it in 1..200_000_000L } ?: 8_000_000L
        val skew = m?.skew?.takeIf { it in 1..80_000_000L } ?: 22_000_000L
        val cz = (m?.zoom?.takeIf { it > 0.1f } ?: CamRec.curZoom).toDouble().coerceAtLeast(0.3)
        val lens = lenses.of(m?.phys, cz)
        // jaka część wysokości matrycy trafia do kadru (zoom cyfrowy i proporcje 16:9 obcinają linie)
        var c = ((if (lensR < 0.999) 1.0 else lens.readout) / cz).coerceIn(0.05, 1.0)
        val lo = min(p.inW, p.inH).toDouble() / max(p.inW, p.inH)
        if (lo < 0.7) c *= lo * 4.0 / 3.0
        val tMid = tC + exp / 2 + skew / 2
        val tb = LongArray(NB) { i -> tMid + (skew * c * (i.toDouble() / (NB - 1) - 0.5)).toLong() }
        val fN = fMain * lensR * lens.cal
        val k = max(1.0, e / (lensR * cz))
        return Fd(tb, tMid, fN, fN * cz * max(p.inW, p.inH), k, exp, skew, cz, e, m?.phys)
    }

    /** Orientacja telefonu dla każdego z 9 pasów klatki (środkowy pas = środek klatki). */
    private fun bands(fd: Fd): Array<DoubleArray>? {
        val out = arrayOfNulls<DoubleArray>(NB)
        for (i in 0 until NB) { if (!Motion.at(fd.tb[i], qTmp)) return null; out[i] = qToM(qTmp) }
        return Array(NB) { out[it]!! }
    }

    /** Punkt kadru wirtualnej kamery → punkt obrazu z matrycy (0…1, t w górę) dla orientacji telefonu [a]. */
    private fun hom(p: Port, a: DoubleArray, v: DoubleArray, f: Double, k: Double): DoubleArray {
        val rc = mMul(mMul(p.b, if (invert) mMul(mT(v), a) else mMul(mT(a), v)), p.bT)
        val w = p.imgW.toDouble(); val h = p.imgH.toDouble()
        val mv = doubleArrayOf(w / k, 0.0, -0.5 * w / k, 0.0, -h / k, 0.5 * h / k, 0.0, 0.0, f)
        val pm = doubleArrayOf(f / w, 0.0, 0.5, 0.0, -f / h, 0.5, 0.0, 0.0, 1.0)
        return mMul(mMul(pm, rc), mv)
    }

    private fun inside(h: DoubleArray, corners: List<DoubleArray>): Boolean {
        for (c in corners) {
            val z = h[6] * c[0] + h[7] * c[1] + h[8]
            if (z <= 1e-6) return false
            val x = (h[0] * c[0] + h[1] * c[1] + h[2]) / z
            val y = (h[3] * c[0] + h[4] * c[1] + h[5]) / z
            if (x < 0.001 || x > 0.999 || y < 0.001 || y > 0.999) return false
        }
        return true
    }

    /** Czy kadr wirtualnej kamery mieści się w obrazie z matrycy (pierwszy, środkowy i ostatni pas). */
    private fun fits(p: Port, bs: Array<DoubleArray>, v: DoubleArray, fd: Fd, corners: List<DoubleArray>): Boolean =
        inside(hom(p, bs[0], v, fd.f, fd.k), corners) && inside(hom(p, bs[NB / 2], v, fd.f, fd.k), corners) && inside(hom(p, bs[NB - 1], v, fd.f, fd.k), corners)

    // =========================================================================
    // Tor wirtualnej kamery
    // =========================================================================
    /**
     * Orientacja wirtualnej kamery dla klatki: [w] – próbki od tej klatki do najnowszej. Tor sam trzyma się zapasu kadru; gdyby kadr
     * mimo to nie mieścił się w obrazie (gwałtowny obrót w czasie odczytu matrycy), kamera jest przyciągana do telefonu.
     */
    private fun virtual(path: PathSmoother, p: Port, w: List<PathSample>, bs: Array<DoubleArray>, fd: Fd, rot: Int, corners: List<DoubleArray>): DoubleArray {
        val a = angles(p, fd, w[0].m, rot)
        val v = path.next(w, rot, horizon, hLock, a.marginH, a.marginV, a.height)
        lastLam = 0.0
        if (fits(p, bs, v, fd, corners)) return v
        val m = bs[NB / 2]
        var lo = 0.0; var hi = 1.0
        repeat(9) { val t = (lo + hi) / 2; if (fits(p, bs, mBlend(v, m, t), fd, corners)) hi = t else lo = t }
        lastLam = hi      // do zapisu: ile ruchu telefonu przeszło do kadru (0 = pełna stabilizacja)
        return mBlend(v, m, hi).also { path.used(it) }
    }

    private fun angles(p: Port, fd: Fd, m: DoubleArray, rot: Int) =
        FrameAngles(fd.fN, min(p.inW, p.inH).toDouble() / max(p.inW, p.inH), fd.cz * fd.k, fd.cz, rot % 2 == 1, if (canLevel(m)) rollOf(m, rot) else 0.0)

    private fun homs(p: Port, bs: Array<DoubleArray>?, v: DoubleArray?, fd: Fd): FloatArray {
        val out = FloatArray(9 * NB)
        for (i in 0 until NB) {
            val h = if (bs != null && v != null) hom(p, bs[i], v, fd.f, fd.k) else hom(p, I3D, I3D, fd.f, fd.k)
            for (c in 0..2) for (r in 0..2) out[i * 9 + c * 3 + r] = h[r * 3 + c].toFloat()
        }
        return out
    }

    /** Położenie wyjść w obrazie z aparatu (macierze i narożniki kadru). */
    private fun place(p: Port, outs: Map<SurfaceOutput, Out>): List<DoubleArray> {
        val corners = ArrayList<DoubleArray>(8)
        for ((so, o) in outs) {
            so.updateTransformMatrix(o.outM, p.stM)
            Matrix.multiplyMM(o.pre, 0, p.stInv, 0, o.outM, 0)
            for (c in 0..3) {
                val u = (c and 1).toFloat(); val w = (c shr 1).toFloat()
                corners.add(doubleArrayOf((o.pre[0] * u + o.pre[4] * w + o.pre[12]).toDouble(), (o.pre[1] * u + o.pre[5] * w + o.pre[13]).toDouble()))
            }
        }
        return corners
    }

    // =========================================================================
    // Klatka
    // =========================================================================
    /** Błąd w jednej klatce nie może zamknąć aplikacji w trakcie nagrywania; seria błędów włącza zwykły obraz. */
    private fun onFrame(p: Port) {
        try { frame(p); errs = 0 } catch (e: Exception) {
            Log.e(TAG, "frame", e)
            if (++errs == 30) { failed = true; CamRec.engineTrouble() }
        }
    }
    private var errs = 0

    private fun frame(p: Port) {
        val tex = p.st ?: return
        if (released) return
        EGL14.eglMakeCurrent(dpy, pbuf, pbuf, ctxEgl)
        try { tex.updateTexImage() } catch (e: Exception) { return }
        tex.getTransformMatrix(p.stM)
        Matrix.invertM(p.stInv, 0, p.stM, 0)
        val sw = abs(p.stM[1]) > abs(p.stM[0])
        if (!p.geoInit || sw != p.swap) {
            p.swap = sw; p.geoInit = true
            p.b = deviceToBuf(if (sw) 0 else sensorRot); p.bT = mT(p.b)
        }
        p.imgW = if (p.swap) p.inH else p.inW; p.imgH = if (p.swap) p.inW else p.inH
        lastFrameMs = SystemClock.elapsedRealtime()
        if (p.outputs.isEmpty()) return
        val ts = tex.timestamp
        val tC = sensorTime(ts) + offsetNs
        val rec = CamRec.recording != null
        when {
            p.video && !p.screen && !rec -> {}                                 // resztka strumienia po zakończonym nagraniu
            pass -> if (!p.video || p.screen || CamRec.filming) plain(p, ts, tC)
            p.screen && !rec -> plain(p, ts, tC)
            p.video -> stabilized(p, ts, tC)
            // podgląd w trakcie nagrania rysowany jest z obrazu do filmu; własny strumień podglądu przydaje się tylko na samym początku
            !screenOk || lastFrameMs - lastVideoMs > 300 -> if (!(unsure(FrameMeta.find(ts)) && lastFrameMs - lastScreenMs < 150)) plain(p, ts, tC)
        }
    }

    /** Zoom aparatu właśnie się zmienia, a dane tej klatki jeszcze nie dotarły – nie wiadomo, jak ją powiększyć. */
    private fun unsure(m: FrameMeta.M?) = m != null && !m.exact && abs(m.zoom / CamRec.camZoom - 1) > 0.01f

    /** Sam kadr, bez stabilizacji (podgląd bez nagrywania i tryb OIS). */
    private fun plain(p: Port, ts: Long, tC: Long) {
        val fd = frameData(p, tC, CamRec.userZoom, FrameMeta.find(ts))
        if (p.screen) lastScreenMs = lastFrameMs
        place(p, p.outputs)
        draw(p, p.outputs, oes(p), homs(p, null, null, fd), ts, ts, p.rotation(), false)
    }

    private fun oes(p: Port) = Src(0, p.texOes, 0, p.stM, p.inW, p.inH)

    /** Klatka do filmu: stabilizacja, bufor z wyprzedzeniem i podgląd z tego samego obrazu. */
    private fun stabilized(p: Port, ts: Long, tC: Long) {
        val rot = p.rotation()
        val e = CamRec.userZoom
        val m = FrameMeta.find(ts)
        val fd = frameData(p, tC, e, m)
        val film = p.screen || CamRec.filming       // po zatrzymaniu nagrania obraz idzie jeszcze przez chwilę tylko na ekran
        if (!Motion.at(fd.tMid, qTmp)) { if (film) plain(p, ts, tC); return }
        val o = qToM(qTmp); val el = elevOf(o)
        // strumień stoi między nagraniami – przerwa oznacza nowe nagranie: tor od nowa, stare klatki nie mogą trafić do filmu
        val fresh = lastTc == 0L || tC <= lastTc || tC - lastTc > 300_000_000L
        val dt = if (fresh) 1.0 / 30 else (tC - lastTc) / 1e9
        lastTc = tC; lastVideoMs = lastFrameMs
        if (fresh) {
            drop(); pick = null; aim.clear(); aimOn = false; shown.clear()
            path.reset(); screen.start(o, fd.tMid / 1e9 - dt); lock.start(Motion.meanElev(fd.tMid) ?: el)
            ringStart = 0; ringCount = 0; lastScreenTs = 0
            standY.reset(); standE.reset(); course = 0.0
        }
        val an = angles(p, fd, o, rot)
        if (fresh && standS > 0) {      // średnia ma sens od pierwszej klatki: ruch telefonu sprzed nagrania
            for (k in (standS / 0.05).toInt() downTo 1) { val t = fd.tMid - k * 50_000_000L; if (Motion.has(t) && Motion.at(t, qTmp)) stand(t / 1e9, qToM(qTmp), an.marginH, an.marginV) }
            standY.settle(); standE.settle()
        }
        val smp = PathSample(fd.tMid / 1e9, o, lock.next(el, dt, an.height), null, stand(fd.tMid / 1e9, o, an.marginH, an.marginV))
        if (!p.screen && !ringTried) allocRing(p)
        if (ringOk) {
            if (ringCount == ringTex.size) emit(p, rot, film)
            pushRing(p, ts, tC, e, smp)
        }
        drawScreen(p, ts, tC, e, smp, m)
        if (ringOk) {
            while (ringCount > 1 && ringTc[(ringStart + ringCount - 1) % ringTex.size] - ringTc[ringStart] >= lookNs - slackNs) emit(p, rot, film)
            if (chase != null) { if (film) feeder.run() else letGo(CamRec.FOLLOW_OFF) }
            else if (aimOn && aim.over(ringSmp[ringStart]?.t ?: smp.t)) { aim.clear(); aimOn = false }
            return
        }
        if (!film) return
        // bez bufora (za mało pamięci albo jeden wspólny strumień): stabilizacja bez wyprzedzenia
        val corners = place(p, p.outputs)
        val bs = if (rawCal) null else bands(fd)
        val v = if (bs != null) virtual(path, p, listOf(smp), bs, fd, rot, corners) else null
        draw(p, p.outputs, oes(p), homs(p, bs, v, fd), ts, ts, rot, true)
        logFrame(p, ts, ts, fd)
    }

    /** Podgląd w trakcie nagrania – z obrazu do filmu, bez opóźnienia, ze stabilizacją szybciej nadążającą za telefonem. */
    private fun drawScreen(p: Port, ts: Long, tC: Long, e: Float, smp: PathSample, m: FrameMeta.M?) {
        val sp = screenPort ?: return
        if (sp === p || sp.outputs.isEmpty()) return
        if (sp.geoInit && sp.swap != p.swap) { screenOk = false; return }
        val rot = sp.rotation()
        var slot = if (ringOk) (ringStart + ringCount - 1) % ringTex.size else -1
        // przy zmianie zoomu pokazujemy najnowszą klatkę o znanym zoomie, a gdy takiej nie ma – zostaje poprzedni obraz (najwyżej 150 ms)
        if (unsure(m)) {
            val j = (1..3).filter { ringOk && it < ringCount }.map { (ringStart + ringCount - 1 - it) % ringTex.size }.firstOrNull { FrameMeta.find(ringTs[it])?.exact == true }
            if (j != null) slot = j else if (lastFrameMs - lastScreenMs < 150) return
        }
        val t = if (slot >= 0) ringTs[slot] else ts
        if (t <= lastScreenTs) return
        lastScreenTs = t; lastScreenMs = lastFrameMs
        val fd = if (slot >= 0) frameData(p, ringTc[slot], ringE[slot], FrameMeta.find(t)) else frameData(p, tC, e, m)
        val s = if (slot >= 0) ringSmp[slot] ?: smp else smp
        val corners = place(p, sp.outputs)
        val bs = bands(fd)
        val v = if (bs != null) virtual(screen, p, listOf(aimed(fd.tMid / 1e9, bs[NB / 2], s)), bs, fd, rot, corners) else null
        if (v != null && slot >= 0) {
            val f = fd.fN * fd.cz * fd.k
            shown.addLast(Shown(SystemClock.uptimeMillis(), t, v, f, rot)); while (shown.size > 24) shown.removeFirst()
            mark(fd.tMid / 1e9, v, f, rot)
        }
        draw(p, sp.outputs, if (slot >= 0) ringSrc(p, slot) else oes(p), homs(p, bs, v, fd), t, t, rot, true, film = false)
    }

    private fun logFrame(p: Port, src: Long, pts: Long, fd: Fd) {
        if (!StabLog.active) return
        if (logSession != StabLog.session) {
            logSession = StabLog.session
            StabLog.line("# algo=2 lock=$hLock stream=${p.inW}x${p.inH} swap=${p.swap} st=${p.stM.take(6).joinToString(";")} rotation=${p.rotation()} lookahead_ms=${lookNs / 1_000_000} fMain=$fMain lensR=$lensR smooth_s=$sigma stand_s=$standS time_offset_us=${offsetNs / 1_000} rs=$rsDir gyro_hz=${"%.0f".format(Locale.US, Motion.gyroHz)}\n")
        }
        StabLog.line("f,$src,$pts,${fd.exp},${fd.skew},${fd.cz},${fd.e},${fd.k},${fd.phys ?: ""},${"%.4f".format(Locale.US, lastLam)}\n")
    }

    /**
     * Rysuje klatkę na wszystkich wyjściach. [cap] – czas zrobienia klatki (do napisu), [pts] – znacznik czasu w filmie,
     * [fine] – dokładne próbkowanie (film i podgląd ze stabilizacją).
     */
    private fun draw(p: Port, outs: Map<SurfaceOutput, Out>, src: Src, hs: FloatArray, cap: Long, pts: Long, rot: Int, fine: Boolean, film: Boolean = p.video) {
        val capNs = camToElapsedNs(cap)
        if (film) updateStamp(capNs)
        for ((so, o) in outs) {
            EGL14.eglMakeCurrent(dpy, o.es, o.es, ctxEgl)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            GLES20.glViewport(0, 0, so.size.width, so.size.height)
            drawWarp(p, src, o.pre, hs, so.size.width, so.size.height, fine)
            if (film) drawStamp(p, so, o, rot)
            val t = if (pts <= o.lastPts) o.lastPts + 1000 else pts
            o.lastPts = t
            EGLExt.eglPresentationTimeANDROID(dpy, o.es, t)
            EGL14.eglSwapBuffers(dpy, o.es)
            if (film) FrameLog.add(t, capNs)
        }
    }

    private fun drawWarp(p: Port, src: Src, pre: FloatArray, hs: FloatArray, ow: Int, oh: Int, fine: Boolean, prog: Prog? = null) {
        val pg = prog ?: (when (src.kind) { 0 -> progOes; 1 -> prog2d; else -> progYc }) ?: return
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glUseProgram(pg.id)
        if (src.kind == 2) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, src.col); GLES20.glUniform1i(pg.sCol, 1)
        }
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(if (src.kind == 0) GLES11Ext.GL_TEXTURE_EXTERNAL_OES else GLES20.GL_TEXTURE_2D, src.tex)
        GLES20.glUniform1i(pg.sTex, 0)
        GLES20.glUniformMatrix4fv(pg.uPre, 1, false, pre, 0)
        GLES20.glUniformMatrix3fv(pg.uH, NB, false, hs, 0)
        GLES20.glUniformMatrix4fv(pg.uPost, 1, false, src.post, 0)
        GLES20.glUniform1f(pg.uRs, rsDir.toFloat())
        // ułamek odczytu matrycy dla punktu obrazu: linie matrycy biegną wzdłuż jej dłuższego boku
        if (p.swap) { if (rsDir >= 0) GLES20.glUniform3f(pg.uRv, -1f, 0f, 1f) else GLES20.glUniform3f(pg.uRv, 1f, 0f, 0f) }
        else { if (rsDir >= 0) GLES20.glUniform3f(pg.uRv, 0f, -1f, 1f) else GLES20.glUniform3f(pg.uRv, 0f, 1f, 0f) }
        // ile pikseli obrazu z aparatu przypada na piksel wyniku (w środku kadru) – od tego zależy sposób próbkowania
        fun at(u: Float, v: Float): FloatArray {
            val cx = pre[0] * u + pre[4] * v + pre[12]; val cy = pre[1] * u + pre[5] * v + pre[13]; val h = 4 * 9
            val z = hs[h + 2] * cx + hs[h + 5] * cy + hs[h + 8]
            val qx = (hs[h] * cx + hs[h + 3] * cy + hs[h + 6]) / z; val qy = (hs[h + 1] * cx + hs[h + 4] * cy + hs[h + 7]) / z
            return floatArrayOf(src.post[0] * qx + src.post[4] * qy + src.post[12], src.post[1] * qx + src.post[5] * qy + src.post[13])
        }
        val c = at(0.5f, 0.5f); val cx = at(0.5f + 16f / ow, 0.5f); val cy = at(0.5f, 0.5f + 16f / oh)
        val dx = floatArrayOf((cx[0] - c[0]) / 16, (cx[1] - c[1]) / 16); val dy = floatArrayOf((cy[0] - c[0]) / 16, (cy[1] - c[1]) / 16)
        val step = sqrt(hypot(dx[0] * src.w, dx[1] * src.h) * hypot(dy[0] * src.w, dy[1] * src.h))
        GLES20.glUniform2f(pg.uSz, src.w.toFloat(), src.h.toFloat())
        GLES20.glUniform2f(pg.uDx, dx[0], dx[1]); GLES20.glUniform2f(pg.uDy, dy[0], dy[1])
        GLES20.glUniform1f(pg.uMode, if (!fine) 0f else if (step > 1.15f) 1f else 2f)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, gridBuf[0]); GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, gridBuf[1])
        GLES20.glEnableVertexAttribArray(pg.aC); GLES20.glVertexAttribPointer(pg.aC, 2, GLES20.GL_FLOAT, false, 0, 0)
        GLES20.glDrawElements(GLES20.GL_TRIANGLES, gridN, GLES20.GL_UNSIGNED_SHORT, 0)
        GLES20.glDisableVertexAttribArray(pg.aC)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0); GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, 0)
    }

    // =========================================================================
    // Bufor opóźnienia (wyprzedzenie toru kamery w nagraniu)
    // =========================================================================
    private fun allocRing(p: Port) {
        ringTried = true
        val per = p.inW.toLong() * p.inH * (if (es3) 3 else 8) / 2
        val rate = if (fps > 0) fps else 30
        val want = Math.round(0.5 * rate).toInt() + 2       // pół sekundy wyprzedzenia
        var n = min(want.toLong(), memBudget() / per).toInt()
        while (n >= 5) {
            if (tryRing(p, n)) {
                val t = 1_000_000_000L / rate
                lookNs = min((n - 2).toLong(), (want - 2).toLong()) * t; slackNs = t * 3 / 10
                ringOk = true
                CamRec.videoDelayMs = (lookNs / 1_000_000).toInt()
                return
            }
            n = n * 2 / 3
        }
        Notifier.toast("SUPER: za mało pamięci – nagrywam bez wyprzedzenia")
    }

    /** Ile pamięci może zająć bufor: na telefonach z 8 GB i więcej starcza na pół sekundy obrazu 4K. */
    private fun memBudget(): Long = try {
        val mi = android.app.ActivityManager.MemoryInfo()
        app.getSystemService(android.app.ActivityManager::class.java).getMemoryInfo(mi)
        (if (mi.totalMem > 6_500_000_000L) 260L else 160L) * 1024 * 1024
    } catch (_: Throwable) { 160L * 1024 * 1024 }

    private fun tryRing(p: Port, n: Int): Boolean {
        while (GLES20.glGetError() != GLES20.GL_NO_ERROR) { }
        val t = IntArray(n); val c = IntArray(if (es3) n else 0); val f = IntArray(1)
        GLES20.glGenTextures(n, t, 0); if (es3) GLES20.glGenTextures(n, c, 0)
        GLES20.glGenFramebuffers(1, f, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        for (id in t) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id); texParams(GLES20.GL_TEXTURE_2D)
            if (es3) GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES30.GL_R8, p.imgW, p.imgH, 0, GLES30.GL_RED, GLES20.GL_UNSIGNED_BYTE, null)
            else GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, p.imgW, p.imgH, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        }
        for (id in c) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id); texParams(GLES20.GL_TEXTURE_2D)
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES30.GL_RG8, p.imgW / 2, p.imgH / 2, 0, GLES30.GL_RG, GLES20.GL_UNSIGNED_BYTE, null)
        }
        var ok = GLES20.glGetError() == GLES20.GL_NO_ERROR
        if (ok) for (id in listOfNotNull(t.firstOrNull(), c.firstOrNull())) {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, f[0])
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, id, 0)
            if (GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) != GLES20.GL_FRAMEBUFFER_COMPLETE) ok = false
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        if (!ok) {
            GLES20.glDeleteTextures(n, t, 0); if (c.isNotEmpty()) GLES20.glDeleteTextures(n, c, 0); GLES20.glDeleteFramebuffers(1, f, 0)
            return false
        }
        ringTex = t; ringCol = c; ringFbo = f[0]
        ringTs = LongArray(n); ringTc = LongArray(n); ringE = FloatArray(n); ringSmp = arrayOfNulls(n); ringStart = 0; ringCount = 0
        return true
    }

    private fun dropRing() {
        if (!ringOk) return
        EGL14.eglMakeCurrent(dpy, pbuf, pbuf, ctxEgl)
        GLES20.glDeleteTextures(ringTex.size, ringTex, 0); if (ringCol.isNotEmpty()) GLES20.glDeleteTextures(ringCol.size, ringCol, 0)
        GLES20.glDeleteFramebuffers(1, intArrayOf(ringFbo), 0)
        ringTex = IntArray(0); ringCol = IntArray(0); ringOk = false; ringCount = 0; ringStart = 0; lookNs = 0
        CamRec.videoDelayMs = 0
    }

    private fun ringSrc(p: Port, slot: Int) = if (es3) Src(2, ringTex[slot], ringCol[slot], I4, p.imgW, p.imgH) else Src(1, ringTex[slot], 0, I4, p.imgW, p.imgH)

    private fun pushRing(p: Port, ts: Long, tC: Long, e: Float, smp: PathSample) {
        val slot = (ringStart + ringCount) % ringTex.size
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, ringFbo)
        GLES20.glDisable(GLES20.GL_BLEND)
        if (es3) { copy(p, copyY!!, ringTex[slot], p.imgW, p.imgH); copy(p, copyC!!, ringCol[slot], p.imgW / 2, p.imgH / 2) }
        else copy(p, copyRgb!!, ringTex[slot], p.imgW, p.imgH)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        ringTs[slot] = ts; ringTc[slot] = tC; ringE[slot] = e; ringSmp[slot] = smp
        ringCount++
    }

    private fun copy(p: Port, c: Copy, dst: Int, w: Int, h: Int) {
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, dst, 0)
        GLES20.glViewport(0, 0, w, h)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)          // karta graficzna nie musi wczytywać starej zawartości
        GLES20.glUseProgram(c.id)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, p.texOes)
        GLES20.glUniformMatrix4fv(c.post, 1, false, p.stM, 0)
        quad(c.pos, c.tex)
    }

    private fun quad(pos: Int, tex: Int) {
        GLES20.glEnableVertexAttribArray(pos); GLES20.glVertexAttribPointer(pos, 2, GLES20.GL_FLOAT, false, 0, QUAD)
        GLES20.glEnableVertexAttribArray(tex); GLES20.glVertexAttribPointer(tex, 2, GLES20.GL_FLOAT, false, 0, QUAD_TEX)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(pos); GLES20.glDisableVertexAttribArray(tex)
    }

    /** Najstarsza klatka z bufora do filmu – tor kamery zna już ruch telefonu z późniejszych klatek. */
    private fun emit(p: Port, rot: Int, film: Boolean) {
        val n = ringTex.size; val slot = ringStart; val ts = ringTs[slot]
        if (!film) { ringStart = (ringStart + 1) % n; ringCount--; return }
        val fd = frameData(p, ringTc[slot], ringE[slot], FrameMeta.find(ts))
        val corners = place(p, p.outputs)
        val bs = if (rawCal) null else bands(fd)
        val v = if (bs != null) {
            val w = ArrayList<PathSample>(ringCount)
            w.add(aimed(fd.tMid / 1e9, bs[NB / 2], ringSmp[slot]!!))
            for (k in 1 until ringCount) { val s = ringSmp[(slot + k) % n]!!; w.add(if (aimOn) aimed(s.t, s.m, s) else s) }
            virtual(path, p, w, bs, fd, rot, corners)
        } else null
        // znacznik czasu przesunięty o stałą wartość: odstępy między klatkami w filmie są dokładnie takie, jak przy nagrywaniu
        draw(p, p.outputs, ringSrc(p, slot), homs(p, bs, v, fd), ts, ts + lookNs, rot, true)
        logFrame(p, ts, ts + lookNs, fd)
        ringStart = (ringStart + 1) % n; ringCount--
    }

    // =========================================================================
    // Trzymanie zawodnika w kadrze
    // =========================================================================
    /** Czy w tym nagraniu da się trzymać zawodnika (potrzebny bufor z wyprzedzeniem). */
    fun canFollow() = ringOk && es3 && !rawCal && !pass

    /**
     * Palec dotknął obrazu w punkcie ([x], [y]) – od środka kadru, w prawo i w górę, w jednostkach dłuższego boku kadru; [mm] – 1 mm ekranu
     * w tych samych jednostkach, [at] – chwila dotknięcia (uptime). Sprawdza, co tam jest; śledzenie zaczyna dopiero [follow].
     */
    fun point(x: Double, y: Double, mm: Double, at: Long) = handler.post {
        picked = true
        pick = try { grab(x, y, mm, at) } catch (e: Exception) { Log.e(TAG, "point", e); null }
    }

    /** To było pojedyncze dotknięcie: od teraz kadr trzyma wskazany obiekt. */
    fun follow() = handler.post {
        val c = pick; pick = null
        if (!picked) return@post
        picked = false
        if (c == null || released) { CamRec.followEvent(CamRec.FOLLOW_NONE); return@post }
        path.holdFc = Prefs.followSpeed; screen.holdFc = max(SCREEN_FC, Prefs.followSpeed); path.edge = Prefs.followEdge; screen.edge = Prefs.followEdge
        drop(); chase = c; c.id = aim.begin(c.first.t, c.f.yaw, c.f.elev); aimOn = true
        feeder.run()
    }

    /** Kadr wraca do ruchu telefonu. */
    fun unfollow() = handler.post { letGo(CamRec.FOLLOW_OFF) }

    private fun letGo(event: Int) {
        if (chase == null) return
        drop(); aim.release(lastTc / 1e9)
        CamRec.followEvent(event)
    }
    private fun drop() {
        handler.removeCallbacks(feeder); CamRec.mark = null
        val c = chase ?: return
        chase = null
        if (c.sync != 0L) { GLES30.glDeleteSync(c.sync); c.sync = 0 }
    }

    private fun aimed(t: Double, m: DoubleArray, s: PathSample): PathSample {
        if (!aimOn) return PathSample(t, m, s.elev, null, s.stand)
        aim.at(t, ao); return PathSample(t, m, s.elev, Mate(ao[0], ao[1], ao[4], ao[2]), s.stand)
    }

    private fun dirOf(yaw: Double, elev: Double) = doubleArrayOf(kotlin.math.cos(elev) * kotlin.math.cos(yaw), kotlin.math.cos(elev) * kotlin.math.sin(yaw), kotlin.math.sin(elev))
    private fun dot3(a: DoubleArray, b: DoubleArray) = a[0] * b[0] + a[1] * b[1] + a[2] * b[2]

    /** Miejsce zawodnika na ekranie – dla ramki rysowanej przez interfejs. */
    private fun mark(t: Double, v: DoubleArray, f: Double, rot: Int) {
        val c = chase
        if (c == null || !c.held) { CamRec.mark = null; return }
        aim.at(t, ao)
        val q = mV(mT(v), dirOf(ao[3], ao[1])); val z = -q[2]
        if (z < 0.1) { CamRec.mark = null; return }
        CamRec.mark = CamRec.Mark((dot3(q, rightAxis(rot)) / z * f).toFloat(), (dot3(q, upAxis(rot)) / z * f).toFloat(),
            (c.f.w * c.size * f).toFloat(), (c.f.h * c.size * f).toFloat(), c.seen, screen.side.toFloat())
    }

    /** Obiekt pod palcem w klatce, która była wtedy na ekranie. */
    private fun grab(x: Double, y: Double, mm: Double, at: Long): Chase? {
        val p = ports.firstOrNull { it.video && !it.screen } ?: return null
        if (released || !canFollow() || ringCount == 0) return null
        val s = shown.lastOrNull { it.at <= at - 35 } ?: shown.firstOrNull() ?: return null      // obraz dociera na ekran po ok. 35 ms
        val slot = (0 until ringCount).map { (ringStart + it) % ringTex.size }.minByOrNull { abs(ringTs[it] - s.ts) } ?: return null
        val er = rightAxis(s.rot); val eu = upAxis(s.rot)
        val d = mV(s.v, DoubleArray(3) { EF[it] + er[it] * x / s.f + eu[it] * y / s.f })
        val yaw = kotlin.math.atan2(d[1], d[0]); val elev = kotlin.math.atan2(d[2], hypot(d[0], d[1])); val rad = mm / s.f
        EGL14.eglMakeCurrent(dpy, pbuf, pbuf, ctxEgl)
        val near = Look(Snap.M, Snap.M); val far = Look(Snap.M, Snap.M)
        if (!shoot(p, slot, near, yaw, elev, rad * Snap.NEAR / Snap.M) || !read(near)) return null
        if (!shoot(p, slot, far, yaw, elev, rad * Snap.FAR / Snap.M) || !read(far)) return null
        val o = Snap.find(near, far, rad, near.minS / 0.6 * 8) ?: return null
        val first = Look(Tracker.W, Tracker.H)
        if (!shoot(p, slot, first, o.yaw, o.elev, Tracker.scale(o.w, o.h, near.minS)) || !read(first)) return null
        return Chase(first, o, ringTs[slot])
    }

    /** Rysuje wycinek klatki [slot] wokół podanego kierunku (wypoziomowany, z korektą odczytu matrycy) do małej tekstury. */
    private fun shoot(p: Port, slot: Int, l: Look, yaw: Double, elev: Double, s: Double): Boolean {
        val d = frameData(p, ringTc[slot], ringE[slot], FrameMeta.find(ringTs[slot]))
        val fd = Fd(d.tb, d.tMid, d.fN, d.f, 1.0, d.exp, d.skew, d.cz, d.e, d.phys)
        val bs = bands(fd) ?: return false
        val pg = progLook ?: return false
        if (lookFbo == 0) {
            val a = IntArray(1)
            GLES20.glGenTextures(1, a, 0); lookTex = a[0]
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lookTex); texParams(GLES20.GL_TEXTURE_2D)
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, Tracker.W, Tracker.H, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
            GLES20.glGenFramebuffers(1, a, 0); lookFbo = a[0]
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, lookFbo)
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, lookTex, 0)
            GLES20.glGenBuffers(1, a, 0); lookPbo = a[0]
            GLES20.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, lookPbo)
            GLES20.glBufferData(GLES30.GL_PIXEL_PACK_BUFFER, Tracker.W * Tracker.H * 4, null, GLES30.GL_STREAM_READ)
            GLES20.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
        }
        l.aim(fd.tMid / 1e9, yaw, elev, s); l.minS = 0.6 / fd.f
        // punkt wycinka (0…1, od lewego dolnego rogu) → punkt obrazu z aparatu dla kamery patrzącej w środek wycinka
        val br = mV(p.b, rightAxis(0)); val bu = mV(p.b, upAxis(0)); val a = l.w * s * fd.f; val b = l.h * s * fd.f
        val m = FloatArray(16)
        m[0] = (a * br[0] / p.imgW).toFloat(); m[1] = (-a * br[1] / p.imgH).toFloat()
        m[4] = (b * bu[0] / p.imgW).toFloat(); m[5] = (-b * bu[1] / p.imgH).toFloat()
        m[10] = 1f; m[15] = 1f
        m[12] = 0.5f - (m[0] + m[4]) / 2; m[13] = 0.5f - (m[1] + m[5]) / 2
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, lookFbo)
        GLES20.glViewport(0, 0, l.w, l.h)
        drawWarp(p, ringSrc(p, slot), m, homs(p, bs, levelAt(yaw, elev, 0), fd), l.w, l.h, true, pg)
        return true
    }

    /** Odczyt wycinka od razu (tylko przy dotknięciu – kilka milisekund). */
    private fun read(l: Look): Boolean {
        val b = ByteBuffer.allocateDirect(l.w * l.h * 4).order(ByteOrder.nativeOrder())
        GLES20.glReadPixels(0, 0, l.w, l.h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, b)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        val a = ByteArray(l.w * l.h * 4); b.position(0); b.get(a); fill(l, a)
        return true
    }
    /** Bajty z karty graficznej (wiersze od dołu) → jasność i kolor wycinka. */
    private fun fill(l: Look, b: ByteArray) {
        val y = l.px[0]; val u = l.px[1]; val v = l.px[2]
        for (r in 0 until l.h) {
            var i = (l.h - 1 - r) * l.w * 4; val o = r * l.w
            for (x in 0 until l.w) { y[o + x] = (b[i].toInt() and 255).toFloat(); u[o + x] = (b[i + 1].toInt() and 255).toFloat(); v[o + x] = (b[i + 2].toInt() and 255).toFloat(); i += 4 }
        }
    }

    /**
     * Kolejne klatki z bufora: wycinek wokół miejsca, w którym zawodnik powinien być → odczyt bez wstrzymywania karty graficznej →
     * obliczenia na osobnym wątku → następna klatka. Jednocześnie w obróbce jest jeden wycinek; zaległości z chwili dotknięcia nadrabia w ułamku sekundy.
     */
    private fun feed() {
        val c = chase ?: return
        if (released || c.busy) return
        val p = ports.firstOrNull { it.video && !it.screen } ?: return
        if (c.sync != 0L) {
            if (GLES30.glClientWaitSync(c.sync, GLES30.GL_SYNC_FLUSH_COMMANDS_BIT, 0) == GLES30.GL_TIMEOUT_EXPIRED) { again(2); return }
            GLES30.glDeleteSync(c.sync); c.sync = 0
            GLES20.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, lookPbo)
            val b = GLES30.glMapBufferRange(GLES30.GL_PIXEL_PACK_BUFFER, 0, c.bytes.size, GLES30.GL_MAP_READ_BIT) as? ByteBuffer
            if (b != null) { b.position(0); b.get(c.bytes) }
            GLES30.glUnmapBuffer(GLES30.GL_PIXEL_PACK_BUFFER); GLES20.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
            if (b == null) return
            c.busy = true
            calc.post {
                try { search(c) } catch (e: Exception) { Log.e(TAG, "search", e) }
                handler.post { c.busy = false; if (chase === c) after(c) }
            }
            return
        }
        // najstarsza klatka, której jeszcze nie sprawdzaliśmy; przy 60 kl./s co druga, a przy większych zaległościach co druga–trzecia
        val n = ringTex.size
        val behind = (0 until ringCount).count { ringTs[(ringStart + it) % n] > c.fed }
        val gap = if (c.held && behind > 6) 60_000_000L else 28_000_000L
        val slot = (0 until ringCount).map { (ringStart + it) % n }.firstOrNull { ringTs[it] - c.fed >= gap } ?: return
        if (unsure(FrameMeta.find(ringTs[slot]))) return            // zoom się zmienia, a dane tej klatki jeszcze nie dotarły
        EGL14.eglMakeCurrent(dpy, pbuf, pbuf, ctxEgl)
        val t = ringSmp[slot]?.t ?: return; val dt = (t - c.st[0]).coerceIn(0.0, 0.3)
        if (!shoot(p, slot, c.look, c.st[1] + c.st[3] * dt, c.st[2] + c.st[4] * dt, c.st[5])) return
        GLES20.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, lookPbo)
        GLES30.glReadPixels(0, 0, Tracker.W, Tracker.H, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, 0)
        GLES20.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        c.sync = GLES30.glFenceSync(GLES30.GL_SYNC_GPU_COMMANDS_COMPLETE, 0); GLES20.glFlush()
        c.fed = ringTs[slot]
        again(2)
    }
    private fun again(ms: Long) { handler.removeCallbacks(feeder); handler.postDelayed(feeder, ms) }

    /** Jeden krok śledzenia (wątek obliczeń). */
    private fun search(c: Chase) {
        val tr = c.tracker ?: Tracker(c.first, c.f.yaw, c.f.elev, c.f.w, c.f.h, 0.0).also { c.tracker = it }
        fill(c.look, c.bytes)
        c.seen = tr.step(c.look); c.size = tr.size
        aim.add(c.id, tr.t, tr.yaw, tr.elev, tr.vYaw, tr.vElev, c.seen)
        if (StabLog.active) StabLog.line("h,${(tr.t * 1e9).toLong()},${"%.5f,%.5f,%.1f,%d,%.3f".format(Locale.US, tr.yaw, tr.elev, tr.psr, tr.lost, tr.size)}\n")
    }

    private fun after(c: Chase) {
        val tr = c.tracker ?: return
        c.st[0] = tr.t; c.st[1] = tr.yaw; c.st[2] = tr.elev; c.st[3] = tr.vYaw; c.st[4] = tr.vElev; c.st[5] = tr.s
        if (aim.gone > (if (c.held) Prefs.followLost else 0.4)) { letGo(if (c.held) CamRec.FOLLOW_LOST else CamRec.FOLLOW_NONE); return }
        if (!c.held && c.seen && lastTc / 1e9 - tr.t < 0.12) { c.held = true; CamRec.followEvent(CamRec.FOLLOW_ON) }
        feed()
    }

    // =========================================================================
    // Czas klatki i odliczanie na obrazie
    // =========================================================================
    private fun upload(tex: Int, bmp: android.graphics.Bitmap, fresh: Boolean) {
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
        if (fresh) { texParams(GLES20.GL_TEXTURE_2D); GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0) }
        else GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, bmp)
    }

    /** Rysuje czas klatki (i odliczanie, gdy trwa) do tekstur – raz na klatkę, wspólne dla wszystkich wyjść. */
    private fun updateStamp(capNs: Long) {
        val st = stamp ?: return
        val utc = GpsClock.utcMs(capNs)
        st.drawTime(utc, GpsClock.gps)
        if (timeTex[0] == 0) { GLES20.glGenTextures(3, timeTex, 0); GLES20.glGenTextures(3, cdTex, 0) }
        tI = (tI + 1) % 3
        upload(timeTex[tI], st.timeBmp, !timeUp[tI]); timeUp[tI] = true
        val cd = LastMinute.text(utc)
        cdOn = cd != null
        // odliczanie zmienia się raz na sekundę (poza ostatnimi 10 s) – rysujemy tylko, gdy tekst inny
        if (cd != null && cd != cdLast) { st.drawCountdown(cd); cI = (cI + 1) % 3; upload(cdTex[cI], st.cdBmp, !cdUp[cI]); cdUp[cI] = true }
        cdLast = cd
    }

    private fun drawStamp(p: Port, so: SurfaceOutput, o: Out, rot: Int) {
        val st = stamp ?: return
        if (timeTex[0] == 0 || progTxt == 0) return
        drawQuad(p, so, o, rot, timeTex[tI], st.timeAspect, 0.036f, right = false)
        if (cdOn) drawQuad(p, so, o, rot, cdTex[cI], st.cdAspect, 0.085f, right = true)
    }

    /** Prostokąt z teksturą w górnym rogu obrazu „tak, jak go widzi widz” – niezależnie od ułożenia bufora wyjścia. */
    private fun drawQuad(p: Port, so: SurfaceOutput, o: Out, rot: Int, tex: Int, aspect: Float, hFrac: Float, right: Boolean) {
        val ow = so.size.width.toFloat(); val oh = so.size.height.toFloat()
        val inv = FloatArray(16)
        if (!Matrix.invertM(inv, 0, o.pre, 0)) return
        fun outDir(e: DoubleArray): FloatArray {
            val b = mV(p.b, e)
            val v = FloatArray(4); Matrix.multiplyMV(v, 0, inv, 0, floatArrayOf(b[0].toFloat(), (-b[1]).toFloat(), 0f, 0f), 0)
            val px = v[0] * ow; val py = v[1] * oh
            return if (abs(px) >= abs(py)) floatArrayOf(sign(px), 0f) else floatArrayOf(0f, sign(py))
        }
        val r = outDir(rightAxis(rot)); val u = outDir(upAxis(rot))
        val halfR = if (r[0] != 0f) ow / 2 else oh / 2
        val halfU = if (u[0] != 0f) ow / 2 else oh / 2
        val th = hFrac * min(ow, oh); val tw = th * aspect; val m = 0.02f * min(ow, oh)
        val mh = m
        val sx = if (right) 1f else -1f
        // narożnik obrazu (lewy albo prawy górny), wcięty o margines
        val cx = ow / 2 + sx * r[0] * halfR + u[0] * halfU - sx * r[0] * mh - u[0] * m
        val cy = oh / 2 + sx * r[1] * halfR + u[1] * halfU - sx * r[1] * mh - u[1] * m
        // lewy górny róg napisu
        val tlx = if (right) cx - r[0] * tw else cx; val tly = if (right) cy - r[1] * tw else cy
        val trx = tlx + r[0] * tw; val tr_y = tly + r[1] * tw
        val blx = tlx - u[0] * th; val bly = tly - u[1] * th
        val brx = trx - u[0] * th; val bry = tr_y - u[1] * th
        fun nx(x: Float) = x / ow * 2 - 1
        fun ny(y: Float) = y / oh * 2 - 1
        txtBuf.clear()
        txtBuf.put(floatArrayOf(
            nx(blx), ny(bly), 0f, 1f,
            nx(brx), ny(bry), 1f, 1f,
            nx(tlx), ny(tly), 0f, 0f,
            nx(trx), ny(tr_y), 1f, 0f))
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        GLES20.glUseProgram(progTxt)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
        txtBuf.position(0)
        GLES20.glEnableVertexAttribArray(txtPos); GLES20.glVertexAttribPointer(txtPos, 2, GLES20.GL_FLOAT, false, 16, txtBuf)
        txtBuf.position(2)
        GLES20.glEnableVertexAttribArray(txtTex); GLES20.glVertexAttribPointer(txtTex, 2, GLES20.GL_FLOAT, false, 16, txtBuf)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(txtPos); GLES20.glDisableVertexAttribArray(txtTex)
        GLES20.glDisable(GLES20.GL_BLEND)
    }

    fun release() {
        handler.post {
            if (released) return@post
            released = true
            if (ringOk) CamRec.videoDelayMs = 0
            Motion.release()
            if (dpy != EGL14.EGL_NO_DISPLAY) EGL14.eglMakeCurrent(dpy, pbuf, pbuf, ctxEgl)      // wyjścia w użyciu nie zostałyby zwolnione od razu
            for (p in ports) { for ((so, o) in p.outputs) { EGL14.eglDestroySurface(dpy, o.es); try { so.close() } catch (_: Exception) {} }; p.outputs.clear() }
            if (dpy != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (pbuf != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, pbuf)
                EGL14.eglDestroyContext(dpy, ctxEgl)
                EGL14.eglTerminate(dpy)
            }
            if (calcThread.isInitialized()) calcThread.value.quitSafely()
            thread.quitSafely()
        }
    }
}
