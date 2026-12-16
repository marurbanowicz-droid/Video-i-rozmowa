package pl.trener.nawodzie

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.view.PreviewView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.util.Locale
import kotlin.math.abs

/**
 * Ekran trenera (widok „I”): obraz z kamery możliwie największy, bez ucinania boków nagrania.
 * Pionowo: na górze kwadraty połączonych osób, pod obrazem rząd 5 przycisków (szum, wyciszenie, spust, ponton, źródło),
 * przy samej krawędzi nazwy trybów. Poziomo układ jest obróconym układem pionowym – przyciski są po tej stronie,
 * gdzie w pionie był dół ekranu, a nazwy trybów i pokrętło zoomu stoją jak w pionie.
 */
class CoachActivity : AppCompatActivity(), Engine.Ui {
    private lateinit var preview: PreviewView
    private lateinit var root: FrameLayout
    private lateinit var frameBox: FrameLayout
    private lateinit var wheel: HalfWheel
    private lateinit var info: LinearLayout
    private lateinit var lmBox: LinearLayout
    private lateinit var volCol: LinearLayout
    private lateinit var volPct: TextView
    private lateinit var athBox: LinearLayout
    private lateinit var athScroll: ViewGroup
    private lateinit var ctrlBox: LinearLayout
    private lateinit var modeStrip: ModeStrip
    private lateinit var shutter: ShutterButton
    private lateinit var noiseBtn: RoundButton
    private lateinit var micBtn: RoundButton
    private lateinit var pontonBtn: RoundButton
    private lateinit var srcBtn: RoundButton
    private lateinit var recPill: TextView
    private lateinit var notePill: TextView
    private lateinit var muteBanner: TextView
    private var rangeKey = ""
    /** 0 = pionowo, 1 = poziomo (przyciski po prawej), 2 = poziomo odwrócone (przyciski po lewej). */
    private var orient = 0
    private var listSig = ""
    private var builtAspect = ""
    private var mode = 0
    private var placedW = 0
    private var placedH = 0
    private val camCb: () -> Unit = { syncZoom(); refresh() }
    /** Obrót o 180° (poziomo w lewo ↔ w prawo) nie zmienia konfiguracji ekranu – wykrywamy go tutaj (film i układ). */
    private val displayListener = object : android.hardware.display.DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) { CamRec.setRotation(rot()); checkOrient() }
    }
    private val ticker = object : Runnable { override fun run() { updateRecTime(); mainHandler.postDelayed(this, 500) } }

    // ostatnia minuta (timer startu) – na obrazie, w prawym górnym rogu
    private lateinit var lmIdle: View
    private lateinit var lmText: TextView
    private lateinit var lmGap: View
    private lateinit var lmRow: LinearLayout
    private val lmTick = object : Runnable { override fun run() { updateLm(); mainHandler.postDelayed(this, if (lmText.visibility == View.VISIBLE) 40 else 300) } }

    private fun updateLm() {
        if (!::lmIdle.isInitialized) return
        val t = LastMinute.text(GpsClock.nowUtc())
        val on = t != null
        lmIdle.visibility = if (on) View.GONE else View.VISIBLE
        lmRow.visibility = if (on) View.VISIBLE else View.GONE
        // odliczanie jest wpalane w obraz (widać je też na podglądzie); osobne pole przy wyłączonym wpalaniu
        // oraz w poziomie z przyciskami po prawej, gdzie wpalone odliczanie leży pod rzędem przycisków
        val burned = Prefs.watermark && orient != 1
        lmText.visibility = if (on && !burned) View.VISIBLE else View.GONE
        lmGap.visibility = if (on && burned) View.VISIBLE else View.GONE
        val before = on && !t!!.startsWith("+")
        lmRow.getChildAt(0).visibility = if (before) View.VISIBLE else View.GONE
        lmRow.getChildAt(1).visibility = if (before) View.VISIBLE else View.GONE
        if (on && !burned) {
            lmText.text = t
            (lmText.background as? GradientDrawable)?.setColor(if (t!!.startsWith("+")) Stamp.GREEN else BRICK)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // pełny ekran jak w aparacie: paski systemu ukryte (wysuwają się po przeciągnięciu od krawędzi)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= 28) window.attributes = window.attributes.apply { layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES }
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        orient = orientNow()
        buildUi()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { moveTaskToBack(true); Notifier.toast("Sesja działa w tle. Zakończysz ją w ustawieniach lub w powiadomieniu.") }
        })
        CamRec.onChange = camCb
        askBatteryOnce()
    }

    override fun onDestroy() {
        if (CamRec.onChange === camCb) CamRec.onChange = null
        super.onDestroy()
    }

    override fun onStart() {
        super.onStart()
        if (builtAspect != Prefs.aspect || orient != orientNow()) { orient = orientNow(); buildUi(); rangeKey = "" }
        Engine.addUi(this)
        CamRec.setSurface(preview.surfaceProvider)
        CamRec.setRotation(rot())
        CamRec.setUiVisible(true)
        try { getSystemService(android.hardware.display.DisplayManager::class.java).registerDisplayListener(displayListener, mainHandler) } catch (_: Exception) {}
        mainHandler.post(ticker)
        GpsClock.start(this)
        mainHandler.post(lmTick)
        syncZoom(); refresh()
    }

    override fun onStop() {
        Engine.removeUi(this)
        try { getSystemService(android.hardware.display.DisplayManager::class.java).unregisterDisplayListener(displayListener) } catch (_: Exception) {}
        CamRec.setSurface(null)
        CamRec.setUiVisible(false)
        mainHandler.removeCallbacks(ticker)
        mainHandler.removeCallbacks(lmTick)
        if (CamRec.recording == null) GpsClock.stop()
        super.onStop()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        CamRec.setRotation(rot())
        checkOrient()
    }

    private fun checkOrient() {
        val o = orientNow()
        if (o != orient) {
            orient = o
            buildUi(); rangeKey = ""
            CamRec.setSurface(preview.surfaceProvider)
            syncZoom(); refresh()
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean = Controls.dispatch(event) || super.dispatchKeyEvent(event)

    @Suppress("DEPRECATION")
    private fun rot(): Int = windowManager.defaultDisplay.rotation
    private fun orientNow(): Int = when (rot()) { Surface.ROTATION_90 -> 1; Surface.ROTATION_270 -> 2; else -> 0 }

    // ---------------- elementy ----------------
    private fun round(icon: Int, desc: String, onClick: () -> Unit) = RoundButton(this).apply {
        setImageResource(icon); imageTintList = ColorStateList.valueOf(TXT); contentDescription = desc
        setOnClickListener { onClick() }
    }

    private fun RoundButton.state(bg: Int, fg: Int) { animBg(bg); imageTintList = ColorStateList.valueOf(fg) }

    private fun pill(sizeSp: Float, color: Int = Color.WHITE) = text("", sizeSp, color, bold = true).apply {
        background = roundBg(0xB81C1A18.toInt(), dp(14).toFloat()); setPadding(dp(10), dp(4), dp(10), dp(5)); maxLines = 1
    }

    /** Odwraca kolejność, gdy układ jest obrócony w lewo (poziomo: „lewa” strona pionu jest na dole ekranu). */
    private fun <T> ordered(list: List<T>): List<T> = if (orient == 1) list.reversed() else list

    @SuppressLint("ClickableViewAccessibility")
    private fun buildUi() {
        listSig = ""; builtAspect = Prefs.aspect; placedW = 0; placedH = 0
        root = FrameLayout(this).apply { setBackgroundColor(BG) }
        if (!::preview.isInitialized) preview = PreviewView(this).apply {
            scaleType = PreviewView.ScaleType.FIT_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE   // płynny obrót bez czarnej klatki
        } else (preview.parent as? ViewGroup)?.removeView(preview)
        val vertical = orient != 0   // paski boczne są pionowe

        // ---- obraz z nakładkami ----
        frameBox = FrameLayout(this).apply { clipChildren = true; setBackgroundColor(Color.BLACK) }
        frameBox.addView(preview, FrameLayout.LayoutParams(-1, -1))
        wheel = HalfWheel(this).apply {
            edge = orient
            onZoom = { z -> CamRec.setZoom(z) }
        }
        frameBox.addView(wheel, FrameLayout.LayoutParams(-1, -1))
        val scale = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(det: ScaleGestureDetector): Boolean { val z0 = wheel.zoom; applyZoom(z0 * det.scaleFactor); wheel.feel(z0, wheel.zoom); return true }
        })
        val swipe = SwipeTracker()
        preview.setOnTouchListener { _, e -> scale.onTouchEvent(e); if (!scale.isInProgress) swipe.feed(e); true }

        recPill = pill(13f).apply { visibility = View.GONE }
        notePill = pill(12f).apply { visibility = View.GONE }
        muteBanner = text("", 13f, INK, bold = true).apply {
            background = roundBg(ROSE, dp(14).toFloat()); setPadding(dp(14), dp(8), dp(14), dp(8)); visibility = View.GONE
            gravity = Gravity.CENTER
            setOnClickListener { if (Engine.allMute) Engine.setAllMute(false) else if (Engine.fullMute) Engine.toggleFullMute() else Engine.setSolo(null) }
        }
        info = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = if (vertical) Gravity.CENTER_HORIZONTAL else Gravity.START
            addView(recPill, LinearLayout.LayoutParams(-2, -2))
            addView(notePill, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(6) })
            addView(muteBanner, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(6) })
        }
        frameBox.addView(info, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or if (vertical) Gravity.CENTER_HORIZONTAL else Gravity.START).apply {
            topMargin = dp(10); leftMargin = dp(10)
        })

        // timer startu (ostatnia minuta)
        val mono = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        lmIdle = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = roundBg(0xB81C1A18.toInt(), dp(28).toFloat()); setPadding(dp(16), 0, dp(20), 0)
            minimumHeight = dp(56); isClickable = true
            contentDescription = "Timer startu: wciśnij na sygnał minuty do startu"
            addView(ImageView(context).apply { setImageResource(R.drawable.ic_timer); imageTintList = ColorStateList.valueOf(Color.WHITE) }, LinearLayout.LayoutParams(dp(26), dp(26)))
            addView(text("1:00", 24f, 0xFFE5B49F.toInt(), bold = true).apply { typeface = mono; setPadding(dp(10), 0, dp(10), 0) })
            addView(text("TIMER", 15f, Color.WHITE, bold = true))
            setOnClickListener { LastMinute.press(); Haptic.heavy(); updateLm() }
        }
        lmText = text("", 34f, Color.WHITE, bold = true).apply {
            typeface = mono; background = roundBg(BRICK, dp(10).toFloat()); setPadding(dp(14), dp(2), dp(14), dp(2)); visibility = View.GONE
        }
        lmGap = View(this).apply { visibility = View.GONE }
        fun lmBtn(t: String, desc: String, f: () -> Unit) = PressText(this).apply {
            text = t; setTextColor(Color.WHITE); textSize = 18f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
            contentDescription = desc; isClickable = true; setOnClickListener { f(); updateLm() }
        }
        lmRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; visibility = View.GONE
            background = roundBg(0xB81C1A18.toInt(), dp(30).toFloat()); setPadding(dp(5), dp(5), dp(5), dp(5))
            addView(lmBtn("0:30", "Sygnał 30 sekund do startu – wyrównaj odliczanie") { LastMinute.sync(30); Haptic.tick() }, LinearLayout.LayoutParams(dp(76), dp(52)))
            addView(lmBtn("0:15", "Sygnał 15 sekund do startu – wyrównaj odliczanie") { LastMinute.sync(15); Haptic.tick() }, LinearLayout.LayoutParams(dp(76), dp(52)))
            addView(lmBtn("×", "Wyłącz timer") { LastMinute.cancel(); Haptic.off() }, LinearLayout.LayoutParams(dp(56), dp(52)))
        }
        lmBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.END
            addView(lmIdle); addView(lmText)
            addView(lmGap, LinearLayout.LayoutParams(1, 1))
            addView(lmRow, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(6) })
        }
        frameBox.addView(lmBox, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END))
        // głośność rozmowy: + / − na obrazie (przyciski głośności telefonu mogą mieć inne funkcje)
        fun volBtn(t: String, up: Boolean) = PressText(this).apply {
            text = t; gravity = Gravity.CENTER; setTextColor(Color.WHITE); textSize = 24f; isClickable = true
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0x99000000.toInt()) }
            contentDescription = if (up) "Głośniej" else "Ciszej"
            setOnClickListener { if (up) Vol.up(this@CoachActivity) else Vol.down(this@CoachActivity); Haptic.tick(); volPct.text = "${Vol.pct(this@CoachActivity)}%" }
        }
        volPct = TextView(this).apply {
            gravity = Gravity.CENTER; setTextColor(Color.WHITE); textSize = 12f; typeface = Typeface.DEFAULT_BOLD
            setShadowLayer(4f, 0f, 0f, Color.BLACK); text = "${Vol.pct(this@CoachActivity)}%"
            setOnClickListener { volumeDialog() }
        }
        volCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            addView(volBtn("+", true), LinearLayout.LayoutParams(dp(46), dp(46)))
            addView(volPct, LinearLayout.LayoutParams(dp(52), -2).apply { topMargin = dp(4); bottomMargin = dp(4) })
            addView(volBtn("−", false), LinearLayout.LayoutParams(dp(46), dp(46)))
        }
        frameBox.addView(volCol, FrameLayout.LayoutParams(-2, -2, Gravity.END or Gravity.CENTER_VERTICAL))
        root.addView(frameBox, FrameLayout.LayoutParams(0, 0))

        // ---- połączone osoby: małe kwadraty ----
        athBox = LinearLayout(this).apply { orientation = if (vertical) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        athScroll = if (vertical) ScrollView(this).apply { isVerticalScrollBarEnabled = false; isFillViewport = true; addView(athBox, FrameLayout.LayoutParams(-1, -2)) }
                    else HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(athBox, FrameLayout.LayoutParams(-2, -1)) }
        root.addView(athScroll, FrameLayout.LayoutParams(0, 0))

        // ---- rząd przycisków ze spustem ----
        noiseBtn = round(R.drawable.ic_noise, "Redukcja szumu w rozmowie") { toggleNoise() }
        micBtn = round(R.drawable.ic_mic, "Wyciszenie mikrofonu (przytrzymaj: wycisz wszystko)") {
            if (Prefs.talkMode != "ptt") { val wasOn = Engine.micOn && !Engine.fullMute; Controls.run("mute_mic", true, true); if (wasOn) Haptic.off() else Haptic.on() }
        }
        micBtn.setOnTouchListener { v, e ->
            if (Prefs.talkMode != "ptt") return@setOnTouchListener false
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { Engine.setPtt(true); Notifier.beep("ptt"); Haptic.on(); v.isPressed = true }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { Engine.setPtt(false); Notifier.beep("ptt_off"); Haptic.tick(); v.isPressed = false }
            }
            true
        }
        micBtn.setOnLongClickListener { if (Prefs.talkMode != "ptt") { Engine.toggleFullMute(); Haptic.heavy(); true } else false }
        pontonBtn = round(R.drawable.ic_ponton, "Tryb ponton: wycisz wszystkich") { Engine.toggleAllMute() }
        srcBtn = round(R.drawable.ic_headset, "Źródło dźwięku: słuchawki / głośnik (przytrzymaj: głośność)") {
            Prefs.speaker = !Prefs.speaker; AudioRouter.apply(); Haptic.tick(); refresh()
            Notifier.toast(if (Prefs.speaker) "Dźwięk z głośnika" else "Dźwięk w słuchawkach (jeśli podłączone)")
        }
        srcBtn.setOnLongClickListener { volumeDialog(); true }
        shutter = ShutterButton(this).apply {
            isClickable = true; contentDescription = "Przycisk główny"
            setOnClickListener { shutterClick() }
            setOnLongClickListener { if (mode == 1 || mode == 0) { imageDialog(); true } else false }
        }
        ctrlBox = SwipeBox(this).apply {
            orientation = if (vertical) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
            val items: List<View> = ordered(listOf(noiseBtn, micBtn, shutter, pontonBtn, srcBtn))
            for (v in items) {
                val s = if (v === shutter) dp(76) else dp(52)
                addView(FrameLayout(context).apply { addView(v, FrameLayout.LayoutParams(s, s, Gravity.CENTER)) },
                    if (vertical) LinearLayout.LayoutParams(-1, 0, 1f) else LinearLayout.LayoutParams(0, -1, 1f))
            }
        }
        root.addView(ctrlBox, FrameLayout.LayoutParams(0, 0))

        // ---- nazwy trybów przy krawędzi ----
        modeStrip = ModeStrip(this).apply {
            axis = orient; selected = mode
            onSelect = { setMode(it) }
        }
        root.addView(modeStrip, FrameLayout.LayoutParams(0, 0))

        root.addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ -> if (r - l != placedW || b - t != placedH) { placedW = r - l; placedH = b - t; root.post { place() } } }
        setContentView(root)
        applyMode(false)
    }

    /** Rozmieszczenie: obraz w proporcjach nagrania (bez ucinania), paski po bokach. */
    private fun place() {
        val w = placedW; val h = placedH
        if (w == 0 || h == 0) return
        val cut = if (Build.VERSION.SDK_INT >= 28) root.rootWindowInsets?.displayCutout else null
        val ratio = if (Prefs.aspect == "16:9") 16f / 9f else 4f / 3f
        val athS = dp(50); val ctrlS = dp(88); val modeS = dp(28)
        fun set(v: View, x: Int, y: Int, vw: Int, vh: Int) {
            v.layoutParams = FrameLayout.LayoutParams(vw, vh).apply { leftMargin = x; topMargin = y }
        }
        val fw: Int; val fh: Int; val fx: Int; val fy: Int
        // jak w aparacie Samsunga: czarne pasy z osobami i nazwami trybów, rząd przycisków nasunięty na obraz
        val inset = dp(12)
        val over = ctrlS + inset   // ile brzegu obrazu zajmują przyciski
        if (orient == 0) {
            val top = athS + (if (Build.VERSION.SDK_INT >= 28) cut?.safeInsetTop ?: 0 else 0)
            val availH = h - top - modeS
            val pw = minOf(w.toFloat(), availH / ratio)
            fw = pw.toInt(); fh = (pw * ratio).toInt()
            fx = (w - fw) / 2; fy = top + (availH - fh) / 2
            set(athScroll, dp(8), top - athS, w - dp(16), athS)
            set(ctrlBox, 0, fy + fh - over, w, ctrlS)
            set(modeStrip, 0, fy + fh, w, modeS)
        } else {
            val cl = if (Build.VERSION.SDK_INT >= 28) cut?.safeInsetLeft ?: 0 else 0
            val cr = if (Build.VERSION.SDK_INT >= 28) cut?.safeInsetRight ?: 0 else 0
            val availW = w - athS - modeS - cl - cr
            val ph = minOf(h.toFloat(), availW / ratio)
            fh = ph.toInt(); fw = (ph * ratio).toInt()
            fy = (h - fh) / 2
            if (orient == 1) {
                set(athScroll, cl, dp(8), athS, h - dp(16))
                fx = cl + athS + (availW - fw) / 2
                set(ctrlBox, fx + fw - over, 0, ctrlS, h)
                set(modeStrip, fx + fw, 0, modeS, h)
            } else {
                fx = cl + modeS + (availW - fw) / 2
                set(modeStrip, fx - modeS, 0, modeS, h)
                set(ctrlBox, fx + inset, 0, ctrlS, h)
                set(athScroll, w - cr - athS, dp(8), athS, h - dp(16))
            }
        }
        set(frameBox, fx, fy, fw, fh)
        // timer pod wpalonym odliczaniem: margines 2% i wysokość odliczania 8,5% krótszego boku (jak w nagraniu)
        val short = minOf(fw, fh); val m = (short * 0.02f).toInt()
        lmBox.layoutParams = FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { topMargin = m; rightMargin = m + if (orient == 1) over else 0 }
        volCol.layoutParams = FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_VERTICAL or if (orient == 1) Gravity.START else Gravity.END)
            .apply { leftMargin = dp(10); rightMargin = dp(10) }
        // koło zoomu nad rzędem przycisków
        wheel.layoutParams = FrameLayout.LayoutParams(-1, -1).apply {
            when (orient) { 0 -> bottomMargin = over; 1 -> rightMargin = over; else -> leftMargin = over }
        }
        lmGap.layoutParams = LinearLayout.LayoutParams(1, (short * 0.085f).toInt())
        // REC i notatka nie nachodzą na wpalony czas GPS w lewym górnym rogu
        info.layoutParams = if (orient == 0) FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { topMargin = m + (short * 0.036f).toInt() + dp(8); leftMargin = m }
            else FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = m }
        root.requestLayout()
    }

    // ---------------- tryby ----------------
    private fun setMode(m: Int) {
        val nm = m.coerceIn(0, 4)
        if (nm == mode) return
        mode = nm; Haptic.tick(); applyMode(true)
    }

    private fun applyMode(anim: Boolean) {
        modeStrip.selected = mode
        shutter.mode = mode
        shutter.contentDescription = when (mode) {
            0 -> "Nagrywanie start / stop (przytrzymaj: obraz)"; 1 -> "Nagrywanie ze stabilizacją start / stop (przytrzymaj: szczegóły obrazu)"
            2 -> "Notatka głosowa start / stop"; 3 -> "Galeria – ostatnie nagranie"; else -> "Ustawienia"
        }
        if (anim) refresh()
    }

    /** Przesunięcie palcem po obrazie zmienia tryb (jak w aparacie); szczypanie nadal przybliża. */
    private inner class SwipeTracker {
        private var x0 = 0f; private var y0 = 0f; private var multi = false
        fun feed(e: MotionEvent) {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { x0 = e.x; y0 = e.y; multi = false }
                MotionEvent.ACTION_POINTER_DOWN -> multi = true
                MotionEvent.ACTION_UP -> if (!multi) step(e.x - x0, e.y - y0, dp(56))
            }
        }
    }

    /** dx, dy na ekranie → krok trybu (w układzie pionowym: przesunięcie w lewo = następny tryb). */
    private fun step(dx: Float, dy: Float, min: Int): Boolean {
        val main = when (orient) { 1 -> -dy; 2 -> dy; else -> dx }
        val cross = if (orient == 0) dy else dx
        if (abs(main) < min || abs(main) < 1.5f * abs(cross)) return false
        setMode(mode + if (main < 0) 1 else -1)
        return true
    }

    /** Rząd przycisków, który przechwytuje przesunięcie palca wzdłuż rzędu (zmiana trybu), a dotknięcia oddaje przyciskom. */
    private inner class SwipeBox(ctx: android.content.Context) : LinearLayout(ctx) {
        private val slop = ViewConfiguration.get(ctx).scaledTouchSlop * 2
        private var x0 = 0f; private var y0 = 0f
        override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { x0 = e.x; y0 = e.y }
                MotionEvent.ACTION_MOVE -> {
                    val main = if (orient == 0) e.x - x0 else e.y - y0
                    val cross = if (orient == 0) e.y - y0 else e.x - x0
                    if (abs(main) > slop && abs(main) > abs(cross)) return true
                }
            }
            return false
        }
        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { x0 = e.x; y0 = e.y }
                MotionEvent.ACTION_UP -> step(e.x - x0, e.y - y0, dp(36))
            }
            return true
        }
    }

    private fun shutterClick() {
        when (mode) {
            0 -> toggleRec()
            1 -> recordStab()
            2 -> { val was = VoiceNote.recording; VoiceNote.toggle(this); if (was) Haptic.off() else Haptic.on(); refresh() }
            3 -> openGallery()
            else -> openSettings()
        }
    }

    /** Poprzedni tryb stabilizacji, gdy nagranie ze stabilizacją (tryb STABILIZACJA) zmieniło go tylko na czas nagrania. */
    private var stabBefore: String? = null
    private var wasRec = false

    /** Spust w trybie STABILIZACJA: start nagrania ze stabilizacją (tryb z ustawień), stop kończy nagranie i przywraca poprzedni tryb. */
    private fun recordStab() {
        if (CamRec.recording != null) { toggleRec(); return }
        val cur = Prefs.stabMode
        val want = Prefs.stabOnMode
        if (cur == want) { toggleRec(); return }
        stabBefore = cur
        Prefs.sp.edit().putString("stab_mode", want).apply()
        CamRec.rebind(); refresh()
        mainHandler.postDelayed({
            if (CamRec.recording == null) toggleRec()
        }, 900)
    }

    private fun restoreStab() {
        val b = stabBefore ?: return
        stabBefore = null
        Prefs.sp.edit().putString("stab_mode", b).apply()
        CamRec.rebind()
    }

    // ---------------- zoom ----------------
    private fun applyZoom(z: Float) {
        val nz = z.coerceIn(wheel.minZ, wheel.maxZ)
        CamRec.setZoom(nz); wheel.setZoomValue(nz)
    }

    private fun syncZoom() {
        if (!::wheel.isInitialized) return
        val (mn, mx) = CamRec.zoomRange()
        val key = "$mn-$mx"
        if (key != rangeKey) { rangeKey = key; wheel.setRange(mn, mx) }
        wheel.setZoomValue(CamRec.zoomRatio())
    }

    // ---------------- szczegóły obrazu (przytrzymanie spustu) ----------------
    private fun imageDialog() {
        val box = column(16).apply { gravity = Gravity.START }
        fun head(t: String) = text(t, 13f, col(R.color.mut), bold = true)
        fun choice(opts: List<Pair<String, String>>, cur: String, set: (String) -> Unit): View {
            val g = android.widget.RadioGroup(this)
            opts.forEachIndexed { i, (k, label) ->
                g.addView(android.widget.RadioButton(this).apply { id = 1000 + i; text = label; setTextColor(col(R.color.txt)); textSize = 15f; isChecked = k == cur })
            }
            g.setOnCheckedChangeListener { _, id -> set(opts[id - 1000].first) }
            return g
        }
        val busy = CamRec.recording != null
        box.addView(head("STABILIZACJA" + if (busy) " (zmiana po zakończeniu nagrania)" else ""), lp())
        box.addView(choice(listOf("off" to "OIS – optyczna (obiektyw)", "eis" to "EIS – elektroniczna systemowa",
            "super" to "SUPER – jak Super Steady", "superh" to "SUPER+H – Super + poziomy horyzont"), Prefs.stabMode) { m ->
            if (CamRec.recording != null) { Notifier.toast("Zatrzymaj nagrywanie, aby zmienić stabilizację"); return@choice }
            Prefs.sp.edit().putString("stab_mode", m).apply()
            if (m != "off") Prefs.sp.edit().putString("stab_on_mode", m).apply()
            Haptic.tick(); CamRec.rebind(); mainHandler.postDelayed({ refresh() }, 800)
        }, lp())
        box.addView(head("JAKOŚĆ"), lp(top = dp(14)))
        box.addView(choice(listOf("HD" to "HD 720p", "FHD" to "Full HD 1080p", "UHD" to "4K"), Prefs.quality) { q ->
            if (CamRec.recording != null) { Notifier.toast("Zatrzymaj nagrywanie, aby zmienić jakość"); return@choice }
            Prefs.sp.edit().putString("quality", q).apply(); Haptic.tick(); CamRec.resetFps(); CamRec.rebind(); refresh()
        }, lp())
        box.addView(head("KLATKI NA SEKUNDĘ"), lp(top = dp(14)))
        box.addView(choice(listOf("0" to "Auto") + CamRec.fpsChoices().map { "$it" to "$it" }, "${Prefs.fps}") { f ->
            if (CamRec.recording != null) { Notifier.toast("Zatrzymaj nagrywanie, aby zmienić liczbę klatek"); return@choice }
            Prefs.sp.edit().putString("fps", f).apply(); Haptic.tick(); CamRec.resetFps(); CamRec.rebind(); refresh()
        }, lp())
        box.addView(text("Wybór zależy od jakości: lista pokazuje tylko to, co aparat obsługuje przy tej rozdzielczości. 8K: " +
            "aplikacje mogą nagrywać najwyżej 4K.", 12f, col(R.color.mut)), lp(top = dp(4)))
        if (CamRec.evSupported()) {
            box.addView(head("JASNOŚĆ"), lp(top = dp(14)))
            val ev = text(CamRec.evLabel(), 16f, bold = true).apply { gravity = Gravity.CENTER }
            box.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                addView(button("−") { CamRec.nudgeEv(-1); Haptic.tick(); mainHandler.postDelayed({ ev.text = CamRec.evLabel() }, 150) }, LinearLayout.LayoutParams(dp(64), -2))
                addView(ev.apply { setOnClickListener { CamRec.nudgeEv(0); Haptic.off(); mainHandler.postDelayed({ ev.text = CamRec.evLabel() }, 150) } }, LinearLayout.LayoutParams(0, -2, 1f))
                addView(button("+") { CamRec.nudgeEv(1); Haptic.tick(); mainHandler.postDelayed({ ev.text = CamRec.evLabel() }, 150) }, LinearLayout.LayoutParams(dp(64), -2))
            }, lp())
            box.addView(text("Dotknij wartości, aby wyzerować.", 12f, col(R.color.mut)), lp(top = dp(4)))
        }
        MaterialAlertDialogBuilder(this).setTitle("Obraz").setView(ScrollView(this).apply { addView(box) }).setPositiveButton("Zamknij", null).show()
    }

    private fun toggleNoise() {
        val on = !Prefs.coachNoise
        Prefs.sp.edit().putBoolean("coach_noise", on).apply()
        Engine.onSettingChanged("coach_noise")
        if (on) Haptic.on() else Haptic.off()
        Notifier.toast(if (on) "Redukcja szumów w rozmowie włączona (nagranie bez zmian)" else "Redukcja szumów wyłączona")
        refresh()
    }

    private fun updateNote() {
        val rec = VoiceNote.recording
        notePill.visibility = if (rec || VoiceNote.processing) View.VISIBLE else View.GONE
        if (rec) { val s = (System.currentTimeMillis() - VoiceNote.startedAt) / 1000; notePill.text = String.format(Locale.US, "●  NOTATKA %d:%02d", s / 60, s % 60) }
        else if (VoiceNote.processing) notePill.text = "Zapis notatki…"
        notePill.setTextColor(if (rec) ROSE else Color.WHITE)
        shutter.active = when (mode) { 1 -> CamRec.recording != null; 2 -> rec; else -> false }
    }

    private fun updateRecTime() {
        if (!::recPill.isInitialized) return
        updateNote()
        val r = CamRec.recording != null
        if (wasRec && !r) restoreStab()
        wasRec = r
        recPill.visibility = if (r || CamRec.muxing) View.VISIBLE else View.GONE
        if (r) {
            val s = (System.currentTimeMillis() - CamRec.recStartedAt) / 1000
            val t = if (s >= 3600) String.format(Locale.US, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60) else String.format(Locale.US, "%02d:%02d", s / 60, s % 60)
            val sp = android.text.SpannableString("●  $t")
            sp.setSpan(android.text.style.ForegroundColorSpan(if (s % 2 == 0L) ROSE else 0x66D4707C), 0, 1, 0)
            recPill.text = sp
        } else if (CamRec.muxing) recPill.text = "Zapis…"
    }

    override fun onEngineChanged() {
        if (!Engine.active) { finish(); return }
        refresh()
    }

    private val isHost get() = Engine.role == Engine.Role.COACH
    private fun roomName() = if (isHost) Prefs.currentRoom().name else Engine.athRoomName.ifEmpty { "Pokój" }
    private fun roomCode() = if (isHost) Prefs.currentRoom().code else Engine.athCode

    private fun initials(n: String): String {
        val parts = n.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        return when {
            parts.size >= 2 -> "${parts[0][0]}${parts[1][0]}"
            parts.isNotEmpty() -> parts[0].take(2)
            else -> "?"
        }.uppercase(Locale.getDefault())
    }

    private fun square(): PressText = PressText(this).apply {
        gravity = Gravity.CENTER; typeface = Typeface.DEFAULT_BOLD; textSize = 12f; isClickable = true
        setTextColor(TXT)
    }

    private fun refresh() {
        if (!::shutter.isInitialized) return
        val all = Engine.athletesView
        // przyciski
        noiseBtn.state(if (Prefs.coachNoise) ACCENT else TILE, if (Prefs.coachNoise) INK else TXT)
        val ptt = Prefs.talkMode == "ptt"
        val talking = if (ptt) Engine.pttActive else Engine.micOn
        micBtn.setImageResource(if (talking && !Engine.fullMute) R.drawable.ic_mic else R.drawable.ic_mic_off)
        when {
            Engine.fullMute -> micBtn.state(ROSE, INK)
            ptt -> micBtn.state(if (Engine.pttActive) ACCENT else TILE, if (Engine.pttActive) INK else TXT)
            !Engine.micOn -> micBtn.state(ROSE, INK)
            else -> micBtn.state(TILE, TXT)
        }
        pontonBtn.state(if (Engine.allMute) ROSE else TILE, if (Engine.allMute) INK else TXT)
        srcBtn.setImageResource(if (Engine.fullMute) R.drawable.ic_volume_off else if (Prefs.speaker) R.drawable.ic_volume_up else R.drawable.ic_headset)
        shutter.recording = CamRec.recording != null
        volPct.text = "${Vol.pct(this)}%"
        shutter.mode = mode
        val soloName = Engine.soloCid?.let { id -> all.firstOrNull { it.cid == id }?.name }
        muteBanner.visibility = if (Engine.fullMute || soloName != null) View.VISIBLE else View.GONE
        muteBanner.text = if (Engine.allMute) "PONTON – wyciszono wszystkich · dotknij, aby przywrócić" else if (Engine.fullMute) "Wyciszono wszystko · dotknij, aby przywrócić" else "Mówisz tylko do: $soloName · dotknij, aby wrócić"
        updateRecTime()
        // kwadraty osób – przebudowa tylko przy zmianie (odświeżanie co 2 s gubiłoby dotknięcia)
        val sig = roomCode() + "#" + Engine.soloCid + "#" + Engine.signalOpen + "#" + all.joinToString("|") { "${it.cid}:${it.name}:${it.status}:${it.muted}:${it.sendOn}" }
        if (sig == listSig) return
        listSig = sig
        athBox.removeAllViews()
        val vertical = orient != 0
        val size = dp(38)
        val items = ArrayList<View>()
        // pokój: liczba połączonych (dotknij – panel pokoju)
        val on = all.count { it.status == "online" }
        items.add(square().apply {
            text = "$on"; compoundDrawablePadding = 0; includeFontPadding = false
            setCompoundDrawables(null, ContextCompat.getDrawable(context, R.drawable.ic_group)?.mutate()?.apply { setBounds(0, 0, dp(18), dp(18)) }, null, null)
            textSize = 11f; setPadding(0, dp(2), 0, dp(2))
            compoundDrawableTintList = ColorStateList.valueOf(if (Engine.signalOpen) TXT else TERRA)
            background = roundBg(ZONE, dp(8).toFloat())
            contentDescription = "Pokój ${roomName()}: połączonych $on z ${all.size}"
            setOnClickListener { roomPanel() }
        })
        for (a in all) {
            val solo = Engine.soloCid == a.cid
            val off = a.status != "online"
            val warn = a.muted || !a.sendOn
            items.add(FrameLayout(this).apply {
                addView(square().apply {
                    text = initials(a.name)
                    background = GradientDrawable().apply {
                        cornerRadius = dp(8).toFloat()
                        if (off) { setColor(Color.TRANSPARENT); setStroke(dp(1), LINE, dp(4).toFloat(), dp(3).toFloat()) } else setColor(if (solo) ACCENT else TILE)
                    }
                    setTextColor(if (off) MUT else if (solo) INK else TXT)
                    contentDescription = "${a.name}${if (off) " – brak połączenia" else ""}: dotknij, aby wyciszyć; przytrzymaj, aby mówić tylko do tej osoby"
                    setOnClickListener { val m = a.muted; Engine.toggleAthleteMute(a.cid); if (m) Haptic.on() else Haptic.off() }
                    setOnLongClickListener { Engine.setSolo(if (solo) null else a.cid); Haptic.heavy(); true }
                }, FrameLayout.LayoutParams(-1, -1))
                if (warn) addView(View(context).apply { background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(ROSE); setStroke(dp(2), BG) } },
                    FrameLayout.LayoutParams(dp(12), dp(12), Gravity.BOTTOM or Gravity.END))
            })
        }
        items.add(square().apply {
            setCompoundDrawablesWithIntrinsicBounds(0, R.drawable.ic_plus, 0, 0); setPadding(0, dp(8), 0, 0)
            compoundDrawableTintList = ColorStateList.valueOf(TXT)
            background = GradientDrawable().apply { cornerRadius = dp(8).toFloat(); setStroke(dp(1), LINE) }
            contentDescription = "Zaproś zawodnika"
            setOnClickListener { inviteDialog() }
        })
        for (v in ordered(items)) athBox.addView(v, LinearLayout.LayoutParams(size, size).apply { if (vertical) { topMargin = dp(3); bottomMargin = dp(3) } else { marginStart = dp(3); marginEnd = dp(3) } })
    }

    private fun toggleRec() {
        if (CamRec.recording != null) { CamRec.stopRec(); restoreStab() } else CamRec.startRec(this)
        SessionService.refresh(this)
        refresh()
    }

    private fun openGallery() {
        val u = CamRec.lastUri
        try {
            if (u != null) startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(u, "video/mp4").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            else startActivity(Intent(Intent.ACTION_VIEW, MediaStore.Video.Media.EXTERNAL_CONTENT_URI))
        } catch (_: Exception) { Notifier.toast("Nagrania są w Galerii: Filmy/TrenerNaWodzie") }
    }

    /** Głośność rozmowy i wzmocnienie mikrofonu (przytrzymaj przycisk głośnika). */
    private fun volumeDialog() {
        val vol = text(Vol.label(this), 16f, bold = true).apply { gravity = Gravity.CENTER }
        val mic = text(Vol.micLabel(), 16f, bold = true).apply { gravity = Gravity.CENTER }
        fun row(lbl: TextView, minus: () -> Unit, plus: () -> Unit, update: () -> String) = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(button("−") { minus(); lbl.text = update() }, LinearLayout.LayoutParams(dp(64), -2))
            addView(lbl, LinearLayout.LayoutParams(0, -2, 1f))
            addView(button("+") { plus(); lbl.text = update() }, LinearLayout.LayoutParams(dp(64), -2))
        }
        val box = column(16).apply {
            addView(text("Słyszę zawodników", 13f, col(R.color.mut)), lp())
            addView(row(vol, { Vol.down(this@CoachActivity) }, { Vol.up(this@CoachActivity) }) { Vol.label(this@CoachActivity) }, lp(top = dp(4)))
            addView(text("Zawodnicy słyszą mnie (nagranie bez zmian)", 13f, col(R.color.mut)), lp(top = dp(16)))
            addView(row(mic, { Vol.micDown() }, { Vol.micUp() }) { Vol.micLabel() }, lp(top = dp(4)))
        }
        MaterialAlertDialogBuilder(this).setTitle("Głośność").setView(box).setPositiveButton("OK", null).show()
    }

    // ---------------- panel zarządzania pokojem ----------------
    private fun roomPanel() {
        val r = Room(roomCode(), roomName())
        var dialogRef: androidx.appcompat.app.AlertDialog? = null
        val head = text("", 13f, col(R.color.mut))
        val listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val box = column(16).apply {
            gravity = Gravity.START
            addView(head, lp())
            addView(button("Kto kogo słyszy…") { hearDialog() }.apply { minHeight = dp(44); setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14f) }, lp(top = dp(8)))
            addView(button(if (Engine.allMute) "Tryb ponton: przywróć dźwięk wszystkim" else "Tryb ponton: wycisz wszystkich") { Engine.toggleAllMute(); dialogRef?.dismiss() }
                .apply { minHeight = dp(44); setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14f) }, lp(top = dp(8)))
            if (isHost) addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(button("Zadzwoń…") { callDialog() }.apply { minHeight = dp(44); setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14f) }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(4) })
                addView(button("Pokoje…") { roomsDialog() }.apply { minHeight = dp(44); setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14f) }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(4) })
            }, lp(top = dp(8)))
            addView(listBox, lp(top = dp(8)))
        }
        class Row(val info: TextView, val send: ImageButton, val recv: ImageButton, val solo: TextView)
        val rows = HashMap<String, Row>()
        var builtFor = ""

        fun toggleBtn(icon: Int, onClick: () -> Unit) = ImageButton(this).apply {
            setImageResource(icon); background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(col(R.color.card)) }
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(42)); setOnClickListener { onClick() }
        }
        fun slider(value: Float, onSet: (Float) -> Unit): View {
            val pct = text("${Math.round(value * 100)}%", 12f, col(R.color.mut)).apply { minWidth = dp(44); gravity = Gravity.END }
            val sb = android.widget.SeekBar(this).apply {
                max = 20; progress = Math.round(value * 10)
                setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(s: android.widget.SeekBar, p: Int, fromUser: Boolean) { pct.text = "${p * 10}%"; if (fromUser) onSet(p / 10f) }
                    override fun onStartTrackingTouch(s: android.widget.SeekBar) {}
                    override fun onStopTrackingTouch(s: android.widget.SeekBar) {}
                })
            }
            return LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                addView(sb, LinearLayout.LayoutParams(0, -2, 1f)); addView(pct)
            }
        }
        fun build(all: List<Engine.AthleteView>) {
            listBox.removeAllViews(); rows.clear()
            if (all.isEmpty()) listBox.addView(text(if (isHost) "Nikt nie jest połączony. Zaproś zawodników albo zadzwoń do osób, które już tu były." else "Nikogo jeszcze nie ma na liście od trenera głównego.", 14f, col(R.color.mut)), lp(top = dp(8)))
            for (a in all) {
                val name = text(a.name, 16f, bold = true)
                val info = text("", 12f, col(R.color.mut))
                val send = toggleBtn(R.drawable.ic_mic) { Engine.setAthleteSend(a.cid, !(Engine.athletesView.firstOrNull { it.cid == a.cid }?.sendOn ?: true)) }
                val recv = toggleBtn(R.drawable.ic_volume_up) { Engine.toggleAthleteMute(a.cid) }
                val solo = text("Mów tylko do tej osoby", 13f, bold = true).apply {
                    gravity = Gravity.CENTER; setPadding(dp(10), dp(8), dp(10), dp(8))
                    setOnClickListener { Engine.setSolo(if (Engine.soloCid == a.cid) null else a.cid) }
                }
                fun line(btn: View, label: String, sl: View) = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                    addView(btn); addView(text(label, 12f, col(R.color.mut)).apply { minWidth = dp(64); setPadding(dp(8), 0, 0, 0) })
                    addView(sl, LinearLayout.LayoutParams(0, -2, 1f))
                }
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL; background = roundBg(col(R.color.card2), dp(14).toFloat()); setPadding(dp(12), dp(10), dp(12), dp(10))
                    addView(name); addView(info)
                    addView(line(send, "Nadaję", slider(a.sendVol) { v -> Engine.setAthleteSendVol(a.cid, v) }), lp(top = dp(6)))
                    addView(line(recv, "Odbieram", slider(a.recvVol) { v -> Engine.setAthleteRecvVol(a.cid, v) }), lp(top = dp(4)))
                    addView(solo, lp(top = dp(6)))
                    if (a.app) addView(text("⚙ Ustawienia zawodnika…", 13f, bold = true).apply {
                        gravity = Gravity.CENTER; setPadding(dp(10), dp(8), dp(10), dp(8)); background = roundBg(col(R.color.card), dp(12).toFloat())
                        setOnClickListener { athleteSettings(a.cid) }
                    }, lp(top = dp(6)))
                }
                listBox.addView(card, lp(top = dp(8)))
                rows[a.cid] = Row(info, send, recv, solo)
            }
        }
        fun update() {
            val all = Engine.athletesView
            val on = all.count { it.status == "online" }
            head.text = "Kod ${roomCode()} · połączonych $on z ${all.size} · dane ${fmtBytes(Engine.bytesSent + Engine.bytesRecv)}" +
                if (!Engine.signalOpen) " · łączenie z serwerem…" else ""
            val key = all.joinToString("|") { it.cid + it.name + it.app }
            if (key != builtFor) { builtFor = key; build(all) }
            for (a in all) {
                val row = rows[a.cid] ?: continue
                val st = when (a.status) { "online" -> "połączony"; "offline" -> "brak połączenia – ponawianie"; else -> "łączenie…" }
                val q = if (a.status == "online" && a.rttMs >= 0) " · opóźnienie ${a.rttMs} ms" + (if (a.lossPct >= 0) ", straty ${a.lossPct}%" else "") else ""
                val bat = if (a.battery >= 0) " · bateria ${a.battery}%" else ""
                row.info.text = st + q + bat + (if (a.app) "" else " · strona") + (if (a.diag.isNotEmpty()) "\n" + a.diag else "")
                row.info.setTextColor(if (a.status == "online" && (a.lossPct > 8 || a.rttMs > 600 || a.battery in 0..15)) ACCENT else col(R.color.mut))
                row.send.setImageResource(if (a.sendOn) R.drawable.ic_mic else R.drawable.ic_mic_off)
                row.send.imageTintList = ColorStateList.valueOf(if (a.sendOn) Color.WHITE else 0xFFFF453A.toInt())
                row.recv.setImageResource(if (a.muted) R.drawable.ic_volume_off else R.drawable.ic_volume_up)
                row.recv.imageTintList = ColorStateList.valueOf(if (a.muted) 0xFFFF453A.toInt() else Color.WHITE)
                val solo = Engine.soloCid == a.cid
                row.solo.text = if (solo) "Mówisz tylko do tej osoby – dotknij, aby wrócić do wszystkich" else "Mów tylko do tej osoby"
                row.solo.background = roundBg(if (solo) ACCENT else col(R.color.card), dp(12).toFloat())
                row.solo.setTextColor(if (solo) Color.BLACK else col(R.color.txt))
            }
        }
        val ui = Engine.Ui { update() }
        val dlg = MaterialAlertDialogBuilder(this).setTitle(r.name)
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Zamknij", null).create()
        dlg.setOnShowListener { Engine.addUi(ui) }
        dlg.setOnDismissListener { Engine.removeUi(ui) }
        dialogRef = dlg
        dlg.show()
    }

    // ---------------- kto kogo słyszy ----------------
    private class Person(val id: String, val label: String, val coach: Boolean)

    private fun hearDialog() {
        val ps = ArrayList<Person>()
        ps.add(Person(Engine.HOST, if (isHost) "Ty" else "Trener główny", true))
        if (!isHost) ps.add(Person(Prefs.cid, "Ty", true))
        Engine.athletesView.forEach { ps.add(Person(it.cid, it.name, it.coach)) }
        val cross = if (isHost) Prefs.crosstalk else Engine.athCross
        val box = column(16).apply { gravity = Gravity.START }
        box.addView(text("Włącz u każdej osoby tych, których ma słyszeć. Zmiana działa od razu.", 12f, col(R.color.mut)), lp())
        if (!cross) box.addView(text("Zawodnicy nie słyszą się nawzajem (wyłączone w ustawieniach) – tych par tu nie ma.", 12f, col(R.color.mut)), lp(top = dp(4)))
        for (l in ps) {
            val rows = ps.filter { it.id != l.id && (cross || l.coach || it.coach) }
            if (rows.isEmpty()) continue
            box.addView(text("${l.label} słyszy:", 15f, bold = true), lp(top = dp(16)))
            for (s in rows) {
                val sw = androidx.appcompat.widget.SwitchCompat(this).apply {
                    text = s.label; setTextColor(col(R.color.txt)); textSize = 14f
                    isChecked = Engine.hears(l.id, s.id)
                    setOnCheckedChangeListener { _, on -> Engine.setHears(l.id, s.id, on) }
                }
                box.addView(sw, lp(top = dp(4)))
            }
        }
        MaterialAlertDialogBuilder(this).setTitle("Kto kogo słyszy").setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Zamknij", null).show()
    }

    // ---------------- zdalne ustawienia zawodnika ----------------
    private val GAINS = listOf("1", "2", "3", "4", "6", "8")
    private val MICS = listOf("0.5", "0.75", "1", "1.5", "2", "3", "4")
    private val ACT_NAMES = mapOf("none" to "Nic", "volume" to "Zwykła głośność", "mute_all" to "Wycisz wszystko", "mute_mic" to "Wycisz mikrofon",
        "ptt" to "Push-to-talk", "record" to "Nagrywanie", "note" to "Notatka głosowa", "mute_everyone" to "Ponton: wycisz wszystkich")

    /** Okno sterowania ustawieniami aplikacji wybranego zawodnika (zmiany działają od razu u niego). */
    private fun athleteSettings(cid: String) {
        val v = Engine.athletesView.firstOrNull { it.cid == cid } ?: return
        val st = HashMap(v.cfg)
        val known = v.cfg.isNotEmpty()
        fun put(k: String, x: String) { st[k] = x; Engine.setAthleteSetting(cid, k, x) }
        val box = column(16).apply { gravity = Gravity.START }
        if (!known) box.addView(text("Aplikacja zawodnika jeszcze nie zgłosiła swoich ustawień – pokazane są wartości domyślne.", 12f, col(R.color.mut)), lp())
        fun sw(label: String, key: String, def: Boolean) {
            val c = androidx.appcompat.widget.SwitchCompat(this).apply {
                text = label; setTextColor(col(R.color.txt)); textSize = 15f
                isChecked = (st[key] ?: def.toString()) == "true"
                setOnCheckedChangeListener { _, on -> put(key, on.toString()) }
            }
            box.addView(c, lp(top = dp(10)))
        }
        fun seek(label: String, max: Int, start: Int, fmt: (Int) -> String, done: (Int) -> Unit) {
            val t = text(label + ": " + fmt(start), 13f, col(R.color.mut))
            val sb = android.widget.SeekBar(this).apply {
                this.max = max; progress = start.coerceIn(0, max)
                setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(s: android.widget.SeekBar, p: Int, u: Boolean) { t.text = label + ": " + fmt(p) }
                    override fun onStartTrackingTouch(s: android.widget.SeekBar) {}
                    override fun onStopTrackingTouch(s: android.widget.SeekBar) { done(s.progress) }
                })
            }
            box.addView(t, lp(top = dp(12))); box.addView(sb, lp())
        }
        fun choice(label: String, key: String, values: List<String>, names: (String) -> String, def: String) {
            val b = button("") {}
            fun show() { b.text = label + ": " + names(st[key] ?: def) }
            b.setOnClickListener {
                val i = values.indexOf(st[key] ?: def)
                put(key, values[(i + 1) % values.size]); show()
            }
            show(); box.addView(b, lp(top = dp(8)))
        }
        val web = !v.app && !v.coach
        if (web) box.addView(text("Zawodnik używa strony (iPhone) – można zdalnie sterować mikrofonem, wyciszeniem i głośnością rozmowy. Pozostałe ustawienia dostępne są tylko w aplikacji.", 12f, col(R.color.mut)), lp())
        if (!web) sw("Dźwięk z głośnika (wyłączone = słuchawki)", "speaker", false)
        sw("Mikrofon wyciszony", "mute", false)
        sw("Wyciszone wszystko (mikrofon i dźwięk)", "full_mute", false)
        seek("Głośność rozmowy", 10, (st["voice_pct"]?.toIntOrNull() ?: 80) / 10, { "${it * 10}%" }) { put("voice_pct", (it * 10).toString()) }
        if (web) { MaterialAlertDialogBuilder(this).setTitle(v.name).setView(ScrollView(this).apply { addView(box) }).setPositiveButton("Zamknij", null).show(); return }
        seek("Wzmocnienie odbieranego głosu", GAINS.size - 1, GAINS.indexOf(st["gain"] ?: "3").coerceAtLeast(0), { GAINS[it] + "×" }) { put("gain", GAINS[it]) }
        seek("Wzmocnienie mikrofonu", MICS.size - 1, MICS.indexOf(st["mic_gain"] ?: "1").coerceAtLeast(0), { MICS[it] + "×" }) { put("mic_gain", MICS[it]) }
        choice("Tryb rozmowy", "talk_mode", listOf("open", "ptt"), { if (it == "ptt") "naciśnij, aby mówić" else "ciągła" }, "open")
        val acts = if (v.coach) listOf("volume", "mute_all", "mute_mic", "ptt", "record", "note", "mute_everyone") else listOf("volume", "mute_all", "mute_mic", "ptt")
        choice("Przycisk głośności +", "vol_up", acts, { ACT_NAMES[it] ?: it }, if (v.coach) "mute_all" else "volume")
        choice("Przycisk głośności −", "vol_down", acts, { ACT_NAMES[it] ?: it }, if (v.coach) "record" else "volume")
        choice("Środkowy przycisk słuchawek", "headset_action", acts.drop(1), { ACT_NAMES[it] ?: it }, "mute_all")
        if (!v.coach) {
            sw("Redukcja szumów", "ath_noise", true)
            sw("Filtr niskich tonów (wiatr)", "ath_wind", true)
        }
        MaterialAlertDialogBuilder(this).setTitle(v.name).setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Zamknij", null).show()
    }

    private fun ago(t: Long): String {
        val m = (System.currentTimeMillis() - t) / 60000
        return when { m < 60 -> "${maxOf(1, m)} min temu"; m < 48 * 60 -> "${m / 60} godz. temu"; else -> "${m / 1440} dni temu" }
    }

    /** Lista osób, które były wcześniej w tym pokoju – wybierz, do kogo zadzwonić. */
    private fun callDialog() {
        val r = Prefs.currentRoom()
        val online = Engine.athletesView.filter { it.status == "online" }.map { it.cid }.toSet()
        val list = Prefs.history(r.code).filter { it.cid !in online }
        if (list.isEmpty()) { Notifier.toast("Wszyscy z tego pokoju są już połączeni"); return }
        val labels = list.map { it.name + " · " + ago(it.last) + if (!it.app) " · strona (nie odbierze)" else "" }.toTypedArray()
        val checked = list.map { it.app }.toBooleanArray()
        MaterialAlertDialogBuilder(this).setTitle("Zadzwoń – ${r.name}")
            .setMultiChoiceItems(labels, checked) { _, i, c -> checked[i] = c }
            .setPositiveButton("Zadzwoń") { _, _ ->
                val sel = list.filterIndexed { i, _ -> checked[i] }
                if (sel.isEmpty()) Notifier.toast("Nikogo nie wybrano") else Engine.ring(sel)
            }
            .setNeutralButton("Usuń zaznaczone z listy") { _, _ ->
                list.filterIndexed { i, _ -> checked[i] }.forEach { Prefs.removeHistory(r.code, it.cid) }; listSig = ""; refresh()
            }
            .setNegativeButton("Anuluj", null).show()
    }

    private fun confirmEnd() {
        val rec = CamRec.recording != null
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setMessage(if (rec) "Zakończyć sesję? Trwające nagranie zostanie zapisane, a wszyscy zostaną rozłączeni." else "Zakończyć sesję i rozłączyć wszystkich?")
            .setPositiveButton("Zakończ") { _, _ -> SessionService.endSession(this); finish() }
            .setNegativeButton("Anuluj", null).show()
    }

    private fun openSettings() = startActivity(Intent(this, SettingsActivity::class.java).putExtra("coach", true))

    // ---------------- zaproszenie ----------------
    private fun inviteDialog() {
        val r = Room(roomCode(), roomName())
        val link = inviteLink(r.code)
        val box = column(16).apply {
            addView(ImageView(context).apply { setImageBitmap(qrBitmap(link, 600)); adjustViewBounds = true }, LinearLayout.LayoutParams(dp(260), dp(260)))
            addView(text("Kod pokoju: ${r.code}", 20f, bold = true).apply { gravity = Gravity.CENTER }, lp(top = dp(10)))
            addView(text(link, 12f, col(R.color.mut)).apply { gravity = Gravity.CENTER; setTextIsSelectable(true) }, lp(top = dp(6)))
            addView(text("iPhone: otwiera stronę. Android z aplikacją: na stronie „Otwórz w aplikacji” albo wpisz kod w aplikacji.", 12f, col(R.color.mut)).apply { gravity = Gravity.CENTER }, lp(top = dp(8)))
        }
        MaterialAlertDialogBuilder(this).setTitle("Zaproś do: ${r.name}").setView(box)
            .setPositiveButton("Udostępnij") { _, _ ->
                startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_TEXT, "Dołącz do łączności treningowej (${r.name}): $link"), "Udostępnij link"))
            }
            .setNeutralButton("Kopiuj") { _, _ ->
                getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("link", link)); Notifier.toast("Skopiowano link")
            }
            .setNegativeButton("Zamknij", null).show()
    }

    // ---------------- pokoje ----------------
    private fun confirmDrop(then: () -> Unit) {
        if (Engine.athletesView.none { it.status == "online" }) { then(); return }
        MaterialAlertDialogBuilder(this).setMessage("Zawodnicy zostaną rozłączeni. Kontynuować?")
            .setPositiveButton("Tak") { _, _ -> then() }.setNegativeButton("Anuluj", null).show()
    }

    private fun input(title: String, value: String, code: Boolean, ok: (String) -> Unit) {
        val e = EditText(this).apply {
            setText(value); setSelection(value.length); setTextColor(col(R.color.txt))
            if (code) { inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS; filters = arrayOf(InputFilter.AllCaps(), InputFilter.LengthFilter(8)) }
        }
        val wrap = FrameLayout(this).apply { setPadding(dp(20), dp(8), dp(20), 0); addView(e) }
        MaterialAlertDialogBuilder(this).setTitle(title).setView(wrap)
            .setPositiveButton("OK") { _, _ -> ok(e.text.toString()) }.setNegativeButton("Anuluj", null).show()
    }

    private fun roomsDialog() {
        val r = Prefs.currentRoom()
        val items = arrayOf("Zmień nazwę pokoju", "Przełącz na inny pokój", "Nowy pokój", "Zmień kod pokoju", "Usuń ten pokój")
        MaterialAlertDialogBuilder(this).setTitle("${r.name} (${r.code})").setItems(items) { _, which ->
            when (which) {
                0 -> input("Nazwa pokoju", r.name, false) { v ->
                    val rs = Prefs.loadRooms(); rs.first { it.code == r.code }.name = v.trim().take(40).ifEmpty { "Pokój" }
                    Prefs.saveRooms(rs); Engine.roomRenamed(); SessionService.refresh(this)
                }
                1 -> {
                    val rs = Prefs.loadRooms()
                    MaterialAlertDialogBuilder(this).setTitle("Wybierz pokój")
                        .setSingleChoiceItems(rs.map { "${it.name} (${it.code})" }.toTypedArray(), rs.indexOfFirst { it.code == r.code }) { d, i ->
                            d.dismiss(); if (rs[i].code != r.code) confirmDrop { Engine.switchRoom(rs[i].code) }
                        }.show()
                }
                2 -> input("Nazwa nowego pokoju", "Nowy pokój", false) { v ->
                    confirmDrop {
                        val rs = Prefs.loadRooms(); var c: String
                        do c = Prefs.genCode(4) while (rs.any { it.code == c })
                        rs.add(Room(c, v.trim().take(40).ifEmpty { "Pokój" })); Prefs.saveRooms(rs)
                        Engine.switchRoom(c); Notifier.toast("Utworzono pokój $c")
                    }
                }
                3 -> input("Nowy kod (4–8 znaków). Stary link przestanie działać.", r.code, true) { v ->
                    val c = Prefs.sanitizeCode(v)
                    val rs = Prefs.loadRooms()
                    when {
                        c == r.code -> {}
                        c.length < 4 -> Notifier.toast("Kod musi mieć co najmniej 4 znaki")
                        rs.any { it.code == c && it.code != r.code } -> Notifier.toast("Taki pokój już istnieje")
                        else -> confirmDrop { rs.first { it.code == r.code }.code = c; Prefs.saveRooms(rs); Prefs.moveHistory(r.code, c); Engine.switchRoom(c) }
                    }
                }
                4 -> {
                    val rs = Prefs.loadRooms()
                    if (rs.size < 2) Notifier.toast("To jedyny pokój – najpierw utwórz inny")
                    else MaterialAlertDialogBuilder(this).setMessage("Usunąć pokój „${r.name}” (${r.code})?")
                        .setPositiveButton("Usuń") { _, _ -> confirmDrop { val left = rs.filter { it.code != r.code }; Prefs.saveRooms(left); Prefs.dropHistory(r.code); Engine.switchRoom(left[0].code) } }
                        .setNegativeButton("Anuluj", null).show()
                }
            }
        }.show()
    }
}
