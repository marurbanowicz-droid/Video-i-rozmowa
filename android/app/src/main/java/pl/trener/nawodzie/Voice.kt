package pl.trener.nawodzie

import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.TreeMap
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/*
 * Głos zawodników w filmie trenera. Bez zależności od Androida – sprawdzane na komputerze, także z gubieniem wiadomości.
 *
 *  - [VoiceOut]: telefon zawodnika zapisuje swój mikrofon (16 kHz) w kawałkach po ok. 1 s i trzyma je, aż trener potwierdzi odbiór.
 *  - [VoiceIn]: telefon trenera odbiera kawałki po kolei i dopisuje do pliku przy nagraniu.
 *  - [VoiceTrack]: układa głosy na osi czasu filmu, zostawia samą mowę i wyrównuje głośność.
 */

/** Kawałek głosu: [seq] – numer, [t] – zegar telefonu zawodnika (ns) w pierwszej próbce, [pcm] – 16 kHz mono; pusty kończy nagranie. */
class VoicePiece(val id: Long, val seq: Int, val t: Long, val pcm: ShortArray) {
    /** Zapis do wysłania i do pliku: próbki spakowane do 4 bitów (IMA ADPCM, ok. 8 kB na sekundę). */
    fun pack(): ByteArray {
        val b = ByteBuffer.allocate(HEAD + (pcm.size + 1) / 2)
        b.putInt(MAGIC).putLong(id).putInt(seq).putLong(t).putInt(pcm.size)
        var p = if (pcm.isEmpty()) 0 else pcm[0].toInt(); var i = 20
        b.putShort(p.toShort()).put(i.toByte()); var hold = 0
        for ((k, v) in pcm.withIndex()) {
            val st = STEP[i]; var d = v - p; var c = 0
            if (d < 0) { c = 8; d = -d }
            var s = st; if (d >= s) { c = c or 4; d -= s }; s = s shr 1; if (d >= s) { c = c or 2; d -= s }; s = s shr 1; if (d >= s) c = c or 1
            p = step(p, st, c); i = (i + IDX[c and 7]).coerceIn(0, 88)
            if (k and 1 == 0) hold = c else b.put((hold or (c shl 4)).toByte())
        }
        if (pcm.size and 1 == 1) b.put(hold.toByte())
        return b.array()
    }

    companion object {
        const val MAGIC = 0x544E5631      // „TNV1”; wiadomości tekstowe zaczynają się od „{”
        const val HEAD = 31
        private val IDX = intArrayOf(-1, -1, -1, -1, 2, 4, 6, 8)
        private val STEP = intArrayOf(7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31, 34, 37, 41, 45, 50, 55, 60, 66, 73, 80, 88, 97, 107, 118, 130, 143, 157, 173, 190, 209, 230, 253, 279, 307,
            337, 371, 408, 449, 494, 544, 598, 658, 724, 796, 876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066, 2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358, 5894, 6484, 7132, 7845, 8630, 9493,
            10442, 11487, 12635, 13899, 15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767)
        private fun step(p: Int, st: Int, c: Int): Int {
            var d = st shr 3; if (c and 4 != 0) d += st; if (c and 2 != 0) d += st shr 1; if (c and 1 != 0) d += st shr 2
            return (if (c and 8 != 0) p - d else p + d).coerceIn(-32768, 32767)
        }
        fun isVoice(b: ByteArray) = b.size >= HEAD && ByteBuffer.wrap(b).int == MAGIC
        /** null – uszkodzony zapis. */
        fun unpack(a: ByteArray): VoicePiece? {
            if (!isVoice(a)) return null
            val b = ByteBuffer.wrap(a); b.int
            val id = b.long; val seq = b.int; val t = b.long; val n = b.int
            if (n < 0 || n > 64000 || a.size != HEAD + (n + 1) / 2 || seq < 0) return null
            var p = b.short.toInt(); var i = b.get().toInt().coerceIn(0, 88)
            return VoicePiece(id, seq, t, ShortArray(n) { k ->
                val v = a[HEAD + k / 2].toInt(); val c = (if (k and 1 == 0) v else v shr 4) and 15
                p = step(p, STEP[i], c); i = (i + IDX[c and 7]).coerceIn(0, 88); p.toShort()
            })
        }
    }
}

/** Nagranie u zawodnika. [mic] dostaje kolejne porcje z mikrofonu; przerwa (wyciszenie, puszczony przycisk „mów”) zaczyna nowy kawałek. */
class VoiceOut(val id: Long) {
    private val pieces = TreeMap<Int, ByteArray>()
    private var seq = 0; private var sent = 0; private var acked = -1; private var ackAt = 0L
    private var buf = FloatArray(0); private var fill = 0; private var pre = 0; private var rate = 0; private var t0 = 0L
    var ended = false; private set
    val done: Boolean @Synchronized get() = ended && acked >= seq - 1
    @Volatile var heard = 0L                // kiedy trener ostatnio potwierdził, że film jeszcze trwa

    /** [t] – zegar telefonu (ns) w pierwszej próbce porcji; [open] – czy mikrofon jest włączony. */
    @Synchronized fun mic(b: ByteArray, sr: Int, ch: Int, t: Long, open: Boolean) {
        if (ended) return
        val n = b.size / 2 / ch
        val gap = rate != 0 && kotlin.math.abs(t - (t0 + (fill - pre) * 1_000_000_000L / rate)) > 60_000_000L
        if (!open || sr != rate || gap) cut()
        if (!open) return
        if (rate == 0) { rate = sr; t0 = t; fill = 0; pre = 0 }
        if (buf.size < fill + n) buf = buf.copyOf(max(fill + n, sr * 2))
        for (i in 0 until n) { var s = 0; for (c in 0 until ch) { val k = (i * ch + c) * 2; s += (b[k + 1].toInt() shl 8) or (b[k].toInt() and 255) }; buf[fill++] = s / (32768f * ch) }
        // sekunda dźwięku i zapas po obu stronach dla filtra zmiany próbkowania
        if (fill >= pre + sr + sr / 50) {
            val y = Clean.resample(buf.copyOf(fill), sr, Clean.SR); val a = (pre.toLong() * Clean.SR / sr).toInt()
            put(y.copyOfRange(a, a + Clean.SR)); val keep = pre + sr - sr / 50
            System.arraycopy(buf, keep, buf, 0, fill - keep); fill -= keep; pre = sr / 50; t0 += 1_000_000_000L
        }
    }
    private fun put(y: FloatArray) { pieces[seq] = VoicePiece(id, seq, t0, ShortArray(y.size) { (y[it] * 32768f).toInt().coerceIn(-32768, 32767).toShort() }).pack(); seq++ }
    private fun cut() {
        if (rate != 0 && fill - pre > rate / 20) { val y = Clean.resample(buf.copyOf(fill), rate, Clean.SR); val a = (pre.toLong() * Clean.SR / rate).toInt(); if (y.size > a) put(y.copyOfRange(a, y.size)) }
        rate = 0; fill = 0; pre = 0
    }
    /** Koniec zapisu mikrofonu bez zamykania nagrania. */
    @Synchronized fun pause() { if (!ended) cut() }
    /** [until] – koniec filmu na zegarze tego telefonu (0 – nieznany): późniejszych, niewysłanych kawałków nie trzeba dosyłać. */
    @Synchronized fun end(until: Long = 0) {
        if (ended) return
        cut()
        if (until > 0) while (seq - 1 > acked && seq - 1 >= sent && (pieces[seq - 1]?.let { ByteBuffer.wrap(it).getLong(16) } ?: 0) > until) { seq--; pieces.remove(seq) }
        pieces[seq] = VoicePiece(id, seq, 0, ShortArray(0)).pack(); seq++; ended = true }

    /** Następny kawałek do wysłania albo null. Bez potwierdzenia przez 4 s wysyła od nowa od pierwszego niepotwierdzonego. */
    @Synchronized fun next(now: Long): ByteArray? {
        if (sent > acked + 1 && now - ackAt > 4000) { sent = acked + 1; ackAt = now }
        val p = pieces[sent] ?: return null
        if (sent == acked + 1) ackAt = now
        sent++; return p
    }
    @Synchronized fun ack(to: Int, now: Long) {
        if (to <= acked || to >= seq) return
        acked = to; ackAt = now; if (sent <= to) sent = to + 1
        pieces.headMap(to, true).clear()
    }
}

/** Odbiór u trenera: kawałki przyjmowane po kolei, plik [f] można czytać w każdej chwili i dokończyć po ponownym uruchomieniu aplikacji. */
class VoiceIn(val f: File) {
    var next = 0; private set
    var ended = false; private set
    init { read(f) { next = it.seq + 1; if (it.pcm.isEmpty()) ended = true } }
    /** Zwraca numer ostatniego przyjętego kawałka (do potwierdzenia). */
    @Synchronized fun add(raw: ByteArray): Int {
        val p = VoicePiece.unpack(raw) ?: return next - 1
        if (p.seq == next) {
            FileOutputStream(f, true).use { it.write(ByteBuffer.allocate(4 + raw.size).putInt(raw.size).put(raw).array()) }
            next++; if (p.pcm.isEmpty()) ended = true
        }
        return next - 1
    }
    companion object {
        fun read(f: File, each: (VoicePiece) -> Unit) {
            if (!f.exists()) return
            var good = 0L
            DataInputStream(f.inputStream().buffered(1 shl 16)).use { d ->
                try { while (true) { val n = d.readInt(); if (n < VoicePiece.HEAD || n > 40_000) break; val b = ByteArray(n); d.readFully(b); val p = VoicePiece.unpack(b) ?: break; each(p); good += 4 + n } } catch (_: java.io.EOFException) {}
            }
            if (good < f.length()) RandomAccessFile(f, "rw").use { it.setLength(good) }     // urwany zapis
        }
    }
}

object VoiceTrack {
    private const val R = Clean.SR
    /**
     * Kawałki z pliku [f] na osi czasu filmu ([n] próbek 16 kHz, [t0] – zegar trenera w pierwszej próbce, [shift] – o ile zegar
     * zawodnika wyprzedza zegar trenera). Zwraca false, gdy w filmie nie ma ani jednej próbki.
     */
    fun lay(f: File, out: File, n: Long, t0: Long, shift: Long): Boolean {
        var any = false
        RandomAccessFile(out, "rw").use { o ->
            o.setLength(0); o.setLength(n * 2); var last = Long.MIN_VALUE
            VoiceIn.read(f) { p ->
                if (p.pcm.isEmpty()) return@read
                var at = (p.t - shift - t0) * R / 1_000_000_000L
                if (last != Long.MIN_VALUE && at - last in -480..480) at = last        // kolejne kawałki stykają się co do próbki
                last = at + p.pcm.size
                val a = max(0L, at); val b = min(n, at + p.pcm.size)
                if (b > a) { val y = ByteBuffer.allocate(((b - a) * 2).toInt()).order(java.nio.ByteOrder.LITTLE_ENDIAN); for (i in a until b) y.putShort(p.pcm[(i - at).toInt()]); o.seek(a * 2); o.write(y.array()); any = true }
            }
        }
        return any
    }

    private fun levels(f: File): FloatArray {        // dB co 20 ms
        RandomAccessFile(f, "r").use { r ->
            val m = (r.length() / 640).toInt(); val out = FloatArray(m); var i = 0
            while (i < m) { val k = min(3000, m - i); val x = Clean.read(r, 1, i * 320L, k * 320); for (j in 0 until k) { var e = 0f; for (q in j * 320 until (j + 1) * 320) e += x[q] * x[q]; out[i + j] = e / 320 }; i += k }
            return FloatArray(m) { a -> var e = 0f; for (k in -2..2) e += out[(a + k).coerceIn(0, m - 1)]; 10 * log10(e / 5 + 1e-10f) }
        }
    }

    /**
     * Dokłada głos jednej osoby do ścieżki [sum] (16 kHz mono, próbki całkowite 32-bitowe). [x] – co brzmi, [d] – mowa oddzielona od szumu;
     * z niej wiadomo, kiedy ktoś mówi. [coach] – mowa trenera na tej samej osi: echo z głośnika zawodnika jest wtedy pomijane. Zwraca sekundy mowy.
     */
    fun add(x: File, d: File, coach: File?, sum: File, gain: Float): Double {
        val lv = levels(d); val n = lv.size; if (n == 0) return 0.0
        val say = lv.filter { it > OPEN }.sorted(); if (say.isEmpty()) return 0.0
        val typ = say[(say.size * 0.7).toInt().coerceAtMost(say.size - 1)]
        val cl = coach?.takeIf { it.exists() }?.let { levels(it) }
        val on = BooleanArray(n) { i ->
            val talk = cl != null && (max(0, i - 35)..min(cl.size - 1, i)).any { cl[it] > -35f }        // trener mówił w ostatnich 0,7 s
            lv[i] > (if (talk) max(OPEN, typ - 10) else OPEN)
        }
        val gate = FloatArray(n) { i -> if ((max(0, i - 12)..min(n - 1, i + 8)).any { on[it] }) 1f else 0f }       // 0,16 s przed słowem i 0,24 s po nim
        // pojedyncze trzaski krótsze niż 0,1 s to nie mowa
        var i = 0
        while (i < n) { if (on[i]) { var j = i; while (j < n && on[j]) j++; if (j - i < 9 && (max(0, i - 25) until i).none { on[it] } && (j until min(n, j + 25)).none { on[it] }) for (k in max(0, i - 8)..min(n - 1, j + 11)) gate[k] = 0f; i = j } else i++ }
        val g = gain * 10f.pow((-20f - typ).coerceIn(-12f, 24f) / 20)
        var cur = 0f; var secs = 0.0
        RandomAccessFile(x, "r").use { rx -> RandomAccessFile(sum, "rw").use { rs ->
            var a = 0
            while (a < n) {
                val k = min(1500, n - a); val y = Clean.read(rx, 1, a * 320L, k * 320); val raw = ByteArray(k * 1280); rs.seek(a * 1280L); rs.readFully(raw)
                val b = ByteBuffer.wrap(raw).asIntBuffer()
                for (j in 0 until k) for (q in 0 until 320) {
                    val t = gate[a + j]; cur += (t - cur) * (if (t > cur) 0.004f else 0.0008f)
                    val p = j * 320 + q; b.put(p, b.get(p) + (y[p] * cur * g * 32768f).toInt())
                }
                for (j in 0 until k) if (gate[a + j] > 0) secs += 0.02
                rs.seek(a * 1280L); rs.write(raw); a += k
            }
        } }
        return secs
    }

    fun empty(sum: File, n: Long) { RandomAccessFile(sum, "rw").use { it.setLength(0); it.setLength((n + 320) * 4) } }
    /** Suma głosów → zwykły PCM 16 bit, z miękkim ograniczeniem szczytów. */
    fun finish(sum: File, out: File, n: Long) {
        RandomAccessFile(sum, "r").use { r -> BufferedOutputStream(FileOutputStream(out), 1 shl 16).use { o ->
            var a = 0L
            while (a < n) { val k = min(48000L, n - a).toInt(); val raw = ByteArray(k * 4); r.seek(a * 4); r.readFully(raw); val b = ByteBuffer.wrap(raw).asIntBuffer(); o.write(Clean.bytes(FloatArray(k) { soft(b.get(it) / 32768f) })); a += k }
        } }
    }
    private fun soft(v: Float): Float { val a = kotlin.math.abs(v); return if (a < 0.7f) v else (0.7f + 0.28f * (1 - kotlin.math.exp(-(a - 0.7f) / 0.28f))) * (if (v < 0) -1 else 1) }

    /** Miesza głosy [voices] (16 kHz mono) z gotową ścieżką filmu [film]. */
    fun mix(film: File, sr: Int, ch: Int, voices: File, out: File) {
        val total = film.length() / (2L * ch); var pos = 0L
        RandomAccessFile(film, "r").use { rf -> RandomAccessFile(voices, "r").use { rv -> BufferedOutputStream(FileOutputStream(out), 1 shl 16).use { o ->
            while (pos < total) {
                val s = pos / sr; val v = Clean.resample(Clean.read(rv, 1, (s - 1) * R, 12 * R), R, sr); val n = min(10L * sr, total - pos).toInt()
                val buf = ByteArray(n * 2 * ch); synchronized(rf) { rf.seek(pos * 2 * ch); rf.readFully(buf) }
                for (i in 0 until n) { val add = v[sr + i]; if (add != 0f) for (c in 0 until ch) { val k = (i * ch + c) * 2; val x = ((buf[k + 1].toInt() shl 8) or (buf[k].toInt() and 255)) / 32768f; val y = (soft(x + add).coerceIn(-1f, 1f) * 32767f).toInt(); buf[k] = y.toByte(); buf[k + 1] = (y shr 8).toByte() } }
                o.write(buf); pos += n
            }
        } } }
    }
    private const val OPEN = -40f        // dB; po odszumieniu sam wiatr zostaje poniżej −50 dB
}

/** Różnica zegarów dwóch telefonów z wymiany krótkich wiadomości: liczy się ta, która wróciła najszybciej. */
class ClockGap {
    private class S(val at: Long, val rtt: Long, val gap: Long)
    private val list = ArrayDeque<S>()
    /** [a] – wysłanie (zegar trenera), [b] – odpowiedź (zegar zawodnika), [c] – odbiór (zegar trenera), ns. */
    @Synchronized fun add(a: Long, b: Long, c: Long) {
        if (c < a || c - a > 5_000_000_000L) return
        val g = b - (a + c) / 2
        if (list.isNotEmpty() && kotlin.math.abs(list.last().gap - g) > 5_000_000_000L) list.clear()       // telefon zawodnika uruchomił się ponownie
        list.addLast(S(c, c - a, g)); while (list.size > 1 && c - list.first().at > 900_000_000_000L) list.removeFirst()
    }
    /** null – nie udało się jeszcze porównać zegarów. */
    val gap: Long? @Synchronized get() = list.minByOrNull { it.rtt }?.gap
    val error: Long @Synchronized get() = (list.minOfOrNull { it.rtt } ?: 0L) / 2
}
