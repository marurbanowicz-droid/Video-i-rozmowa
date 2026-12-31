package pl.trener.nawodzie

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/*
 * „Trzymaj zawodnika”: śledzenie osoby albo latawca wskazanego palcem w trakcie nagrania. Sama matematyka, bez zależności
 * od Androida – da się ją sprawdzać na filmach z wody.
 *
 *  - [Look]: mały wycinek obrazu z aparatu w układzie świata: wypoziomowany, niezależny od ruchu telefonu i zoomu,
 *  - [Snap]: co leży pod palcem – obiekt odcinający się od morza, nieba i brzegu,
 *  - [Tracker]: filtr korelacyjny, który uczy się wyglądu zawodnika (obraz, kontury, kolory), ocenia pewność i szuka po zgubieniu,
 *  - [Aim]: kurs do zawodnika w czasie – cel dla toru kamery w StabPath.kt.
 */

/** Różnica kątów w zakresie −π…π. */
internal fun wrap(a: Double): Double { var x = a; while (x > PI) x -= 2 * PI; while (x < -PI) x += 2 * PI; return x }

/** Wycinek [w] × [h] pikseli wokół kierunku ([yaw], [elev]), [s] radianów na piksel; [px] – Y, U, V (0…255), wiersze od góry. */
class Look(val w: Int, val h: Int) {
    val px = Array(3) { FloatArray(w * h) }
    var t = 0.0; private set
    var yaw = 0.0; private set
    var elev = 0.0; private set
    var s = 1.0; private set
    /** Najmniejsza sensowna skala (rad na piksel): dokładniejszego obrazu aparat w tej chwili nie daje. */
    var minS = 0.0
    private val f = DoubleArray(3); private val r = DoubleArray(3); private val u = DoubleArray(3)

    fun aim(t: Double, yaw: Double, elev: Double, s: Double) {
        this.t = t; this.yaw = yaw; this.elev = elev; this.s = s
        f[0] = cos(elev) * cos(yaw); f[1] = cos(elev) * sin(yaw); f[2] = sin(elev)
        r[0] = sin(yaw); r[1] = -cos(yaw); r[2] = 0.0
        u[0] = r[1] * f[2]; u[1] = -r[0] * f[2]; u[2] = r[0] * f[1] - r[1] * f[0]
    }

    /** Kierunek → punkt wycinka (x w prawo, y w dół). */
    fun point(yaw: Double, elev: Double, o: DoubleArray) {
        val x = cos(elev) * cos(yaw); val y = cos(elev) * sin(yaw); val z = sin(elev)
        val d = max(0.05, x * f[0] + y * f[1] + z * f[2])
        o[0] = (w - 1) / 2.0 + (x * r[0] + y * r[1] + z * r[2]) / d / s
        o[1] = (h - 1) / 2.0 - (x * u[0] + y * u[1] + z * u[2]) / d / s
    }

    /** Punkt wycinka → kierunek (o[0] – kurs, o[1] – wysokość). */
    fun dir(x: Double, y: Double, o: DoubleArray) {
        val a = (x - (w - 1) / 2.0) * s; val b = -(y - (h - 1) / 2.0) * s
        val dx = f[0] + a * r[0] + b * u[0]; val dy = f[1] + a * r[1] + b * u[1]; val dz = f[2] + a * r[2] + b * u[2]
        o[0] = atan2(dy, dx); o[1] = atan2(dz, hypot(dx, dy))
    }

    private var ix = IntArray(0); private var fx = FloatArray(0)
    /** Okno n × n o środku (x, y), co [k] pikseli wycinka (między pikselami liniowo, poza brzegiem powtórzony brzeg). */
    fun window(x: Double, y: Double, k: Double, n: Int, out: Array<FloatArray>) {
        if (ix.size != n) { ix = IntArray(n); fx = FloatArray(n) }
        val c = (n - 1) / 2.0
        for (i in 0 until n) { val v = (x + (i - c) * k).coerceIn(0.0, w - 1.0); val q = min(floor(v).toInt(), w - 2); ix[i] = q; fx[i] = (v - q).toFloat() }
        for (j in 0 until n) {
            val v = (y + (j - c) * k).coerceIn(0.0, h - 1.0); val q = min(floor(v).toInt(), h - 2); val fy = (v - q).toFloat()
            val a = q * w; val b = a + w
            for (ch in 0..2) {
                val p = px[ch]; val o = out[ch]; val row = j * n
                for (i in 0 until n) {
                    val i0 = ix[i]; val g = fx[i]
                    val top = p[a + i0] + (p[a + i0 + 1] - p[a + i0]) * g
                    val bot = p[b + i0] + (p[b + i0 + 1] - p[b + i0]) * g
                    o[row + i] = top + (bot - top) * fy
                }
            }
        }
    }
}

// ======================================================================================
// Co jest pod palcem
// ======================================================================================
/** Obiekt pod palcem: środek i rozmiar w radianach. */
class Found(val yaw: Double, val elev: Double, val w: Double, val h: Double)

/**
 * Morze, niebo i brzeg układają się w obrazie poziomo, więc tło liczone jest osobno w każdym wierszu (mediana i rozrzut),
 * a zawodnik, deska, latawiec czy żaglówka to spójne plamy, które od niego odstają. Wygrywa plama blisko palca, wyraźna i nie za mała.
 */
object Snap {
    const val M = 96
    /** Ile milimetrów ekranu obejmują dwa sprawdzane wycinki: mały (zawodnik) i duży (latawiec). */
    const val NEAR = 18.0; const val FAR = 42.0

    private class Blob(val yaw: Double, val elev: Double, val w: Double, val h: Double, val v: Double, val dn: Double)

    /** [near], [far] – wycinki M × M o środku w miejscu dotknięcia, [mm] – ile radianów to 1 mm ekranu, [minPx] – najmniejszy bok obiektu (rad). */
    fun find(near: Look, far: Look, mm: Double, minPx: Double): Found? {
        val a = blob(near, mm); val b = blob(far, mm)
        val o = (if (b != null && b.dn <= 0.6 && max(b.w, b.h) >= 7 * mm) b else a ?: b) ?: return null
        val low = max(2.2 * mm, minPx)
        return Found(o.yaw, o.elev, max(o.w * 1.25, low), max(o.h * 1.25, low))
    }

    /** Jak bardzo każdy piksel odstaje od tła swojego wiersza (0…12). */
    private fun contrast(l: Look): FloatArray {
        val q = Array(3) { blur(l.px[it]) }
        val med = Array(3) { FloatArray(M) }; val mad = Array(3) { FloatArray(M) }
        val row = FloatArray(M)
        for (c in 0..2) for (y in 0 until M) {
            System.arraycopy(q[c], y * M, row, 0, M); val m = median(row); med[c][y] = m
            for (x in 0 until M) row[x] = abs(q[c][y * M + x] - m)
            mad[c][y] = median(row) * 1.48f
        }
        val out = FloatArray(M * M)
        for (y in 0 until M) {
            // rozrzut wygładzony w pionie – jeden wiersz pełen obiektu nie staje się przez to tłem
            val k = FloatArray(3) { c -> var s = 0f; for (d in -2..2) s += mad[c][mirror(y + d, M)]; 1f / (s / 5 + FLOOR[c]) }
            for (x in 0 until M) {
                val i = y * M + x
                val a = (q[0][i] - med[0][y]) * k[0]; val b = (q[1][i] - med[1][y]) * k[1]; val c = (q[2][i] - med[2][y]) * k[2]
                out[i] = (sqrt(a * a + b * b + c * c) - 3f).coerceIn(0f, 12f)
            }
        }
        return out
    }
    private val FLOOR = floatArrayOf(4f, 1.6f, 1.6f)

    private fun median(a: FloatArray): Float { a.sort(); return (a[(a.size - 1) / 2] + a[a.size / 2]) / 2 }

    private val GAUSS = FloatArray(7) { exp(-0.5 * ((it - 3) / 0.8) * ((it - 3) / 0.8)).toFloat() }.let { g -> val s = g.sum(); FloatArray(7) { g[it] / s } }
    private fun blur(p: FloatArray): FloatArray {
        val t = FloatArray(M * M); val o = FloatArray(M * M)
        for (y in 0 until M) for (x in 0 until M) { var s = 0f; for (d in -3..3) s += GAUSS[d + 3] * p[y * M + mirror(x + d, M)]; t[y * M + x] = s }
        for (y in 0 until M) for (x in 0 until M) { var s = 0f; for (d in -3..3) s += GAUSS[d + 3] * t[mirror(y + d, M) * M + x]; o[y * M + x] = s }
        return o
    }

    private fun blob(l: Look, mm: Double): Blob? {
        val sal = contrast(l)
        // domknięcie 3 × 3: przerwy na jeden piksel (np. między zawodnikiem a deską) nie dzielą plamy
        val m = BooleanArray(M * M) { sal[it] > 1f }; val d = BooleanArray(M * M); val c = BooleanArray(M * M)
        for (y in 0 until M) for (x in 0 until M) {
            var on = false
            for (j in max(0, y - 1)..min(M - 1, y + 1)) for (i in max(0, x - 1)..min(M - 1, x + 1)) if (m[j * M + i]) on = true
            d[y * M + x] = on
        }
        for (y in 0 until M) for (x in 0 until M) {
            var on = true
            for (j in max(0, y - 1)..min(M - 1, y + 1)) for (i in max(0, x - 1)..min(M - 1, x + 1)) if (!d[j * M + i]) on = false
            c[y * M + x] = on
        }
        val seen = BooleanArray(M * M); val st = IntArray(M * M); val k = l.s / mm; val mid = (M - 1) / 2.0
        var best: Blob? = null; val o = DoubleArray(2)
        for (i0 in 0 until M * M) {
            if (!c[i0] || seen[i0]) continue
            var n = 0; st[n++] = i0; seen[i0] = true
            var x0 = M; var x1 = -1; var y0 = M; var y1 = -1; var area = 0; var sum = 0.0; var near = 1e9
            while (n > 0) {
                val i = st[--n]; val x = i % M; val y = i / M
                area++; sum += sal[i]; near = min(near, hypot(x - mid, y - mid) * k)
                if (x < x0) x0 = x; if (x > x1) x1 = x; if (y < y0) y0 = y; if (y > y1) y1 = y
                for (j in max(0, y - 1)..min(M - 1, y + 1)) for (q in max(0, x - 1)..min(M - 1, x + 1)) { val z = j * M + q; if (c[z] && !seen[z]) { seen[z] = true; st[n++] = z } }
            }
            val bw = x1 - x0 + 1; val bh = y1 - y0 + 1; val mean = sum / area
            if (area < 6 || bw > 72 || bh > 72 || x0 == 0 || y0 == 0 || x1 == M - 1 || y1 == M - 1 || near > 7 || mean < 1.5) continue
            val v = ln(1 + mean) * (area * k * k / 0.035).pow(0.15) * exp(-0.5 * (near / 2.2) * (near / 2.2))
            if (best == null || v > best.v) { l.dir((x0 + x1) / 2.0, (y0 + y1) / 2.0, o); best = Blob(o[0], o[1], bw * l.s, bh * l.s, v, near) }
        }
        return best
    }
}

/** Indeks odbity od brzegu (…2 1 | 0 1 2…). */
private fun mirror(i: Int, n: Int): Int = if (i < 0) -i else if (i >= n) 2 * n - 2 - i else i

// ======================================================================================
// Śledzenie
// ======================================================================================
/**
 * Śledzi obiekt w kolejnych wycinkach [Look]. Szablon (widmo obrazu 64 × 64, konturów i koloru) uczy się powoli tylko wtedy, gdy
 * trafienie jest pewne, więc bryzgi czy przepływająca łódka go nie psują. Po zgubieniu szuka w siatce okien wokół miejsca, w którym
 * zawodnik powinien być. Skala dopasowuje się, gdy zawodnik zbliża się albo oddala.
 */
class Tracker(l: Look, yaw: Double, elev: Double, private val w0: Double, private val h0: Double, vYaw: Double) {
    companion object {
        const val N = 64
        private const val Q = N * N
        /** Rozmiar wycinka, który wystarcza do śledzenia i szukania. */
        const val W = 256; const val H = 128
        private const val LR = 0.03f; private const val HLR = 0.04f
        private const val LAM = 1e-3f * Q
        private const val GOOD = 8.0; private const val WEAK = 6.0; private const val AGAIN = 11.0
        private const val STEP = 1.05
        private val GAIN = floatArrayOf(1f, 2f, 2f, 1f, 1f)         // jasność, kolor (2×), kontury w poziomie i w pionie
        private val HANN = FloatArray(N) { (0.5 - 0.5 * cos(2 * PI * (it + 1) / (N + 1))).toFloat() }
        private val WIN = FloatArray(Q) { HANN[it % N] * HANN[it / N] }
        private val WSUM = WIN.sum()
        private val COS = FloatArray(N / 2) { cos(2 * PI * it / N).toFloat() }
        private val SIN = FloatArray(N / 2) { sin(2 * PI * it / N).toFloat() }
        private val REV = IntArray(N) { var r = 0; for (b in 0 until 6) if (it shr b and 1 == 1) r = r or (1 shl (5 - b)); r }

        /** Skala wycinka dla obiektu o danym rozmiarze (rad); [minS] – najmniejsza sensowna. */
        fun scale(w: Double, h: Double, minS: Double) = max(minS * 1.25, max(w, h) * 2.6 / N)

        /** Dwuwymiarowa transformata Fouriera 64 × 64 w miejscu (odwrotna: zamienione [re] i [im]). */
        private fun fft(re: FloatArray, im: FloatArray) {
            for (y in 0 until N) {
                val o = y * N
                for (i in 0 until N) { val j = REV[i]; if (j > i) { var v = re[o + i]; re[o + i] = re[o + j]; re[o + j] = v; v = im[o + i]; im[o + i] = im[o + j]; im[o + j] = v } }
                var len = 2
                while (len <= N) {
                    val half = len / 2; val st = N / len; var b = o
                    while (b < o + N) {
                        for (k in 0 until half) {
                            val wr = COS[k * st]; val wi = -SIN[k * st]; val p = b + k; val q = p + half
                            val xr = re[q] * wr - im[q] * wi; val xi = re[q] * wi + im[q] * wr
                            re[q] = re[p] - xr; im[q] = im[p] - xi; re[p] = re[p] + xr; im[p] = im[p] + xi
                        }
                        b += len
                    }
                    len *= 2
                }
            }
            for (i in 0 until N) { val j = REV[i]; if (j > i) for (x in 0 until N) { var v = re[i * N + x]; re[i * N + x] = re[j * N + x]; re[j * N + x] = v; v = im[i * N + x]; im[i * N + x] = im[j * N + x]; im[j * N + x] = v } }
            var len = 2
            while (len <= N) {
                val half = len / 2; val st = N / len; var b = 0
                while (b < N) {
                    for (k in 0 until half) {
                        val wr = COS[k * st]; val wi = -SIN[k * st]; val p = (b + k) * N; val q = p + half * N
                        for (x in 0 until N) {
                            val xr = re[q + x] * wr - im[q + x] * wi; val xi = re[q + x] * wi + im[q + x] * wr
                            re[q + x] = re[p + x] - xr; im[q + x] = im[p + x] - xi; re[p + x] = re[p + x] + xr; im[p + x] = im[p + x] + xi
                        }
                    }
                    b += len
                }
                len *= 2
            }
        }
    }

    /** Położenie zawodnika w chwili [t] (rad; kurs bez przeskoku przy ±π) i prędkość (rad/s). */
    var yaw = yaw; private set
    var elev = elev; private set
    var vYaw = vYaw; private set
    var vElev = 0.0; private set
    var t = l.t; private set
    /** Bieżąca skala (rad na piksel okna) i rozmiar obiektu względem początkowego. */
    var s = l.s; private set
    var size = 1.0; private set
    /** Ile klatek z rzędu bez pewnego trafienia; [psr] – wyrazistość ostatniego trafienia. */
    var lost = 0; private set
    var psr = 0.0; private set
    val w get() = w0 * size
    val h get() = h0 * size

    private val s0 = l.s
    private val win = Array(3) { FloatArray(Q) }
    private val fr = Array(5) { FloatArray(Q) }; private val fi = Array(5) { FloatArray(Q) }     // widma bieżącego okna
    private val ar = Array(5) { FloatArray(Q) }; private val ai = Array(5) { FloatArray(Q) }     // szablon
    private val den = FloatArray(Q)
    private val g = FloatArray(Q)                                                                // widmo oczekiwanej odpowiedzi (rzeczywiste)
    private val re = FloatArray(Q); private val im = FloatArray(Q)
    private val hf = FloatArray(4096); private val hb = FloatArray(4096)                         // kolory zawodnika i tła
    private val col = FloatArray(Q); private val tmp = FloatArray(Q)
    private var norm = 0f
    private var top = -1.0                                                                       // zwykła wysokość maksimum
    private val col0: Double
    private var n = 0
    private val p = DoubleArray(2)

    private class Hit { var x = 0.0; var y = 0.0; var psr = 0.0; var peak = 0.0; var col = 0.0; fun set(o: Hit) { x = o.x; y = o.y; psr = o.psr; peak = o.peak; col = o.col } }
    private val hit = Hit(); private val alt = Hit(); private val best = Hit()

    init {
        val sig = max(1.0, sqrt(w0 * h0) / s / 12)
        for (y in 0 until N) for (x in 0 until N) { val a = min(x, N - x); val b = min(y, N - y); re[y * N + x] = exp(-0.5 * (a * a + b * b) / (sig * sig)).toFloat() }
        fft(re, im); System.arraycopy(re, 0, g, 0, Q)
        l.point(yaw, elev, p)
        l.window(p[0], p[1], 1.0, N, win)
        spectra(); learn(1f); colors(1f)
        chance(); col0 = max(0.05, col[N / 2 * N + N / 2].toDouble())
    }

    /** Następna klatka. Zwraca, czy zawodnik jest widoczny. */
    fun step(l: Look): Boolean {
        val dt = (l.t - t).coerceIn(0.001, 1.0); val fr30 = dt * 30; t = l.t
        val pa = yaw + vYaw * dt; val pe = elev + vElev * dt
        l.point(pa, pe, p); val px = p[0]; val py = p[1]
        val k = s / l.s
        look(l, px, py, k, hit)
        val ref = if (top < 0) hit.peak else top
        var good = hit.psr >= GOOD && hit.peak >= 0.3 * ref && lost == 0
        if (!good) {
            // siatka okien wokół spodziewanego miejsca; po kilku klatkach szerzej na boki
            val r = if (lost > 4) 2 else 1; best.peak = -1.0
            if (sure(hit, ref)) best.set(hit)
            for (gy in -1..1) for (gx in -r..r) {
                if (gx == 0 && gy == 0) continue
                look(l, px + gx * 0.5 * N * k, py + gy * 0.5 * N * k, k, alt)
                if (sure(alt, ref) && alt.peak > best.peak) best.set(alt)
            }
            if (best.peak > 0) { hit.set(best); good = true }
        }
        val weak = !good && lost == 0 && hit.psr >= WEAK && hit.peak >= 0.2 * ref
        psr = hit.psr; n++
        if (!good && !weak) { yaw = pa; elev = pe; lost++; vElev *= 0.95.pow(fr30); return false }
        l.dir(hit.x, hit.y, p)
        val a = yaw + wrap(p[0] - yaw)
        if (lost == 0) { val q = 1 - 0.8.pow(fr30); vYaw += q * ((a - yaw) / dt - vYaw); vElev += q * ((p[1] - elev) / dt - vElev) }
        yaw = a; elev = p[1]; lost = 0
        if (good) {
            l.window(hit.x, hit.y, k, N, win); spectra(); learn(LR); colors(HLR)
            top = if (top < 0) hit.peak else top * 0.97 + hit.peak * 0.03
            if (n % 2 == 0) {
                // skala: czy w oknie odrobinę mniejszym albo większym szablon pasuje lepiej
                val mid = respond() * 1.005
                l.window(hit.x, hit.y, k / STEP, N, win); spectra(); val less = respond()
                l.window(hit.x, hit.y, k * STEP, N, win); spectra(); val more = respond()
                val q = if (less > mid && less >= more) 1 / STEP else if (more > mid) STEP else 1.0
                if (q != 1.0) { size = (size * (1 + (q - 1) * 0.25)).coerceIn(0.4, 8.0); s = max(l.minS, s0 * size) }
            }
        }
        return true
    }

    private fun sure(o: Hit, ref: Double) = o.psr >= AGAIN && o.peak >= 0.45 * ref && o.col > 0.45 * col0

    /** Najlepsze miejsce w oknie o środku (x, y): zgodność z szablonem i z kolorami zawodnika. */
    private fun look(l: Look, x: Double, y: Double, k: Double, o: Hit) {
        l.window(x, y, k, N, win); spectra(); filter(); chance()
        var bi = 0; var bv = -1e9f
        for (i in 0 until Q) { val v = score(i); if (v > bv) { bv = v; bi = i } }
        val ix = bi % N; val iy = bi / N
        var sum = 0.0; var sq = 0.0; var c = 0
        for (j in 0 until N) for (i in 0 until N) { if (abs(i - ix) <= 6 && abs(j - iy) <= 6) continue; val v = re[at(i, j)].toDouble(); sum += v; sq += v * v; c++ }
        val m = sum / c; val sd = sqrt(max(0.0, sq / c - m * m))
        o.peak = re[at(ix, iy)].toDouble(); o.psr = (o.peak - m) / (sd + 1e-6); o.col = col[bi].toDouble()
        val dx = ix - N / 2 + if (ix in 1..N - 2) sub(score(bi - 1), bv, score(bi + 1)) else 0.0
        val dy = iy - N / 2 + if (iy in 1..N - 2) sub(score(bi - N), bv, score(bi + N)) else 0.0
        o.x = x + dx * k; o.y = y + dy * k
    }
    /** Odpowiedź filtra jest cykliczna: przesunięcie zerowe leży w rogu tablicy. */
    private fun at(x: Int, y: Int) = ((y + N / 2) and (N - 1)) * N + ((x + N / 2) and (N - 1))
    private fun score(i: Int) = 0.7f * re[at(i % N, i / N)] + 0.3f * col[i] * WIN[i]
    private fun sub(a: Float, b: Float, c: Float): Double { val d = a - 2 * b + c; return if (abs(d) < 1e-9f) 0.0 else (0.5 * (a - c) / d).coerceIn(-0.5, 0.5) }

    /** Widma pięciu cech okna: jasność, dwa kolory i kontury (dwie cechy na jedną transformatę). */
    private fun spectra() {
        val y = win[0]
        for (c in 0..2) { val a = win[c]; var m = 0f; for (i in 0 until Q) m += a[i] * WIN[i]; m /= WSUM; val o = if (c == 0) fr[0] else if (c == 1) fi[0] else fr[1]; for (i in 0 until Q) o[i] = (a[i] - m) * GAIN[c] }
        for (j in 0 until N) {
            val u = mirror(j - 1, N) * N; val o = j * N; val d = mirror(j + 1, N) * N
            for (i in 0 until N) {
                val a = mirror(i - 1, N); val b = mirror(i + 1, N)
                fi[1][o + i] = (y[u + b] - y[u + a] + 2 * (y[o + b] - y[o + a]) + y[d + b] - y[d + a]) / 4 * GAIN[3]
                fr[2][o + i] = (y[d + a] - y[u + a] + 2 * (y[d + i] - y[u + i]) + y[d + b] - y[u + b]) / 4 * GAIN[4]
            }
        }
        if (norm == 0f) {
            var e = 0.0
            for (o in listOf(fr[0], fi[0], fr[1], fi[1], fr[2])) for (i in 0 until Q) e += o[i] * o[i] * WIN[i]
            norm = (sqrt(e / WSUM / 5) + 1).toFloat()
        }
        for (i in 0 until Q) { val q = WIN[i] / norm; fr[0][i] = fr[0][i] * q; fi[0][i] = fi[0][i] * q; fr[1][i] = fr[1][i] * q; fi[1][i] = fi[1][i] * q; fr[2][i] = fr[2][i] * q; fi[2][i] = 0f }
        fft(fr[0], fi[0]); fft(fr[1], fi[1]); fft(fr[2], fi[2])
        // rozdzielenie par: część parzysta to pierwsza cecha, nieparzysta – druga
        split(0, 3); split(1, 4)
    }
    /** Widmo pary (a + i·b) w [k] → widmo a w [k], widmo b w [q]. */
    private fun split(k: Int, q: Int) {
        val zr = fr[k]; val zi = fi[k]; val br = fr[q]; val bi = fi[q]
        for (y in 0 until N) for (x in 0 until N) {
            val i = y * N + x; val j = ((N - y) and (N - 1)) * N + ((N - x) and (N - 1))
            if (j < i) continue
            val r1 = zr[i]; val i1 = zi[i]; val r2 = zr[j]; val i2 = zi[j]
            val er = (r1 + r2) / 2; val ei = (i1 - i2) / 2; val or = (i1 + i2) / 2; val oi = (r2 - r1) / 2
            zr[i] = er; zi[i] = ei; zr[j] = er; zi[j] = -ei
            br[i] = or; bi[i] = oi; br[j] = or; bi[j] = -oi
        }
    }

    private fun learn(k: Float) {
        for (c in 0..4) { val a = ar[c]; val b = ai[c]; val x = fr[c]; val y = fi[c]; for (i in 0 until Q) { a[i] = a[i] + (g[i] * x[i] - a[i]) * k; b[i] = b[i] + (g[i] * y[i] - b[i]) * k } }
        for (i in 0 until Q) { var e = 0f; for (c in 0..4) e += fr[c][i] * fr[c][i] + fi[c][i] * fi[c][i]; den[i] = den[i] + (e - den[i]) * k }
    }

    /** Odpowiedź filtra na bieżące okno (w [re]). */
    private fun filter() {
        re.fill(0f); im.fill(0f)
        for (c in 0..4) { val a = ar[c]; val b = ai[c]; val x = fr[c]; val y = fi[c]; for (i in 0 until Q) { re[i] = re[i] + a[i] * x[i] + b[i] * y[i]; im[i] = im[i] + a[i] * y[i] - b[i] * x[i] } }
        for (i in 0 until Q) { val q = 1f / ((den[i] + LAM) * Q); re[i] = re[i] * q; im[i] = im[i] * q }
        fft(im, re)
    }
    private fun respond(): Double { filter(); var m = -1e9f; for (y in -4..4) for (x in -4..4) m = max(m, re[((y + N) and (N - 1)) * N + ((x + N) and (N - 1))]); return m.toDouble() }

    private fun bin(i: Int) = (win[0][i].toInt().coerceIn(0, 255) shr 4 shl 8) or (win[1][i].toInt().coerceIn(0, 255) shr 4 shl 4) or (win[2][i].toInt().coerceIn(0, 255) shr 4)

    /** Kolory zawodnika (elipsa w środku okna) i tła (na zewnątrz). */
    private fun colors(k: Float) {
        val a = w / s / 2; val b = h / s / 2; val c = (N - 1) / 2.0
        val f = FloatArray(4096); val o = FloatArray(4096); var nf = 0; var no = 0
        for (i in 0 until Q) {
            val x = i % N - c; val y = i / N - c
            if (x * x / (a * a) + y * y / (b * b) <= 1) { f[bin(i)]++; nf++ }
            val p = a * 1.5 + 1; val q = b * 1.5 + 1
            if (x * x / (p * p) + y * y / (q * q) > 1) { o[bin(i)]++; no++ }
        }
        for (i in 0 until 4096) { hf[i] = hf[i] + (f[i] / max(1, nf) - hf[i]) * k; hb[i] = hb[i] + (o[i] / max(1, no) - hb[i]) * k }
    }

    /** Ile „koloru zawodnika” jest w prostokącie jego wielkości wokół każdego punktu okna (w [col]). */
    private fun chance() {
        val bw = max(3, Math.round(w / s).toInt()).coerceAtMost(N - 2); val bh = max(3, Math.round(h / s).toInt()).coerceAtMost(N - 2)
        for (i in 0 until Q) { val b = bin(i); tmp[i] = hf[b] / (hf[b] + hb[b] + 1e-4f) }
        // średnia w prostokącie: najpierw w poziomie, potem w pionie (suma krocząca)
        for (y in 0 until N) {
            val o = y * N; var s = 0f
            for (d in 0 until bw) s += tmp[o + mirror(d - bw / 2, N)]
            for (x in 0 until N) { im[o + x] = s / bw; s += tmp[o + mirror(x - bw / 2 + bw, N)] - tmp[o + mirror(x - bw / 2, N)] }
        }
        for (x in 0 until N) {
            var s = 0f
            for (d in 0 until bh) s += im[mirror(d - bh / 2, N) * N + x]
            for (y in 0 until N) { col[y * N + x] = s / bh; s += im[mirror(y - bh / 2 + bh, N) * N + x] - im[mirror(y - bh / 2, N) * N + x] }
        }
    }
}

// ======================================================================================
// Cel kamery
// ======================================================================================
/**
 * Kurs do zawodnika w czasie i siła, z jaką kadr się go trzyma (0…1). Zapisuje wątek obliczeń, czyta wątek obrazu.
 * Siła narasta po wskazaniu, a maleje, gdy zawodnik zniknie na dłużej albo zostanie puszczony – kadr wraca wtedy do ruchu telefonu.
 */
class Aim {
    private companion object {
        const val N = 128
        const val RISE = 0.9; const val FALL = 1.2      // s – jak długo kadr przechodzi na zawodnika i jak długo wraca
        const val PATIENCE = 0.7                        // s – tyle zawodnika może nie być widać (fala, inna łódka), zanim kadr zacznie wracać
        const val AHEAD = 0.6                           // s – najdłuższe przewidywanie za ostatnim pomiarem
    }
    private val ts = DoubleArray(N); private val ys = DoubleArray(N); private val es = DoubleArray(N); private val ks = DoubleArray(N)
    private var n = 0; private var head = 0             // head – miejsce na następny pomiar
    private var v = 0.0; private var ve = 0.0
    private var end = Double.NaN
    private var jump = 0.0; private var jump0 = 0.0     // różnica kursu przy przejściu z jednego zawodnika na drugiego
    /** Od ilu sekund zawodnika nie widać. */
    @Volatile var gone = 0.0; private set
    private val o = DoubleArray(5)

    @Synchronized fun clear() { n = 0; head = 0; end = Double.NaN; gone = 0.0; jump = 0.0 }

    /** Nowy cel od chwili [t]; jeśli kadr trzymał już kogoś innego, przechodzi na niego płynnie. Zwraca numer celu dla [add]. */
    @Synchronized fun begin(t: Double, yaw: Double, elev: Double): Int {
        at(t, o); val k = if (n > 0) raw(t) else 0.0; val y0 = o[0]; val e0 = o[1]
        if (k <= 0) clear()
        else {
            // pomiary sprzed dotknięcia zostają: film jest opóźniony i jeszcze z nich korzysta
            if (jump != 0.0) for (i in 0 until n) { val j = (head - 1 - i + 2 * N) % N; if (ts[j] >= jump0) ys[j] = ys[j] + jump * (1 - ease((ts[j] - jump0) / RISE)) }
            while (n > 0 && ts[(head - 1 + N) % N] >= t - 1e-6) { head = (head - 1 + N) % N; n-- }
            put(t - 1e-6, y0, e0, k)
        }
        jump = if (k > 0) wrap(y0 - yaw) else 0.0; jump0 = t; end = Double.NaN; gone = 0.0; v = 0.0; ve = 0.0
        put(t, yaw, elev, k)
        return ++id
    }
    private var id = 0

    /** Kolejny wynik śledzenia celu o numerze [who] (spóźnione wyniki poprzedniego celu są pomijane). */
    @Synchronized fun add(who: Int, t: Double, yaw: Double, elev: Double, vYaw: Double, vElev: Double, seen: Boolean) {
        if (n == 0 || who != id) return
        val i = (head - 1 + N) % N; val dt = t - ts[i]
        if (dt <= 0) return
        gone = if (seen) 0.0 else gone + dt
        val k = if (seen) ks[i] + dt / RISE else if (gone > PATIENCE) ks[i] - dt / (2 * RISE) else ks[i]
        v = vYaw; ve = vElev; put(t, yaw, elev, k.coerceIn(0.0, 1.0))
    }
    private fun put(t: Double, y: Double, e: Double, k: Double) { ts[head] = t; ys[head] = y; es[head] = e; ks[head] = k; head = (head + 1) % N; if (n < N) n++ }

    /** Od chwili [t] kadr wraca do ruchu telefonu. */
    @Synchronized fun release(t: Double) { if (n > 0 && end.isNaN()) end = t }
    /** Czy kadr zdążył już wrócić. */
    @Synchronized fun over(t: Double) = n == 0 || (!end.isNaN() && t > end + FALL)

    /** Cel w chwili [t]: o[0] – kurs dla kamery, o[2] – siła, o[1] i o[3] – wysokość i kurs samego zawodnika, o[4] – jego prędkość w bok. */
    @Synchronized fun at(t: Double, o: DoubleArray) {
        o.fill(0.0)
        if (n == 0) return
        var y: Double; val e: Double
        val last = (head - 1 + N) % N; val first = (head - n + N) % N
        if (t >= ts[last]) { val d = min(t - ts[last], AHEAD); y = ys[last] + v * d; e = es[last] + ve * min(d, 0.2) }
        else if (t <= ts[first]) { y = ys[first]; e = es[first] }
        else {
            var j = last; while (ts[j] > t) j = (j - 1 + N) % N
            val i = (j + 1) % N; val q = (t - ts[j]) / (ts[i] - ts[j])
            y = ys[j] + (ys[i] - ys[j]) * q; e = es[j] + (es[i] - es[j]) * q
        }
        o[1] = e; o[3] = y; o[4] = v
        if (jump != 0.0 && t >= jump0) y += jump * (1 - ease((t - jump0) / RISE))
        o[0] = y; o[2] = ease(raw(t))
    }
    private fun raw(t: Double): Double {
        val last = (head - 1 + N) % N; val first = (head - n + N) % N
        val x = if (end.isNaN()) t else min(t, end)
        val k = when {
            x >= ts[last] -> ks[last]
            x <= ts[first] -> ks[first]
            else -> { var j = last; while (ts[j] > x) j = (j - 1 + N) % N; val i = (j + 1) % N; ks[j] + (ks[i] - ks[j]) * (x - ts[j]) / (ts[i] - ts[j]) }
        }
        return if (end.isNaN() || t <= end) k else max(0.0, k - (t - end) / FALL)
    }
    private fun ease(x: Double): Double { val a = x.coerceIn(0.0, 1.0); return a * a * (3 - 2 * a) }
}
