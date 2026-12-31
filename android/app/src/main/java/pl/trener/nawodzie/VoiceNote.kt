package pl.trener.nawodzie

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Notatka głosowa: nagrywa dźwięk z tego samego mikrofonu, który obsługuje rozmowę i nagrywanie wideo
 * (więc działa równolegle z nimi), na czas notatki wstrzymuje wysyłanie głosu do zawodników,
 * a po zakończeniu oddaje dźwięk do kolejki notatek ([NoteStore]).
 * Pliki zapisywane w telefonie trafiają do: Dokumenty / TrenerNaWodzie / Notatki.
 */
object VoiceNote {
    @Volatile var recording = false; private set
    @Volatile var startedAt = 0L; private set
    private val jobs = java.util.concurrent.atomic.AtomicInteger(0)
    /** Czy trwa zapis którejś notatki – aplikacja nie zamyka się, dopóki się nie skończy. */
    val processing: Boolean get() = jobs.get() > 0

    private val lock = Any()
    private var out: OutputStream? = null
    private var pcm: File? = null
    private var rate = 0
    private var channels = 1
    private var takenMs = 0L

    fun toggle(ctx: Context) { if (recording) stop(ctx) else start(ctx) }

    fun start(ctx: Context) {
        if (recording) return
        if (Engine.role == Engine.Role.NONE) { Notifier.toast("Notatkę można nagrać w trakcie sesji"); return }
        val app = ctx.applicationContext
        takenMs = System.currentTimeMillis()
        val f = File(app.filesDir, "note_$takenMs.pcm"); val mf = metaOf(f)
        try { synchronized(lock) { out = BufferedOutputStream(FileOutputStream(f), 1 shl 16) } } catch (e: Exception) { Notifier.toast("Nie można zacząć notatki: ${e.message}"); return }
        pcm = f; rate = 0; channels = 1
        Engine.noteSink = { b, r, c ->
            synchronized(lock) {
                if (rate == 0) { rate = r; channels = c; try { mf.writeText("$r,$c") } catch (_: Exception) {} }   // potrzebne, gdyby aplikacja została zamknięta w trakcie
                try { out?.write(b) } catch (_: Exception) {}
            }
        }
        Engine.setNoteMute(true)
        recording = true; startedAt = takenMs
        Notifier.beep("ptt")
        Notifier.toast("Notatka: nagrywam. Zawodnicy w tym czasie Cię nie słyszą.")
    }

    fun stop(ctx: Context) {
        if (!recording) return
        recording = false
        Engine.noteSink = null
        Engine.setNoteMute(false)
        Notifier.beep("ptt_off")
        val f = pcm; var r = 0; var c = 1
        synchronized(lock) { try { out?.flush(); out?.close() } catch (_: Exception) {}; out = null; r = rate; c = channels }
        val rr = r; val cc = c
        pcm = null
        val app = ctx.applicationContext
        if (f == null || rr <= 0 || f.length() < rr * 2L * cc / 5) { f?.let { it.delete(); metaOf(it).delete() }; Notifier.toast("Notatka jest pusta – nie zapisano"); return }
        jobs.incrementAndGet()
        val t = takenMs
        Thread {
            try { process(app, f, rr, cc, t); f.delete(); metaOf(f).delete() }
            catch (e: Throwable) { Notifier.toast("Notatka czeka na zapis (${e.message?.take(40)}). Spróbuję przy następnym uruchomieniu") }
            finally { jobs.decrementAndGet() }
        }.start()
    }

    private fun metaOf(f: File) = File(f.parentFile, f.nameWithoutExtension + ".meta")

    /** Start aplikacji: notatki, których zapis się nie udał albo przerwało je zamknięcie aplikacji. */
    fun recover(ctx: Context) {
        val app = ctx.applicationContext
        val left = app.filesDir.listFiles { f -> f.name.startsWith("note_") && f.name.endsWith(".pcm") }?.filter { it != pcm }?.sortedBy { it.name } ?: return
        if (left.isEmpty()) return
        jobs.incrementAndGet()
        Thread {
            try {
                for (f in left) {
                    val t = f.nameWithoutExtension.removePrefix("note_").toLongOrNull()
                    val m = try { metaOf(f).readText().trim().split(",").map { it.toInt() } } catch (_: Exception) { listOf(48000, 1) }   // starsze wersje nie zapisywały opisu
                    if (t == null || NoteStore.list.any { it.id == t } || f.length() < m[0] * 2L * m[1] / 5) { f.delete(); metaOf(f).delete(); continue }
                    val hm = SimpleDateFormat("dd.MM HH:mm", Locale.US).format(Date(t))
                    try { process(app, f, m[0], m[1], t); f.delete(); metaOf(f).delete(); Notifier.toast("Odzyskano notatkę z $hm") }
                    catch (e: Throwable) { android.util.Log.w("VoiceNote", "recover", e); Notifier.toast("Notatka z $hm nadal czeka na zapis (${e.message?.take(40)})") }
                }
            } finally { jobs.decrementAndGet() }
        }.start()
    }

    /** Dźwięk trafia do kolejki notatek; co z nim zrobić, wybiera użytkownik (albo ustawienia domyślne). */
    private fun process(ctx: Context, raw: File, rate: Int, ch: Int, t: Long) {
        val s = Transcriber.to16k(raw, rate, ch)
        val lvl = Transcriber.speechLevel(s)
        if (lvl < -50) { Notifier.toast("Notatka jest pusta (cisza) – nie zapisano"); return }
        val n = NoteStore.Note(t).apply { ms = s.size / 16L; quiet = lvl < -26 }
        NoteStore.pcm(n).outputStream().use { o ->
            val b = java.nio.ByteBuffer.allocate(s.size * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN); b.asShortBuffer().put(s); o.write(b.array())
        }
        encodeM4a(raw, rate, ch, NoteStore.m4a(n))
        NoteStore.add(n)
    }

    /** Zapisuje plik w „Dokumenty/TrenerNaWodzie/Notatki”; gdy system nie pozwala na dźwięk w Dokumentach – w Nagraniach. */
    fun saveFile(ctx: Context, name: String, mime: String, src: File, audio: Boolean, sub: String = "Notatki", replace: Boolean = false): Uri? {
        val rel = "Documents/TrenerNaWodzie/$sub"
        if (Build.VERSION.SDK_INT >= 29) {
            val attempts = buildList {
                add(MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to rel)
                if (audio) add(MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to
                    (if (Build.VERSION.SDK_INT >= 31) "Recordings/TrenerNaWodzie" else "Music/TrenerNaWodzie"))
            }
            for ((coll, path) in attempts) {
                var uri: Uri? = null
                try {
                    val cv = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, name); put(MediaStore.MediaColumns.MIME_TYPE, mime)
                        put(MediaStore.MediaColumns.RELATIVE_PATH, path); put(MediaStore.MediaColumns.IS_PENDING, 1)
                    }
                    // nowa wersja tego samego pliku: bez usunięcia starej Android dopisałby do nazwy „(1)”
                    if (replace) ctx.contentResolver.delete(coll, "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.RELATIVE_PATH}=?", arrayOf(name, "$path/"))
                    uri = ctx.contentResolver.insert(coll, cv) ?: continue
                    ctx.contentResolver.openOutputStream(uri)!!.use { o -> FileInputStream(src).use { it.copyTo(o) } }
                    ctx.contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                    return uri
                } catch (_: Exception) { uri?.let { try { ctx.contentResolver.delete(it, null, null) } catch (_: Exception) {} } }
            }
            return null
        }
        return try {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "TrenerNaWodzie/$sub").apply { mkdirs() }
            val f = File(dir, name); src.copyTo(f, true)
            android.media.MediaScannerConnection.scanFile(ctx, arrayOf(f.absolutePath), arrayOf(mime), null)
            Uri.fromFile(f)
        } catch (_: Exception) { null }
    }

    /** PCM 16-bit → AAC w kontenerze .m4a (64 kb/s – wystarczy dla mowy). */
    fun encodeM4a(pcm: File, sr: Int, ch: Int, dst: File) {
        val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sr, ch).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 64_000 * ch)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        val muxer = MediaMuxer(dst.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        val inp = BufferedInputStream(FileInputStream(pcm), 1 shl 16)
        val info = MediaCodec.BufferInfo()
        val bpf = 2 * ch
        var track = -1; var started = false
        try {
            codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE); codec.start()
            var frames = 0L; var inDone = false; var outDone = false
            val tmp = ByteArray(8192)
            while (!outDone) {
                if (!inDone) {
                    val idx = codec.dequeueInputBuffer(10_000)
                    if (idx >= 0) {
                        val ib = codec.getInputBuffer(idx)!!; ib.clear()
                        val want = minOf(ib.remaining(), tmp.size) / bpf * bpf
                        var n = 0
                        while (n < want) { val r = inp.read(tmp, n, want - n); if (r <= 0) break; n += r }
                        n = n / bpf * bpf
                        val pts = frames * 1_000_000L / sr
                        if (n <= 0) { codec.queueInputBuffer(idx, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true }
                        else { ib.put(tmp, 0, n); codec.queueInputBuffer(idx, 0, n, pts, 0); frames += n / bpf }
                    }
                }
                val o = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> { track = muxer.addTrack(codec.outputFormat); muxer.start(); started = true }
                    o >= 0 -> {
                        val ob = codec.getOutputBuffer(o)!!
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0 && started) {
                            ob.position(info.offset); ob.limit(info.offset + info.size); muxer.writeSampleData(track, ob, info)
                        }
                        codec.releaseOutputBuffer(o, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outDone = true
                    }
                }
            }
        } finally {
            try { inp.close() } catch (_: Exception) {}
            try { codec.stop() } catch (_: Exception) {}
            try { codec.release() } catch (_: Exception) {}
            try { if (started) muxer.stop() } catch (_: Exception) {}
            try { muxer.release() } catch (_: Exception) {}
        }
    }
}
