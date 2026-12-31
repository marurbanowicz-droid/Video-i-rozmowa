package pl.trener.nawodzie

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Składanie odszumionego dźwięku filmu z dwóch zapisów: oryginału i tego, co zostawił model mowy (16 kHz).
 * Model usuwa wszystko poza mową, więc tutaj wraca do niej:
 *  - część tła, zależnie od siły ([Level]),
 *  - cały dźwięk tam, gdzie wokół jest cicho (na postoju nie ma czego wyciszać, a model potrafi zgubić głośne okrzyki),
 *  - stałe tony: gwizdek, trąbka, pikanie zegarka.
 * Bez zależności od Androida – sprawdzane na komputerze na nagraniach z wody.
 */
object Clean {
    const val SR = 16000
    private const val N = 512
    private const val HOP = 128
    private const val BINS = N / 2 + 1
    private const val HZ = SR.toDouble() / N

    // ---------------- FFT ----------------
    private val cosT = FloatArray(N / 2) { cos(2 * PI * it / N).toFloat() }
    private val sinT = FloatArray(N / 2) { sin(2 * PI * it / N).toFloat() }
    private val win = FloatArray(N) { (0.5 - 0.5 * cos(2 * PI * it / N)).toFloat() }
    private fun fft(re: FloatArray, im: FloatArray, inverse: Boolean) {
        var j = 0
        for (i in 1 until N) {
            var b = N shr 1
            while (j and b != 0) { j = j xor b; b = b shr 1 }
            j = j or b
            if (i < j) { val a = re[i]; re[i] = re[j]; re[j] = a; val c = im[i]; im[i] = im[j]; im[j] = c }
        }
        var len = 2
        while (len <= N) {
            val h = len / 2; val st = N / len
            var i = 0
            while (i < N) {
                for (k in 0 until h) {
                    val wr = cosT[k * st]; val wi = if (inverse) sinT[k * st] else -sinT[k * st]
                    val a = i + k; val b = a + h
                    val xr = re[b] * wr - im[b] * wi; val xi = re[b] * wi + im[b] * wr
                    re[b] = re[a] - xr; im[b] = im[a] - xi; re[a] += xr; im[a] += xi
                }
                i += len
            }
            len = len shl 1
        }
    }

    // ---------------- zmiana próbkowania ----------------
    /** Filtr o liniowej fazie: chwila 0 na wejściu to chwila 0 na wyjściu. */
    fun resample(x: FloatArray, from: Int, to: Int): FloatArray {
        if (from == to) return x
        var a = from; var b = to; while (b != 0) { val t = a % b; a = b; b = t }
        val up = to / a; val down = from / a
        val fc = 0.5 * 0.95 * min(1.0, to.toDouble() / from)          // względem próbkowania wejścia
        val half = ceil(20 / (2 * fc)).toInt()
        val tab = Array(up) { p ->
            val frac = p.toDouble() / up; var s = 0.0
            val c = DoubleArray(2 * half) { k ->
                val t = k - half + 1 - frac; val u = t / half
                val w = if (abs(u) >= 1) 0.0 else 0.42 + 0.5 * cos(PI * u) + 0.08 * cos(2 * PI * u)
                (if (abs(t) < 1e-9) 2 * fc else sin(2 * PI * fc * t) / (PI * t)) * w
            }
            for (v in c) s += v
            FloatArray(c.size) { (c[it] / s).toFloat() }
        }
        val n = (x.size.toLong() * up / down).toInt()
        return FloatArray(n) { i ->
            val pos = i.toLong() * down; val i0 = (pos / up).toInt() - half + 1; val c = tab[(pos % up).toInt()]
            var s = 0f
            for (k in max(0, -i0) until min(c.size, x.size - i0)) s += x[i0 + k] * c[k]
            s
        }
    }

    private class Biquad(private val b0: Double, private val b1: Double, private val b2: Double, private val a1: Double, private val a2: Double) {
        private var z1 = 0.0; private var z2 = 0.0
        fun f(x: Double): Double { val y = b0 * x + z1; z1 = b1 * x - a1 * y + z2; z2 = b2 * x - a2 * y; return y }
    }

    // ---------------- cisza w tle ----------------
    /** 0…1 co 10 ms: 1 tam, gdzie dźwięk wystaje o ponad 42 dB nad ciche tło. */
    private fun quiet(x: FloatArray): FloatArray {
        val f = listOf(Biquad(0.16169320013783298, 0.32338640027566595, 0.16169320013783298, 0.3567527522964479, 0.07440777115017813),
            Biquad(1.0, 2.0, 1.0, 0.5622634120123404, 0.49827532762876536), Biquad(1.0, -2.0, 1.0, -1.8168667744176286, 0.8267434764508227),
            Biquad(1.0, -2.0, 1.0, -1.9215689407645609, 0.9310292857173345))           // 250–5000 Hz
        val h = 160; val n = x.size / h
        if (n == 0) return FloatArray(0)
        val p = DoubleArray(n) { i -> var e = 0.0; for (k in i * h until (i + 1) * h) { var v = x[k].toDouble(); for (q in f) v = q.f(v); e += v * v }; e / h }
        val lv = DoubleArray(n) { i -> 10 * log10((p[max(0, i - 1)] + p[i] + p[min(n - 1, i + 1)]) / 3 + 1e-10) }
        // tło: 15. percentyl z 10 s wokół; bez cyfrowej ciszy, którą nagranie ma na początku i na końcu
        val hist = IntArray(480); var cnt = 0
        fun slot(v: Double) = ((v + 100) * 4).toInt().coerceIn(0, 479)
        fun put(i: Int, d: Int) { if (i in 0 until n && lv[i] > -96) { hist[slot(lv[i])] += d; cnt += d } }
        for (i in 0 until min(n, 500)) put(i, 1)
        val fl = DoubleArray(n)
        for (i in 0 until n) {
            put(i + 500, 1); put(i - 501, -1)
            if (cnt == 0) { fl[i] = lv[i]; continue }
            var c = (cnt * 0.15).toInt(); var s = 0
            while (s < 479) { c -= hist[s]; if (c < 0) break; s++ }
            fl[i] = s / 4.0 - 100
        }
        val fs = mean(fl, 100)
        val w = FloatArray(n) { val t = ((lv[it] - fs[it] - 30) / 12).coerceIn(0.0, 1.0); (t * t * (3 - 2 * t)).toFloat() }
        val m = FloatArray(n) { i -> var a = 0f; for (k in max(0, i - 12)..min(n - 1, i + 12)) a = max(a, w[k]); a }
        return FloatArray(n) { i -> var a = 0f; for (k in -4..4) a += m[(i + k).coerceIn(0, n - 1)]; a / 9 }
    }

    private fun mean(v: DoubleArray, w: Int): DoubleArray {
        val n = v.size; val c = DoubleArray(n + 1); for (i in 0 until n) c[i + 1] = c[i] + v[i]
        return DoubleArray(n) { val a = max(0, it - w / 2); val b = min(n, it + w / 2); (c[b] - c[a]) / max(1, b - a) }
    }

    // ---------------- stałe tony ----------------
    private class Tone(val t: Int, val f: DoubleArray, val d: DoubleArray) {
        val n get() = f.size
        val end get() = t + n
        val mid = median(f)
        val hz get() = mid * HZ
        val std = std(f, 0, f.size)
    }
    private fun median(v: DoubleArray): Double { val s = v.sortedArray(); val n = s.size; return if (n == 0) 0.0 else if (n % 2 == 1) s[n / 2] else (s[n / 2 - 1] + s[n / 2]) / 2 }
    private fun std(v: DoubleArray, a: Int, b: Int): Double { var m = 0.0; for (i in a until b) m += v[i]; m /= b - a; var s = 0.0; for (i in a until b) s += (v[i] - m) * (v[i] - m); return sqrt(s / (b - a)) }

    private class Track(val t: Int, f0: Double, d0: Double) { val f = arrayListOf(f0); val d = arrayListOf(d0); var gap = 0 }

    /** Wąskie linie widma, które trwają i nie zmieniają wysokości. [p] – widmo w dB. */
    private fun tracks(p: Array<FloatArray>): List<Tone> {
        val k0 = (250 / HZ).toInt(); val out = ArrayList<Tone>()
        var act = ArrayList<Track>(); val done = ArrayList<Track>()
        val w = FloatArray(25); val fr = DoubleArray(BINS); val dev = DoubleArray(BINS); val used = BooleanArray(BINS)
        for (t in p.indices) {
            val v = p[t]; val pk = ArrayList<Int>()
            for (i in max(1, k0) until BINS - 1) {
                if (!(v[i] >= v[i - 1] && v[i] > v[i + 1])) continue
                for (k in -12..12) w[k + 12] = v[(i + k).coerceIn(0, BINS - 1)]
                w.sort(); val d = (v[i] - w[12]).toDouble()
                if (d <= 11.0) continue
                val a = v[i - 1].toDouble(); val c = v[i + 1].toDouble(); val q = a - 2 * v[i] + c
                fr[i] = i + if (abs(q) < 1e-9) 0.0 else (0.5 * (a - c) / q).coerceIn(-0.5, 0.5)
                dev[i] = d; used[i] = false; pk.add(i)
            }
            val nxt = ArrayList<Track>()
            for (tr in act) {
                var bi = -1; var be = 1.3
                for (i in pk) { if (used[i]) continue; val e = abs(fr[i] - tr.f.last()); if (e <= 1.3 && (bi < 0 || e < be)) { be = e; bi = i } }
                if (bi >= 0) { used[bi] = true; tr.f.add(fr[bi]); tr.d.add(dev[bi]); tr.gap = 0; nxt.add(tr) }
                else if (tr.gap < 2) { tr.gap++; tr.f.add(tr.f.last()); tr.d.add(0.0); nxt.add(tr) }
                else done.add(tr)
            }
            for (i in pk) if (!used[i]) nxt.add(Track(t, fr[i], dev[i]))
            act = nxt
        }
        done.addAll(act)
        for (tr in done) {
            val n = tr.f.size - tr.gap
            if (n < 10) continue
            val f = DoubleArray(n) { tr.f[it] }; val d = DoubleArray(n) { tr.d[it] }
            var i = 0
            while (i < n) {
                var j = i
                while (j < n && std(f, max(0, j - 3), min(n, j + 4)) < 0.55) j++
                if (j - i >= 10) out.add(Tone(tr.t + i, f.copyOfRange(i, j), d.copyOfRange(i, j)))
                i = if (j > i) j else i + 1
            }
        }
        return out
    }

    private val RATIOS = doubleArrayOf(2.0, 3.0, 4.0, 5.0, 1.5, 4.0 / 3, 1.25, 5.0 / 3, 2.5)
    /** Powyżej 1,5 kHz wystarcza wyraźny ton; niżej wiatr sam robi krótkie tony, więc musi być długi i równy albo mieć harmoniczne. */
    private fun keep(all: List<Tone>): List<Tone> = all.filter { t ->
        if (t.hz >= 1500) median(t.d) >= 13 || t.n >= 18
        else (t.n >= 25 && t.std < 0.35) || all.count { o ->
            min(t.end, o.end) - max(t.t, o.t) >= 0.6 * min(t.n, o.n) && abs(o.hz - t.hz) > 100 &&
                RATIOS.any { q -> abs(max(o.hz, t.hz) / min(o.hz, t.hz) - q) < 0.02 * q }
        } >= 2
    }

    /** Trąbka: ton podstawowy i co najmniej dwie harmoniczne naraz – chronimy całą rodzinę przez cały czas jej trwania. */
    private fun horns(all: List<Tone>): List<Tone> {
        class G(var a: Int, var b: Int, val f: Double)
        val g = ArrayList<G>()
        for (t in all) {
            if (t.hz !in 180.0..950.0) continue
            val fam = arrayListOf(t to 1)
            for (o in all) {
                val k = (o.hz / t.hz).roundToInt()
                if (k in 2..20 && abs(o.hz - k * t.hz) < 12 + 0.006 * o.hz && min(t.end, o.end) - max(t.t, o.t) >= 0.4 * min(t.n, o.n)) fam.add(o to k)
            }
            if (fam.map { it.second }.toSet().size >= 3) g.add(G(fam.minOf { it.first.t }, fam.maxOf { it.first.end }, median(DoubleArray(fam.size) { fam[it].first.hz / fam[it].second })))
        }
        g.sortWith(compareBy({ it.a }, { it.b }, { it.f }))
        val m = ArrayList<G>()
        for (x in g) { val y = m.firstOrNull { abs(it.f - x.f) < 0.015 * x.f && x.a - it.b < 40 }; if (y != null) y.b = max(y.b, x.b) else m.add(x) }
        val out = ArrayList<Tone>()
        for (h in m) {
            if (h.b - h.a < 38) continue        // krócej niż 0,3 s to sylaba, nie trąbka
            for (l in all) { val k = (l.hz / h.f).roundToInt(); if (k >= 1 && abs(l.hz - k * h.f) < 12 + 0.006 * l.hz && l.t - h.b < 25 && h.a - l.end < 25) { h.a = min(h.a, l.t); h.b = max(h.b, l.end) } }
            val n = h.b - h.a
            for (k in 1..(7800 / h.f).toInt()) out.add(Tone(h.a, DoubleArray(n) { k * h.f / HZ }, DoubleArray(n) { 15.0 }))
        }
        return out
    }

    /** Dodaje do [y] stałe tony z oryginału [x]. Zwraca liczbę chronionych linii. */
    private fun protect(x: FloatArray, y: FloatArray): Int {
        val frames = x.size / HOP + 1
        val re = FloatArray(N); val im = FloatArray(N)
        fun load(t: Int, s: (Int) -> Float) { val a = t * HOP - N / 2; for (i in 0 until N) { val k = a + i; re[i] = if (k in x.indices) s(k) * win[i] else 0f; im[i] = 0f }; fft(re, im, false) }
        val p = Array(frames) { t -> load(t) { x[it] }; FloatArray(BINS) { b -> (20 * log10(sqrt(re[b] * re[b] + im[b] * im[b]) / (N / 2) + 1e-7f)) } }
        val all = tracks(p); val tones = keep(all) + horns(all)
        if (tones.isEmpty()) return 0
        val g = arrayOfNulls<FloatArray>(frames)
        val pre = 5; val post = 8
        for (o in tones) {
            val ww = 4 + if (o.d.max() > 25) 2 else 0
            for (i in -pre until o.n + post) {
                val t = o.t + i
                if (t !in 0 until frames) continue
                val a = if (i in 0 until o.n) 1.0 else 0.5 + 0.5 * cos(PI * (if (i < 0) -i / (pre + 1.0) else (i - o.n + 1) / (post + 1.0)))
                val c = o.f[i.coerceIn(0, o.n - 1)]
                val m = g[t] ?: FloatArray(BINS).also { g[t] = it }
                for (b in floor(c - ww).toInt()..ceil(c + ww).toInt()) if (b in 0 until BINS) m[b] = max(m[b], (a * (1.5 - abs(b - c) / (ww + 0.01)).coerceIn(0.0, 1.0)).toFloat())
            }
        }
        val y0 = y.copyOf()
        val norm = 1f / (N * 1.5f)          // suma kwadratów okna przy czterech nałożonych ramkach
        for (t in 0 until frames) {
            val m = g[t] ?: continue
            load(t) { x[it] - y0[it] }
            for (b in 0 until BINS) { re[b] *= m[b]; im[b] *= m[b]; if (b in 1 until N / 2) { re[N - b] = re[b]; im[N - b] = -im[b] } }
            fft(re, im, true)
            val a = t * HOP - N / 2
            for (i in 0 until N) { val k = a + i; if (k in y.indices) y[k] += re[i] * win[i] * norm }
        }
        return tones.size
    }

    var lastTones = 0; private set
    /** [x] – oryginał, [d] – wynik modelu (oba 16 kHz, ta sama długość); [bg] – ile tła zostaje (0…1). */
    fun post(x: FloatArray, d: FloatArray, bg: Float, signals: Boolean): FloatArray {
        val w = quiet(x); val top = 10f.pow(-1.5f / 20)
        val y = FloatArray(x.size) { i ->
            val p = i / 160f - 0.5f; val a = floor(p).toInt()
            val q = if (w.isEmpty()) 0f else { val u = w[a.coerceIn(0, w.size - 1)]; u + (w[(a + 1).coerceIn(0, w.size - 1)] - u) * (p - a) }
            val m = max(bg, q * top); (1 - m) * d[i] + m * x[i]
        }
        lastTones = if (signals) protect(x, y) else 0
        return y
    }

    // ---------------- całe nagranie ----------------
    private const val CORE = 20
    private const val EDGE = 6
    private const val FADE = 0.05

    /** Odczyt [n] próbek mono (średnia kanałów) od próbki [from]; poza plikiem – cisza. */
    fun read(f: RandomAccessFile, ch: Int, from: Long, n: Int): FloatArray {
        val out = FloatArray(n); val total = f.length() / (2L * ch)
        val a = max(0L, from); val b = min(total, from + n)
        if (b <= a) return out
        val buf = ByteArray(((b - a) * 2 * ch).toInt())
        synchronized(f) { f.seek(a * 2 * ch); f.readFully(buf) }
        val o = (a - from).toInt()
        for (i in 0 until (b - a).toInt()) { var s = 0; for (c in 0 until ch) { val k = (i * ch + c) * 2; s += (buf[k + 1].toInt() shl 8) or (buf[k].toInt() and 255) }; out[o + i] = s / (32768f * ch) }
        return out
    }

    fun bytes(x: FloatArray, ch: Int = 1): ByteArray {
        val b = ByteArray(x.size * 2 * ch); var k = 0
        for (v in x) { val s = (v * 32768f).roundToInt().coerceIn(-32768, 32767); for (c in 0 until ch) { b[k++] = s.toByte(); b[k++] = (s shr 8).toByte() } }
        return b
    }

    /**
     * Składa nagranie [orig] (PCM 16 bit) z wynikiem modelu [model] (PCM 16 bit, 16 kHz, mono) do pliku [out] o tej samej długości.
     * Pracuje kawałkami, więc długość filmu nie ma znaczenia. [step] dostaje postęp 0…1 i może przerwać pracę (false).
     */
    fun render(orig: File, sr: Int, ch: Int, model: File, out: File, bg: Float, signals: Boolean, step: (Float) -> Boolean): Boolean {
        val total = orig.length() / (2L * ch); var pos = 0L
        val fade = (sr * FADE).toInt(); var tail: FloatArray? = null
        RandomAccessFile(orig, "r").use { fo -> RandomAccessFile(model, "r").use { fm ->
            BufferedOutputStream(FileOutputStream(out), 1 shl 16).use { o ->
                while (pos < total) {
                    if (!step(pos.toFloat() / total)) return false
                    val s0 = pos / sr - EDGE; val len = CORE + 2 * EDGE              // pełne sekundy: próbki 16 kHz i filmu pokrywają się na początku kawałka
                    val x = read(fo, ch, s0 * sr, len * sr)
                    val x16 = resample(x, sr, SR); val d = read(fm, 1, s0 * SR, x16.size)
                    val y16 = post(x16, d, bg, signals)
                    val y = if (sr == SR) y16 else wide(x, x16, y16, sr)
                    val a = EDGE * sr; val n = min(CORE.toLong() * sr, total - pos).toInt()
                    val part = y.copyOfRange(a, a + n)
                    tail?.let { t -> for (i in 0 until min(fade, n)) { val u = i / fade.toFloat(); part[i] = t[i] * (1 - u) + part[i] * u } }
                    tail = y.copyOfRange(a + CORE * sr, a + CORE * sr + fade)
                    o.write(bytes(part, ch)); pos += n
                }
            }
        } }
        step(1f)
        return true
    }

    /** Powrót do próbkowania filmu. Pasmo powyżej 8 kHz, którego model nie widzi, jest ściszane tak samo jak 4,5–8 kHz. */
    private fun wide(x: FloatArray, x16: FloatArray, y16: FloatArray, sr: Int): FloatArray {
        val xu = resample(x16, SR, sr); val yu = resample(y16, SR, sr)
        if (sr < SR) return yu.copyOf(x.size)
        fun pow(v: FloatArray): DoubleArray {
            val h = Biquad(0.23764399438510747, -0.47528798877021494, 0.23764399438510747, 0.23039625268721672, 0.1809722302276467)
            return mean(DoubleArray(v.size / 160) { i -> var e = 1e-9; for (k in i * 160 until (i + 1) * 160) { val q = h.f(v[k].toDouble()); e += q * q }; e }, 4)
        }
        val a = pow(x16); val b = pow(y16); val g = FloatArray(a.size) { sqrt(b[it] / a[it]).coerceIn(0.0, 1.0).toFloat() }
        val st = sr / 100f
        return FloatArray(x.size) { i ->
            val p = i / st - 0.5f; val k = floor(p).toInt()
            val u = g[k.coerceIn(0, g.size - 1)]; val q = u + (g[(k + 1).coerceIn(0, g.size - 1)] - u) * (p - k)
            (yu.getOrElse(i) { 0f }) + (x[i] - xu.getOrElse(i) { 0f }) * q
        }
    }
}
