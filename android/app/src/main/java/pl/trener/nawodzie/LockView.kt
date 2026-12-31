package pl.trener.nawodzie

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/**
 * Blokada ekranu zawodnika, niezależna od blokady telefonu. Po chwili bez dotykania ekran robi się czarny i nie reaguje na przypadkowe
 * dotknięcia (kieszeń, woda, neopren). Krótkie dotknięcie pokazuje na kilka sekund stan rozmowy i koło; obrót koła odblokowuje.
 */
class LockView(ctx: Context) : View(ctx) {
    private val d = resources.displayMetrics.density
    /** Koło obrócone – ekran odblokowany. */
    var onOpen: (() -> Unit)? = null
    /** true – ekran ma być czarny (najmniejsza jasność), false – ma pokazać koło. */
    var onDark: ((Boolean) -> Unit)? = null
    var dark = false; private set

    private var title = ""; private var link = ""; private var linkBad = false; private var micIcon = R.drawable.ic_mic; private var talking = true
    private var show = 0f; private var showA: ValueAnimator? = null        // 0 – sama czerń, 1 – widać koło
    private var back = 0f; private var backA: ValueAnimator? = null        // krycie czarnego tła przy blokowaniu i odblokowaniu
    private var turned = 0f; private var last = 0f; private var step = 0
    private val need get() = Prefs.athLockTurn                              // obrót potrzebny do odblokowania (stopnie, w dowolną stronę)
    private var grabbed = false; private var opening = false
    private var returnA: ValueAnimator? = null
    private var hint = -1f; private var hintA: ValueAnimator? = null       // poświata biegnąca od gałki – podpowiada ruch
    private var downAt = 0L; private var downX = 0f; private var downY = 0f; private var clean = false

    private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; fontFeatureSettings = "tnum" }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val box = RectF()
    private val icons = HashMap<Int, android.graphics.drawable.Drawable>()
    private var cx = 0f; private var cy = 0f; private var r = 0f
    private val darkR = Runnable { darken() }
    private val giveUpR = Runnable { springBack() }

    init { visibility = GONE; isClickable = true; contentDescription = "Ekran zablokowany. Dotknij, a potem zakręć kołem, aby odblokować" }

    /** Stan rozmowy pokazywany w środku koła. */
    fun state(title: String, talking: Boolean, link: String, linkBad: Boolean) {
        val icon = if (talking) R.drawable.ic_mic else R.drawable.ic_mic_off
        if (title == this.title && link == this.link && talking == this.talking && linkBad == this.linkBad) return
        this.title = title; this.talking = talking; this.link = link; this.linkBad = linkBad; micIcon = icon
        if (!dark && visibility == VISIBLE) invalidate()
    }

    /** Zablokuj: koło widać jeszcze przez [ms], potem ekran gaśnie. */
    fun lock(ms: Long) {
        opening = false; turned = 0f; step = 0; grabbed = false; dark = false; visibility = VISIBLE
        fadeBack(1f, 260); wake(ms)
    }

    /** Zasłoń ekran od razu, bez animacji (ekran przebudowany po obróceniu telefonu). */
    fun cover() { visibility = VISIBLE; back = 1f; show = 0f }

    /** Zdejmij blokadę bez obracania koła. */
    fun release() { removeCallbacks(darkR); removeCallbacks(giveUpR); stopHint(); showA?.cancel(); backA?.cancel(); show = 0f; back = 0f; dark = false; turned = 0f; grabbed = false; visibility = GONE }

    /** Pokaż koło na [ms]. */
    fun wake(ms: Long = 4000) {
        if (visibility != VISIBLE || opening) return
        if (dark) { dark = false; onDark?.invoke(false) }
        fadeShow(1f, 180); startHint(); arm(ms)
    }

    /** Natychmiast czarny ekran (telefon zgaszony bocznym klawiszem). */
    fun darkNow() {
        visibility = VISIBLE; opening = false; backA?.cancel(); back = 1f; showA?.cancel(); show = 0f; turned = 0f; step = 0; grabbed = false
        removeCallbacks(darkR); stopHint()
        if (!dark) { dark = true; onDark?.invoke(true) }
        invalidate()
    }

    private fun arm(ms: Long) { removeCallbacks(darkR); postDelayed(darkR, ms) }
    private fun darken() {
        if (grabbed || opening) { arm(1500); return }
        stopHint()
        fadeShow(0f, 420) { if (!dark && !opening && visibility == VISIBLE) { dark = true; turned = 0f; step = 0; onDark?.invoke(true) } }
    }

    private fun anim(from: Float, to: Float, ms: Long, set: (Float) -> Unit, end: (() -> Unit)? = null) = ValueAnimator.ofFloat(from, to).setDuration(ms).apply {
        interpolator = DecelerateInterpolator(); addUpdateListener { set(it.animatedValue as Float); invalidate() }
        if (end != null) addListener(object : android.animation.AnimatorListenerAdapter() {
            private var stop = false
            override fun onAnimationCancel(a: android.animation.Animator) { stop = true }
            override fun onAnimationEnd(a: android.animation.Animator) { if (!stop) end() }
        })
        start()
    }
    private fun fadeShow(to: Float, ms: Long, end: (() -> Unit)? = null) { showA?.cancel(); showA = anim(show, to, ms, { show = it }, end) }
    private fun fadeBack(to: Float, ms: Long, end: (() -> Unit)? = null) { backA?.cancel(); backA = anim(back, to, ms, { back = it }, end) }

    private fun startHint() {
        if (hintA != null) return
        hintA = ValueAnimator.ofFloat(0f, 1.5f).setDuration(2100).apply {
            interpolator = LinearInterpolator(); repeatCount = ValueAnimator.INFINITE
            addUpdateListener { hint = it.animatedValue as Float; if (!grabbed && turned == 0f) invalidate() }; start()
        }
    }
    private fun stopHint() { hintA?.cancel(); hintA = null; hint = -1f }

    override fun onDetachedFromWindow() {
        removeCallbacks(darkR); removeCallbacks(giveUpR); showA?.cancel(); backA?.cancel(); returnA?.cancel(); stopHint(); super.onDetachedFromWindow()
    }

    // ---------------- dotyk ----------------
    private fun angle(x: Float, y: Float) = Math.toDegrees(atan2((y - cy).toDouble(), (x - cx).toDouble())).toFloat()
    private fun norm(a: Float): Float { var v = a % 360f; if (v > 180f) v -= 360f; if (v < -180f) v += 360f; return v }
    private fun springBack() {
        grabbed = false; returnA?.cancel()
        returnA = anim(turned, 0f, 420, { turned = it }) { step = 0 }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (opening) return true
        if (dark) {
            // budzi tylko krótkie, pojedyncze dotknięcie – nie ocieranie ani przyciskanie w kieszeni
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downAt = e.eventTime; downX = e.x; downY = e.y; clean = true }
                MotionEvent.ACTION_POINTER_DOWN -> clean = false
                MotionEvent.ACTION_MOVE -> if (hypot(e.x - downX, e.y - downY) > 24 * d) clean = false
                MotionEvent.ACTION_UP -> if (clean && e.eventTime - downAt in 15..600) { Haptic.tick(); wake() }
            }
            return true
        }
        arm(4000)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val dist = hypot(e.x - cx, e.y - cy); val a = angle(e.x, e.y)
                if (dist in 0.5f * r..1.55f * r && abs(norm(a - (turned - 90f))) < 48f) { returnA?.cancel(); removeCallbacks(giveUpR); grabbed = true; last = a; stopHint(); invalidate() }
            }
            MotionEvent.ACTION_POINTER_DOWN -> if (grabbed) springBack()
            MotionEvent.ACTION_MOVE -> if (grabbed && hypot(e.x - cx, e.y - cy) > 0.3f * r) {
                val a = angle(e.x, e.y)
                turned = (turned + norm(a - last)).coerceIn(-need - 10f, need + 10f); last = a
                val s = (turned / 30f).toInt(); if (s != step) { step = s; Haptic.tick() }
                if (abs(turned) >= need) open() else invalidate()
            }
            // mokry ekran potrafi na moment zgubić palec – obrót czeka chwilę na ciąg dalszy
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (grabbed) { grabbed = false; removeCallbacks(giveUpR); postDelayed(giveUpR, 650) }
        }
        return true
    }

    private fun open() {
        opening = true; grabbed = false; removeCallbacks(darkR); removeCallbacks(giveUpR); stopHint(); Haptic.heavy()
        turned = if (turned < 0) -360f else 360f
        fadeShow(0f, 300); fadeBack(0f, 360) { visibility = GONE; opening = false; turned = 0f; step = 0 }
        onOpen?.invoke()
    }

    // ---------------- rysunek ----------------
    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        if (h >= w) { r = min(min(w * 0.34f, h * 0.22f), 150 * d); cx = w / 2f; cy = h * 0.57f }
        else { r = min(h * 0.33f, 150 * d); cx = w * 0.68f; cy = h * 0.5f }
    }

    private fun Paint.mid(y: Float) = y - (descent() + ascent()) / 2
    private fun line(c: Canvas, s: String, x: Float, y: Float, sp: Float, color: Int, heavy: Boolean, maxW: Float) {
        txt.typeface = if (heavy) Fonts.extra else Fonts.bold; txt.textSize = sp * resources.displayMetrics.scaledDensity
        val w = txt.measureText(s); if (w > maxW) txt.textSize = txt.textSize * maxW / w
        txt.color = color; txt.alpha = (255 * show).toInt(); c.drawText(s, x, txt.mid(y), txt)
    }
    private fun icon(c: Canvas, id: Int, x: Float, y: Float, half: Float, color: Int) {
        val dr = icons.getOrPut(id) { ContextCompat.getDrawable(context, id)!!.mutate() }
        dr.setBounds((x - half).toInt(), (y - half).toInt(), (x + half).toInt(), (y + half).toInt()); dr.setTint(color); dr.alpha = (255 * show).toInt(); dr.draw(c)
    }

    override fun onDraw(c: Canvas) {
        c.drawColor(Color.argb((255 * back).toInt().coerceIn(0, 255), 0, 0, 0))
        if (show <= 0.01f || r == 0f) return
        val wide = width > height; val left = if (wide) width * 0.26f else cx; val maxW = if (wide) width * 0.42f else width - 40 * d
        // zegar i połączenie
        val top = if (wide) cy - 46 * d else height * 0.15f
        line(c, SimpleDateFormat("H:mm", Locale.US).format(Date()), left, top, 56f, TXT, true, maxW)
        line(c, link, left, top + 48 * d, 14f, if (linkBad) ACCENT else MUT, false, maxW)
        line(c, "Zakręć kołem, aby odblokować", left, if (wide) top + 92 * d else cy + r + 64 * d, 15f, TXT, false, maxW)
        // koło
        val k = 0.92f + 0.08f * show; c.save(); c.scale(k, k, cx, cy)
        ring.color = SOFT; ring.alpha = (255 * show).toInt(); ring.strokeWidth = 30 * d; c.drawCircle(cx, cy, r, ring)
        ring.strokeWidth = 1.8f * d; ring.color = TXT
        for (i in 0 until 12) { val a = Math.toRadians(i * 30.0); val s = sin(a).toFloat(); val q = cos(a).toFloat(); ring.alpha = (70 * show).toInt(); c.drawLine(cx + q * (r - 5 * d), cy + s * (r - 5 * d), cx + q * (r + 5 * d), cy + s * (r + 5 * d), ring) }
        box.set(cx - r, cy - r, cx + r, cy + r)
        if (hint in 0f..1f && turned == 0f && !grabbed) {     // podpowiedź: łuk wybiegający od gałki
            ring.strokeWidth = 30 * d; ring.color = ACCENT; ring.alpha = (120 * show * (1f - hint)).toInt(); c.drawArc(box, -90f, 100f * hint, false, ring)
        }
        if (turned != 0f) { ring.strokeWidth = 30 * d; ring.color = ACCENT; ring.alpha = (255 * show).toInt(); c.drawArc(box, -90f, turned, false, ring) }
        val a = Math.toRadians((turned - 90f).toDouble()); val kx = cx + r * cos(a).toFloat(); val ky = cy + r * sin(a).toFloat()
        fill.color = ACCENT; fill.alpha = (255 * show).toInt(); c.drawCircle(kx, ky, (if (grabbed) 31f else 28f) * d, fill)
        icon(c, R.drawable.ic_lock, kx, ky, 13 * d, INK)
        c.restore()
        // stan mikrofonu
        icon(c, micIcon, cx, cy - 20 * d, 20 * d, if (talking) TXT else ACCENT)
        line(c, title, cx, cy + 22 * d, 18f, if (talking) TXT else ACCENT, true, r * 1.45f)
    }

    private companion object {
        const val SOFT = 0xFF1C2A33.toInt()
    }
}
