package pl.trener.nawodzie

import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import java.io.File
import java.security.MessageDigest

/**
 * Rozpoznawanie mowy w telefonie: model Parakeet TDT 0.6b v3 (NVIDIA, 25 języków, w tym polski) przez bibliotekę sherpa-onnx.
 * Model (ok. 671 MB) pobiera się raz systemowym menedżerem pobierania; potem działa bez internetu.
 */
object Parakeet {
    private class Part(val name: String, val size: Long, val sha: String)
    private val PARTS = listOf(
        Part("encoder.int8.onnx", 652_282_294L, "1afbe69c1ffdabee94755f42e4daf1d93549131a3da11356bda84fcef0f2c479"),
        Part("decoder.int8.onnx", 11_845_274L, "0222a86147299d4dee90edf95b6d13827edb42ad8b7c9cf0b2582f030937c0b5"),
        Part("joiner.int8.onnx", 6_355_277L, "cbd02f3696e9944970111fb439d9c3fd365a80374565f13f2b9c7007d253fc98"),
        Part("tokens.txt", 93_939L, "d58544679ea4bc6ac563d1f545eb7d474bd6cfa467f0a6e2c1dc1c7d37e3c35d"))
    // stała wersja plików – na „main” autorzy podmieniają model i sumy kontrolne przestają się zgadzać
    private const val BASE = "https://huggingface.co/csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8/resolve/ed5d745623472f97cfc2e6c2916ee248798fc5a8/"
    val totalBytes = PARTS.sumOf { it.size }

    private lateinit var app: Context
    @Volatile private var verifying = false
    @Volatile private var recheck = false     // kolejny plik skończył się pobierać w trakcie sprawdzania
    @Volatile var lastError = ""; private set

    /** Biblioteka jest dołączona tylko dla procesorów 64-bitowych ARM (wszystkie nowsze telefony). */
    val supported get() = Build.SUPPORTED_ABIS.contains("arm64-v8a")

    fun init(ctx: Context) {
        app = ctx.applicationContext
        try {
            ContextCompat.registerReceiver(app, object : BroadcastReceiver() {
                override fun onReceive(c: Context?, i: Intent?) {
                    val id = i?.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L) ?: return
                    if (id in ids().values) check()
                }
            }, IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE), ContextCompat.RECEIVER_EXPORTED)
        } catch (e: Throwable) { Log.w("Parakeet", "receiver", e) }
        if (!ready && ids().isNotEmpty()) check()
    }

    private fun dir(): File? = app.getExternalFilesDir("parakeet")
    private fun file(p: Part) = File(dir(), p.name)
    private fun marker() = File(dir(), "ok.txt")

    val ready: Boolean get() = try { supported && dir() != null && marker().exists() && PARTS.all { file(it).length() == it.size } } catch (_: Throwable) { false }

    // identyfikatory pobierań: „nazwa=id;…”
    private fun ids(): Map<String, Long> = (Prefs.sp.getString("parakeet_dl", "") ?: "").split(";").mapNotNull {
        val a = it.split("="); if (a.size == 2) a[1].toLongOrNull()?.let { id -> a[0] to id } else null }.toMap()
    private fun setIds(m: Map<String, Long>) = Prefs.sp.edit().putString("parakeet_dl", m.entries.joinToString(";") { "${it.key}=${it.value}" }).apply()

    val downloading: Boolean get() = ids().isNotEmpty()

    fun download(metered: Boolean) {
        if (!supported) { Notifier.toast("Rozpoznawanie mowy wymaga telefonu z 64-bitowym procesorem"); return }
        if (ready) return
        val d = dir() ?: run { Notifier.toast("Pamięć telefonu jest niedostępna"); return }
        if (d.usableSpace < totalBytes + 300L * 1024 * 1024) { Notifier.toast("Za mało miejsca: model zajmuje ${fmtBytes(totalBytes)}"); return }
        cancelDownload(); lastError = ""
        try {
            val dm = app.getSystemService(DownloadManager::class.java)
            val m = LinkedHashMap<String, Long>()
            for (p in PARTS) {
                val f = file(p)
                if (f.length() == p.size) continue
                f.delete()
                m[p.name] = dm.enqueue(DownloadManager.Request(Uri.parse(BASE + p.name))
                    .setTitle("Trener na wodzie: rozpoznawanie mowy").setDescription(p.name)
                    .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
                    .setAllowedOverMetered(metered).setAllowedOverRoaming(false)
                    .setDestinationInExternalFilesDir(app, "parakeet", p.name))
            }
            setIds(m)
            if (m.isEmpty()) check() else Notifier.toast("Pobieram model rozpoznawania mowy w tle")
        } catch (e: Throwable) { lastError = "pobieranie: ${e.message}"; Notifier.toast("Nie udało się zacząć pobierania") }
    }

    fun cancelDownload() {
        val m = ids()
        if (m.isNotEmpty()) try { app.getSystemService(DownloadManager::class.java).remove(*m.values.toLongArray()) } catch (_: Throwable) {}
        setIds(emptyMap())
    }

    fun delete() { cancelDownload(); try { marker().delete(); PARTS.forEach { file(it).delete() } } catch (_: Throwable) {} }

    /** Pobrano (bajty) i ewentualny powód czekania. */
    private fun progress(): Pair<Long, String> {
        val m = ids(); var got = 0L; var why = ""
        PARTS.filter { it.name !in m }.forEach { got += file(it).length() }
        try {
            app.getSystemService(DownloadManager::class.java).query(DownloadManager.Query().setFilterById(*m.values.toLongArray()))?.use { c ->
                while (c.moveToNext()) {
                    got += c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)).coerceAtLeast(0)
                    val st = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                    val r = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
                    if (st == DownloadManager.STATUS_PAUSED) why = if (r == DownloadManager.PAUSED_QUEUED_FOR_WIFI) " – czeka na Wi‑Fi" else " – czeka na internet"
                }
            }
        } catch (_: Throwable) {}
        return got to why
    }

    fun status(): String = when {
        !supported -> "Niedostępne: potrzebny 64-bitowy procesor."
        ready -> "Pobrany (${fmtBytes(totalBytes)}). Działa bez internetu."
        verifying -> "Sprawdzam pobrane pliki…"
        downloading -> { val (g, w) = progress(); "Pobieranie: ${(g * 100 / totalBytes).coerceIn(0, 100)}%$w. Dotknij, aby przerwać." }
        else -> "Niepobrany. Dotknij, aby pobrać ${fmtBytes(totalBytes)}." + if (lastError.isNotEmpty()) "\nOstatni błąd: $lastError" else ""
    }

    /** Po zakończeniu pobierania: rozmiar i suma kontrolna każdego pliku, potem model jest gotowy. */
    private fun check() {
        if (verifying) { recheck = true; return }
        recheck = false
        verifying = true
        Thread {
            var kick = false
            try {
                val dm = app.getSystemService(DownloadManager::class.java)
                var running = false; var failed = ""
                val m = ids()
                if (m.isNotEmpty()) dm.query(DownloadManager.Query().setFilterById(*m.values.toLongArray()))?.use { c ->
                    while (c.moveToNext()) when (c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))) {
                        DownloadManager.STATUS_FAILED -> failed = "pobieranie przerwane (kod ${c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))})"
                        DownloadManager.STATUS_SUCCESSFUL -> {}
                        else -> running = true
                    }
                }
                if (failed.isNotEmpty()) { lastError = failed; cancelKeepDone(); Notifier.toast("Model mowy: $failed") }
                else if (!running) {
                    val bad = PARTS.filter { file(it).length() != it.size || sha(file(it)) != it.sha }
                    setIds(emptyMap())
                    if (bad.isEmpty()) { marker().writeText("ok"); lastError = ""; kick = true; Notifier.toast("Rozpoznawanie mowy gotowe") }
                    else { bad.forEach { file(it).delete() }; lastError = "uszkodzony plik ${bad.first().name}"; Notifier.toast("Model mowy: ${lastError}. Pobierz ponownie.") }
                }
            } catch (e: Throwable) { lastError = "${e.message}" } finally { verifying = false }
            if (recheck && ids().isNotEmpty()) onMain { check() }
            if (kick) NoteStore.kick()
        }.start()
    }

    /** Usuwa nieudane pobierania, ale zostawia pliki już pobrane w całości. */
    private fun cancelKeepDone() {
        val dm = app.getSystemService(DownloadManager::class.java)
        for ((n, id) in ids()) { val p = PARTS.firstOrNull { it.name == n } ?: continue; if (file(p).length() != p.size) dm.remove(id) }
        setIds(emptyMap())
    }

    private fun sha(f: File): String {
        val md = MessageDigest.getInstance("SHA-256"); val b = ByteArray(1 shl 18)
        f.inputStream().use { while (true) { val n = it.read(b); if (n < 0) break; md.update(b, 0, n) } }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /** Tekst z próbek 16 kHz mono. Model jest wczytywany na czas pracy i zwalniany (zajmuje ok. 1 GB pamięci). */
    fun transcribe(parts: List<ShortArray>): String {
        val d = dir() ?: throw IllegalStateException("pamięć telefonu jest niedostępna")
        val rec = OfflineRecognizer(null, OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80, dither = 0f),
            modelConfig = OfflineModelConfig(
                transducer = OfflineTransducerModelConfig(File(d, "encoder.int8.onnx").path, File(d, "decoder.int8.onnx").path, File(d, "joiner.int8.onnx").path),
                tokens = File(d, "tokens.txt").path, modelType = "nemo_transducer", numThreads = 4)))
        try {
            return parts.map { p ->
                val s = rec.createStream()
                try {
                    s.acceptWaveform(FloatArray(p.size) { p[it] / 32768f }, 16000)
                    rec.decode(s); rec.getResult(s).text.trim()
                } finally { s.release() }
            }.filter { it.isNotEmpty() }.joinToString(" ")
        } finally { rec.release() }
    }

    fun askDownload(a: android.app.Activity) {
        if (ready) return
        if (downloading) {
            MaterialAlertDialogBuilder(a).setTitle("Rozpoznawanie mowy").setMessage(status())
                .setPositiveButton("Pobieraj dalej", null).setNegativeButton("Przerwij") { _, _ -> cancelDownload() }.show()
            return
        }
        MaterialAlertDialogBuilder(a).setTitle("Pobrać rozpoznawanie mowy?")
            .setMessage("Model Parakeet zajmuje ${fmtBytes(totalBytes)}. Pobiera się raz, w tle, a potem zamienia notatki na tekst w telefonie, bez internetu.\n\nNotatki nagrane wcześniej poczekają i zamienią się na tekst same.")
            .setPositiveButton("Przez Wi‑Fi") { _, _ -> download(false) }
            .setNeutralButton("Także przez dane") { _, _ -> download(true) }
            .setNegativeButton("Później", null).show()
    }
}
