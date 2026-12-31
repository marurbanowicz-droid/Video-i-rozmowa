package pl.trener.nawodzie

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer

/**
 * Surowe klatki filmu przerwanego w trakcie. Plik MP4 dostaje spis klatek dopiero przy zatrzymaniu nagrania, więc po nagłym zamknięciu
 * aplikacji żaden odtwarzacz go nie otworzy – ale same klatki są w pliku jedna za drugą, każda część poprzedzona swoją długością.
 */
object RawFilm {
    class Frame(val pos: Long, val len: Int, val key: Boolean)
    private const val MAX_PART = 48 * 1024 * 1024

    private fun int32(b: ByteArray, o: Int) = ((b[o].toInt() and 0xff) shl 24) or ((b[o + 1].toInt() and 0xff) shl 16) or ((b[o + 2].toInt() and 0xff) shl 8) or (b[o + 3].toInt() and 0xff)

    /** Początek danych obrazu (za nagłówkiem „mdat”) albo -1. */
    private fun dataStart(r: RandomAccessFile): Long {
        val b = ByteArray(16); var p = 0L; val size = r.length()
        repeat(20) {
            if (p + 16 > size) return -1
            r.seek(p); r.readFully(b)
            val n = int32(b, 0).toLong() and 0xffffffffL; val type = String(b, 4, 4, Charsets.ISO_8859_1)
            if (type == "mdat") return p + if (n == 1L) 16 else 8
            if (n < 8) return -1
            p += n
        }
        return -1
    }

    /** Spis klatek odtworzony z danych. Ostatnia klatka mogła zostać zapisana tylko częściowo, więc ją pomijamy. */
    fun scan(f: File, hevc: Boolean): List<Frame> {
        val out = ArrayList<Frame>()
        RandomAccessFile(f, "r").use { r ->
            val size = r.length(); var p = dataStart(r)
            if (p < 0) return out
            val b = ByteArray(8); var start = -1L; var key = false; var picture = false
            while (p + 8 <= size) {
                r.seek(p); r.readFully(b)
                val n = int32(b, 0)
                if (n < 2 || n > MAX_PART || p + 4 + n > size) break
                val h = b[4].toInt() and 0xff
                val t = if (hevc) (h shr 1) and 0x3f else h and 0x1f
                val known = if (hevc) t <= 9 || t in 16..21 || t in 32..40 else t in 1..12
                if (h and 0x80 != 0 || !known) break                       // to już nie są dane obrazu
                val pic = if (hevc) t <= 31 else t <= 5
                val tail = if (hevc) t in 36..38 || t == 40 else t in 10..12   // dodatki na końcu klatki
                val first = pic && (b[if (hevc) 6 else 5].toInt() and 0x80) != 0
                if (picture && !tail && (first || !pic)) { out.add(Frame(start, (p - start).toInt(), key)); start = -1; key = false; picture = false }
                if (start < 0) start = p
                if (pic) { picture = true; if (if (hevc) t in 16..21 else t == 5) key = true }
                p += 4L + n
            }
        }
        val k = out.indexOfFirst { it.key }
        return if (k < 0) emptyList() else out.subList(k, out.size)
    }

    /** Klatka w postaci, jaką przyjmuje MediaMuxer: długości zamienione na znaczniki 00 00 00 01. */
    fun read(r: RandomAccessFile, f: Frame, dst: ByteArray) {
        r.seek(f.pos); r.readFully(dst, 0, f.len)
        var o = 0
        while (o + 4 <= f.len) {
            val n = int32(dst, o)
            dst[o] = 0; dst[o + 1] = 0; dst[o + 2] = 0; dst[o + 3] = 1
            o += 4 + n
        }
    }
}

/**
 * Odzyskiwanie przerwanych nagrań. Klatki daje [RawFilm], czasy – dziennik klatek prowadzony w czasie nagrywania ([FrameLog]),
 * a opis obrazu, bez którego nie da się go rozkodować, pochodzi z ostatniego udanego nagrania o tych samych ustawieniach.
 */
object Rescue {
    private const val TAG = "Rescue"
    private fun pattern(ctx: Context, key: String) =
        File(File(ctx.filesDir, "wzorce").apply { mkdirs() }, key.replace(Regex("[^A-Za-z0-9.-]"), "_") + ".json")

    private val INTS = listOf(MediaFormat.KEY_WIDTH, MediaFormat.KEY_HEIGHT, MediaFormat.KEY_ROTATION, MediaFormat.KEY_PROFILE, MediaFormat.KEY_LEVEL,
        MediaFormat.KEY_COLOR_STANDARD, MediaFormat.KEY_COLOR_RANGE, MediaFormat.KEY_COLOR_TRANSFER)

    /** Po udanym nagraniu: zapamiętuje opis obrazu. [skip] – ile klatek z dziennika było przed pierwszą klatką filmu. */
    fun remember(ctx: Context, key: String, video: File, skip: Int) {
        val ex = MediaExtractor()
        try {
            ex.setDataSource(video.absolutePath)
            val f = (0 until ex.trackCount).map { ex.getTrackFormat(it) }.firstOrNull { it.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true } ?: return
            val o = JSONObject().put("mime", f.getString(MediaFormat.KEY_MIME)).put("skip", skip.coerceIn(0, 60))
            for (k in INTS) if (f.containsKey(k)) o.put(k, f.getInteger(k))
            for (k in listOf("csd-0", "csd-1", "csd-2")) f.getByteBuffer(k)?.let { b -> val a = ByteArray(b.remaining()); b.duplicate().get(a); o.put(k, Base64.encodeToString(a, Base64.NO_WRAP)) }
            if (o.has("csd-0")) pattern(ctx, key).writeText(o.toString())
        } catch (e: Throwable) { Log.w(TAG, "remember", e) } finally { try { ex.release() } catch (_: Throwable) {} }
    }

    fun hasPattern(ctx: Context, key: String) = key.isNotEmpty() && pattern(ctx, key).exists()

    /** Odzyskany film: klatki, ich czasy w pliku (µs od pierwszej) i dziennik z czasami zrobienia klatek. */
    class Film(private val file: File, private val fmt: MediaFormat, val frames: List<RawFilm.Frame>, val pts: LongArray,
               val logPts: LongArray, val logCap: LongArray, val skip: Int) {
        val durUs: Long get() = if (pts.isEmpty()) 0L else pts.last() + step
        private val step: Long get() = if (pts.size > 1) pts.last() / (pts.size - 1) else 33_333L

        fun source(): Muxer.Source = object : Muxer.Source {
            private val r = RandomAccessFile(file, "r")
            private var i = 0
            private var a = ByteArray(1 shl 20)
            override val fmt = this@Film.fmt
            override val t0 = 0L
            override val durUs = this@Film.durUs
            override var time = 0L; private set
            override var key = false; private set
            override fun next(buf: ByteBuffer): Int {
                if (i >= frames.size) return -1
                val f = frames[i]
                if (a.size < f.len) a = ByteArray(f.len + (f.len shr 2))
                RawFilm.read(r, f, a)
                buf.clear(); buf.put(a, 0, f.len); buf.flip()
                time = pts[i]; key = f.key; i++
                return f.len
            }
            override fun close() { try { r.close() } catch (_: Exception) {} }
        }
    }

    /** null – w pliku nie ma czego ratować (nagranie urwało się w pierwszych chwilach). */
    fun open(ctx: Context, video: File, key: String, log: File): Film? {
        val o = JSONObject(pattern(ctx, key).readText())
        val mime = o.getString("mime")
        val fmt = MediaFormat.createVideoFormat(mime, o.getInt(MediaFormat.KEY_WIDTH), o.getInt(MediaFormat.KEY_HEIGHT))
        for (k in INTS) if (o.has(k)) fmt.setInteger(k, o.getInt(k))
        for (k in listOf("csd-0", "csd-1", "csd-2")) if (o.has(k)) fmt.setByteBuffer(k, ByteBuffer.wrap(Base64.decode(o.getString(k), Base64.NO_WRAP)))
        val frames = RawFilm.scan(video, mime == MediaFormat.MIMETYPE_VIDEO_HEVC)
        if (frames.size < 10) return null
        fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, frames.maxOf { it.len })
        val (p, c) = FrameLog.read(log)
        val skip = o.optInt("skip").let { if (it < p.size) it else 0 }
        val step = if (p.size > 1) (p.last() - p[0]) / (p.size - 1) else 33_333_333L
        val pts = LongArray(frames.size)
        for (i in 1 until pts.size) {
            val t = if (skip + i < p.size) (p[skip + i] - p[skip]) / 1000 else pts[i - 1] + step / 1000
            pts[i] = maxOf(t, pts[i - 1] + 1)
        }
        return Film(video, fmt, frames, pts, p, c, skip)
    }
}
