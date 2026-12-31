package pl.trener.nawodzie

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/*
 * Matematyka stabilizacji SUPER – bez zależności od Androida, żeby dało się ją sprawdzać na zapisanych danych z wody.
 *
 *  - [Attitude]: orientacja telefonu z samego żyroskopu, a pion z długiej średniej przyspieszeń (fale go nie rozchwiewają).
 *  - [HorizonLock]: stała wysokość horyzontu – kadr nadąża dopiero za wyraźnym, trwałym przechyleniem telefonu.
 *  - [PathSmoother]: tor wirtualnej kamery: najgładszy ruch, który mieści się w zapasie kadru (z wyprzedzeniem, jeśli jest bufor).
 *  - [Lenses]: dobór zoomu aparatu do zoomu użytkownika, tak żeby zostawić największy zapas bez utraty szczegółów.
 */

// ---------------------------------------------------------------- macierze 3×3 (wierszowo) i kwaterniony (w, x, y, z)
internal fun qNorm(q: DoubleArray) { val n = sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3]); for (i in 0..3) q[i] /= n }

internal fun qMul(a: DoubleArray, b: DoubleArray) = doubleArrayOf(
    a[0] * b[0] - a[1] * b[1] - a[2] * b[2] - a[3] * b[3],
    a[0] * b[1] + a[1] * b[0] + a[2] * b[3] - a[3] * b[2],
    a[0] * b[2] - a[1] * b[3] + a[2] * b[0] + a[3] * b[1],
    a[0] * b[3] + a[1] * b[2] - a[2] * b[1] + a[3] * b[0])

/** Kwaternion z wektora obrotu (rad). */
internal fun qExp(x: Double, y: Double, z: Double): DoubleArray {
    val a = sqrt(x * x + y * y + z * z); val s = if (a > 1e-12) sin(a / 2) / a else 0.5
    return doubleArrayOf(cos(a / 2), x * s, y * s, z * s)
}

internal fun qToM(q: DoubleArray): DoubleArray {
    val w = q[0]; val x = q[1]; val y = q[2]; val z = q[3]
    return doubleArrayOf(
        1 - 2 * (y * y + z * z), 2 * (x * y - w * z), 2 * (x * z + w * y),
        2 * (x * y + w * z), 1 - 2 * (x * x + z * z), 2 * (y * z - w * x),
        2 * (x * z - w * y), 2 * (y * z + w * x), 1 - 2 * (x * x + y * y))
}

internal fun mToQ(m: DoubleArray): DoubleArray {
    val tr = m[0] + m[4] + m[8]
    val q = DoubleArray(4)
    if (tr > 0) {
        val s = sqrt(tr + 1) * 2
        q[0] = 0.25 * s; q[1] = (m[7] - m[5]) / s; q[2] = (m[2] - m[6]) / s; q[3] = (m[3] - m[1]) / s
    } else if (m[0] > m[4] && m[0] > m[8]) {
        val s = sqrt(1 + m[0] - m[4] - m[8]) * 2
        q[0] = (m[7] - m[5]) / s; q[1] = 0.25 * s; q[2] = (m[1] + m[3]) / s; q[3] = (m[2] + m[6]) / s
    } else if (m[4] > m[8]) {
        val s = sqrt(1 + m[4] - m[0] - m[8]) * 2
        q[0] = (m[2] - m[6]) / s; q[1] = (m[1] + m[3]) / s; q[2] = 0.25 * s; q[3] = (m[5] + m[7]) / s
    } else {
        val s = sqrt(1 + m[8] - m[0] - m[4]) * 2
        q[0] = (m[3] - m[1]) / s; q[1] = (m[2] + m[6]) / s; q[2] = (m[5] + m[7]) / s; q[3] = 0.25 * s
    }
    qNorm(q); return q
}

internal fun mMul(a: DoubleArray, b: DoubleArray): DoubleArray {
    val r = DoubleArray(9)
    for (i in 0..2) for (j in 0..2) r[i * 3 + j] = a[i * 3] * b[j] + a[i * 3 + 1] * b[3 + j] + a[i * 3 + 2] * b[6 + j]
    return r
}

internal fun mT(a: DoubleArray) = doubleArrayOf(a[0], a[3], a[6], a[1], a[4], a[7], a[2], a[5], a[8])

internal fun mV(m: DoubleArray, v: DoubleArray) = doubleArrayOf(
    m[0] * v[0] + m[1] * v[1] + m[2] * v[2], m[3] * v[0] + m[4] * v[1] + m[5] * v[2], m[6] * v[0] + m[7] * v[1] + m[8] * v[2])

/** Wektor obrotu macierzy (logarytm), rad. */
internal fun mLog(m: DoubleArray): DoubleArray {
    val q = mToQ(m); val sg = if (q[0] < 0) -1.0 else 1.0
    val n = sqrt(q[1] * q[1] + q[2] * q[2] + q[3] * q[3])
    val k = if (n > 1e-12) 2 * atan2(n, q[0] * sg) / n * sg else 2.0 * sg
    return doubleArrayOf(q[1] * k, q[2] * k, q[3] * k)
}

/** Płynne przejście między orientacjami (t = 0 → a, t = 1 → b). */
internal fun mBlend(a: DoubleArray, b: DoubleArray, t: Double): DoubleArray {
    val qa = mToQ(a); val qb = mToQ(b)
    val sg = if (qa[0] * qb[0] + qa[1] * qb[1] + qa[2] * qb[2] + qa[3] * qb[3] < 0) -1.0 else 1.0
    val q = DoubleArray(4) { qa[it] * (1 - t) + qb[it] * sg * t }
    qNorm(q); return qToM(q)
}

private fun dot(a: DoubleArray, b: DoubleArray) = a[0] * b[0] + a[1] * b[1] + a[2] * b[2]

internal val EF = doubleArrayOf(0.0, 0.0, -1.0)      // oś optyczna tylnego aparatu w układzie telefonu

/** Osie „w prawo” i „w górę” obrazu w układzie telefonu – zależnie od tego, jak trzymany jest telefon (Surface.ROTATION_*: 0…3). */
internal fun rightAxis(r: Int) = when (r) {
    1 -> doubleArrayOf(0.0, -1.0, 0.0); 2 -> doubleArrayOf(-1.0, 0.0, 0.0)
    3 -> doubleArrayOf(0.0, 1.0, 0.0); else -> doubleArrayOf(1.0, 0.0, 0.0)
}
internal fun upAxis(r: Int) = when (r) {
    1 -> doubleArrayOf(1.0, 0.0, 0.0); 2 -> doubleArrayOf(0.0, -1.0, 0.0)
    3 -> doubleArrayOf(-1.0, 0.0, 0.0); else -> doubleArrayOf(0.0, 1.0, 0.0)
}

/** Wypoziomowana orientacja kamery patrzącej w kierunku (yaw, elev). */
internal fun levelAt(yaw: Double, elev: Double, rot: Int): DoubleArray {
    val er = rightAxis(rot); val eu = upAxis(rot)
    val f = doubleArrayOf(cos(elev) * cos(yaw), cos(elev) * sin(yaw), sin(elev))
    var hx = f[1]; var hy = -f[0]
    val hn = sqrt(hx * hx + hy * hy); hx /= hn; hy /= hn
    val h = doubleArrayOf(hx, hy, 0.0)
    val u = doubleArrayOf(h[1] * f[2] - h[2] * f[1], h[2] * f[0] - h[0] * f[2], h[0] * f[1] - h[1] * f[0])
    val r = DoubleArray(9)
    for (i in 0..2) for (j in 0..2) r[i * 3 + j] = h[i] * er[j] + u[i] * eu[j] + f[i] * EF[j]
    return r
}
internal fun yawOf(m: DoubleArray): Double { val f = mV(m, EF); return atan2(f[1], f[0]) }
internal fun elevOf(m: DoubleArray): Double = asin(mV(m, EF)[2].coerceIn(-1.0, 1.0))
/** Czy da się wyznaczyć poziom: aparat nie patrzy stromo w górę ani w dół. */
internal fun canLevel(m: DoubleArray) = abs(mV(m, EF)[2]) <= 0.85
/** Przechył obrazu względem poziomu (rad). */
internal fun rollOf(m: DoubleArray, rot: Int): Double {
    val r = mV(m, rightAxis(rot)); val u = mV(m, upAxis(rot)); return atan2(r[2], u[2])
}

// ======================================================================================
// Orientacja telefonu
// ======================================================================================
/**
 * Orientacja z żyroskopu (całkowanie trapezami); pion z przyspieszeń uśrednionych w układzie świata z ostatniej minuty.
 * Na fali średnia przyspieszeń z długiego czasu to dokładnie grawitacja, a pojedyncze wstrząsy się znoszą – dlatego żadnej
 * próbki nie odrzucamy. W czasie nagrania ([hold]) poprawka pionu wchodzi stopniowo, żeby nie było jej widać w obrazie.
 */
class Attitude {
    private companion object {
        const val TAU = 60.0                       // s – z tylu sekund liczony jest pion
        const val ROLL_RATE = 0.10 * PI / 180      // rad/s – poprawka przechyłu w czasie nagrania …
        const val ROLL_TIME = 3.0                  // s – … a większy błąd (nagranie tuż po otwarciu aplikacji) znika z taką stałą czasową
        const val PITCH_RATE = 0.01 * PI / 180     // rad/s – poprawka pochylenia (przesuwa horyzont w górę i w dół)
    }
    private val g = doubleArrayOf(1.0, 0.0, 0.0, 0.0)      // sam żyroskop
    private val al = doubleArrayOf(1.0, 0.0, 0.0, 0.0)     // poprawka pionu
    private val s = DoubleArray(3); private var sw = 0.0
    private var accTs = 0L; private var gyroTs = 0L
    private val pw = DoubleArray(3); private var hasPw = false
    var ready = false; private set
    @Volatile var hold = false
    /** Orientacja telefon → świat (oś z świata w górę) i prędkość kątowa z ostatniej próbki. */
    val q = doubleArrayOf(1.0, 0.0, 0.0, 0.0)
    val w = DoubleArray(3)

    fun reset() {
        g[0] = 1.0; g[1] = 0.0; g[2] = 0.0; g[3] = 0.0; al[0] = 1.0; al[1] = 0.0; al[2] = 0.0; al[3] = 0.0
        s.fill(0.0); sw = 0.0; accTs = 0; gyroTs = 0; hasPw = false; ready = false
    }

    fun acc(ts: Long, ax: Double, ay: Double, az: Double) {
        val an = sqrt(ax * ax + ay * ay + az * az)
        if (!ready) {
            if (an < 1.0) return
            // najkrótszy obrót przenoszący „górę” telefonu na oś z świata
            val q0 = toZ(ax / an, ay / an, az / an)
            for (i in 0..3) g[i] = q0[i]
            ready = true; accTs = ts
            s[2] = 0.01 * an; sw = 0.01
            return
        }
        val dt = ((ts - accTs) / 1e9).coerceIn(0.0, 0.1); accTs = ts
        if (dt <= 0.0) return
        val a = mV(qToM(g), doubleArrayOf(ax, ay, az))
        val k = exp(-dt / TAU)
        for (i in 0..2) s[i] = s[i] * k + a[i] * dt
        sw = sw * k + dt
        val n = sqrt(dot(s, s)); if (n < 1e-6) return
        val target = toZ(s[0] / n, s[1] / n, s[2] / n)
        if (!hold) { for (i in 0..3) al[i] = target[i]; return }
        // różnica między poprawką docelową a obecną: mały obrót wokół osi poziomej
        val inv = doubleArrayOf(al[0], -al[1], -al[2], -al[3]); val d = qMul(target, inv)
        val sg = if (d[0] < 0) -1.0 else 1.0
        var rx = 2 * d[1] * sg; var ry = 2 * d[2] * sg
        // oś wzdłuż kierunku patrzenia = przechył obrazu, oś w poprzek = wysokość horyzontu
        val f = mV(qToM(qMul(al, g)), EF); val fn = sqrt(f[0] * f[0] + f[1] * f[1])
        if (fn < 0.2) return
        val fx = f[0] / fn; val fy = f[1] / fn
        val tilt = rx * fx + ry * fy; val lim = max(ROLL_RATE, abs(tilt) / ROLL_TIME) * dt
        val roll = tilt.coerceIn(-lim, lim)
        val pitch = (rx * fy - ry * fx).coerceIn(-PITCH_RATE * dt, PITCH_RATE * dt)
        rx = roll * fx + pitch * fy; ry = roll * fy - pitch * fx
        val r = qMul(qExp(rx, ry, 0.0), al); qNorm(r); for (i in 0..3) al[i] = r[i]
    }

    /** Zwraca true, gdy [q] i [w] zostały uaktualnione. */
    fun gyro(ts: Long, wx: Double, wy: Double, wz: Double): Boolean {
        if (!ready) return false
        if (gyroTs == 0L) { gyroTs = ts; return false }
        val dt = ((ts - gyroTs) / 1e9).coerceIn(0.0, 0.3); gyroTs = ts      // przerwa przy zmianie częstotliwości czujnika też się liczy
        if (dt <= 0.0) return false
        // metoda trapezów: średnia prędkość z początku i końca przedziału
        val mx = if (hasPw) (wx + pw[0]) / 2 else wx; val my = if (hasPw) (wy + pw[1]) / 2 else wy; val mz = if (hasPw) (wz + pw[2]) / 2 else wz
        pw[0] = wx; pw[1] = wy; pw[2] = wz; hasPw = true
        val n = qMul(g, qExp(mx * dt, my * dt, mz * dt)); qNorm(n); for (i in 0..3) g[i] = n[i]
        val o = qMul(al, g); qNorm(o); for (i in 0..3) q[i] = o[i]
        w[0] = wx; w[1] = wy; w[2] = wz
        return true
    }

    private fun toZ(ax: Double, ay: Double, az: Double): DoubleArray {
        if (az < -0.999) return doubleArrayOf(0.0, 1.0, 0.0, 0.0)
        val r = doubleArrayOf(1 + az, ay, -ax, 0.0); qNorm(r); return r
    }
}

// ======================================================================================
// Stała wysokość horyzontu
// ======================================================================================
/**
 * Wysokość, na której kamera trzyma horyzont. Kołysanie i szukanie zawodnika nie ruszają kadru; dopiero gdy telefon
 * zostaje wyraźnie wyżej albo niżej (np. celowo za latawcem), kadr za nim nadąża – tym szybciej, im większa różnica.
 */
class HorizonLock {
    private var aim = 0.0; private var target = 0.0
    var active = false; private set
    fun reset() { active = false }
    fun start(elev: Double) { aim = elev; target = elev; active = true }
    /** [elev] – pochylenie telefonu, [frameH] – kąt widzenia filmu w pionie (rad). */
    fun next(elev: Double, dt: Double, frameH: Double): Double {
        if (!active) { start(elev); return target }
        aim += (elev - aim) * (1 - exp(-dt / 0.8))
        val r = abs(aim - target) / frameH
        val x = ((r - 0.15) / 0.30).coerceIn(0.0, 1.0)
        val tau = 6.0 * (0.8 / 6.0).pow(x)          // 6 s przy małej różnicy … 0,8 s przy różnicy ponad 45 % kadru
        target += (aim - target) * (1 - exp(-dt / tau))
        return target
    }
}

// ======================================================================================
// Kadr, który stoi
// ======================================================================================
/**
 * Miejsce, w którym stoi kadr (osobno w bok i w pionie). Bujanie w tę i z powrotem go nie rusza: liczy się średnie położenie telefonu z ostatnich
 * [span] sekund, a kadr przesuwa się dopiero, gdy ta średnia wyraźnie odejdzie – wtedy przechodzi na nią cały i znów staje.
 * Prowadzenie w jedną stronę (za płynącym zawodnikiem) średnia widziałaby z opóźnieniem, więc im bardziej ruch jest jednokierunkowy,
 * tym mocniej liczy się jego kierunek, a nie sama średnia.
 */
class Anchor(private val span: Double) {
    private val t = ArrayDeque<Double>(); private val y = ArrayDeque<Double>()
    private var low = 0.0; private var target = 0.0; private var going = false; private var speed = 0.0
    var active = false; private set
    fun reset() { active = false; t.clear(); y.clear(); going = false; speed = 0.0 }

    /** Koniec wczytywania ruchu sprzed nagrania: kadr staje w średnim położeniu telefonu, a nie w chwilowym wychyleniu. */
    fun settle() { if (y.isNotEmpty()) target = y.average(); going = false; speed = 0.0 }

    /** [v] – kierunek telefonu, [room] – zapas kadru w tę stronę (rad). Zwraca kierunek, w którym ma stać kadr. */
    fun next(now: Double, v: Double, room: Double): Double {
        if (active && now - t.last() > 0.5) reset()
        if (!active) { active = true; low = v; target = v }
        val dt = if (t.isEmpty()) 0.0 else now - t.last()
        low += (v - low) * (1 - exp(-dt / 0.15))              // drżenie ręki nie udaje bujania
        t.addLast(now); y.addLast(low)
        while (now - t.first() > span) { t.removeFirst(); y.removeFirst() }
        val n = t.size; val len = now - t.first()
        var mt = 0.0; var my = 0.0; var path = 0.0
        for (i in 0 until n) { mt += t[i]; my += y[i]; if (i > 0) path += abs(y[i] - y[i - 1]) }
        mt /= n; my /= n
        var sty = 0.0; var stt = 0.0
        for (i in 0 until n) { sty += (t[i] - mt) * (y[i] - my); stt += (t[i] - mt) * (t[i] - mt) }
        val one = if (path > 1e-9) abs(y.last() - y.first()) / path else 0.0          // 1 – ruch w jedną stronę, 0 – bujanie
        // zaraz po starcie nie wiadomo jeszcze, czy to bujanie: krótka historia nie wystarcza do przewidywania
        val trust = ((one - 0.45) / 0.4).coerceIn(0.0, 1.0) * (len / min(1.5, span)).coerceAtMost(1.0)
        val lead = (if (stt > 1e-9) sty / stt else 0.0) * trust          // prędkość prowadzenia w jedną stronę
        // … ale nie dalej, niż telefon naprawdę doszedł w ostatniej chwili (po szybkim obrocie kadr by przestrzelił)
        var last = 0.0; var ln = 0; for (i in n - 1 downTo 0) { if (now - t[i] > 0.6) break; last += y[i]; ln++ }
        last /= ln
        val aim = (my + lead * (now - mt)).let { if (lead > 0) min(it, max(my, last)) else max(it, min(my, last)) }
        val d = aim - target
        if (!going && abs(d) > ZONE * room) going = true
        if (going) {
            val want = (if (lead * d > 0) lead else 0.0) + d / FOLLOW; speed += (want - speed) * (1 - exp(-dt / 0.25)); target += speed * dt
            if (abs(d) < 0.05 * room && abs(speed) < 0.1 * room && abs(lead) < 0.02 * room) { going = false; speed = 0.0 }
        }
        return target
    }
    private companion object {
        const val ZONE = 0.30        // o jaką część zapasu średnia musi odejść, żeby kadr ruszył
        const val FOLLOW = 0.8      // s – tak szybko kadr przechodzi w nowe miejsce
    }
}

// ======================================================================================
// Tor wirtualnej kamery
// ======================================================================================
/**
 * Orientacja telefonu w chwili klatki; [t] w sekundach, [m] telefon → świat, [elev] – wysokość z [HorizonLock],
 * [mate] – wskazany zawodnik, którego kadr ma się trzymać (patrz [Aim]), [stand] – kierunek i wysokość, w których stoi kadr (patrz [Anchor]).
 */
class PathSample(val t: Double, val m: DoubleArray, val elev: Double, val mate: Mate? = null, val stand: DoubleArray? = null) {
    /** O ile (rad) cel kamery różni się od zwykłego: w bok i w górę. */
    internal var turn = 0.0; internal var lift = 0.0
}
/** Kurs, wysokość i prędkość (w bok, rad/s) zawodnika; [hold] – jak mocno kadr ma się go trzymać (0 – wcale, 1 – całkiem). */
class Mate(val yaw: Double, val elev: Double, val vYaw: Double, val hold: Double)

/**
 * Najgładszy tor, który nadąża za telefonem i nie wychodzi poza zapas kadru. W każdej klatce rozwiązuje małe zadanie najmniejszych
 * kwadratów: odległość od celu + „przyspieszenie” kamery, z warunkiem, że kadr mieści się w obrazie z aparatu. Dzięki temu kamera
 * zwalnia przed granicą, zamiast przepuszczać szarpnięcia telefonu.
 *
 * [fc] – powyżej jakiej częstotliwości (Hz) ruch telefonu jest odrzucany.
 */
class PathSmoother(private val fc: Double) {
    private var v1: DoubleArray? = null; private var v2: DoubleArray? = null   // dwie poprzednie orientacje kamery
    private var t1 = 0.0; private var t2 = 0.0
    private val past = ArrayDeque<PathSample>()                                // telefon z ostatniej ok. 1,2 s – do oceny, czy kamera jest prowadzona

    /** Trzymanie zawodnika: jak szybko kadr za nim nadąża (Hz) i jak daleko od środka w pionie może być (część wysokości kadru). */
    var holdFc = 0.45; var edge = 0.36
    /** Gdzie jest zawodnik względem kierunku telefonu: 0 – na wprost, ±1 – na granicy zapasu kadru (plus = w lewo). */
    var side = 0.0; private set

    fun reset() { v1 = null; v2 = null; past.clear(); side = 0.0 }

    /** Początek toru od danej orientacji (np. surowego obrazu z podglądu) – przejście do obrazu stabilizowanego jest wtedy płynne. */
    fun start(v: DoubleArray, t: Double) { reset(); v1 = v; t1 = t }

    /** Rzeczywiście użyta orientacja (gdy trzeba ją było poprawić przy granicy kadru) – od niej zaczyna się następna klatka. */
    fun used(v: DoubleArray) { v1 = v }

    /**
     * [w] – próbki od bieżącej klatki do najnowszej; [level] – horyzont poziomo; [lock] – stała wysokość horyzontu;
     * [mH], [mV] – zapas kadru w bok i w pionie, [high] – kąt widzenia filmu w pionie (rad).
     */
    fun next(w: List<PathSample>, rot: Int, level: Boolean, lock: Boolean, mH: Double, mV: Double, high: Double = 0.5): DoubleArray {
        val now = w[0]
        val p = v1
        if (p != null && (now.t - t1 > 0.25 || now.t <= t1)) reset()
        val lv = level && w.all { canLevel(it.m) }
        aims(w, lv && lock, mH, mV, high)
        fun goal(s: PathSample) = if (lv) levelAt(yawOf(s.m) + s.turn, (if (lock) s.elev else elevOf(s.m)) + s.lift, rot) else if (s.turn == 0.0 && s.lift == 0.0) s.m else turned(s)
        val base = v1 ?: goal(now)                     // układ odniesienia: poprzednia klatka
        val bT = mT(base)
        val er = rightAxis(rot); val eu = upAxis(rot)
        val n = w.size; val ext = EXT.size; val tot = n + ext
        // siatka czasu: klatki z bufora, dalej przewidywanie (ruch wygasa po ok. 0,6 s)
        val t = DoubleArray(tot) { if (it < n) w[it].t else w[n - 1].t + EXT[it - n] }
        val g = Array(3) { DoubleArray(tot) }; val a = Array(3) { DoubleArray(tot) }
        for (i in 0 until n) {
            val rg = mLog(mMul(bT, goal(w[i]))); val ra = mLog(mMul(bT, w[i].m))
            g[0][i] = dot(rg, eu); g[1][i] = dot(rg, er); g[2][i] = dot(rg, EF)
            a[0][i] = dot(ra, eu); a[1][i] = dot(ra, er); a[2][i] = dot(ra, EF)
        }
        // prowadzenie kamery (np. za płynącym zawodnikiem): nachylenie z ostatnich 1,2 s – drżenie ręki i fala się w nim znoszą
        val vg = DoubleArray(3); val va = DoubleArray(3)
        velocity(w, bT, er, eu, g, a, ::goal, vg, va)
        // przy trzymaniu zawodnika kamera dalej poruszy się tak jak on – samo przejście na niego się nie liczy (inaczej kadr by przestrzelił)
        w[n - 1].mate?.let { if (it.hold > 0) vg[0] = (1 - it.hold) * va[0] + it.hold * it.vYaw * cos(elevOf(base)) }
        if (past.isEmpty() || now.t - past.last().t > 0.028) past.addLast(now)
        while (past.size > 2 && now.t - past.first().t > SPAN) past.removeFirst()
        val back = v2; val x2 = if (v1 != null && back != null) mLog(mMul(bT, back)) else null
        val out = DoubleArray(3)
        for (c in 0..2) {
            for (i in 0 until ext) {
                val k = LEAD * (1 - exp(-EXT[i] / LEAD))
                g[c][n + i] = g[c][n - 1] + vg[c] * k; a[c][n + i] = a[c][n - 1] + va[c] * k
            }
            val m = when (c) { 0 -> mH; 1 -> mV; else -> 0.0 }
            val h2 = when { x2 == null -> 0.0; c == 0 -> dot(x2, eu); c == 1 -> dot(x2, er); else -> dot(x2, EF) }
            // zawodnik płynie równo (bez drżenia ręki), więc przy trzymaniu go w kadrze kamera może nadążać szybciej
            val f = if (c == 0) fc + (holdFc - fc) * (now.mate?.hold ?: 0.0) else fc
            out[c] = solve(t, g[c], if (m > 0) a[c] else null, m, n, v1 != null, x2 != null, h2, f)
        }
        val r = DoubleArray(3) { out[0] * eu[it] + out[1] * er[it] + out[2] * EF[it] }
        var v = mMul(base, qToM(qExp(r[0], r[1], r[2])))
        if (lv && canLevel(v)) {
            // resztki przechyłu (po zmianie trybu) znikają płynnie, w stanie ustalonym horyzont jest dokładnie poziomy
            val roll = rollOf(v, rot); val dt = if (v1 != null) now.t - t1 else 1.0
            val keep = if (v1 == null) 0.0 else roll * exp(-dt / 0.25)
            val l = levelAt(yawOf(v), elevOf(v), rot)
            v = if (abs(keep) < 1e-6) l else mMul(l, qToM(qExp(-EF[0] * keep, -EF[1] * keep, -EF[2] * keep)))
        }
        v2 = v1; t2 = t1; v1 = v; t1 = now.t
        return v
    }

    /** Orientacja telefonu obrócona w bok (wokół pionu) i w górę (wokół poziomej osi w poprzek kierunku patrzenia). */
    private fun turned(s: PathSample): DoubleArray {
        val c = cos(s.turn); val q = sin(s.turn); val m = mMul(doubleArrayOf(c, -q, 0.0, q, c, 0.0, 0.0, 0.0, 1.0), s.m); val y = yawOf(m)
        return if (s.lift == 0.0) m else mMul(qToM(qExp(sin(y) * s.lift, -cos(y) * s.lift, 0.0)), m)
    }

    /**
     * Cel kamery przy trzymaniu zawodnika. W bok: zawodnik na środku. W pionie: kadr zostaje taki, jak prowadzi go trener (np. z latawcem),
     * tylko zawodnik nie może wyjść poza jego krawędź. W obu kierunkach najwyżej tyle, ile daje zapas wokół wygładzonego ruchu telefonu –
     * kadr oparty o granicę zapasu powtarzałby każde drgnięcie ręki.
     */
    private fun aims(w: List<PathSample>, lock: Boolean, mH: Double, mV: Double, high: Double) {
        for (s in w) { s.turn = s.stand?.let { wrap(it[0] - yawOf(s.m)) } ?: 0.0; s.lift = if (lock) 0.0 else s.stand?.let { it[1] - elevOf(s.m) } ?: 0.0 }
        if (w.all { it.mate == null }) { side = 0.0; return }
        val ref = yawOf(w[0].m); val all = past.filter { it.t < w[0].t - 0.005 } + w
        val y = DoubleArray(all.size) { wrap(yawOf(all[it].m) - ref) }; val e = DoubleArray(all.size) { elevOf(all[it].m) }
        for ((i, s) in w.withIndex()) {
            val o = s.mate ?: continue
            val own = all.size - w.size + i
            // wygładzony ruch telefonu: prosta dopasowana do sąsiednich próbek (ok. ±0,5 s)
            var s0 = 0.0; var s1 = 0.0; var s2 = 0.0; var y0 = 0.0; var y1 = 0.0; var e0 = 0.0; var e1 = 0.0
            for ((j, q) in all.withIndex()) {
                val d = q.t - s.t; val g = exp(-0.5 * (d / 0.25) * (d / 0.25))
                s0 += g; s1 += g * d; s2 += g * d * d; y0 += g * y[j]; y1 += g * d * y[j]; e0 += g * e[j]; e1 += g * d * e[j]
            }
            val det = s0 * s2 - s1 * s1; val ok = det > 1e-6 * s0 * s0
            val yMid = if (ok) (y0 * s2 - y1 * s1) / det else y0 / s0; val eMid = if (ok) (e0 * s2 - e1 * s1) / det else e0 / s0
            val off = wrap(o.yaw - ref - yMid)
            if (i == 0) side = if (mH > 1e-6) off / mH else 0.0
            s.turn = (1 - o.hold) * s.turn + o.hold * (yMid + off.coerceIn(-ROOM * mH, ROOM * mH) - y[own])
            val now = if (lock) s.elev else e[own] + s.lift; val want = now.coerceIn(o.elev - edge * high, o.elev + edge * high)
            val lim = if (want > now) min(want, max(now, eMid + ROOM * mV)) else max(want, min(now, eMid - ROOM * mV))
            s.lift += o.hold * (lim - now)
        }
    }

    /** Prędkość celu i telefonu (nachylenie prostej z ostatnich [SPAN] sekund, z bufora i z przeszłości), rad/s. */
    private fun velocity(w: List<PathSample>, bT: DoubleArray, er: DoubleArray, eu: DoubleArray, g: Array<DoubleArray>, a: Array<DoubleArray>,
                         goal: (PathSample) -> DoubleArray, vg: DoubleArray, va: DoubleArray) {
        val end = w[w.size - 1].t
        val old = past.filter { end - it.t <= SPAN && it.t < w[0].t - 0.005 }
        val from = w.indexOfFirst { end - it.t <= SPAN }
        val c = old.size + w.size - from
        val t = DoubleArray(c); val pg = Array(3) { DoubleArray(c) }; val pa = Array(3) { DoubleArray(c) }
        for ((i, s) in old.withIndex()) {
            t[i] = s.t
            val rg = mLog(mMul(bT, goal(s))); val ra = mLog(mMul(bT, s.m))
            pg[0][i] = dot(rg, eu); pg[1][i] = dot(rg, er); pg[2][i] = dot(rg, EF)
            pa[0][i] = dot(ra, eu); pa[1][i] = dot(ra, er); pa[2][i] = dot(ra, EF)
        }
        for (i in from until w.size) { val j = old.size + i - from; t[j] = w[i].t; for (k in 0..2) { pg[k][j] = g[k][i]; pa[k][j] = a[k][i] } }
        if (c < 4 || t[c - 1] - t[0] < 0.4 * SPAN) return
        val mt = t.average(); var d = 0.0; for (x in t) d += (x - mt) * (x - mt)
        for (k in 0..2) { var ug = 0.0; var ua = 0.0; for (i in 0 until c) { ug += (t[i] - mt) * pg[k][i]; ua += (t[i] - mt) * pa[k][i] }; vg[k] = ug / d; va[k] = ua / d }
    }

    /** Minimum: Σ hᵢ(xᵢ−gᵢ)² + Λ Σ hᵢ(x″ᵢ)² przy |xᵢ−aᵢ| ≤ m. Zwraca x₀. */
    private fun solve(t: DoubleArray, g: DoubleArray, a: DoubleArray?, m: Double, real: Int, hasPrev: Boolean, hist: Boolean, h2: Double, fc: Double): Double {
        val n = t.size
        val lam = 1.0 / (2 * PI * fc).pow(4)
        val h = DoubleArray(n) { i -> val l = if (i > 0) t[i] - t[i - 1] else if (hasPrev) t[0] - t1 else t[1] - t[0]; val r = if (i < n - 1) t[i + 1] - t[i] else l; (l + r) / 2 }
        // układ pięcioprzekątniowy: d0 – przekątna, d1, d2 – dwie pod nią
        val d0 = DoubleArray(n); val d1 = DoubleArray(n); val d2 = DoubleArray(n); val b0 = DoubleArray(n)
        fun row(tA: Double, tB: Double, tC: Double, iA: Int, iB: Int, iC: Int, xA: Double, xB: Double) {
            val p = tB - tA; val q = tC - tB; if (p <= 1e-6 || q <= 1e-6) return
            val s = 2 / (p + q); val cA = s / p; val cC = s / q; val cB = -cA - cC; val w = lam * (p + q) / 2
            // część stała od próbek z przeszłości (indeks ujemny)
            val k = (if (iA < 0) cA * xA else 0.0) + (if (iB < 0) cB * xB else 0.0)
            if (iA >= 0) { d0[iA] += w * cA * cA; if (iB >= 0) d1[iB] += w * cA * cB; d2[iC] += w * cA * cC; b0[iA] -= w * cA * k }
            if (iB >= 0) { d0[iB] += w * cB * cB; d1[iC] += w * cB * cC; b0[iB] -= w * cB * k }
            d0[iC] += w * cC * cC; b0[iC] -= w * cC * k
        }
        if (hist) row(t2, t1, t[0], -2, -1, 0, h2, 0.0)
        if (hasPrev) row(t1, t[0], t[1], -1, 0, 1, 0.0, 0.0)
        for (i in 0 until n - 2) row(t[i], t[i + 1], t[i + 2], i, i + 1, i + 2, 0.0, 0.0)
        val on = IntArray(n); var x = DoubleArray(n)
        for (iter in 0 until 8) {
            val e0 = DoubleArray(n) { d0[it] + h[it] }; val b = DoubleArray(n) { b0[it] + h[it] * g[it] }
            if (a != null) for (i in 0 until n) if (on[i] != 0) {
                val w = h[i] * (if (i < real) 3000.0 else 30.0); e0[i] += w; b[i] += w * (a[i] + on[i] * m * (if (i < real) 1.0 else 1.5))
            }
            x = band(e0, d1, d2, b)
            if (a == null) break
            var ch = false
            for (i in 0 until n) {
                val lim = m * (if (i < real) 1.0 else 1.5); val d = x[i] - a[i]
                val s = if (d > lim * 1.001) 1 else if (d < -lim * 1.001) -1 else 0
                if (s != 0 && on[i] != s) { on[i] = s; ch = true }
                else if (s == 0 && on[i] != 0 && abs(d) < lim * 0.985) { on[i] = 0; ch = true }
            }
            if (!ch) break
        }
        return if (a != null) x[0].coerceIn(a[0] - m, a[0] + m) else x[0]
    }

    /** Rozwiązanie układu symetrycznego pięcioprzekątniowego (rozkład LDLᵀ). */
    private fun band(d0: DoubleArray, d1: DoubleArray, d2: DoubleArray, b: DoubleArray): DoubleArray {
        val n = d0.size; val d = DoubleArray(n); val l1 = DoubleArray(n); val l2 = DoubleArray(n); val y = DoubleArray(n)
        for (i in 0 until n) {
            l2[i] = if (i >= 2) d2[i] / d[i - 2] else 0.0
            l1[i] = if (i >= 1) (d1[i] - (if (i >= 2) l2[i] * d[i - 2] * l1[i - 1] else 0.0)) / d[i - 1] else 0.0
            d[i] = d0[i] - (if (i >= 1) l1[i] * l1[i] * d[i - 1] else 0.0) - (if (i >= 2) l2[i] * l2[i] * d[i - 2] else 0.0)
            y[i] = b[i] - (if (i >= 1) l1[i] * y[i - 1] else 0.0) - (if (i >= 2) l2[i] * y[i - 2] else 0.0)
        }
        for (i in 0 until n) y[i] /= d[i]
        for (i in n - 1 downTo 0) y[i] -= (if (i + 1 < n) l1[i + 1] * y[i + 1] else 0.0) + (if (i + 2 < n) l2[i + 2] * y[i + 2] else 0.0)
        return y
    }

    companion object {
        private const val SPAN = 1.2      // s – z jakiego czasu oceniane jest prowadzenie kamery
        private const val LEAD = 0.6      // s – jak długo przewidywany ruch trwa po końcu bufora
        private const val ROOM = 0.85     // jaką część zapasu kadru może zająć przesunięcie w stronę zawodnika
        /** Siatka przewidywania za końcem bufora (s): gęsto na początku, dalej rzadziej, do 5 s. */
        private val EXT = DoubleArray(34) { i -> if (i < 10) (i + 1) / 30.0 else 1 / 3.0 + (i - 9) * 0.2 }
        /** Ustawienie „siła wygładzania” (0,2 / 0,35 / 0,6 / 1,0) → częstotliwość graniczna. */
        fun cutoff(strength: Double) = 0.15 / sqrt(strength.coerceIn(0.1, 1.5))
    }
}

// ======================================================================================
// Obiektywy
// ======================================================================================
/**
 * Jeden obiektyw aparatu. [id] – numer fizycznego aparatu (null = główny), [native] – najmniejszy zoom aparatu, przy którym działa
 * i pokazuje cały swój obraz, [px] – piksele matrycy wzdłuż dłuższego boku, [cal] – poprawka ogniskowej względem danych z aparatu,
 * [readout] – zoom, przy którym odczytywana jest cała wysokość matrycy (do korekty „galaretki”).
 */
class LensSpec(val id: String?, val native: Double, val px: Double, val cal: Double, val readout: Double)

/**
 * Obiektywy od najszerszego. Zoom powyżej zoomu własnego obiektywu to i tak powiększenie cyfrowe – w nagraniu aplikacja robi je sama
 * z całego obrazu obiektywu i dostaje dzięki temu znacznie większy zapas na stabilizację.
 */
class Lenses(val list: List<LensSpec>) {
    private var zone = -1

    /** Dane obiektywu, z którego pochodzi klatka: po numerze fizycznego aparatu, a gdy go brak – po zoomie. */
    fun of(phys: String?, cz: Double): LensSpec {
        if (phys != null) list.firstOrNull { it.id == phys }?.let { return it }
        return if (cz < 0.999) list[0] else list.firstOrNull { it.id == null } ?: list[0]
    }

    /** Początek nagrania: zostajemy na obiektywie, który właśnie pracuje (o ile ma zapas kadru). */
    fun start(phys: String?) { zone = if (phys == null) -1 else list.indexOfFirst { it.id == phys }.let { if (it < 0) list.indexOfFirst { l -> l.id == null } else it } }

    /**
     * Zoom aparatu dla zoomu użytkownika [e]. [stream], [film] – dłuższy bok obrazu z aparatu i filmu (px), [kNom] – zapas kadru,
     * poniżej którego nie schodzimy, [czMax] – zakres aparatu. Szczegółów nie ubywa: obraz z aparatu mieści w kadrze tyle pikseli,
     * ile naprawdę widzi matryca (albo ile ma film) – przy małym obrazie z aparatu wychodzi z tego zwykły zapas [kNom].
     */
    fun camera(e: Double, stream: Int, film: Int, kNom: Double, czMax: Double): Double {
        // przejście na dłuższy obiektyw przy pełnym zapasie, powrót trochę niżej – żeby przy granicy nie przeskakiwał tam i z powrotem
        var z = 0
        for (i in 1 until list.size) if (e >= list[i].native * kNom * (if (i <= zone) 0.9 else 1.02)) z = i
        zone = z
        val l = list[z]
        val detail = min(l.px * l.native / e, film.toDouble()) * 0.9 * e / stream
        return max(l.native, min(detail, e / kNom)).coerceAtMost(czMax)
    }
}

/** Kąty kadru i zapasu dla danego zoomu. [fN] – ogniskowa / dłuższy bok obrazu przy zoomie 1×, [ar] – krótszy / dłuższy bok. */
class FrameAngles(fN: Double, ar: Double, e: Double, cz: Double, landscape: Boolean, roll: Double) {
    val height: Double                 // kąt widzenia filmu w pionie
    val marginH: Double; val marginV: Double
    init {
        val oL = 0.5 / (fN * e); val oS = oL * ar; val sL = 0.5 / (fN * cz); val sS = sL * ar
        val ox = if (landscape) oL else oS; val oy = if (landscape) oS else oL
        val sx = if (landscape) sL else sS; val sy = if (landscape) sS else sL
        val c = cos(roll); val s = abs(sin(roll))
        height = 2 * atan(oy)
        marginH = max(0.0, atan(sx) - atan(ox * c + oy * s)) * 0.9
        marginV = max(0.0, atan(sy) - atan(ox * s + oy * c)) * 0.9
    }
}
