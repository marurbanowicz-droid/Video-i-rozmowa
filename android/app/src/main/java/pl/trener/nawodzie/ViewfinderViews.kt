package pl.trener.nawodzie

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.view.MotionEvent
import android.view.View
import android.view.animation.OvershootInterpolator
import androidx.appcompat.widget.AppCompatImageButton
import androidx.appcompat.widget.AppCompatTextView
import androidx.core.content.ContextCompat
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sin

// Paleta NCS (wersja ciemna)
const val ACCENT = 0xFF94AE97.toInt()   // S 2020-G10Y szałwia – włączone / aktywne
const val ROSE = 0xFFD4707C.toInt()     // S 1050-R10B róż koralowy – nagrywanie, wyciszenie, uwaga
const val TERRA = 0xFFC4907A.toInt()    // S 2030-Y70R terakota – czas
const val BEIGE = 0xFFC9C2B8.toInt()    // S 2005-Y20R ciepła szarość
const val BG = 0xFF1C1A18.toInt()
const val PANEL = 0xFF24211E.toInt()
const val ZONE = 0xFF2E2A27.toInt()
const val TILE = 0xFF3B3632.toInt()
const val LINE = 0xFF5A534D.toInt()
const val TXT = 0xFFEDE8E1.toInt()
const val MUT = 0xFFA39B91.toInt()
const val INK = 0xFF1C1A18.toInt()
const val BRICK = 0xFFA2543F.toInt()    // odliczanie wpalane w nagranie

/** Płynna zmiana koloru tła (GradientDrawable). */
fun View.animBg(to: Int, ms: Long = 180) {
    val g = background as? GradientDrawable ?: return
    val from = (getTag(R.id.bg_color) as? Int) ?: to
    setTag(R.id.bg_color, to)
    if (from == to) { g.setColor(to); return }
    ValueAnimator.ofArgb(from, to).setDuration(ms).apply { addUpdateListener { g.setColor(it.animatedValue as Int) }; start() }
}

private fun View.pressScale(p: Boolean) {
    animate().scaleX(if (p) 0.88f else 1f).scaleY(if (p) 0.88f else 1f)
        .setDuration(if (p) 90 else 160).setInterpolator(if (p) null else OvershootInterpolator(3f)).start()
}

/** Okrągły przycisk z ikoną, który przy dotknięciu lekko się wciska. */
class RoundButton(ctx: Context) : AppCompatImageButton(ctx) {
    init {
        scaleType = android.widget.ImageView.ScaleType.CENTER
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(TILE) }
        setTag(R.id.bg_color, TILE)
    }
    override fun setPressed(pressed: Boolean) { if (pressed != isPressed) pressScale(pressed); super.setPressed(pressed) }
}

/** Tekst-przycisk z tym samym wciśnięciem. */
class PressText(ctx: Context) : AppCompatTextView(ctx) {
    override fun setPressed(pressed: Boolean) { if (pressed != isPressed) pressScale(pressed); super.setPressed(pressed) }
}

/**
 * Pokrętło zoomu: połowa koła, której środek leży za krawędzią obrazu (dół w pionie, prawa / lewa w poziomie).
 * Podziałka obraca się za palcem (skala logarytmiczna), przyciski ×0.6 / ×1 / ×3 / ×10 stoją w miejscu.
 * Napisy są obrócone tak, jak w ustawieniu pionowym – pokrętło nie zmienia ułożenia razem z telefonem.
 */
class HalfWheel(ctx: Context) : View(ctx) {
    var minZ = 1f; private set
    var maxZ = 1f; private set
    var zoom = 1f; private set
    var onZoom: ((Float) -> Unit)? = null
    /** 0 = dolna krawędź, 1 = prawa (napisy −90°), 2 = lewa (napisy +90°). */
    var edge = 0
        set(v) { field = v; invalidate() }

    private val d = resources.displayMetrics.density
    private val K = 0.75f   // radiany na jednostkę ln(zoomu)
    private val tickP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt(); strokeWidth = 1.6f * d; strokeCap = Paint.Cap.ROUND }
    private val majorP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt(); strokeWidth = 2.6f * d; strokeCap = Paint.Cap.ROUND }
    private val shadeP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x66000000; strokeWidth = 4.5f * d; strokeCap = Paint.Cap.ROUND }
    private val chipP = Paint(Paint.ANTI_ALIAS_FLAG)
    private val chipT = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 12f * d; textAlign = Paint.Align.CENTER; typeface = Typeface.DEFAULT_BOLD }
    private val valP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ACCENT }
    private val valT = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = INK; textSize = 14f * d; textAlign = Paint.Align.CENTER; typeface = Typeface.DEFAULT_BOLD }
    private val tri = Path()
    private val rect = RectF()
    private var ticks: List<Pair<Float, Boolean>> = emptyList()
    private val presetVals = listOf(0.6f, 1f, 3f, 10f)
    private val presetAng = floatArrayOf(-0.62f, -0.24f, 0.24f, 0.62f)
    private var presets: List<Float> = emptyList()

    fun setRange(min: Float, max: Float) {
        minZ = min; maxZ = maxOf(min, max)
        zoom = zoom.coerceIn(minZ, maxZ)
        ticks = buildTicks()
        presets = presetVals.filter { it >= minZ - 0.05f && it <= maxZ + 0.01f }.map { it.coerceAtLeast(minZ) }.distinct()
        invalidate()
    }

    fun setZoomValue(z: Float) { zoom = z.coerceIn(minZ, maxZ); invalidate() }

    private fun buildTicks(): List<Pair<Float, Boolean>> {
        val majors = listOf(0.5f, 0.6f, 1f, 2f, 3f, 5f, 10f, 20f, 30f, 50f, 100f)
        val out = ArrayList<Pair<Float, Boolean>>()
        var v = (minZ * 10).roundToInt() / 10f
        while (v <= maxZ + 1e-3f) {
            out.add(v to majors.any { abs(it - v) < 1e-3f })
            v += when { v < 2f -> 0.1f; v < 5f -> 0.25f; v < 10f -> 0.5f; v < 30f -> 1f; else -> 5f }
            v = (v * 100).roundToInt() / 100f
        }
        return out
    }

    // geometria: środek C za krawędzią, n – w stronę obrazu, t – „w prawo” układu pionowego
    private val short get() = minOf(width, height).toFloat()
    private val rad get() = 0.44f * short
    private val cX get() = when (edge) { 1 -> width + 0.53f * rad; 2 -> -0.53f * rad; else -> width / 2f }
    private val cY get() = when (edge) { 1, 2 -> height / 2f; else -> height + 0.53f * rad }
    private val nX get() = when (edge) { 1 -> -1f; 2 -> 1f; else -> 0f }
    private val nY get() = when (edge) { 1, 2 -> 0f; else -> -1f }
    private val tX get() = when (edge) { 1, 2 -> 0f; else -> 1f }
    private val tY get() = when (edge) { 1 -> -1f; 2 -> 1f; else -> 0f }
    private val textRot get() = when (edge) { 1 -> -90f; 2 -> 90f; else -> 0f }
    private fun px(phi: Float, r: Float) = cX + r * (cos(phi) * nX + sin(phi) * tX)
    private fun py(phi: Float, r: Float) = cY + r * (cos(phi) * nY + sin(phi) * tY)
    private fun phiOf(x: Float, y: Float): Float { val dx = x - cX; val dy = y - cY; return atan2(dx * tX + dy * tY, dx * nX + dy * nY) }

    private fun chipRect(i: Int, out: RectF) {
        val a = presetAng[i]; val r = rad - 34f * d
        val x = px(a, r); val y = py(a, r)
        val w = 42f * d; val h = 26f * d
        if (edge == 0) out.set(x - w / 2, y - h / 2, x + w / 2, y + h / 2) else out.set(x - h / 2, y - w / 2, x + h / 2, y + w / 2)
    }

    private var dragging = false
    private var lastPhi = 0f
    private var downChip = -1
    private var lastMajor = -1f

    private var lastFeel = 0L
    /**
     * Wibracja przy zmianie zoomu (pokrętło i szczypanie): lekkie tyknięcie co ok. 6 % zmiany
     * (0,1× przy ×1,5), mocniejsze przy przejściu przez ×0.6, ×1, ×3 i ×10 oraz na końcu zakresu.
     */
    fun feel(old: Float, new: Float) {
        if (old == new) return
        val lo = minOf(old, new); val hi = maxOf(old, new)
        if (presets.any { it in minZ..maxZ && it > lo && it <= hi } || (new <= minZ && old > minZ) || (new >= maxZ && old < maxZ)) { Haptic.on(); lastFeel = System.currentTimeMillis(); return }
        val step = ln(1.06f)
        if (floor(ln(old) / step) != floor(ln(new) / step)) {
            val now = System.currentTimeMillis()
            if (now - lastFeel >= 30) { Haptic.tick(); lastFeel = now }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downChip = -1
                for (i in presets.indices) { chipRect(i, rect); rect.inset(-6 * d, -6 * d); if (rect.contains(e.x, e.y)) { downChip = i; return true } }
                val dist = hypot(e.x - cX, e.y - cY)
                if (dist < rad - 58f * d || dist > rad + 40f * d) return false
                dragging = true; lastPhi = phiOf(e.x, e.y)
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging) return downChip >= 0
                val p = phiOf(e.x, e.y); val dp = p - lastPhi; lastPhi = p
                val nz = exp(ln(zoom) - dp / K).coerceIn(minZ, maxZ)
                if (nz != zoom) {
                    feel(zoom, nz)
                    zoom = nz
                    onZoom?.invoke(nz); invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (downChip >= 0) {
                    chipRect(downChip, rect); rect.inset(-10 * d, -10 * d)
                    if (rect.contains(e.x, e.y)) { zoom = presets[downChip].coerceIn(minZ, maxZ); Haptic.on(); onZoom?.invoke(zoom); invalidate() }
                }
                dragging = false; downChip = -1; return true
            }
            MotionEvent.ACTION_CANCEL -> { dragging = false; downChip = -1; return true }
        }
        return super.onTouchEvent(e)
    }

    private fun textAt(c: Canvas, s: String, x: Float, y: Float, p: Paint) {
        c.save(); c.rotate(textRot, x, y); c.drawText(s, x, y - (p.descent() + p.ascent()) / 2, p); c.restore()
    }

    override fun onDraw(c: Canvas) {
        if (width == 0 || maxZ <= minZ) return
        val r = rad; val lz = ln(zoom)
        for ((v, major) in ticks) {
            val phi = (ln(v) - lz) * K
            if (abs(phi) > 1.15f) continue
            val x1 = px(phi, r); val y1 = py(phi, r)
            if (x1 < 0 || y1 < 0 || x1 > width || y1 > height) continue
            val len = if (major) 13f * d else 7f * d
            val x2 = px(phi, r - len); val y2 = py(phi, r - len)
            val a = (1f - abs(phi) / 1.15f).coerceIn(0.25f, 1f)
            shadeP.alpha = (100 * a).toInt(); c.drawLine(x1, y1, x2, y2, shadeP)
            val p = if (major) majorP else tickP
            p.alpha = (255 * a).toInt(); c.drawLine(x1, y1, x2, y2, p)
        }
        // wskaźnik i aktualna wartość (nad łukiem)
        val ax = px(0f, r + 4 * d); val ay = py(0f, r + 4 * d)
        val bx = px(0f, r + 14 * d); val by = py(0f, r + 14 * d)
        val ox = tX * 6 * d; val oy = tY * 6 * d
        tri.reset(); tri.moveTo(ax, ay); tri.lineTo(bx + ox, by + oy); tri.lineTo(bx - ox, by - oy); tri.close()
        c.drawPath(tri, valP)
        val vx = px(0f, r + 32 * d); val vy = py(0f, r + 32 * d)
        val txt = if (zoom < 1f) String.format(Locale.US, "%.1f×", zoom).removePrefix("0") else String.format(Locale.US, "%.1f×", zoom)
        val w = valT.measureText(txt) + 18 * d; val h = 24f * d
        c.save(); c.rotate(textRot, vx, vy)
        rect.set(vx - w / 2, vy - h / 2, vx + w / 2, vy + h / 2); c.drawRoundRect(rect, h / 2, h / 2, valP)
        c.drawText(txt, vx, vy - (valT.descent() + valT.ascent()) / 2, valT)
        c.restore()
        // przyciski stałych przybliżeń
        for (i in presets.indices) {
            val v = presets[i]
            chipRect(i, rect)
            val on = abs(v - zoom) < 0.03f * v
            chipP.color = if (on) ACCENT else 0x8C000000.toInt()
            c.drawRoundRect(rect, 13 * d, 13 * d, chipP)
            chipT.color = if (on) INK else 0xFFFFFFFF.toInt()
            textAt(c, if (v < 1f) String.format(Locale.US, "×%.1f", v) else "×${v.roundToInt()}", rect.centerX(), rect.centerY(), chipT)
        }
    }
}

/**
 * Pasek trybów przy krawędzi ekranu: NAGRYWANIE, STABILIZACJA, NOTATKA, GALERIA, USTAWIENIA.
 * Napisy stoją jak w ustawieniu pionowym (poziomo obrócone o ±90°). Dotknięcie nazwy wybiera tryb.
 */
class ModeStrip(ctx: Context) : View(ctx) {
    val labels = listOf("NAGRYWANIE", "STABILIZACJA", "NOTATKA", "GALERIA", "USTAWIENIA")
    /** 0 = poziomo, 1 = pionowo od dołu do góry (napisy −90°), 2 = pionowo od góry do dołu (napisy +90°). */
    var axis = 0
        set(v) { field = v; invalidate() }
    var selected = 0
        set(v) {
            if (v == field) return
            val from = field; field = v
            anim?.cancel()
            anim = ValueAnimator.ofFloat(from.toFloat(), v.toFloat()).setDuration(220).apply { addUpdateListener { pos = it.animatedValue as Float; invalidate() }; start() }
        }
    var onSelect: ((Int) -> Unit)? = null
    private var pos = 0f
    private var anim: ValueAnimator? = null
    private val d = resources.displayMetrics.density
    private val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 11f * d; typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD); letterSpacing = 0.04f; textAlign = Paint.Align.CENTER }
    private val centers = FloatArray(5)

    private fun layoutCenters() {
        val len = (if (axis == 0) width else height).toFloat()
        val widths = labels.map { tp.measureText(it) }
        val gap = ((len - widths.sum()) / (labels.size + 1)).coerceAtLeast(8f * d)
        val total = widths.sum() + gap * (labels.size - 1)
        var s = (len - total) / 2
        for (i in labels.indices) { centers[i] = s + widths[i] / 2; s += widths[i] + gap }
        if (axis == 1) for (i in labels.indices) centers[i] = len - centers[i]   // od dołu
    }

    override fun onDraw(c: Canvas) {
        layoutCenters()
        for (i in labels.indices) {
            val k = (1f - abs(i - pos)).coerceIn(0f, 1f)
            tp.color = blend(MUT, ACCENT, k)
            val x = if (axis == 0) centers[i] else width / 2f
            val y = if (axis == 0) height / 2f else centers[i]
            c.save(); if (axis != 0) c.rotate(if (axis == 1) -90f else 90f, x, y)
            c.drawText(labels[i], x, y - (tp.descent() + tp.ascent()) / 2, tp)
            c.restore()
        }
    }

    private fun blend(a: Int, b: Int, k: Float): Int {
        fun ch(s: Int) = (((a shr s) and 255) * (1 - k) + ((b shr s) and 255) * k).toInt()
        return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) return true
        if (e.actionMasked == MotionEvent.ACTION_UP) {
            layoutCenters()
            val p = if (axis == 0) e.x else e.y
            val i = centers.indices.minByOrNull { abs(centers[it] - p) } ?: return true
            onSelect?.invoke(i)
        }
        return true
    }
}

/**
 * Główny przycisk – zmienia wygląd i działanie z trybem:
 * nagrywanie (czerwone koło / kwadrat), stabilizacja (szałwiowy, gdy włączona), notatka, galeria, ustawienia.
 */
class ShutterButton(ctx: Context) : View(ctx) {
    private val d = resources.displayMetrics.density
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = TXT; style = Paint.Style.STROKE; strokeWidth = 4f * d }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ROSE }
    private var p = 0f
    private var anim: ValueAnimator? = null
    private var swap = 1f
    private var swapAnim: ValueAnimator? = null
    private val icons = HashMap<Int, Drawable?>()

    var recording = false
        set(v) {
            if (field == v) return
            field = v
            anim?.cancel()
            anim = ValueAnimator.ofFloat(p, if (v) 1f else 0f).setDuration(240).apply { addUpdateListener { p = it.animatedValue as Float; invalidate() }; start() }
            pulseAnim?.cancel(); pulse = 0f
            if (v) pulseAnim = ValueAnimator.ofFloat(0f, 1f).setDuration(1100).apply {
                repeatCount = ValueAnimator.INFINITE; repeatMode = ValueAnimator.REVERSE
                addUpdateListener { pulse = it.animatedValue as Float; invalidate() }; start()
            }
            invalidate()
        }
    private var pulse = 0f
    private var pulseAnim: ValueAnimator? = null
    override fun onDetachedFromWindow() { pulseAnim?.cancel(); super.onDetachedFromWindow() }
    /** 0 nagrywanie, 1 stabilizacja, 2 notatka, 3 galeria, 4 ustawienia. */
    var mode = 0
        set(v) {
            if (field == v) return
            field = v
            swapAnim?.cancel()
            swapAnim = ValueAnimator.ofFloat(0.6f, 1f).setDuration(220).apply { interpolator = OvershootInterpolator(2f); addUpdateListener { swap = it.animatedValue as Float; invalidate() }; start() }
        }
    /** Stabilizacja włączona / notatka nagrywana. */
    var active = false
        set(v) { if (field != v) { field = v; invalidate() } }

    private fun icon(res: Int): Drawable? = icons.getOrPut(res) { ContextCompat.getDrawable(context, res)?.mutate() }

    override fun setPressed(pressed: Boolean) {
        if (pressed != isPressed) animate().scaleX(if (pressed) 0.9f else 1f).scaleY(if (pressed) 0.9f else 1f).setDuration(if (pressed) 90 else 180)
            .setInterpolator(if (pressed) null else OvershootInterpolator(3f)).start()
        super.setPressed(pressed)
    }

    override fun onDraw(c: Canvas) {
        val cx = width / 2f; val cy = height / 2f
        val r = minOf(width, height) / 2f - 3f * d
        val inner = (r - 7f * d) * swap
        if (mode == 0 || mode == 1) {
            // nagrywanie (z stabilizacją w trybie 1): czerwone koło → kwadrat stop, pulsujący czerwony pierścień
            if (recording) {
                ring.color = ROSE; ring.alpha = (255 * (0.45f + 0.55f * pulse)).toInt(); ring.strokeWidth = (3f + 3f * pulse) * d
            } else { ring.color = if (mode == 1) ACCENT else TXT; ring.strokeWidth = 4f * d }
            c.drawCircle(cx, cy, r, ring)
            ring.alpha = 255; ring.strokeWidth = 4f * d
            fill.color = ROSE
            val half = inner * (1f - 0.45f * p)
            val corner = half * (1f - 0.75f * p)
            c.drawRoundRect(RectF(cx - half, cy - half, cx + half, cy + half), corner, corner, fill)
            if (mode == 1) {
                val ic = icon(R.drawable.ic_stab) ?: return
                ic.setTint(0xFFFFFFFF.toInt())
                val s = (13f * d * swap * (1f - 0.3f * p)).toInt()
                ic.setBounds((cx - s).toInt(), (cy - s).toInt(), (cx + s).toInt(), (cy + s).toInt())
                ic.draw(c)
            }
            return
        }
        ring.color = TXT
        c.drawCircle(cx, cy, r, ring)
        fill.color = when (mode) { 2 -> if (active) ROSE else TILE; else -> TILE }
        c.drawCircle(cx, cy, inner, fill)
        val res = when (mode) { 1 -> R.drawable.ic_stab; 2 -> R.drawable.ic_note; 3 -> R.drawable.ic_gallery; else -> R.drawable.ic_settings }
        val ic = icon(res) ?: return
        ic.setTint(if (mode == 2 && active) INK else TXT)
        val s = (15f * d * swap).toInt()
        ic.setBounds((cx - s).toInt(), (cy - s).toInt(), (cx + s).toInt(), (cy + s).toInt())
        ic.draw(c)
    }
}
