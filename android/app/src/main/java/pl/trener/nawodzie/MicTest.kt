package pl.trener.nawodzie

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.core.content.FileProvider
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File
import java.io.RandomAccessFile
import java.util.Locale
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Próba dźwięku: 20 s z dwóch mikrofonów naraz w trakcie sesji. U trenera – mikrofon rozmowy (zwykle słuchawki) i mikrofon telefonu,
 * u zawodnika – mikrofon rozmowy z wyciszaniem telefonu i ten sam mikrofon bez obróbki. Pliki można od razu udostępnić.
 */
object MicTest {
    private const val SECS = 20
    private class Wav(val f: File) {
        private val o = RandomAccessFile(f, "rw").apply { setLength(0); write(ByteArray(44)) }
        var rate = 0; private var ch = 1; private var n = 0L; private var e = 0.0; private var pk = 0
        @Synchronized fun add(b: ByteArray, len: Int, r: Int, c: Int) {
            if (closed) return
            if (rate == 0) { rate = r; ch = c }
            o.write(b, 0, len)
            var i = 0
            while (i + 1 < len) { val v = (b[i + 1].toInt() shl 8) or (b[i].toInt() and 255); e += v.toDouble() * v; pk = max(pk, kotlin.math.abs(v)); n++; i += 2 }
        }
        private var closed = false
        @Synchronized fun close() {
            if (closed) return
            closed = true
            val h = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN); val d = (n * 2).toInt(); val r = if (rate == 0) 48000 else rate
            h.put("RIFF".toByteArray()).putInt(36 + d).put("WAVEfmt ".toByteArray()).putInt(16).putShort(1).putShort(ch.toShort()).putInt(r).putInt(r * 2 * ch).putShort((2 * ch).toShort()).putShort(16).put("data".toByteArray()).putInt(d)
            o.seek(0); o.write(h.array()); o.close()
        }
        val secs get() = if (rate == 0) 0.0 else n / (rate.toDouble() * ch)
        /** Czy mikrofon naprawdę coś łapie, a nie oddaje samą ciszę. */
        val alive get() = pk > 8 && secs > SECS * 0.7
        fun line() = String.format(Locale.US, "%.1f s, %d Hz, średnio %.0f dB, szczyt %.0f dB", secs, rate, 20 * log10(sqrt(e / max(1L, n)) / 32768 + 1e-6), 20 * log10(pk / 32768.0 + 1e-6))
    }

    fun ask(a: Activity, coach: Boolean) {
        if (!Engine.active) { Notifier.toast(if (coach) "Najpierw rozpocznij sesję (Jestem trenerem), a potem wróć tutaj" else "Najpierw dołącz do trenera, a potem wróć tutaj"); return }
        if (CamRec.recording != null || VoiceNote.recording) { Notifier.toast("Próbę zrobisz po zakończeniu nagrywania"); return }
        MaterialAlertDialogBuilder(a).setTitle("Próba dźwięku")
            .setMessage((if (coach) "Załóż słuchawki, tak jak na treningu. Telefon nagra przez $SECS s jednocześnie słuchawki i własny mikrofon.\n\nPowiedz kilka zdań, zagwiżdż i włącz pikanie zegarka."
                else "Trzymaj telefon tak, jak na treningu. Telefon nagra przez $SECS s Twój głos z wyciszaniem szumów i bez niego.\n\nPowiedz kilka zdań, najlepiej na wietrze.") + " Na koniec wyślesz pliki jednym przyciskiem.")
            .setPositiveButton("Zacznij") { _, _ -> run(a, coach) }.setNegativeButton("Anuluj", null).show()
    }

    @SuppressLint("MissingPermission")
    private fun run(a: Activity, coach: Boolean) {
        val dir = File(a.cacheDir, "proba").apply { deleteRecursively(); mkdirs() }
        val who = if (coach) "trener" else "zawodnik"
        val w1 = Wav(File(dir, "${who}_rozmowa.wav")); val w2 = Wav(File(dir, if (coach) "trener_mikrofon-telefonu.wav" else "zawodnik_bez-obrobki.wav"))
        val am = a.getSystemService(AudioManager::class.java)
        val log = StringBuilder("Próba dźwięku ($who), wersja ${BuildConfig.VERSION_NAME}, ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}\n")
        val msg = a.text("", 16f).apply { setPadding(a.dp(24), a.dp(16), a.dp(24), a.dp(8)) }
        val dlg = MaterialAlertDialogBuilder(a).setTitle("Nagrywam próbę").setView(msg).setCancelable(false).show()
        Engine.testSink = { b, r, c -> w1.add(b, b.size, r, c) }
        Thread {
            var err = ""; var route = "?"
            try {
                val src = if (coach) MediaRecorder.AudioSource.CAMCORDER else MediaRecorder.AudioSource.UNPROCESSED
                val fmt = AudioFormat.Builder().setSampleRate(48000).setChannelMask(AudioFormat.CHANNEL_IN_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()
                val rec = AudioRecord.Builder().setAudioSource(src).setAudioFormat(fmt).setBufferSizeInBytes(max(AudioRecord.getMinBufferSize(48000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT), 19200)).build()
                try {
                    am.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }?.let { log.append("wybrany mikrofon telefonu: ${rec.setPreferredDevice(it)}\n") }
                    rec.startRecording()
                    val b = ByteArray(9600); val t0 = System.currentTimeMillis()
                    while (System.currentTimeMillis() - t0 < SECS * 1000L) {
                        val n = rec.read(b, 0, b.size)
                        if (n < 0) { err = "błąd odczytu $n"; break }
                        w2.add(b, n, 48000, 1)
                        val left = SECS - (System.currentTimeMillis() - t0) / 1000; onMain { msg.text = "Mów, zostało $left s" }
                    }
                    route = dev(rec.routedDevice)
                    if (Build.VERSION.SDK_INT >= 29) am.activeRecordingConfigurations.forEach { log.append("nagrywa: źródło ${it.clientAudioSource}, urządzenie ${dev(it.audioDevice)}, wyciszone przez system: ${it.isClientSilenced}\n") }
                    rec.stop()
                } finally { rec.release() }
            } catch (e: Throwable) { Log.w("MicTest", "run", e); err = "${e.message}" }
            Engine.testSink = null; w1.close(); w2.close()
            if (Build.VERSION.SDK_INT >= 31) log.append("urządzenie rozmowy: ${dev(am.communicationDevice)}\n")
            log.append("rozmowa: ${w1.line()}\n${if (coach) "mikrofon telefonu" else "bez obróbki"} ($route): ${w2.line()}\n"); if (err.isNotEmpty()) log.append("błąd: $err\n")
            File(dir, "${who}_opis.txt").writeText(log.toString()); Log.i("MicTest", log.toString())
            onMain {
                try { dlg.dismiss() } catch (_: Exception) {}
                if (a.isFinishing || a.isDestroyed) return@onMain
                val res = when { w1.alive && w2.alive -> "Oba mikrofony nagrywały naraz."; w2.alive -> "Mikrofon rozmowy milczał."; w1.alive -> "Drugi mikrofon milczał: telefon nie pozwala nagrywać z obu naraz."; else -> "Żaden mikrofon nic nie złapał." }
                MaterialAlertDialogBuilder(a).setTitle("Próba gotowa").setMessage("$res\n\nWyślij pliki, a sprawdzę, co da się z nich odzyskać.").setPositiveButton("Udostępnij pliki") { _, _ -> share(a, dir) }.setNegativeButton("Zamknij", null).show()
            }
        }.start()
    }

    private fun dev(d: AudioDeviceInfo?) = if (d == null) "nieznane" else when (d.type) {
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "mikrofon telefonu"; AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "głośnik telefonu"; AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth (SCO)"; 26 -> "Bluetooth (BLE)"; else -> "typ ${d.type}"
    } + " ${d.productName}"

    private fun share(a: Activity, dir: File) {
        try {
            val u = ArrayList<Uri>(); dir.listFiles()?.sorted()?.forEach { u.add(FileProvider.getUriForFile(a, a.packageName + ".files", it)) }
            val i = Intent(Intent.ACTION_SEND_MULTIPLE).setType("*/*").putParcelableArrayListExtra(Intent.EXTRA_STREAM, u).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            i.clipData = ClipData.newUri(a.contentResolver, "Próba", u[0]).apply { for (k in 1 until u.size) addItem(ClipData.Item(u[k])) }
            a.startActivity(Intent.createChooser(i, "Próba dźwięku"))
        } catch (e: Exception) { Log.w("MicTest", "share", e); Notifier.toast("Nie udało się otworzyć okna udostępniania") }
    }
}
