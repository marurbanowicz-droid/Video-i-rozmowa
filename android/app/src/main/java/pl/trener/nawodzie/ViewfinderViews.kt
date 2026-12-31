package pl.trener.nawodzie

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.view.animation.OvershootInterpolator
import androidx.appcompat.widget.AppCompatTextView
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sin

// Paleta: czerń z odcieniem granatu i jeden kolor akcentu, wybierany w ustawieniach (domyślnie malinowy NCS S 1050-R10B)
val ACCENT: Int get() = Prefs.accent
/** Napisy i ikony na tle akcentu – ciemne, a przy ciemnym akcencie białe. */
val INK: Int get() {
    val c = ACCENT
    fun l(s: Int): Double { val v = ((c shr s) and 255) / 255.0; return if (v <= .04) v / 12.92 else Math.pow((v + .055) / 1.055, 2.4) }
    return if (.2126 * l(16) + .7152 * l(8) + .0722 * l(0) > .2) 0xFF1B0A0D.toInt() else 0xFFFFFFFF.toInt()
}
const val SAGE = 0xFF94AE97.toInt()     // po starcie
const val BG = 0xFF04090D.toInt()
const val GLASS = 0xD9122029.toInt()    // tło pigułek na obrazie
const val TILE = 0xFF22313B.toInt()
const val LINE = 0xFF42525D.toInt()
const val TXT = 0xFFFFFFFF.toInt()
const val MUT = 0xFFA9B6BE.toInt()

/** Krój pisma ekranów trenera i zawodnika (Manrope, licencja OFL). */
object Fonts {
    var semi: Typeface = Typeface.DEFAULT; private set
    var bold: Typeface = Typeface.DEFAULT_BOLD; private set
    var extra: Typeface = Typeface.DEFAULT_BOLD; private set
    fun init(ctx: Context) {
        fun f(id: Int, d: Typeface) = try { ResourcesCompat.getFont(ctx, id) ?: d } catch (_: Throwable) { d }
        semi = f(R.font.manrope_semibold, semi); bold = f(R.font.manrope_bold, bold); extra = f(R.font.manrope_extrabold, extra)
    }
}

/** Płynna zmiana koloru tła (GradientDrawable). */
fun View.animBg(to: Int, ms: Long = 180) {
    val g = background as? GradientDrawable ?: return
    val from = (getTag(R.id.bg_color) as? Int) ?: to
    setTag(R.id.bg_color, to)
    if (from == to) { g.setColor(to); return }
    ValueAnimator.ofArgb(from, to).setDuration(ms).apply { addUpdateListener { g.setColor(it.animatedValue as Int) }; start() }
}

fun View.pressScale(p: Boolean) {
    animate().scaleX(if (p) 0.88f else 1f).scaleY(if (p) 0.88f else 1f)
        .setDuration(if (p) 90 else 160).setInterpolator(if (p) null else OvershootInterpolator(3f)).start()
}

/** Tekst-przycisk z tym samym wciśnięciem. */
class PressText(ctx: Context) : AppCompatTextView(ctx) {
    override fun setPressed(pressed: Boolean) { if (pressed != isPressed) pressScale(pressed); super.setPressed(pressed) }
}

private fun mix(a: Int, b: Int, k: Float): Int {
    fun ch(s: Int) = (((a ushr s) and 255) * (1 - k) + ((b ushr s) and 255) * k).roundToInt().coerceIn(0, 255)
    return (ch(24) shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
}

private fun Drawable.at(cx: Float, cy: Float, half: Float, color: Int, c: Canvas) {
    setTint(color); setBounds((cx - half).toInt(), (cy - half).toInt(), (cx + half).toInt(), (cy + half).toInt()); draw(c)
}

private fun Paint.mid(y: Float) = y - (descent() + ascent()) / 2

/**
 * Zoom: taśma z podziałką pod stałym wskaźnikiem i przyciski ×0.6 / ×1 / ×3 / ×10.
 * Taśma jedzie za palcem; po szybkim ruchu leci jeszcze chwilę, po wolnym staje od razu.
 * W poziomie widok jest obrócony razem z rzędem przycisków; [mirror] odwraca skalę tak, żeby ruch w dół zawsze przybliżał.
 */
class ZoomTape(ctx: Context) : View(ctx) {
    var minZ = 1f; private set
    var maxZ = 1f; private set
    var zoom = 1f; private set
    private var shown = 1f                      // wartość rysowana (dogania zoom po dotknięciu przycisku)
    var onZoom: ((Float) -> Unit)? = null
    var mirror = false
        set(v) { field = v; invalidate() }

    private val d = resources.displayMetrics.density
    private val k = 440f * d                    // px na jednostkę ln(zoomu)
    private val tick = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = TXT; strokeCap = Paint.Cap.ROUND; setShadowLayer(3f * d, 0f, d, 0xB0000810.toInt()) }
    private val num = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = TXT; textSize = 12f * d; textAlign = Paint.Align.CENTER; typeface = Fonts.bold; setShadowLayer(3f * d, 0f, d, 0xB0000810.toInt()) }
    private val big = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = TXT; textSize = 19f * d; textAlign = Paint.Align.CENTER; typeface = Fonts.extra; setShadowLayer(4f * d, 0f, d, 0xC0000810.toInt()) }
    private val chip = Paint(Paint.ANTI_ALIAS_FLAG)
    private val chipT = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 16f * d; textAlign = Paint.Align.CENTER; typeface = Fonts.extra }
    private val rect = RectF()
    private var ticks: List<Pair<Float, Boolean>> = emptyList()
    private var presets: List<Float> = emptyList()
    private val chipK = HashMap<Float, Float>() // 0…1 – podświetlenie przycisków
    private var lastOwn = 0L                    // chwila ostatniej zmiany stąd – aparat odpowiada z opóźnieniem

    fun setRange(min: Float, max: Float) {
        minZ = min; maxZ = maxOf(min, max)
        zoom = zoom.coerceIn(minZ, maxZ); shown = zoom
        val out = ArrayList<Pair<Float, Boolean>>()
        val majors = listOf(0.6f, 1f, 1.5f, 2f, 2.5f, 3f, 4f, 5f, 6f, 8f, 10f, 15f, 20f, 30f, 50f)
        var v = Math.ceil(minZ * 10.0 - 0.01).toFloat() / 10f
        while (v <= maxZ + 1e-3f) {
            out.add(v to majors.any { abs(it - v) < 1e-3f })
            v += when { v < 2.99f -> 0.1f; v < 5.99f -> 0.2f; v < 11.99f -> 0.5f; v < 29.9f -> 1f; else -> 5f }
            v = (v * 100).roundToInt() / 100f
        }
        ticks = out
        presets = listOf(0.6f, 1f, 3f, 10f).filter { it >= minZ - 0.05f && it <= maxZ + 0.01f }.map { it.coerceAtLeast(minZ) }.distinct()
        invalidate()
    }

    private val busy get() = dragging || flying || settle?.isRunning == true || System.currentTimeMillis() - lastOwn < 500

    /** Wartość z aparatu (np. po zmianie trybu) – pomijana, gdy użytkownik właśnie kręci zoomem. */
    fun sync(z: Float) { if (busy) return; zoom = z.coerceIn(minZ, maxZ); shown = zoom; invalidate() }

    /** Zmiana z zewnątrz (szczypanie). */
    fun setZoomValue(z: Float) { stopAll(); zoom = z.coerceIn(minZ, maxZ); shown = zoom; lastOwn = System.currentTimeMillis(); invalidate() }

    /** Skok do wartości z płynnym przejazdem taśmy. */
    fun jump(z: Float) {
        stopAll()
        val from = shown; zoom = z.coerceIn(minZ, maxZ); lastOwn = System.currentTimeMillis()
        onZoom?.invoke(zoom)
        settle = ValueAnimator.ofFloat(ln(from), ln(zoom)).setDuration(340).apply {
            interpolator = DecelerateInterpolator(1.8f)
            addUpdateListener { shown = exp(it.animatedValue as Float); invalidate() }; start()
        }
    }

    private var settle: ValueAnimator? = null
    private fun stopAll() { flying = false; settle?.cancel(); settle = null }

    private var lastFeel = 0L
    /** Wibracja: lekkie tyknięcie co kreskę podziałki, mocniejsze przy ×1, ×3, ×10 i na końcach zakresu. */
    fun feel(old: Float, new: Float) {
        if (old == new) return
        val lo = minOf(old, new); val hi = maxOf(old, new)
        if (presets.any { it > lo && it <= hi } || (new <= minZ && old > minZ) || (new >= maxZ && old < maxZ)) { Haptic.on(); lastFeel = System.currentTimeMillis(); return }
        val st = when { hi < 3f -> 0.1f; hi < 6f -> 0.2f; hi < 12f -> 0.5f; else -> 1f }
        if (floor(old / st + 1e-3f) != floor(new / st + 1e-3f)) {
            val now = System.currentTimeMillis()
            if (now - lastFeel >= 35) { Haptic.tick(); lastFeel = now }
        }
    }

    private fun nudge(dx: Float): Boolean {
        val nz = (zoom * exp((if (mirror) dx else -dx) / k)).coerceIn(minZ, maxZ)
        if (nz == zoom) return false
        feel(zoom, nz); zoom = nz; shown = nz; lastOwn = System.currentTimeMillis()
        onZoom?.invoke(nz); invalidate()
        return true
    }

    // ---- bezwładność ----
    private var flying = false
    private var v = 0f; private var tPrev = 0L
    private val fly = object : Runnable {
        override fun run() {
            if (!flying) return
            val now = System.nanoTime(); val dt = ((now - tPrev) / 1e6f).coerceIn(1f, 40f); tPrev = now
            val moved = nudge(v * dt)
            v *= exp(-dt / 130f)
            if (!moved || abs(v) < 0.04f * d) { flying = false; return }
            postOnAnimation(this)
        }
    }
    private fun fling(pxPerMs: Float) {
        if (abs(pxPerMs) < 0.6f * d) return
        v = pxPerMs.coerceIn(-3f * d, 3f * d); flying = true; tPrev = System.nanoTime(); postOnAnimation(fly)
    }

    private val chipY get() = 101f * d
    private fun chipX(i: Int): Float { val o = (i - (presets.size - 1) / 2f) * minOf(82f * d, width / (presets.size + 0.3f)); return width / 2f + if (mirror) -o else o }

    private var dragging = false
    private var lastX = 0f; private var down = -1
    private var vt: VelocityTracker? = null

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                stopAll(); down = -1
                if (e.y > 82 * d) {
                    down = presets.indices.minByOrNull { abs(chipX(it) - e.x) }?.takeIf { abs(chipX(it) - e.x) < 42 * d } ?: -1
                    return down >= 0
                }
                parent?.requestDisallowInterceptTouchEvent(true)
                dragging = true; lastX = e.x
                vt = VelocityTracker.obtain().apply { addMovement(e) }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging) return true
                vt?.addMovement(e); nudge(e.x - lastX); lastX = e.x
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val up = e.actionMasked == MotionEvent.ACTION_UP
                if (dragging) {
                    dragging = false
                    vt?.let { it.addMovement(e); it.computeCurrentVelocity(1); if (up) fling(it.xVelocity); it.recycle() }; vt = null
                } else if (down >= 0 && up && abs(chipX(down) - e.x) < 50 * d) { Haptic.on(); performClick(); jump(presets[down]) }
                down = -1
                return true
            }
        }
        return super.onTouchEvent(e)
    }
    override fun performClick(): Boolean { super.performClick(); return true }
    override fun onDetachedFromWindow() { stopAll(); super.onDetachedFromWindow() }

    private fun fmt(z: Float) = if (z == z.roundToInt().toFloat()) "${z.roundToInt()}" else String.format(Locale.US, "%.1f", z)

    override fun onDraw(c: Canvas) {
        if (width == 0 || maxZ <= minZ) return
        val mid = width / 2f; val lz = ln(shown); val dir = if (mirror) -1f else 1f
        c.drawText(String.format(Locale.US, "%.1f×", shown), mid, big.mid(12f * d), big)
        val y0 = 30f * d
        for ((t, major) in ticks) {
            val x = mid + dir * k * (ln(t) - lz)
            if (x < 0 || x > width) continue
            val edge = (minOf(x, width - x) / (width * 0.10f)).coerceIn(0.25f, 1f)
            tick.alpha = ((if (major) 255 else 165) * edge).toInt(); tick.strokeWidth = (if (major) 2.2f else 1.5f) * d
            c.drawLine(x, y0, x, y0 + (if (major) 20f else 11f) * d, tick)
            if (major && abs(x - mid) > 1) { num.alpha = (235 * edge).toInt(); c.drawText(fmt(t), x, num.mid(66f * d), num) }
        }
        chip.color = ACCENT
        rect.set(mid - 2 * d, y0 - 3 * d, mid + 2 * d, y0 + 30 * d); c.drawRoundRect(rect, 2 * d, 2 * d, chip)
        var moving = false
        for (i in presets.indices) {
            val p = presets[i]; val on = abs(p - zoom) < 0.03f * p
            val cur = chipK[p] ?: 0f; val target = if (on) 1f else 0f
            val nk = if (abs(target - cur) < 0.02f) target else cur + (target - cur) * 0.28f
            chipK[p] = nk; if (nk != target) moving = true
            val x = chipX(i); val w = 33f * d; val h = 20f * d
            if (nk > 0f) { chip.color = ACCENT; chip.alpha = (255 * nk).toInt(); rect.set(x - w, chipY - h, x + w, chipY + h); c.drawRoundRect(rect, h, h, chip); chip.alpha = 255 }
            chipT.color = mix(TXT, INK, nk)
            if (nk < 0.5f) chipT.setShadowLayer(3f * d, 0f, d, 0xB0000810.toInt()) else chipT.clearShadowLayer()
            c.drawText("×${fmt(p)}", x, chipT.mid(chipY), chipT)
        }
        if (moving) postInvalidateOnAnimation()
    }
}

/** 0 → 1 z lekkim przestrzeleniem ponad 1 – rozwijanie się tła przycisku. */
private fun spring(t: Float): Float { val x = t.coerceIn(0f, 1f) - 1f; return x * x * (2.9f * x + 1.9f) + 1f }

/**
 * Przycisk funkcyjny: ikona i nazwa, tło tylko gdy włączony. [turn] obraca zawartość, żeby w poziomie stała prosto.
 * Włączenie: tło wyrasta ze środka, od niego odchodzi obwódka, ikona podskakuje. Wyłączenie: tło zwija się i gaśnie.
 */
class TileButton(ctx: Context, icon: Int, label: String) : View(ctx) {
    private val d = resources.displayMetrics.density
    private val bg = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 10.5f * d; textAlign = Paint.Align.CENTER; typeface = Fonts.bold }
    private val rect = RectF()
    private var dr: Drawable? = null
    private var tint = 0f               // 0…1 – kolor ikony i napisu
    private var grow = 0f               // wielkość tła (1 = całe)
    private var alphaBg = 0f
    private var wave = 1f               // 0…1 – odchodząca obwódka (1 = niewidoczna)
    private var hop = 1f                // wielkość ikony
    private var anim: ValueAnimator? = null
    var turn = 0f
    var icon = 0
        set(v) { if (field == v) return; field = v; dr = ContextCompat.getDrawable(context, v)?.mutate(); invalidate() }
    var label = label
        set(v) { if (field == v) return; field = v; invalidate() }
    var active = false
        set(v) {
            if (field == v) return
            field = v; anim?.cancel()
            if (!isLaidOut) { tint = if (v) 1f else 0f; grow = tint; alphaBg = tint; wave = 1f; hop = 1f; invalidate(); return }     // przy budowaniu ekranu bez animacji
            if (v) play(460) { t ->
                tint = maxOf(tint, (t / 0.3f).coerceAtMost(1f)); alphaBg = maxOf(alphaBg, (t / 0.2f).coerceAtMost(1f))
                grow = 0.3f + 0.7f * spring(t / 0.7f); wave = ((t - 0.2f) / 0.8f).coerceIn(0f, 1f); hop = 1f + 0.3f * bump(t / 0.75f)
            } else {
                val g0 = grow; val a0 = alphaBg; val c0 = tint
                play(300) { t -> grow = g0 + (0.35f - g0) * t * t; alphaBg = a0 * (1f - t * t); tint = c0 * (1f - t); wave = 1f; hop = 1f - 0.2f * bump(t) }
            }
        }
    /** Chwilowo niedostępny (np. stabilizacja w trakcie nagrania). */
    var dim = false
        set(v) { if (field == v) return; field = v; animate().alpha(if (v) 0.45f else 1f).setDuration(180).start() }

    /** Potwierdzenie zmiany przy przycisku, który pozostaje włączony (np. inny tryb stabilizacji). */
    fun nudge() { if (!active || !isLaidOut) return; anim?.cancel(); play(460) { t -> tint = 1f; alphaBg = 1f; grow = 1f + 0.08f * bump(t / 0.6f); wave = t; hop = 1f + 0.3f * bump(t / 0.75f) } }

    private fun bump(t: Float) = if (t <= 0f || t >= 1f) 0f else sin(Math.PI.toFloat() * t)
    private fun play(ms: Long, step: (Float) -> Unit) {
        anim = ValueAnimator.ofFloat(0f, 1f).setDuration(ms).apply {
            interpolator = LinearInterpolator()
            addUpdateListener { step(it.animatedValue as Float); invalidate() }
            start()
        }
    }

    init { this.icon = icon; isClickable = true }
    override fun setPressed(pressed: Boolean) { if (pressed != isPressed) pressScale(pressed); super.setPressed(pressed) }

    override fun onDraw(c: Canvas) {
        val cx = width / 2f; val cy = height / 2f
        val hw = minOf(33f * d, cx - 3f * d); val hh = 28f * d          // odstęp od sąsiednich przycisków
        if (alphaBg > 0f) {
            bg.color = ACCENT; bg.alpha = (255 * alphaBg).toInt()
            rect.set(cx - hw * grow, cy - hh * grow, cx + hw * grow, cy + hh * grow); c.drawRoundRect(rect, 20 * d * grow, 20 * d * grow, bg)
        }
        if (wave < 1f) {
            val g = 12f * d * wave
            ring.color = ACCENT; ring.alpha = (210 * (1f - wave)).toInt(); ring.strokeWidth = (3.2f - 2.2f * wave) * d
            rect.set(cx - hw - g, cy - hh - g, cx + hw + g, cy + hh + g); c.drawRoundRect(rect, 20 * d + g, 20 * d + g, ring)
        }
        val col = mix(TXT, INK, tint)
        c.save(); c.rotate(turn, cx, cy)
        dr?.at(cx, cy - 8 * d, 11 * d * hop, col, c)
        tp.color = col; tp.textSize = 10.5f * d
        val room = (if (turn == 0f) 2 * hw else 2 * hh) - 10 * d    // podpis mieści się w tle przycisku i nie dotyka jego krawędzi
        val tw = tp.measureText(label); if (tw > room) tp.textSize *= room / tw
        if (tint < 0.5f) tp.setShadowLayer(3f * d, 0f, d, 0xB0000810.toInt()) else tp.clearShadowLayer()
        c.drawText(label, cx, cy + 19 * d, tp)
        c.restore()
    }
}

/**
 * Spust w kształcie pigułki. Tryby: 0 nagrywanie (czas w środku), 1 źródło dźwięku, 2 szum, 3 galeria, 4 ustawienia.
 * W trybach 1–4 czas trwającego filmu widać na małej plakietce nad spustem.
 */
class ShutterPill(ctx: Context) : View(ctx) {
    private val d = resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val time = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 20f * d; typeface = Fonts.extra; textAlign = Paint.Align.CENTER; fontFeatureSettings = "tnum" }
    private val lab = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 11f * d; typeface = Fonts.bold; textAlign = Paint.Align.CENTER }
    private val rect = RectF()
    private var dr: Drawable? = null
    private var pop = 1f; private var popA: ValueAnimator? = null
    private var on = 0f; private var onA: ValueAnimator? = null         // 0…1 – kolor wypełnienia rozwija się z kropki do całej pigułki
    private var wave = 1f; private var waveA: ValueAnimator? = null     // obwódka odchodząca przy włączeniu
    private var full = false
    private var pulse = 0f; private var pulseA: ValueAnimator? = null
    var turn = 0f
    var recText = ""
        set(v) { if (field != v) { field = v; invalidate() } }
    var label = ""
        set(v) { if (field != v) { field = v; invalidate() } }
    var icon = 0
        set(v) { if (field == v) return; field = v; dr = if (v == 0) null else ContextCompat.getDrawable(context, v)?.mutate(); popIn() }
    var mode = 0
        set(v) { if (field == v) return; field = v; popIn(); state() }
    var recording = false
        set(v) { if (field == v) return; field = v; popIn(); state() }
    /** Szum włączony. */
    var active = false
        set(v) { if (field == v) return; field = v; state() }

    init { isClickable = true }
    private fun popIn() { popA?.cancel(); popA = ValueAnimator.ofFloat(0.6f, 1f).setDuration(260).apply { interpolator = OvershootInterpolator(2f); addUpdateListener { pop = it.animatedValue as Float; invalidate() }; start() } }
    private fun state() {
        val f = (mode == 0 && recording) || (mode == 2 && active)
        if (f != full || (on != 0f && on != 1f && onA?.isRunning != true)) {
            full = f; onA?.cancel()
            if (!isLaidOut) on = if (f) 1f else 0f
            else {
                val from = on.coerceAtMost(1f)
                onA = ValueAnimator.ofFloat(0f, 1f).setDuration(if (f) 440 else 320).apply {
                    interpolator = LinearInterpolator()
                    addUpdateListener { val t = it.animatedValue as Float; on = if (f) from + (1f - from) * spring(t) else from * (1f - t) * (1f - t); invalidate() }; start()
                }
                if (f) { waveA?.cancel(); waveA = ValueAnimator.ofFloat(0f, 1f).setDuration(560).apply { interpolator = DecelerateInterpolator(); addUpdateListener { wave = it.animatedValue as Float; invalidate() }; start() } }
            }
        }
        val beat = mode == 0 && recording && isAttachedToWindow
        if (beat && pulseA == null) pulseA = ValueAnimator.ofFloat(0f, 1f).setDuration(650).apply {
            repeatCount = ValueAnimator.INFINITE; repeatMode = ValueAnimator.REVERSE; addUpdateListener { pulse = it.animatedValue as Float; invalidate() }; start()
        } else if (!beat) { pulseA?.cancel(); pulseA = null; pulse = 0f; invalidate() }
    }
    override fun onAttachedToWindow() { super.onAttachedToWindow(); state() }
    override fun onDetachedFromWindow() { pulseA?.cancel(); pulseA = null; super.onDetachedFromWindow() }
    override fun setPressed(pressed: Boolean) { if (pressed != isPressed) pressScale(pressed); super.setPressed(pressed) }

    override fun onDraw(c: Canvas) {
        val cx = width / 2f; val cy = height / 2f
        val hw = minOf(cx - 5 * d, 47 * d); val hh = 28 * d
        if (pulse > 0f) { val g = 5 * d * pulse; fill.color = ACCENT; fill.alpha = (95 * pulse).toInt(); rect.set(cx - hw - g, cy - hh - g, cx + hw + g, cy + hh + g); c.drawRoundRect(rect, hh + g, hh + g, fill) }
        if (wave < 1f) {
            val g = 16 * d * wave
            line.color = ACCENT; line.alpha = (220 * (1f - wave)).toInt(); line.strokeWidth = (4f - 2.5f * wave) * d
            rect.set(cx - hw - g, cy - hh - g, cx + hw + g, cy + hh + g); c.drawRoundRect(rect, hh + g, hh + g, line)
        }
        val lit = on.coerceIn(0f, 1f)
        rect.set(cx - hw, cy - hh, cx + hw, cy + hh)
        fill.color = 0xC70E1A22.toInt(); c.drawRoundRect(rect, hh, hh, fill)
        if (on > 0f) {          // wypełnienie wyrasta z kropki nagrywania (na środku ikony) i do niej wraca
            val a = Math.toRadians(turn.toDouble()); val off = 7 * d * (1f - lit)
            val x = cx + off * sin(a).toFloat(); val y = cy - off * cos(a).toFloat(); val r0 = 12 * d
            val w = r0 + (hw - r0) * on; val h = r0 + (hh - r0) * on
            fill.color = ACCENT; if (mode != 0) fill.alpha = (255 * (lit * 3f).coerceAtMost(1f)).toInt()
            rect.set(x - w, y - h, x + w, y + h); c.drawRoundRect(rect, h, h, fill)
        }
        if (lit < 1f) { line.color = TXT; line.alpha = (255 * (1 - lit)).toInt(); line.strokeWidth = 3 * d; rect.set(cx - hw, cy - hh, cx + hw, cy + hh); rect.inset(1.5f * d, 1.5f * d); c.drawRoundRect(rect, hh, hh, line) }
        val col = mix(TXT, INK, lit)
        c.save(); c.rotate(turn, cx, cy)
        lab.color = col
        if (mode == 0 && recording) {
            time.color = col; fill.color = col
            val long = recText.length > 5
            if (turn == 0f) {
                time.textSize = (if (long) 16f else 20f) * d
                val tw = time.measureText(recText); val sq = 7 * d * pop; val tot = 14 * d + 6 * d + tw; val x0 = cx - tot / 2
                rect.set(x0 + 7 * d - sq, cy - 7 * d - sq, x0 + 7 * d + sq, cy - 7 * d + sq); c.drawRoundRect(rect, 4 * d, 4 * d, fill)
                c.drawText(recText, x0 + 20 * d + tw / 2, time.mid(cy - 7 * d), time)
                c.drawText("Zatrzymaj", cx, lab.mid(cy + 14 * d), lab)
            } else {
                time.textSize = (if (long) 13f else 18f) * d
                val sq = 7 * d * pop
                rect.set(cx - sq, cy - 24 * d - sq, cx + sq, cy - 24 * d + sq); c.drawRoundRect(rect, 4 * d, 4 * d, fill)
                c.drawText(recText, cx, time.mid(cy), time)
                lab.textSize = 10f * d; c.drawText("Zatrzymaj", cx, lab.mid(cy + 20 * d), lab); lab.textSize = 11f * d
            }
        } else {
            if (mode == 0) { fill.color = ACCENT; c.drawCircle(cx, cy - 7 * d, 12 * d * pop, fill) }
            else dr?.at(cx, cy - 8 * d, 11.5f * d * pop, col, c)
            // podpis nie dotyka krawędzi pigułki (poziomo miejsca jest tyle, ile ma ona wysokości)
            val room = (if (turn == 0f) 2 * hw - 20 * d else 2 * hh - 10 * d); val tw = lab.measureText(label)
            if (tw > room) lab.textSize *= room / tw
            c.drawText(label, cx, lab.mid(cy + 15 * d), lab); lab.textSize = 11f * d
        }
        c.restore()
        if (recording && mode != 0) {
            c.save(); c.rotate(turn, cx, cy)
            time.textSize = 13f * d; time.color = 0xFF1B0A0D.toInt()
            val w = time.measureText(recText) / 2 + 9 * d; val by = cy - (if (turn == 0f) 36 else 53) * d
            fill.color = TXT; rect.set(cx - w, by - 11 * d, cx + w, by + 11 * d); c.drawRoundRect(rect, 11 * d, 11 * d, fill)
            c.drawText(recText, cx, time.mid(by), time); c.restore()
        }
    }
}

/** Lista trybów pokazywana tylko w trakcie przeciągania: nazwy i przesuwające się podświetlenie. */
class ModeBar(ctx: Context) : View(ctx) {
    val labels = listOf("Nagrywanie", "Źródło", "Szum", "Galeria", "Ustawienia")
    var onSelect: ((Int) -> Unit)? = null
    var selected = 0
        set(v) {
            if (v == field) return
            val from = pos; field = v; anim?.cancel()
            anim = ValueAnimator.ofFloat(from, v.toFloat()).setDuration(260).apply { interpolator = DecelerateInterpolator(1.6f); addUpdateListener { pos = it.animatedValue as Float; invalidate() }; start() }
        }
    private var pos = 0f
    private var anim: ValueAnimator? = null
    private val d = resources.displayMetrics.density
    private val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 13f * d; typeface = Fonts.extra; textAlign = Paint.Align.CENTER }
    private val bg = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val x0 = FloatArray(6)

    private fun lay() {
        var pad = 24f * d; tp.textSize = 13f * d
        var w = labels.map { tp.measureText(it) }
        val room = width - 12 * d
        if (w.sum() + pad * 5 > room) pad = ((room - w.sum()) / 5).coerceAtLeast(12 * d)
        if (w.sum() + pad * 5 > room) { tp.textSize *= (room - pad * 5) / w.sum(); w = labels.map { tp.measureText(it) } }
        x0[0] = (width - w.sum() - pad * 5) / 2
        for (i in labels.indices) x0[i + 1] = x0[i] + w[i] + pad
    }

    override fun onDraw(c: Canvas) {
        lay()
        val i = floor(pos).toInt().coerceIn(0, 4); val j = (i + 1).coerceAtMost(4); val f = pos - i
        val l = x0[i] * (1 - f) + x0[j] * f; val r = x0[i + 1] * (1 - f) + x0[j + 1] * f
        val cy = height / 2f
        bg.color = ACCENT; rect.set(l, cy - 18 * d, r, cy + 18 * d); c.drawRoundRect(rect, 18 * d, 18 * d, bg)
        for (n in labels.indices) { tp.color = mix(TXT, INK, (1f - abs(n - pos)).coerceIn(0f, 1f)); c.drawText(labels[n], (x0[n] + x0[n + 1]) / 2, tp.mid(cy), tp) }
    }

    /** Dotknięcie nazwy (współrzędna w tym widoku). */
    fun tap(x: Float) { lay(); val i = labels.indices.firstOrNull { x >= x0[it] && x < x0[it + 1] } ?: return; onSelect?.invoke(i) }
}

/** Pionowa skala głośności z + i −; podziałka po stronie krawędzi ekranu. */
class VolumeScale(ctx: Context, private val right: Boolean) : View(ctx) {
    private val d = resources.displayMetrics.density
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND; setShadowLayer(3f * d, 0f, d, 0xB0000810.toInt()) }
    private val disc = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = GLASS }
    private val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = TXT; textSize = 16f * d; typeface = Fonts.extra; textAlign = if (right) Paint.Align.RIGHT else Paint.Align.LEFT; setShadowLayer(4f * d, 0f, d, 0xC0000810.toInt()) }
    var onSet: ((Int) -> Unit)? = null
    var onStep: ((Boolean) -> Unit)? = null
    var pct = 0
        set(v) {
            if (field == v) return
            field = v; anim?.cancel()
            anim = ValueAnimator.ofFloat(shown, v.toFloat()).setDuration(140).apply { addUpdateListener { shown = it.animatedValue as Float; invalidate() }; start() }
        }
    private var shown = 0f
    private var anim: ValueAnimator? = null
    private var grab = 0                        // 1 = +, 2 = −, 3 = skala
    private var last = -1
    private val top get() = 58f * d
    private val bot get() = height - 58f * d

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { parent?.requestDisallowInterceptTouchEvent(true); grab = if (e.y < 50 * d) 1 else if (e.y > height - 50 * d) 2 else 3; last = -1; if (grab == 3) drag(e.y) }
            MotionEvent.ACTION_MOVE -> if (grab == 3) drag(e.y)
            MotionEvent.ACTION_UP -> { if (grab == 1 && e.y < 60 * d) onStep?.invoke(true) else if (grab == 2 && e.y > height - 60 * d) onStep?.invoke(false); performClick() }
        }
        return true
    }
    override fun performClick(): Boolean { super.performClick(); return true }
    private fun drag(y: Float) {
        val v = (((bot - y) / (bot - top)).coerceIn(0f, 1f) * 20).roundToInt() * 5
        if (v != last) { if (last >= 0) { if (v % 25 == 0) Haptic.on() else Haptic.tick() }; last = v; onSet?.invoke(v) }
    }

    override fun onDraw(c: Canvas) {
        val ex = if (right) width.toFloat() - 2 * d else 2 * d; val s = if (right) -1f else 1f
        val bx = ex + s * 20 * d
        for (n in 0..1) {
            val y = if (n == 0) 22 * d else height - 22 * d
            c.drawCircle(bx, y, 22 * d, disc)
            p.color = TXT; p.strokeWidth = 2.4f * d
            c.drawLine(bx - 7 * d, y, bx + 7 * d, y, p); if (n == 0) c.drawLine(bx, y - 7 * d, bx, y + 7 * d, p)
        }
        val yv = bot - (bot - top) * shown / 100f
        for (i in 0..20) {
            val y = top + (bot - top) * i / 20f; val m = i % 5 == 0
            p.color = if (y >= yv - 1) ACCENT else TXT; p.alpha = if (m) 255 else 185; p.strokeWidth = (if (m) 2.2f else 1.5f) * d
            c.drawLine(ex, y, ex + s * (if (m) 14 else 9) * d, y, p)
        }
        c.drawText("${shown.roundToInt()}%", ex + s * 22 * d, tp.mid(yv), tp)
    }
}

/** Cieniowanie krawędzi obrazu pod napisami i przyciskami. [turn]: 0 pion, 1 przyciski po prawej, 2 po lewej. */
class Shade(ctx: Context, private val turn: Int) : View(ctx) {
    private val a = Paint(); private val b = Paint(); private val t = Paint()
    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        val near = intArrayOf(0xFF000000.toInt(), 0xCC000306.toInt(), 0x7A00050A, 0x00020A12); val np = floatArrayOf(0f, .05f, .14f, .27f)
        val far = intArrayOf(0xFF000000.toInt(), 0xB8000407.toInt(), 0x6B03090D, 0x0003090D); val fp = floatArrayOf(0f, .07f, .18f, .32f)
        val W = w.toFloat(); val H = h.toFloat()
        when (turn) {
            0 -> { a.shader = LinearGradient(0f, 0f, 0f, H, near, np, Shader.TileMode.CLAMP); b.shader = LinearGradient(0f, H, 0f, 0f, far, fp, Shader.TileMode.CLAMP) }
            1 -> { a.shader = LinearGradient(0f, 0f, W, 0f, near, floatArrayOf(0f, .03f, .08f, .2f), Shader.TileMode.CLAMP); b.shader = LinearGradient(W, 0f, 0f, 0f, far, fp, Shader.TileMode.CLAMP) }
            else -> { a.shader = LinearGradient(W, 0f, 0f, 0f, near, floatArrayOf(0f, .03f, .08f, .2f), Shader.TileMode.CLAMP); b.shader = LinearGradient(0f, 0f, W, 0f, far, fp, Shader.TileMode.CLAMP) }
        }
        t.shader = if (turn == 0) null else LinearGradient(0f, 0f, 0f, H * .27f, 0xA8020A12.toInt(), 0x00020A12, Shader.TileMode.CLAMP)
    }
    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        c.drawRect(0f, 0f, w, h, a); c.drawRect(0f, 0f, w, h, b); if (turn != 0) c.drawRect(0f, 0f, w, h * .27f, t)
    }
}
