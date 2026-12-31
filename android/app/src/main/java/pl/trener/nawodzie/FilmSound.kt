package pl.trener.nawodzie

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.util.Log
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiserDpdfNetModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiserModelConfig
import com.k2fsa.sherpa.onnx.OnlineSpeechDenoiser
import com.k2fsa.sherpa.onnx.OnlineSpeechDenoiserConfig
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest

/** Siła wyciszania wiatru w filmie; [bg] – ile tła zostaje (0…1). */
enum class Wind(val key: String, val label: String, val about: String, val bg: Float, val file: String) {
    STRONG("strong", "Mocno", "Wiatr ciszej o ok. 20 dB", 0.1f, "mocno"),
    LIGHT("light", "Łagodnie", "Wiatr ciszej o ok. 10 dB", 0.316f, "lagodnie"),
    NONE("none", "Wcale", "Dźwięk taki, jak z mikrofonu", 1f, "bez-wyciszania");
    companion object { fun of(k: String?) = values().firstOrNull { it.key == k } ?: STRONG }
}

/**
 * Dźwięk filmów: model DPDFNet-2 (sherpa-onnx) oddziela mowę od wiatru po zatrzymaniu nagrania, [Clean] składa z tego gotową ścieżkę.
 * Oryginał z mikrofonu zostaje w aplikacji przez 2 dni – można go posłuchać i zapisać film w innej wersji (Ustawienia → Dźwięk nagrań).
 */
object FilmSound {
    private const val TAG = "FilmSound"
    private const val URL = "https://github.com/k2-fsa/sherpa-onnx/releases/download/speech-enhancement-models/dpdfnet2.onnx"
    private const val SIZE = 10_249_356L
    private const val SHA = "ce35d6025fc71df0ef10d1540e1b7916837bbfe5f6896deb744508d2cad487a9"
    const val KEEP_MS = 48 * 3600_000L
    /** Tyle próbek (16 kHz) model spóźnia się przy pracy na bieżąco. */
    private const val LAG = 640

    private lateinit var app: Context
    fun init(ctx: Context) { app = ctx.applicationContext }

    // ---------------- model ----------------
    private fun model() = File(app.filesDir, "model/dpdfnet2.onnx")
    val ready: Boolean get() = Parakeet.supported && model().length() == SIZE
    @Volatile var fetching = false; private set
    @Volatile var fetchPct = 0; private set
    @Volatile private var fetchErr = ""

    fun status(): String = when {
        !Parakeet.supported -> "Niedostępne: potrzebny 64-bitowy procesor."
        ready -> "Gotowe, działa bez internetu."
        fetching -> "Pobieram plik (10 MB): $fetchPct%"
        fetchErr.isNotEmpty() -> "Plik (10 MB) się nie pobrał: $fetchErr. Dotknij, aby spróbować ponownie."
        else -> "Potrzebny plik (10 MB) nie jest jeszcze pobrany. Dotknij, aby pobrać."
    }

    /** Pobiera model raz, w tle; do pliku tymczasowego, z kontrolą sumy. */
    fun fetch() {
        if (ready || fetching || !Parakeet.supported) return
        fetching = true; fetchErr = ""; fetchPct = 0
        Thread {
            val f = model(); val tmp = File(f.path + ".tmp")
            try {
                f.parentFile?.mkdirs()
                val md = MessageDigest.getInstance("SHA-256")
                val http = okhttp3.OkHttpClient.Builder().readTimeout(30, java.util.concurrent.TimeUnit.SECONDS).build()
                http.newCall(okhttp3.Request.Builder().url(URL).build()).execute().use { r ->
                    if (!r.isSuccessful) throw IllegalStateException("błąd ${r.code}")
                    val inp = r.body!!.byteStream(); val b = ByteArray(1 shl 16); var n = 0L
                    FileOutputStream(tmp).use { o -> while (true) { val k = inp.read(b); if (k < 0) break; o.write(b, 0, k); md.update(b, 0, k); n += k; fetchPct = (n * 100 / SIZE).toInt() } }
                }
                if (md.digest().joinToString("") { "%02x".format(it) } != SHA) throw IllegalStateException("uszkodzony plik")
                if (!tmp.renameTo(f)) throw IllegalStateException("brak miejsca")
                Log.i(TAG, "model pobrany")
            } catch (e: Throwable) { Log.w(TAG, "fetch", e); fetchErr = if (e is java.io.IOException) "brak internetu" else "${e.message}" }
            finally { tmp.delete(); fetching = false }
        }.start()
    }

    // ---------------- obróbka ----------------
    /** Postęp wyciszania w procentach (-1 – nic nie trwa). */
    @Volatile var progress = -1; private set
    private val lock = Any()

    /** Model na całym nagraniu: PCM → mowa 16 kHz mono w pliku [dst]. Pracuje kawałkami. */
    private fun analyse(pcm: File, sr: Int, ch: Int, dst: File, step: (Float) -> Unit) {
        val tmp = File(dst.path + ".tmp")
        val den = OnlineSpeechDenoiser(null, OnlineSpeechDenoiserConfig(OfflineSpeechDenoiserModelConfig(
            dpdfnet = OfflineSpeechDenoiserDpdfNetModelConfig(model = model().path), numThreads = if (CamRec.recording != null) 1 else 2)))
        try {
            RandomAccessFile(pcm, "r").use { f ->
                val secs = f.length() / (2.0 * ch * sr); val want = (secs * Clean.SR).toLong()
                var skip = LAG; var out = 0L
                BufferedOutputStream(FileOutputStream(tmp), 1 shl 16).use { o ->
                    fun put(s: FloatArray) {
                        val a = minOf(skip, s.size); skip -= a
                        val n = minOf((s.size - a).toLong(), want - out).toInt()
                        if (n > 0) { o.write(Clean.bytes(s.copyOfRange(a, a + n))); out += n }
                    }
                    var t = 0L
                    while (t < secs) {
                        val x = Clean.resample(Clean.read(f, ch, (t - 1) * sr, 12 * sr), sr, Clean.SR)      // 10 s i po sekundzie zapasu z obu stron
                        put(den.run(x.copyOfRange(Clean.SR, 11 * Clean.SR), Clean.SR).samples)
                        t += 10; step((t / secs).toFloat().coerceAtMost(1f))
                    }
                    put(den.run(FloatArray(LAG * 2), Clean.SR).samples)
                }
            }
            if (!tmp.renameTo(dst)) throw IllegalStateException("zapis")
        } finally { tmp.delete(); den.release() }
    }

    /** Ścieżka w wersji [w] (null – nie udało się albo nie ma modelu). [m16] powstaje raz i służy do każdej siły. */
    private fun make(pcm: File, sr: Int, ch: Int, m16: File, out: File, w: Wind, step: (Float) -> Boolean): File? = synchronized(lock) {
        try {
            if (!m16.exists()) { if (!ready) return null; analyse(pcm, sr, ch, m16) { step(it * 0.9f) } }
            if (Clean.render(pcm, sr, ch, m16, out, w.bg, Prefs.filmSignals) { step(0.9f + it * 0.1f) }) out else null
        } catch (e: Throwable) { Log.e(TAG, "make", e); null }
    }

    /** Przy zapisie filmu: gotowa ścieżka do dołączenia (null – film dostaje oryginał). */
    fun forFilm(pcm: File, sr: Int, ch: Int, m16: File, out: File, w: Wind): File? {
        if (w == Wind.NONE || sr <= 0 || pcm.length() == 0L) return null
        if (!ready) fetch()
        android.os.Process.setThreadPriority(5)       // ustępuje nagrywaniu i rozmowie, ale nie spada na najwolniejsze rdzenie
        val t = System.currentTimeMillis()
        progress = 0
        try { return make(pcm, sr, ch, m16, out, w) { progress = (it * 100).toInt(); true } }
        finally { progress = -1; Log.i(TAG, "obróbka ${pcm.length() / (2L * ch * maxOf(1, sr))} s dźwięku: ${System.currentTimeMillis() - t} ms, tony ${Clean.lastTones}") }
    }

    // ---------------- kopie oryginałów ----------------
    class Item(val dir: File, val o: JSONObject) {
        val taken get() = o.getLong("taken")
        val sr get() = o.getInt("sr")
        val ch get() = o.getInt("ch")
        val offMs get() = o.optLong("off")
        val suffix: String get() = o.optString("suffix")
        val pcm get() = File(dir, "o.pcm")
        val m16 get() = File(dir, "m.pcm")
        val secs get() = pcm.length() / (2.0 * ch * maxOf(1, sr))
        val left get() = taken + KEEP_MS - System.currentTimeMillis()
        /** Wersje zapisane w Galerii, których plik nadal istnieje. */
        fun saved(ctx: Context): Map<Wind, Uri> {
            val s = o.optJSONObject("saved") ?: return emptyMap()
            return Wind.values().mapNotNull { w -> s.optString(w.key).takeIf { it.isNotEmpty() }?.let { w to Uri.parse(it) } }.filter { exists(ctx, it.second) }.toMap()
        }
    }
    private fun exists(ctx: Context, u: Uri) = try { ctx.contentResolver.openFileDescriptor(u, "r")?.use { it.statSize > 0 } ?: false } catch (_: Exception) { false }
    private fun root() = File(app.filesDir, "orig")

    /** Po udanym zapisie filmu przenosi oryginał do kopii na 2 dni. */
    fun keep(taken: Long, pcm: File, sr: Int, ch: Int, m16: File, offMs: Long, suffix: String, saved: Wind, uri: Uri, utc: Long, json: String?) {
        if (!pcm.exists() || pcm.length() == 0L || sr <= 0) return
        try {
            val d = File(root(), "$taken").apply { mkdirs() }
            if (!pcm.renameTo(File(d, "o.pcm"))) return
            if (m16.exists()) m16.renameTo(File(d, "m.pcm"))
            File(d, "info.json").writeText(JSONObject().put("taken", taken).put("sr", sr).put("ch", ch).put("off", offMs).put("suffix", suffix)
                .put("saved", JSONObject().put(saved.key, uri.toString())).put("utc", utc).put("json", json ?: "").toString())
        } catch (e: Throwable) { Log.w(TAG, "keep", e) }
        sweep()
    }

    fun items(): List<Item> = (root().listFiles() ?: emptyArray()).mapNotNull { d ->
        try { Item(d, JSONObject(File(d, "info.json").readText())).takeIf { it.pcm.length() > 0 && it.left > 0 } } catch (_: Exception) { null }
    }.sortedByDescending { it.taken }

    /** Usuwa kopie starsze niż 2 dni i umawia następne sprzątanie. */
    fun sweep() {
        try {
            var next = Long.MAX_VALUE
            for (d in root().listFiles() ?: emptyArray()) {
                val left = (d.name.toLongOrNull() ?: 0L) + KEEP_MS - System.currentTimeMillis()
                if (left <= 0) d.deleteRecursively() else next = minOf(next, left)
            }
            val js = app.getSystemService(JobScheduler::class.java)
            if (next == Long.MAX_VALUE) js.cancel(JOB)
            else js.schedule(JobInfo.Builder(JOB, ComponentName(app, SweepJob::class.java)).setMinimumLatency(next + 1000).setOverrideDeadline(next + 3600_000).setPersisted(true).build())
        } catch (e: Throwable) { Log.w(TAG, "sweep", e) }
    }
    private const val JOB = 4801

    /** Dźwięk w wersji [w] do odsłuchu: gotowy plik PCM (oryginał albo wyrenderowany do pamięci podręcznej). */
    fun preview(i: Item, w: Wind, step: (Float) -> Boolean): File? =
        if (w == Wind.NONE) i.pcm else {
            val f = File(File(app.cacheDir, "odsluch").apply { mkdirs() }, "${i.taken}_${w.key}_${Prefs.filmSignals}.pcm")
            if (f.length() == i.pcm.length()) f else {
                val t = File(f.path + ".tmp")
                make(i.pcm, i.sr, i.ch, i.m16, t, w, step)?.let { if (t.renameTo(f)) f else null }.also { t.delete() }
            }
        }
    fun clearPreviews() { File(app.cacheDir, "odsluch").deleteRecursively() }

    /** Nowy film w Galerii: ten sam obraz, ścieżka w wersji [w]. Zwraca nazwę pliku. */
    fun saveFilm(i: Item, w: Wind, step: (Float) -> Boolean): String {
        val src = i.saved(app).values.firstOrNull() ?: throw IllegalStateException("Filmu nie ma już w Galerii, więc nie ma obrazu do nowego pliku")
        val snd = preview(i, w, step) ?: throw IllegalStateException(if (ready) "Nie udało się przygotować dźwięku" else "Brakuje pliku do wyciszania (10 MB)")
        val suffix = "${i.suffix}_${w.file}"; val name = Muxer.fileName(i.taken, suffix)
        val utc = i.o.optLong("utc")
        val json = i.o.optString("json").takeIf { it.isNotEmpty() }?.replace(Muxer.fileName(i.taken, i.suffix), name)
        val stamp: ((java.io.FileDescriptor) -> Unit)? = if (utc > 0 && json != null && Prefs.mp4Meta) { fd -> Mp4Stamp.apply(fd, utc, json) } else null
        val uri = Muxer.again(app, src, snd, i.sr, i.ch, i.offMs, i.taken, suffix, stamp) ?: throw IllegalStateException("Nie udało się zapisać filmu")
        if (json != null) try {
            val t = File(app.cacheDir, "${i.taken}.json"); t.writeText(json)
            VoiceNote.saveFile(app, name.removeSuffix(".mp4") + ".json", "application/json", t, audio = false, sub = "Czas nagrań"); t.delete()
        } catch (e: Throwable) { Log.w(TAG, "json", e) }
        val s = i.o.optJSONObject("saved") ?: JSONObject(); s.put(w.key, uri.toString()); i.o.put("saved", s)
        File(i.dir, "info.json").writeText(i.o.toString())
        return name
    }
}

/** Kasowanie kopii po 2 dniach także wtedy, gdy nikt nie otwiera aplikacji. */
class SweepJob : JobService() {
    override fun onStartJob(p: JobParameters?): Boolean { FilmSound.sweep(); return false }
    override fun onStopJob(p: JobParameters?) = false
}
