package pl.trener.nawodzie

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.os.SystemClock
import android.view.View
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Ramka wokół zawodnika, którego trzyma kadr. Po dotknięciu narożniki pojawiają się pod palcem i zaciskają na zawodniku.
 * Gdy kończy się zapas kadru, strzałki obok ramki pokazują, w którą stronę obrócić telefon.
 */
@SuppressLint("ViewConstructor")
class FollowView(ctx: Context) : View(ctx) {
    private enum class Mode { IDLE, ASK, HOLD, LEAVE }
    private var mode = if (CamRec.mark != null) Mode.HOLD else Mode.IDLE
    private var since = 0L; private var last = 0L
    private var cx = 0f; private var cy = 0f; private var cw = 0f; private var ch = 0f       // ramka teraz (px)
    private var fresh = true
    private var alpha0 = 0f; private var shake = false; private var pushed = false
    private val d = resources.displayMetrics.density
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val path = Path()

    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

    /** Palec dotknął obrazu – ramka czeka w tym miejscu na odpowiedź. */
    fun ping(x: Float, y: Float) { set(Mode.ASK); cx = x; cy = y; cw = 96 * d; ch = 96 * d; alpha0 = 0f; shake = false; fresh = false }
    /** To jednak było podwójne dotknięcie (zoom). */
    fun cancel() { if (mode == Mode.ASK) set(if (CamRec.mark != null) Mode.HOLD else Mode.LEAVE) }
    fun event(e: Int) {
        when (e) {
            CamRec.FOLLOW_ON -> set(Mode.HOLD)
            CamRec.FOLLOW_NONE -> if (CamRec.mark != null) set(Mode.HOLD) else { shake = true; set(Mode.LEAVE) }     // poprzedni zawodnik zostaje
            else -> if (mode != Mode.IDLE) { shake = false; set(Mode.LEAVE) }
        }
    }
    /** Czy dotknięto zawodnika, którego kadr właśnie trzyma. */
    fun hit(x: Float, y: Float) = mode == Mode.HOLD && CamRec.mark != null && abs(x - cx) < max(cw / 2, 28 * d) && abs(y - cy) < max(ch / 2, 28 * d)

    private fun set(m: Mode) { mode = m; since = SystemClock.uptimeMillis(); if (last == 0L) last = since; postInvalidateOnAnimation() }

    override fun onDraw(c: Canvas) {
        val now = SystemClock.uptimeMillis(); val dt = min(100L, now - last).toFloat(); last = now
        if (mode == Mode.IDLE) { last = 0; return }
        val age = now - since
        val m = if (CamRec.recording != null) CamRec.mark else null
        var strong = true
        when (mode) {
            Mode.ASK -> {
                val k = 1 - exp(-dt / 70f); alpha0 += (1 - alpha0) * k
                val s = (62 + 6 * sin(age / 110f)) * d; cw += (s - cw) * k; ch += (s - ch) * k
                if (age > 2_000) set(Mode.LEAVE)
            }
            Mode.HOLD -> if (m == null) { if (age > 400) set(Mode.LEAVE) } else {
                val l = max(width, height).toFloat()
                val tx = width / 2f + m.x * l; val ty = height / 2f - m.y * l; val tw = max(m.w * l * 1.2f + 14 * d, 40 * d); val th = max(m.h * l * 1.2f + 14 * d, 40 * d)
                // najpierw miękkie zaciśnięcie z miejsca dotknięcia, potem ramka idzie razem z obrazem
                val k = if (fresh) 1f else 1 - exp(-dt / (if (age < 450) 90f else 35f))
                cx += (tx - cx) * k; cy += (ty - cy) * k; cw += (tw - cw) * k; ch += (th - ch) * k; fresh = false
                strong = m.seen
                val a = if (m.seen) 1f else 0.45f + 0.25f * sin(now / 130f); alpha0 += (a - alpha0) * (1 - exp(-dt / 80f))
            }
            else -> { alpha0 -= dt / 260f; cw += dt * 0.12f * d; ch += dt * 0.12f * d; if (alpha0 <= 0f) { mode = Mode.IDLE; last = 0; fresh = true; return } }
        }
        val dx = if (mode == Mode.LEAVE && shake) sin(age / 22f) * 7 * d * max(0f, 1 - age / 260f) else 0f
        corners(c, cx + dx, cy, cw / 2, ch / 2, if (strong) ACCENT else TXT)
        val side = if (mode == Mode.HOLD) m?.side ?: 0f else 0f
        val need = if (Prefs.followArrows) abs(side) else 0f
        if (need > 0.8f && !pushed) { pushed = true; Haptic.tick() } else if (need < 0.65f) pushed = false
        if (pushed) arrows(c, if (side > 0) -1 else 1, now)
        postInvalidateOnAnimation()
    }

    private fun stroke(c: Canvas, color: Int, a: Float) {
        val v = (alpha0.coerceIn(0f, 1f) * a * 255).toInt()
        p.color = 0xFF000000.toInt(); p.alpha = v * 2 / 5; p.strokeWidth = 5f * d; c.drawPath(path, p)
        p.color = color; p.alpha = v; p.strokeWidth = 2.6f * d; c.drawPath(path, p)
    }

    private fun corners(c: Canvas, x: Float, y: Float, a: Float, b: Float, color: Int) {
        val r = min(12 * d, min(a, b) * 0.55f); val s = r * 0.9f
        path.rewind()
        for (sx in intArrayOf(-1, 1)) for (sy in intArrayOf(-1, 1)) {
            val px = x + sx * a; val py = y + sy * b
            path.moveTo(px, py - sy * (r + s)); path.lineTo(px, py - sy * r); path.quadTo(px, py, px - sx * r, py); path.lineTo(px - sx * (r + s), py)
        }
        stroke(c, color, 1f)
    }

    private fun arrows(c: Canvas, dir: Int, now: Long) {
        for (i in 0..1) {
            val t = ((now / 900f + i * 0.5f) % 1f); val x = cx + dir * (cw / 2 + (12 + 22 * t) * d); val h = 8 * d
            path.rewind(); path.moveTo(x, cy - h); path.lineTo(x + dir * 7 * d, cy); path.lineTo(x, cy + h)
            stroke(c, ACCENT, sin(t * Math.PI.toFloat()))
        }
    }
}
