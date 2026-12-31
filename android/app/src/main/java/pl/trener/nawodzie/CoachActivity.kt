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
import android.view.GestureDetector
import android.view.animation.OvershootInterpolator
import androidx.activity.result.contract.ActivityResultContracts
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
 * Ekran trenera (makieta J7): obraz bez ucinania boków nagrania, na nim taśma zoomu i rząd przycisków przy krawędzi:
 * spust i po dwa przyciski wybrane w ustawieniach ([DockItem]). Przeciągnięcie palcem zmienia tryb spustu (jedno przeciągnięcie – jeden tryb),
 * lista trybów wysuwa się tylko na ten czas. Osoby i głośność są zwinięte do pigułek.
 * Poziomo cały rząd jest obrócony – leży po tej stronie, gdzie w pionie był dół ekranu; ikony i podpisy stoją prosto.
 */
class CoachActivity : AppCompatActivity(), Engine.Ui {
    private lateinit var preview: PreviewView
    private lateinit var root: FrameLayout
    private lateinit var frameBox: FrameLayout
    private lateinit var shade: Shade
    private lateinit var followView: FollowView
    private lateinit var deck: Deck
    private lateinit var tape: ZoomTape
    private lateinit var dock: LinearLayout
    private lateinit var strip: FrameLayout
    private lateinit var modeBar: ModeBar
    private lateinit var shutter: ShutterPill
    private lateinit var noteBtn: TileButton
    private lateinit var micBtn: TileButton
    private lateinit var pontonBtn: TileButton
    private lateinit var stabBtn: TileButton
    private lateinit var noiseBtn: TileButton
    private lateinit var sourceBtn: TileButton
    private lateinit var brand: LinearLayout
    private lateinit var brandName: TextView
    private lateinit var brandSub: TextView
    private lateinit var pills: LinearLayout
    private lateinit var peoplePill: TextView
    private lateinit var volPill: TextView
    private lateinit var volScale: VolumeScale
    private lateinit var athBox: LinearLayout
    private lateinit var athScroll: ViewGroup
    private lateinit var info: LinearLayout
    private lateinit var savePill: TextView
    private lateinit var muteBanner: TextView
    private lateinit var warnPill: TextView
    private val warnHide = Runnable { showWarn(null) }
    private var peopleOpen = false
    private var volOpen = false
    private var rangeKey = ""
    /** 0 = pionowo, 1 = poziomo (przyciski po prawej), 2 = poziomo odwrócone (przyciski po lewej). */
    private var orient = 0
    private var listSig = ""
    private var builtAspect = ""
    private var builtAccent = 0
    private var builtDock = emptyList<String>()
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

    // timer startu: 1, 2 albo 3 minuty, dwa przyciski wyrównania najbliższe bieżącemu czasowi
    private lateinit var lmBox: FrameLayout
    private lateinit var lmIdle: LinearLayout
    private lateinit var lmRow: LinearLayout
    private lateinit var lmText: TextView
    private lateinit var lmA: TextView
    private lateinit var lmB: TextView
    private var lmState = -1            // 0 bezczynny, 1 odliczanie, 2 ostatnie 10 s, 3 po starcie
    private var lmLen = 0
    private val lmTick = object : Runnable { override fun run() { updateLm(); mainHandler.postDelayed(this, if (lmState > 0) 40 else 300) } }

    private fun updateLm() {
        if (!::lmIdle.isInitialized) return
        val now = GpsClock.nowUtc()
        val t = LastMinute.text(now)
        val left = LastMinute.left(now)
        val st = when { t == null -> 0; t.startsWith("+") -> 3; left <= 10.0 -> 2; else -> 1 }
        if (st != lmState) {
            val first = lmState == -1
            if (!first && (st == 0) != (lmState == 0)) swap(if (st == 0) lmRow else lmIdle, if (st == 0) lmIdle else lmRow)
            else if (first) { lmIdle.visibility = if (st == 0) View.VISIBLE else View.GONE; lmRow.visibility = if (st == 0) View.GONE else View.VISIBLE }
            lmText.animBg(when (st) { 2 -> ACCENT; 3 -> SAGE; else -> GLASS }, 200)
            lmText.setTextColor(when (st) { 2 -> INK; 3 -> 0xFF0B140C.toInt(); else -> TXT })
            val sync = if (st == 1 || st == 2) View.VISIBLE else View.GONE
            lmA.visibility = sync; lmB.visibility = sync
            lmState = st
        }
        if (t == null) return
        if (t.length != lmLen) {        // stała szerokość – cyfry nie przesuwają pigułki
            lmLen = t.length
            lmText.layoutParams = lmText.layoutParams.apply { width = (lmText.paint.measureText(t.replace(Regex("[0-9]"), "0")) + dp(34)).toInt() }
        }
        lmText.text = t
        if (st == 1 || st == 2) {
            val (a, b) = LastMinute.pair(left)
            fun f(s: Int) = "${s / 60}:%02d".format(Locale.US, s % 60)
            if (lmA.tag != a) { lmA.tag = a; lmA.text = f(a); lmA.contentDescription = "Sygnał ${f(a)} do startu – wyrównaj odliczanie" }
            if (lmB.tag != b) { lmB.tag = b; lmB.text = f(b); lmB.contentDescription = "Sygnał ${f(b)} do startu – wyrównaj odliczanie" }
        }
    }

    /** Płynna podmiana dwóch widoków w tym samym miejscu. */
    private fun swap(out: View, inn: View) {
        out.animate().alpha(0f).scaleX(0.8f).scaleY(0.8f).setDuration(140).withEndAction { out.visibility = View.GONE }.start()
        inn.alpha = 0f; inn.scaleX = 0.8f; inn.scaleY = 0.8f; inn.visibility = View.VISIBLE
        inn.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(260).setInterpolator(OvershootInterpolator(1.4f)).withEndAction(null).start()
    }

    // wybór folderu w Obsidianie (systemowe okno)
    private val pickTree = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { u -> if (u != null) { NoteStore.setTree(this, u); Notifier.toast("Folder Obsidiana: ${NoteStore.treeLabel()}") } }

    override fun onCreate(savedInstanceState: Bundle?) {
        applyAccent()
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
            override fun handleOnBackPressed() { if (stabMenu != null) { closeStabMenu(); return }; moveTaskToBack(true); Notifier.toast("Sesja działa w tle. Zakończysz ją w ustawieniach lub w powiadomieniu.") }
        })
        CamRec.onChange = camCb; CamRec.onFollow = followCb
        askBatteryOnce()
        if (Prefs.filmWind != Wind.NONE) FilmSound.fetch()
    }

    override fun onDestroy() {
        if (CamRec.onChange === camCb) CamRec.onChange = null
        if (CamRec.onFollow === followCb) CamRec.onFollow = null
        super.onDestroy()
    }

    override fun onStart() {
        super.onStart()
        if (builtAspect != Prefs.aspect || builtAccent != ACCENT || builtDock != Prefs.dock || orient != orientNow()) { orient = orientNow(); buildUi(); rangeKey = "" }
        Engine.addUi(this)
        CamRec.setSurface(preview.surfaceProvider)
        CamRec.setRotation(rot())
        CamRec.setUiVisible(true)
        try { getSystemService(android.hardware.display.DisplayManager::class.java).registerDisplayListener(displayListener, mainHandler) } catch (_: Exception) {}
        mainHandler.post(ticker)
        GpsClock.start(this)
        mainHandler.post(lmTick)
        NoteStore.asker = { askNote(it) }
        Budget.onWarn = { showWarn(it) }
        syncZoom(); refresh()
    }

    override fun onStop() {
        NoteStore.asker = null; Budget.onWarn = null
        cardNote?.let { closeCard(true) }      // ekran znika: zapis tego, co zaznaczone
        closeStabMenu()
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
    private fun label(t: String, sp: Float, face: Typeface = Fonts.extra, color: Int = TXT) = PressText(this).apply {
        text = t; textSize = sp; typeface = face; setTextColor(color); gravity = Gravity.CENTER; includeFontPadding = false; maxLines = 1
        fontFeatureSettings = "tnum"
    }

    private fun glass(v: TextView, icon: Int, vertical: Boolean) = v.apply {
        background = roundBg(GLASS, dp(22).toFloat())
        val dr = ContextCompat.getDrawable(context, icon)?.mutate()?.apply { setBounds(0, 0, dp(20), dp(20)); setTint(TXT) }
        if (vertical) { setCompoundDrawables(null, dr, null, null); setPadding(0, dp(12), 0, dp(10)); compoundDrawablePadding = dp(5) }
        else { setCompoundDrawables(dr, null, null, null); setPadding(dp(12), 0, dp(14), 0); compoundDrawablePadding = dp(2) }
    }

    /** Odwraca kolejność, gdy układ jest obrócony w lewo (poziomo: „lewa” strona pionu jest na dole ekranu). */
    private fun <T> ordered(list: List<T>): List<T> = if (orient == 1) list.reversed() else list

    private val deckH get() = dp(122 + 16 + 58 + 22)
    private val dockTop get() = dp(122 + 16)

    @SuppressLint("ClickableViewAccessibility")
    private fun buildUi() {
        listSig = ""; builtAspect = Prefs.aspect; builtDock = Prefs.dock; builtAccent = ACCENT; placedW = 0; placedH = 0
        peopleOpen = false; volOpen = false; lmState = -1; lmLen = 0
        mainHandler.removeCallbacks(stripHide); stripOn = false; stabMenu = null; bannerOn = false
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK); clipChildren = false }
        if (!::preview.isInitialized) preview = PreviewView(this).apply {
            scaleType = PreviewView.ScaleType.FIT_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE   // płynny obrót bez czarnej klatki
        } else (preview.parent as? ViewGroup)?.removeView(preview)
        val vertical = orient != 0
        val turn = when (orient) { 1 -> 90f; 2 -> -90f; else -> 0f }

        // ---- obraz ----
        frameBox = FrameLayout(this).apply { clipChildren = true; setBackgroundColor(Color.BLACK) }
        frameBox.addView(preview, FrameLayout.LayoutParams(-1, -1))
        shade = Shade(this, orient)
        frameBox.addView(shade, FrameLayout.LayoutParams(-1, -1))
        followView = FollowView(this)
        frameBox.addView(followView, FrameLayout.LayoutParams(-1, -1))
        root.addView(frameBox, FrameLayout.LayoutParams(0, 0))

        // ---- taśma zoomu, przyciski i lista trybów: w układzie pionowym, w poziomie obrócone w całości ----
        tape = ZoomTape(this).apply { mirror = orient == 2; onZoom = { z -> CamRec.setZoom(z) } }
        val scale = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(det: ScaleGestureDetector): Boolean { val z0 = tape.zoom; applyZoom(z0 * det.scaleFactor); tape.feel(z0, tape.zoom); return true }
        })
        scale.isQuickScaleEnabled = false     // podwójne dotknięcie to przełączenie ×1 / ×3
        val taps = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            private var closed = 0L
            override fun onDown(e: MotionEvent) = true
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                if (peopleOpen || volOpen) { showPeople(false); showVol(false); Haptic.tick(); closed = System.currentTimeMillis() }
                else if (CamRec.recording != null && Prefs.follow) touchAthlete(e)
                return true
            }
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean { confirmAthlete(); return true }
            override fun onDoubleTap(e: MotionEvent): Boolean {
                touched = 0; followView.cancel()
                if (System.currentTimeMillis() - closed < 600) return true
                Haptic.on(); tape.jump(if (abs(tape.zoom - 1f) < 0.05f) 3f else 1f)
                return true
            }
        })
        val swipe = ModeSwipe()
        var x0 = 0f; var y0 = 0f
        preview.setOnTouchListener { _, e ->
            scale.onTouchEvent(e); taps.onTouchEvent(e)
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { x0 = e.x; y0 = e.y; swipe.begin() }
                MotionEvent.ACTION_POINTER_DOWN -> swipe.cancel()
                MotionEvent.ACTION_MOVE -> { val dx = e.x - x0; val dy = e.y - y0; when (orient) { 1 -> swipe.move(-dy, dx); 2 -> swipe.move(dy, dx); else -> swipe.move(dx, dy) } }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> swipe.end()
            }
            true
        }

        noteBtn = TileButton(this, R.drawable.ic_note, "Notatka").apply {
            contentDescription = "Notatka głosowa start / stop"
            setOnClickListener { val was = VoiceNote.recording; VoiceNote.toggle(this@CoachActivity); if (was) Haptic.off() else Haptic.on(); refresh() }
        }
        micBtn = TileButton(this, R.drawable.ic_mic, "Wyciszenie").apply {
            contentDescription = "Wyciszenie mikrofonu (przytrzymaj: wycisz wszystko)"
            setOnClickListener {
                if (Prefs.talkMode != "ptt") { val wasOn = Engine.micOn && !Engine.fullMute; Controls.run("mute_mic", true, true); if (wasOn) Haptic.off() else Haptic.on() }
            }
            setOnTouchListener { v, e ->
                if (Prefs.talkMode != "ptt") return@setOnTouchListener false
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { v.parent.requestDisallowInterceptTouchEvent(true); Engine.setPtt(true); Notifier.beep("ptt"); Haptic.on(); v.isPressed = true }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { Engine.setPtt(false); Notifier.beep("ptt_off"); Haptic.tick(); v.isPressed = false }
                }
                true
            }
            setOnLongClickListener { if (Prefs.talkMode != "ptt") { Engine.toggleFullMute(); Haptic.heavy(); true } else false }
        }
        pontonBtn = TileButton(this, R.drawable.ic_ponton, "Ponton").apply {
            contentDescription = "Tryb ponton: wycisz wszystkich"
            setOnClickListener { val was = Engine.allMute; Engine.toggleAllMute(); if (was) Haptic.on() else Haptic.heavy() }
        }
        stabBtn = TileButton(this, R.drawable.ic_stab, "Stabilizacja").apply {
            setOnClickListener { openStabMenu() }
            setOnLongClickListener { imageDialog(); true }
        }
        noiseBtn = TileButton(this, R.drawable.ic_noise, "Szum").apply { setOnClickListener { openNoiseMenu() } }
        sourceBtn = TileButton(this, R.drawable.ic_headset, "Słuchawki").apply { setOnClickListener { toggleSource() } }
        val tiles = mapOf("note" to noteBtn, "mic" to micBtn, "ponton" to pontonBtn, "stab" to stabBtn, "noise" to noiseBtn, "source" to sourceBtn,
            "gallery" to TileButton(this, R.drawable.ic_gallery, "Galeria").apply { contentDescription = "Galeria – ostatnie nagranie"; setOnClickListener { Haptic.tick(); openGallery() } },
            "settings" to TileButton(this, R.drawable.ic_settings, "Ustawienia").apply { contentDescription = "Ustawienia"; setOnClickListener { Haptic.tick(); openSettings() } })
        val four = builtDock.map { tiles.getValue(it) }
        shutter = ShutterPill(this).apply {
            setOnClickListener { shutterClick() }
            setOnLongClickListener { if (mode == 0) { Haptic.heavy(); imageDialog(); true } else false }
        }
        dock = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; clipChildren = false; clipToPadding = false; setPadding(dp(6), 0, dp(6), 0)
            for (v in four.take(2) + shutter + four.drop(2)) {
                if (v is TileButton) v.turn = turn
                addView(v, if (v === shutter) LinearLayout.LayoutParams(dp(104), -1) else LinearLayout.LayoutParams(0, -1, 1f))
            }
        }
        shutter.turn = turn
        modeBar = ModeBar(this).apply { selected = mode; onSelect = { setMode(it); hideStrip() } }
        var tapX = 0f
        modeBar.setOnTouchListener { _, e -> if (e.actionMasked == MotionEvent.ACTION_DOWN) tapX = e.x; false }
        modeBar.setOnClickListener { modeBar.tap(tapX) }
        strip = FrameLayout(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, intArrayOf(0xFF000000.toInt(), 0xF5000306.toInt(), 0xB8000408.toInt(), 0x00000408))
            visibility = View.INVISIBLE; alpha = 0f; isClickable = true
            addView(modeBar, FrameLayout.LayoutParams(-1, dp(44), Gravity.BOTTOM).apply { bottomMargin = dp(29) })
        }
        deck = Deck(this).apply {
            clipChildren = false
            addView(tape, FrameLayout.LayoutParams(-1, dp(122), Gravity.TOP))
            addView(dock, FrameLayout.LayoutParams(-1, dp(66), Gravity.TOP).apply { topMargin = dockTop - dp(4) })
            addView(strip, FrameLayout.LayoutParams(-1, dp(210), Gravity.BOTTOM))
            rotation = when (orient) { 1 -> -90f; 2 -> 90f; else -> 0f }
        }
        root.addView(deck, FrameLayout.LayoutParams(0, 0))

        // ---- nazwa pokoju ----
        brandName = label("", 16f).apply { gravity = Gravity.START; maxWidth = dp(120); ellipsize = android.text.TextUtils.TruncateAt.END; setShadowLayer(6f, 0f, 2f, 0xC0000000.toInt()) }
        brandSub = label("", 9f, Fonts.bold).apply { gravity = Gravity.START; letterSpacing = 0.12f; setShadowLayer(6f, 0f, 2f, 0xC0000000.toInt()) }
        brand = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; isClickable = true; minimumHeight = dp(44)
            contentDescription = "Panel pokoju"
            addView(ImageView(context).apply { setImageResource(R.drawable.ic_sail); imageTintList = ColorStateList.valueOf(ACCENT) }, LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(9) })
            addView(LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; addView(brandName, LinearLayout.LayoutParams(-2, -2)); addView(brandSub, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(3) }) })
            setOnClickListener { Haptic.tick(); roomPanel() }
        }
        root.addView(brand, FrameLayout.LayoutParams(-2, -2))

        // ---- pigułki: osoby i głośność (pionowo obok siebie, poziomo jedna pod drugą) ----
        peoplePill = glass(label("", 15f), R.drawable.ic_group, vertical).apply { isClickable = true; setOnClickListener { Haptic.on(); showPeople(true) } }
        volPill = glass(label("", if (vertical) 13f else 15f), R.drawable.ic_volume_up, vertical).apply {
            isClickable = true; contentDescription = "Głośność rozmowy, otwórz (przytrzymaj: głośność i mikrofon)"
            setOnClickListener { Haptic.on(); showVol(!volOpen) }
            setOnLongClickListener { Haptic.heavy(); volumeDialog(); true }
        }
        pills = LinearLayout(this).apply {
            orientation = if (vertical) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
            if (vertical) {
                addView(peoplePill, LinearLayout.LayoutParams(dp(46), dp(68)))
                addView(volPill, LinearLayout.LayoutParams(dp(46), dp(68)).apply { topMargin = dp(32) })     // przerwa na otwór aparatu
            } else {
                addView(peoplePill, LinearLayout.LayoutParams(-2, dp(44)))
                addView(volPill, LinearLayout.LayoutParams(-2, dp(44)).apply { marginStart = dp(8) })
            }
        }
        root.addView(pills, FrameLayout.LayoutParams(-2, -2))
        athBox = LinearLayout(this).apply { orientation = if (vertical) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        athScroll = if (vertical) ScrollView(this).apply { isVerticalScrollBarEnabled = false; isFillViewport = true; addView(athBox, FrameLayout.LayoutParams(-1, -2)) }
                    else HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; isFillViewport = true; addView(athBox, FrameLayout.LayoutParams(-2, -1)) }
        athBox.gravity = if (vertical) Gravity.CENTER else Gravity.END or Gravity.CENTER_VERTICAL
        athScroll.visibility = View.INVISIBLE
        root.addView(athScroll, FrameLayout.LayoutParams(0, 0))
        volScale = VolumeScale(this, right = orient != 1).apply {
            contentDescription = "Skala głośności"; visibility = View.INVISIBLE
            onSet = { Vol.set(this@CoachActivity, it); updateVol() }
            onStep = { up -> if (up) Vol.up(this@CoachActivity) else Vol.down(this@CoachActivity); Haptic.on(); updateVol() }
        }
        root.addView(volScale, FrameLayout.LayoutParams(0, 0))

        // ---- timer startu ----
        lmIdle = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = roundBg(GLASS, dp(24).toFloat()); setPadding(dp(14), 0, dp(6), 0)
            addView(ImageView(context).apply { setImageResource(R.drawable.ic_timer); imageTintList = ColorStateList.valueOf(ACCENT) }, LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(2) })
            for (m in 1..3) addView(label("$m:00", 17f).apply {
                isClickable = true; contentDescription = "Timer startu: wciśnij na sygnał $m min do startu"
                setOnClickListener { LastMinute.press(m * 60); Haptic.heavy(); updateLm() }
            }, LinearLayout.LayoutParams(dp(56), -1))
        }
        fun lmBtn(t: String) = label(t, 15f).apply { background = roundBg(GLASS, dp(24).toFloat()); isClickable = true }
        lmA = lmBtn("").apply { setOnClickListener { (tag as? Int)?.let { LastMinute.sync(it) }; Haptic.on(); updateLm() } }
        lmB = lmBtn("").apply { setOnClickListener { (tag as? Int)?.let { LastMinute.sync(it) }; Haptic.on(); updateLm() } }
        lmText = label("", 26f).apply { background = roundBg(GLASS, dp(24).toFloat()); setTag(R.id.bg_color, GLASS) }
        lmRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
            addView(lmA, LinearLayout.LayoutParams(dp(56), dp(48)).apply { marginEnd = dp(6) })
            addView(lmText, LinearLayout.LayoutParams(dp(96), dp(48)))
            addView(lmB, LinearLayout.LayoutParams(dp(56), dp(48)).apply { marginStart = dp(6) })
            addView(lmBtn("×").apply { textSize = 28f; contentDescription = "Wyłącz timer"; setOnClickListener { LastMinute.cancel(); Haptic.off(); updateLm() } }, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(6) })
        }
        lmBox = FrameLayout(this).apply {
            clipChildren = false
            addView(lmIdle, FrameLayout.LayoutParams(-2, dp(48), Gravity.CENTER)); addView(lmRow, FrameLayout.LayoutParams(-2, dp(48), Gravity.CENTER))
        }
        root.addView(lmBox, FrameLayout.LayoutParams(-2, dp(48)))

        // ---- komunikaty pod timerem ----
        savePill = label("Zapis filmu…", 13f).apply { background = roundBg(GLASS, dp(16).toFloat()); setPadding(dp(14), dp(8), dp(14), dp(8)); visibility = View.GONE }
        muteBanner = text("", 13f, INK).apply {
            typeface = Fonts.extra; background = roundBg(ACCENT, dp(18).toFloat()); setPadding(dp(16), dp(9), dp(16), dp(9)); visibility = View.GONE; gravity = Gravity.CENTER
            setOnClickListener { Haptic.on(); if (Engine.allMute) Engine.setAllMute(false) else if (Engine.fullMute) Engine.toggleFullMute() else Engine.setSolo(null) }
        }
        warnPill = text("", 13f, TXT).apply {
            typeface = Fonts.bold; gravity = Gravity.CENTER; setPadding(dp(16), dp(9), dp(16), dp(9)); visibility = View.GONE
            background = roundBg(0xF20C171E.toInt(), dp(18).toFloat()).apply { setStroke(dp(2), ACCENT) }
            setOnClickListener { Haptic.tick(); showWarn(null) }
        }
        info = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            addView(muteBanner, LinearLayout.LayoutParams(-2, -2))
            addView(savePill, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(6) })
            addView(warnPill, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(6) })
        }
        root.addView(info, FrameLayout.LayoutParams(-2, -2))

        root.addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ -> if (r - l != placedW || b - t != placedH) { placedW = r - l; placedH = b - t; root.post { place() } } }
        setContentView(root)
        applyMode(); updateVol(); updateLm()
        cardNote?.let { card = null; showCard(it) }
    }

    /** Rozmieszczenie: obraz w proporcjach nagrania (bez ucinania), przyciski przy krawędzi. */
    private fun place() {
        val w = placedW; val h = placedH
        if (w == 0 || h == 0) return
        val cut = if (Build.VERSION.SDK_INT >= 28) root.rootWindowInsets?.displayCutout else null
        val ct = if (Build.VERSION.SDK_INT >= 28) cut?.safeInsetTop ?: 0 else 0
        val cl = if (Build.VERSION.SDK_INT >= 28) cut?.safeInsetLeft ?: 0 else 0
        val cr = if (Build.VERSION.SDK_INT >= 28) cut?.safeInsetRight ?: 0 else 0
        val ratio = if (Prefs.aspect == "16:9") 16f / 9f else 4f / 3f
        fun set(v: View, x: Int, y: Int, vw: Int, vh: Int, g: Int = Gravity.TOP or Gravity.START) {
            v.layoutParams = FrameLayout.LayoutParams(vw, vh, g).apply { leftMargin = x; topMargin = y }
        }
        /** Widok wyśrodkowany w poziomie na [cx]. */
        fun center(v: View, cx: Int, y: Int, maxW: Int, vh: Int = -2) {
            v.layoutParams = FrameLayout.LayoutParams(-2, vh, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { val o = cx - w / 2; if (o >= 0) leftMargin = o else rightMargin = -o; topMargin = y }
            if (v === info) { muteBanner.maxWidth = maxW; warnPill.maxWidth = maxW }
        }
        val bh = deckH
        if (orient == 0) {
            val fw = minOf(w.toFloat(), h / ratio).toInt(); val fh = (fw * ratio).toInt()
            val fx = (w - fw) / 2; val fy = (h - fh) / 2
            set(frameBox, fx, fy, fw, fh)
            set(deck, 0, h - bh, w, bh)
            val top = maxOf(dp(20), ct)
            set(brand, dp(14), top, -2, dp(44))
            brandName.maxWidth = w - dp(14 + 37 + 12 + 190)
            pills.layoutParams = FrameLayout.LayoutParams(-2, dp(44), Gravity.TOP or Gravity.END).apply { topMargin = top; rightMargin = dp(12) }
            set(athScroll, dp(8), top - dp(2), w - dp(16), dp(48))
            val ty = maxOf(fy + dp(12), top + dp(44 + 12)).coerceAtMost(top + dp(80))
            center(lmBox, w / 2, ty, w, dp(48))
            center(info, w / 2, ty + dp(58), w - dp(24))
            volScale.layoutParams = FrameLayout.LayoutParams(dp(92), minOf(dp(300), h - bh - ty - dp(110)), Gravity.TOP or Gravity.END).apply { topMargin = ty + dp(104); rightMargin = dp(8) }
        } else {
            val fh = minOf(h.toFloat(), w / ratio).toInt(); val fw = (fh * ratio).toInt()
            // środek obrazu na środku ekranu; pas z pigułkami po stronie górnej krawędzi telefonu
            val fx = (w - fw) / 2; val fy = (h - fh) / 2
            set(frameBox, fx, fy, fw, fh)
            val cx = if (orient == 1) w - bh / 2 else bh / 2
            set(deck, cx - h / 2, h / 2 - bh / 2, h, bh)
            val pillW = dp(46); val sideW = dp(48); val px = ((fx - pillW) / 2).coerceIn(dp(6), dp(16))
            val x0 = maxOf(fx, dp(56))           // początek obrazu od strony pasa
            if (orient == 1) {
                set(pills, px, (h - dp(168)) / 2, pillW, dp(168))
                set(athScroll, maxOf(dp(6), cl), dp(8), sideW, h - dp(16))
                set(brand, maxOf(x0 + dp(14), cl + dp(8)), dp(10), -2, dp(44))
                set(volScale, x0 + dp(12), dp(66), dp(92), h - dp(78))
            } else {
                set(pills, w - px - pillW, (h - dp(168)) / 2, pillW, dp(168))
                set(athScroll, w - maxOf(dp(6), cr) - sideW, dp(8), sideW, h - dp(16))
                brand.layoutParams = FrameLayout.LayoutParams(-2, dp(44), Gravity.TOP or Gravity.END).apply { topMargin = dp(10); rightMargin = maxOf(x0 + dp(14), cr + dp(8)) }
                volScale.layoutParams = FrameLayout.LayoutParams(dp(92), h - dp(78), Gravity.TOP or Gravity.END).apply { topMargin = dp(66); rightMargin = x0 + dp(12) }
            }
            // timer między nazwą pokoju a taśmą zoomu
            val free = dp(14 + 37 + 128)
            brandName.maxWidth = dp(120)
            val a = x0 + free; val b = w - bh + dp(20)
            val mid = (a + b) / 2
            val tc = if (orient == 1) mid else w - mid
            center(lmBox, tc, dp(8), b - a, dp(48)); center(info, tc, dp(64), b - a)
        }
        root.requestLayout()
    }

    // ---------------- panele ----------------
    private fun pop(v: View, show: Boolean, px: Float, py: Float) {
        v.pivotX = px; v.pivotY = py
        if (show) {
            v.animate().cancel(); v.visibility = View.VISIBLE; v.alpha = 0f; v.scaleX = 0.55f; v.scaleY = 0.55f
            v.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(320).setInterpolator(OvershootInterpolator(1.1f)).withEndAction(null).start()
        } else v.animate().alpha(0f).scaleX(0.55f).scaleY(0.55f).setDuration(180).setInterpolator(null).withEndAction { v.visibility = View.INVISIBLE }.start()
    }
    private fun fade(v: View, show: Boolean) {
        if (show) { v.visibility = View.VISIBLE; v.animate().alpha(1f).setDuration(220).withEndAction(null).start() }
        else v.animate().alpha(0f).setDuration(140).withEndAction { v.visibility = View.INVISIBLE }.start()
    }

    private fun showPeople(on: Boolean) {
        if (on == peopleOpen) return
        peopleOpen = on
        if (on && orient != 0) showVol(false)
        if (orient == 0) pop(athScroll, on, athScroll.width.toFloat(), athScroll.height / 2f) else pop(athScroll, on, athScroll.width / 2f, athScroll.height / 2f)
        fade(pills, !on); if (orient == 0) fade(brand, !on)
    }

    private fun showVol(on: Boolean) {
        if (on == volOpen) return
        volOpen = on
        pop(volScale, on, if (orient == 1) 0f else volScale.width.toFloat(), 0f)
        volPill.animBg(if (on) ACCENT else GLASS); volPill.setTextColor(if (on) INK else TXT)
        volPill.compoundDrawables.forEach { it?.setTint(if (on) INK else TXT) }
    }

    // ---------------- tryby ----------------
    private fun setMode(m: Int) {
        val nm = m.coerceIn(0, 4)
        if (nm == mode) return
        mode = nm; Haptic.on(); applyMode()
    }

    private fun applyMode() {
        modeBar.selected = mode
        shutter.icon = when (mode) {
            1 -> if (Prefs.speaker) R.drawable.ic_volume_up else R.drawable.ic_headset
            2 -> R.drawable.ic_noise; 3 -> R.drawable.ic_gallery; 4 -> R.drawable.ic_settings; else -> 0
        }
        shutter.label = when (mode) {
            1 -> if (Prefs.speaker) "Głośnik" else "Słuchawki"
            2 -> if (Prefs.coachNoise) "Szum: wł." else "Szum: wył."
            3 -> "Galeria"; 4 -> "Ustawienia"; else -> "Nagraj"
        }
        shutter.active = mode == 2 && Prefs.coachNoise
        shutter.mode = mode
        shutter.contentDescription = when (mode) {
            0 -> "Nagrywanie start / stop (przytrzymaj: obraz)"; 1 -> "Źródło dźwięku: słuchawki / głośnik"
            2 -> "Redukcja szumu w rozmowie"; 3 -> "Galeria – ostatnie nagranie"; else -> "Ustawienia"
        }
    }

    private var stripOn = false
    private val stripHide = Runnable { stripShow(false) }
    private fun stripShow(on: Boolean) {
        mainHandler.removeCallbacks(stripHide)
        if (on == stripOn && (strip.visibility == View.VISIBLE) == on) return
        stripOn = on
        if (on) {
            Haptic.tick(); strip.visibility = View.VISIBLE
            strip.animate().alpha(1f).setDuration(240).withEndAction(null).start()
            modeBar.translationY = dp(26).toFloat(); modeBar.animate().translationY(0f).setDuration(320).setInterpolator(OvershootInterpolator(0.8f)).start()
            dock.animate().alpha(0f).translationY(dp(10).toFloat()).setDuration(180).start()
        } else {
            strip.animate().alpha(0f).setDuration(260).withEndAction { strip.visibility = View.INVISIBLE }.start()
            dock.animate().alpha(1f).translationY(0f).setDuration(300).start()
        }
    }
    private fun hideStrip() { mainHandler.removeCallbacks(stripHide); mainHandler.postDelayed(stripHide, 1300) }

    /** Przeciągnięcie wzdłuż rzędu przycisków: lista trybów pojawia się od razu, tryb zmienia się o jeden na całe przeciągnięcie. */
    private inner class ModeSwipe {
        private val slop = ViewConfiguration.get(this@CoachActivity).scaledTouchSlop * 1.5f
        private var live = false; private var on = false; private var done = false
        fun begin() { live = true; on = false; done = false }
        fun cancel() { live = false; if (on) { on = false; hideStrip() } }
        /** main > 0 – ruch w prawo w układzie pionowym (poprzedni tryb). */
        fun move(main: Float, cross: Float): Boolean {
            if (!live) return false
            if (!on && abs(main) > slop && abs(main) > 1.4f * abs(cross)) { on = true; stripShow(true) }
            if (on && !done && abs(main) > dp(40)) { done = true; setMode(mode + if (main < 0) 1 else -1) }
            return on
        }
        fun end() { live = false; if (on) { on = false; hideStrip() } }
    }

    /** Dolny blok w układzie pionowym: w strefie przycisków przejmuje przeciągnięcia, dotknięcia oddaje przyciskom. */
    private inner class Deck(ctx: android.content.Context) : FrameLayout(ctx) {
        private val sw = ModeSwipe()
        private var x0 = 0f; private var y0 = 0f; private var zone = false
        override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { x0 = e.x; y0 = e.y; zone = e.y > dockTop - dp(6); sw.begin() }
                MotionEvent.ACTION_POINTER_DOWN -> zone = false
                MotionEvent.ACTION_MOVE -> if (zone && sw.move(e.x - x0, e.y - y0)) return true
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (zone) sw.end()
            }
            return false
        }
        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: MotionEvent): Boolean {
            if (!zone) return false
            when (e.actionMasked) {
                MotionEvent.ACTION_MOVE -> sw.move(e.x - x0, e.y - y0)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> sw.end()
            }
            return true
        }
    }

    private fun shutterClick() {
        when (mode) {
            0 -> { Haptic.heavy(); toggleRec() }
            1 -> toggleSource()
            2 -> toggleNoise()
            3 -> { Haptic.tick(); openGallery() }
            else -> { Haptic.tick(); openSettings() }
        }
    }

    private fun toggleSource() {
        Prefs.speaker = !Prefs.speaker; AudioRouter.apply(); Haptic.on(); refresh()
        Notifier.toast(if (Prefs.speaker) "Dźwięk z głośnika" else "Dźwięk w słuchawkach (jeśli podłączone)")
    }

    // ---------------- menu wyciszania ----------------
    /** Siła wyciszania wiatru w filmie i wyciszanie szumu u zawodników. Działa też w trakcie nagrania, bo film jest obrabiany po zatrzymaniu. */
    private fun openNoiseMenu() {
        if (stabMenu != null) { closeStabMenu(); return }
        showPeople(false); showVol(false); Haptic.on()
        val box = menuBox()
        fun head(t: String) = box.addView(label(t, 11.5f, Fonts.bold, MUT).apply { gravity = Gravity.START or Gravity.CENTER_VERTICAL; setPadding(dp(14), 0, dp(12), 0) }, LinearLayout.LayoutParams(-1, dp(30)))
        head("Wiatr w filmie")
        val rows = Wind.values().map { w ->
            menuRow(w.label, w.about, w == Prefs.filmWind).apply { tag = w; contentDescription = "Wiatr w filmie: ${w.label}. ${w.about}" + if (w == Prefs.filmWind) " (wybrane)" else "" }
        }
        for (r in rows) {
            r.setOnClickListener {
                val w = r.tag as Wind
                if (w != Prefs.filmWind) { Prefs.filmWind = w; if (w == Wind.NONE) Haptic.off() else { Haptic.on(); FilmSound.fetch() }; refresh(); noiseBtn.nudge() } else Haptic.tick()
                for (x in rows) paintRow(x, x === r)
                val shown = stabMenu; mainHandler.postDelayed({ if (stabMenu === shown) closeStabMenu() }, 200)
            }
            box.addView(r, LinearLayout.LayoutParams(-1, dp(54)))
        }
        head("Szum w rozmowie")
        fun info(): String {
            val on = Engine.athletesView.filter { it.status == "online" && it.app && !it.coach }
            return if (on.isEmpty()) "Zadziała, gdy zawodnicy się połączą" else "Włączone u ${on.count { (it.cfg["ath_noise"] ?: "true") == "true" }} z ${on.size} połączonych"
        }
        val sw = androidx.appcompat.widget.SwitchCompat(this).apply { isChecked = Prefs.athletesNoise ?: true; isClickable = false; isFocusable = false; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
        val sub = label(info(), 11.5f, Fonts.semi, MUT).apply { gravity = Gravity.START }
        box.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; isClickable = true; setPadding(dp(14), 0, dp(10), 0)
            addView(LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; addView(label("Wycisz u zawodników", 15f).apply { gravity = Gravity.START }, LinearLayout.LayoutParams(-2, -2)); addView(sub, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(4) }) }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(sw, LinearLayout.LayoutParams(-2, -2))
            fun say() { contentDescription = "Wyciszanie szumu u zawodników: " + if (sw.isChecked) "włączone" else "wyłączone" }
            say()
            setOnClickListener { val on = !sw.isChecked; sw.isChecked = on; if (on) Haptic.on() else Haptic.off(); Engine.setAthletesNoise(on); say(); mainHandler.postDelayed({ sub.text = info() }, 400) }
        }, LinearLayout.LayoutParams(-1, dp(58)))
        popMenu(box, noiseBtn, "Zamknij menu wyciszania", dp(264))
    }

    private fun menuBox() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; isClickable = true; background = roundBg(0xF20C171E.toInt(), dp(24).toFloat()); setPadding(dp(6), dp(6), dp(6), dp(6))
    }
    private fun menuRow(name: String, about: String, sel: Boolean) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL; isClickable = true; setPadding(dp(14), 0, dp(12), 0)
        background = roundBg(if (sel) ACCENT else 0x000C171E, dp(18).toFloat()); setTag(R.id.bg_color, if (sel) ACCENT else 0x000C171E)
        addView(label(name, 15f, color = if (sel) INK else TXT).apply { gravity = Gravity.START }, LinearLayout.LayoutParams(-2, -2))
        addView(label(about, 11.5f, Fonts.semi, if (sel) INK else MUT).apply { gravity = Gravity.START }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(4) })
    }
    private fun paintRow(row: ViewGroup, sel: Boolean) {
        row.animBg(if (sel) ACCENT else 0x000C171E, 160)
        (row.getChildAt(0) as? TextView)?.setTextColor(if (sel) INK else TXT); (row.getChildAt(1) as? TextView)?.setTextColor(if (sel) INK else MUT)
    }

    // ---------------- menu stabilizacji ----------------
    private var stabMenu: View? = null
    private fun stabName(k: String) = when (k) { "eis" -> "EIS"; "super" -> "SUPER"; "superh" -> "SUPER+H"; "horizon" -> "HORYZONT"; else -> "Stabilizacja" }
    private fun stabOptions(): List<Triple<String, String, String>> = listOfNotNull(
        Triple("off", "Wyłączona", "Tylko optyczna, w obiektywie (OIS)"),
        if (CamRec.eisSupported || Prefs.stabChoice == "eis") Triple("eis", "EIS", "Elektroniczna, systemu telefonu") else null,
        Triple("super", "SUPER", "Tłumi drgania i kołysanie"),
        Triple("superh", "SUPER+H", "SUPER i poziomy horyzont"),
        Triple("horizon", "HORYZONT", "SUPER+H i stała wysokość horyzontu"))

    /** Środek widoku w układzie ekranu (rząd przycisków bywa obrócony). */
    private fun centerOf(v: View): FloatArray {
        val p = floatArrayOf(v.width / 2f, v.height / 2f); var x: View = v
        while (x !== root) { x.matrix.mapPoints(p); p[0] = p[0] + x.left; p[1] = p[1] + x.top; x = x.parent as? View ?: break }
        return p
    }

    /** Lista trybów stabilizacji wysuwana z przycisku; dotknięcie obok ją zamyka. */
    private fun openStabMenu() {
        if (stabMenu != null) { closeStabMenu(); return }
        if (CamRec.recording != null) { Haptic.off(); Notifier.toast("Stabilizację zmienisz po zatrzymaniu nagrywania"); return }
        showPeople(false); showVol(false); Haptic.on()
        val box = menuBox()
        for ((k, name, about) in stabOptions()) {
            val sel = k == Prefs.stabChoice
            box.addView(menuRow(name, about, sel).apply {
                tag = k; contentDescription = "Stabilizacja: $name. $about" + if (sel) " (wybrana)" else ""
                setOnClickListener { pickStab(k) }
            }, LinearLayout.LayoutParams(-1, dp(54)))
        }
        popMenu(box, stabBtn, "Zamknij listę trybów stabilizacji", dp(248))
    }

    /** Wysuwa [box] z przycisku [from]; dotknięcie obok go zamyka. */
    private fun popMenu(box: View, from: View, close: String, w: Int) {
        box.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        val h = box.measuredHeight; val (bx, by) = centerOf(from); val gap = dp(33 + 9)
        val x: Int; val y: Int
        if (orient == 0) { x = (if (bx > placedW / 2f) bx + dp(33) - w else bx - dp(33)).toInt().coerceIn(dp(8), maxOf(dp(8), placedW - w - dp(8))); y = (by - gap - h).toInt().coerceAtLeast(dp(8)) }
        else { x = if (orient == 1) (bx - gap - w).toInt() else (bx + gap).toInt(); y = (by - dp(33)).toInt().coerceIn(dp(8), maxOf(dp(8), placedH - h - dp(8))) }
        val holder = FrameLayout(this).apply {
            clipChildren = false; isClickable = true; setOnClickListener { Haptic.tick(); closeStabMenu() }
            contentDescription = close
            addView(box, FrameLayout.LayoutParams(w, h).apply { leftMargin = x; topMargin = y })
        }
        root.addView(holder, FrameLayout.LayoutParams(-1, -1))
        stabMenu = holder
        pop(box, true, bx - x, by - y)
    }

    private fun closeStabMenu() {
        val m = stabMenu as? ViewGroup ?: return
        stabMenu = null; m.isClickable = false
        m.getChildAt(0)?.animate()?.alpha(0f)?.scaleX(0.55f)?.scaleY(0.55f)?.setDuration(180)?.setInterpolator(null)?.withEndAction { (m.parent as? ViewGroup)?.removeView(m) }?.start()
    }

    private fun pickStab(k: String) {
        val old = Prefs.stabChoice
        val box = (stabMenu as? ViewGroup)?.getChildAt(0) as? ViewGroup
        for (i in 0 until (box?.childCount ?: 0)) {
            val row = box?.getChildAt(i) as? ViewGroup ?: continue
            paintRow(row, row.tag == k)
        }
        if (k != old) {
            Prefs.stabChoice = k
            if (k == "off") Haptic.off() else Haptic.on()
            refresh(); if (old != "off" && k != "off") stabBtn.nudge()
            CamRec.rebind()
        } else Haptic.tick()
        val shown = stabMenu
        mainHandler.postDelayed({ if (stabMenu === shown) closeStabMenu() }, 200)
    }

    // ---------------- komunikat o wyciszeniu ----------------
    private var bannerOn = false
    private fun banner(t: String?) {
        if (t != null) muteBanner.text = t
        if ((t != null) == bannerOn) return
        bannerOn = t != null
        muteBanner.animate().cancel()
        if (bannerOn) {
            muteBanner.visibility = View.VISIBLE; muteBanner.alpha = 0f; muteBanner.translationY = -dp(16).toFloat(); muteBanner.scaleX = 0.85f; muteBanner.scaleY = 0.85f
            muteBanner.animate().alpha(1f).translationY(0f).scaleX(1f).scaleY(1f).setDuration(340).setInterpolator(OvershootInterpolator(1.4f)).withEndAction(null).start()
        } else muteBanner.animate().alpha(0f).translationY(-dp(12).toFloat()).scaleX(0.9f).scaleY(0.9f).setDuration(200).setInterpolator(null).withEndAction { muteBanner.visibility = View.GONE }.start()
    }

    // ---------------- trzymanie zawodnika w kadrze ----------------
    private var touched = 0             // 1 – wskazano zawodnika, 2 – puścić go, 3 – tryb bez śledzenia; czeka, czy nie będzie drugiego dotknięcia
    private var hintFor = 0L
    /** Dotknięcie obrazu w trakcie nagrania. */
    private fun touchAthlete(e: MotionEvent) {
        val w = followView.width; val h = followView.height
        if (w == 0 || h == 0) return
        val l = maxOf(w, h).toDouble()
        touched = if (!CamRec.canFollow) 3 else if (followView.hit(e.x, e.y)) 2 else {
            followView.ping(e.x, e.y)
            CamRec.point((e.x - w / 2f) / l, (h / 2f - e.y) / l, resources.displayMetrics.xdpi / 25.4 / l, e.downTime)
            1
        }
    }
    private fun confirmAthlete() {
        when (touched) {
            1 -> { CamRec.follow(); Haptic.tick() }
            2 -> { CamRec.unfollow(); Haptic.off() }
            3 -> if (CamRec.recording != null && hintFor != CamRec.recStartedAt) { hintFor = CamRec.recStartedAt; Notifier.toast("Kadr trzyma zawodnika tylko w trybach SUPER, SUPER+H i HORYZONT") }
        }
        touched = 0
    }
    private val followCb: (Int) -> Unit = { e ->
        if (::followView.isInitialized) followView.event(e)
        when (e) {
            CamRec.FOLLOW_ON -> { Haptic.on(); showWarn(null) }
            CamRec.FOLLOW_NONE -> { Haptic.off(); showWarn("Nie widzę tu zawodnika. Dotknij go jeszcze raz.", 3_000) }
            CamRec.FOLLOW_LOST -> { Haptic.lost(); showWarn("Zgubiłem zawodnika. Dotknij go, gdy znów będzie w kadrze.", 5_000) }
        }
    }

    // ---------------- zapas nagrań i ostrzeżenia ----------------
    /** Ostrzeżenie pod timerem: znika po kilkunastu sekundach albo po dotknięciu. */
    private fun showWarn(t: String?, ms: Long = 15_000) {
        mainHandler.removeCallbacks(warnHide)
        if (!::warnPill.isInitialized) return
        warnPill.animate().cancel()
        if (t != null) {
            warnPill.text = t; warnPill.visibility = View.VISIBLE; warnPill.alpha = 0f; warnPill.scaleX = 0.85f; warnPill.scaleY = 0.85f
            warnPill.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(320).setInterpolator(OvershootInterpolator(1.3f)).withEndAction(null).start()
            mainHandler.postDelayed(warnHide, ms)
        } else warnPill.animate().alpha(0f).setDuration(200).setInterpolator(null).withEndAction { warnPill.visibility = View.GONE }.start()
    }

    /** Pod nazwą pokoju: połączenie i minuty, które jeszcze zmieszczą się w telefonie i wystarczy na nie baterii. */
    private fun statusLine(): CharSequence {
        val link = if (Engine.signalOpen) "POŁĄCZONO" else "ŁĄCZENIE…"
        val m = if (Prefs.budgetShow) Budget.min else -1
        val s = android.text.SpannableStringBuilder(link)
        if (!Engine.signalOpen) s.setSpan(android.text.style.ForegroundColorSpan(ACCENT), 0, s.length, 33)
        if (m >= 0) {
            val a = s.length; s.append("  ●"); s.setSpan(android.text.style.ForegroundColorSpan(ACCENT), a, s.length, 33)
            val b = s.length; s.append(if (m >= 600) " 10 H+" else " $m MIN"); if (m <= 10) s.setSpan(android.text.style.ForegroundColorSpan(ACCENT), b, s.length, 33)
        }
        return s
    }

    // ---------------- karta po notatce ----------------
    private var cardNote: NoteStore.Note? = null
    private var card: View? = null
    private var cardWhat = ""
    private var cardDest = ""
    private var cardLeft = 0
    private var cardSave: TextView? = null
    private val cardTick = object : Runnable {
        override fun run() {
            if (cardNote == null || cardLeft < 0) return
            if (cardLeft == 0) { closeCard(true); return }
            cardSave?.text = "Zapisz (${cardLeft--})"; mainHandler.postDelayed(this, 1000)
        }
    }

    /** Po zakończeniu notatki: co i gdzie zapisać. Bez dotknięcia po 10 s zapisuje się wybór domyślny. */
    private fun askNote(n: NoteStore.Note) {
        if (cardNote != null) closeCard(true)
        cardNote = n; cardWhat = Prefs.noteWhat; cardDest = Prefs.noteDest; cardLeft = (NoteStore.DECIDE_MS / 1000).toInt()
        showCard(n)
        card?.let { it.alpha = 0f; it.scaleX = 0.85f; it.scaleY = 0.85f; it.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(300).setInterpolator(OvershootInterpolator(1.2f)).start() }
        Haptic.on()
    }

    private fun closeCard(save: Boolean) {
        val n = cardNote ?: return
        cardNote = null; mainHandler.removeCallbacks(cardTick)
        card?.let { c -> c.animate().alpha(0f).scaleX(0.9f).scaleY(0.9f).setDuration(160).withEndAction { (c.parent as? ViewGroup)?.removeView(c) }.start() }
        card = null; cardSave = null
        if (save) NoteStore.choose(n, cardWhat, cardDest) else NoteStore.drop(n)
    }

    private fun showCard(n: NoteStore.Note) {
        val hint = text("", 12f, MUT).apply { typeface = Fonts.semi }
        val extra = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun touched() { cardLeft = -1; mainHandler.removeCallbacks(cardTick); cardSave?.text = "Zapisz" }
        fun chip(t: String, click: () -> Unit) = label(t, 13f).apply {
            background = roundBg(TILE, dp(18).toFloat()); setPadding(dp(14), 0, dp(14), 0); isClickable = true; setOnClickListener { touched(); Haptic.on(); click() }
        }
        fun state() {
            hint.text = listOfNotNull(
                if (n.quiet) "Nagranie jest ciche – tekst może być z błędami." else null,
                if (cardWhat != NoteStore.AUDIO && !Parakeet.ready) (if (Prefs.openaiKey.isNotEmpty()) "Model mowy nie jest pobrany – tekst zrobi OpenAI." else if (Parakeet.downloading) "Tekst powstanie po pobraniu modelu mowy." else "Tekst powstanie, gdy pobierzesz model mowy.") else null,
                if (cardDest != NoteStore.PHONE && Prefs.obsidianTree.isEmpty()) "Wybierz raz folder w Obsidianie – notatka poczeka." else null).joinToString("\n")
            hint.visibility = if (hint.text.isEmpty()) View.GONE else View.VISIBLE
            extra.removeAllViews()
            if (cardWhat != NoteStore.AUDIO && !Parakeet.ready && !Parakeet.downloading && Parakeet.supported) extra.addView(chip("Pobierz model…") { Parakeet.askDownload(this) }, LinearLayout.LayoutParams(-2, dp(36)).apply { marginEnd = dp(8) })
            if (cardDest != NoteStore.PHONE && Prefs.obsidianTree.isEmpty()) extra.addView(chip("Wybierz folder…") { pickFolder() }, LinearLayout.LayoutParams(-2, dp(36)))
            extra.visibility = if (extra.childCount == 0) View.GONE else View.VISIBLE
        }
        fun seg(opts: List<Pair<String, String>>, cur: () -> String, set: (String) -> Unit): View {
            val vs = ArrayList<TextView>()
            fun paint() = opts.forEachIndexed { i, (k, _) -> val s = k == cur(); vs[i].animBg(if (s) ACCENT else TILE); vs[i].setTextColor(if (s) INK else TXT) }
            return LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; background = roundBg(TILE, dp(21).toFloat())
                for ((k, t) in opts) addView(label(t, 13f).apply {
                    background = roundBg(TILE, dp(21).toFloat()); setTag(R.id.bg_color, TILE); isClickable = true
                    setOnClickListener { touched(); if (cur() != k) { set(k); Haptic.tick(); paint(); state() } }
                }.also { vs.add(it) }, LinearLayout.LayoutParams(0, dp(42), 1f))
                paint()
            }
        }
        val save = label("Zapisz", 15f, color = INK).apply { background = roundBg(ACCENT, dp(23).toFloat()); isClickable = true; setOnClickListener { Haptic.on(); closeCard(true) } }
        cardSave = save
        val s = n.ms / 1000
        val c = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; isClickable = true
            background = roundBg(0xF20C171E.toInt(), dp(26).toFloat()); setPadding(dp(16), dp(14), dp(16), dp(14))
            addView(label("Notatka ${n.time("HH:mm:ss")} · ${s / 60}:%02d".format(Locale.US, s % 60), 16f), LinearLayout.LayoutParams(-2, -2))
            addView(seg(listOf(NoteStore.TEXT to "Tekst", NoteStore.AUDIO to "Nagranie", NoteStore.BOTH to "Oba"), { cardWhat }) { cardWhat = it }, lp(top = dp(12)))
            addView(seg(listOf(NoteStore.OBSIDIAN to "Obsidian", NoteStore.PHONE to "Telefon", NoteStore.ALL to "Oba miejsca"), { cardDest }) { cardDest = it }, lp(top = dp(8)))
            addView(hint, lp(top = dp(10))); addView(extra, lp(top = dp(8)))
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(label("Porzuć", 15f, color = ACCENT).apply { isClickable = true; setOnClickListener { Haptic.off(); closeCard(false) } }, LinearLayout.LayoutParams(0, dp(46), 1f))
                addView(save, LinearLayout.LayoutParams(0, dp(46), 1.4f))
            }, lp(top = dp(10)))
        }
        state()
        card = c
        val m = resources.displayMetrics
        val short = minOf(m.widthPixels, m.heightPixels)
        root.addView(c, FrameLayout.LayoutParams(minOf(short - dp(24), dp(364)), -2, Gravity.CENTER).apply {
            when (orient) { 0 -> bottomMargin = dp(40); 1 -> rightMargin = dp(120); else -> leftMargin = dp(120) }
        })
        mainHandler.removeCallbacks(cardTick)
        if (cardLeft >= 0) cardTick.run()
    }

    private fun pickFolder() {
        try { pickTree.launch(null) } catch (_: Exception) { Notifier.toast("Telefon nie ma okna wyboru folderu") }
    }

    // ---------------- zoom ----------------
    private fun applyZoom(z: Float) {
        val nz = z.coerceIn(tape.minZ, tape.maxZ)
        CamRec.setZoom(nz); tape.setZoomValue(nz)
    }

    private fun syncZoom() {
        if (!::tape.isInitialized) return
        val (mn, mx) = CamRec.zoomRange()
        val key = "$mn-$mx"
        if (key != rangeKey) { rangeKey = key; tape.setRange(mn, mx) }
        tape.sync(CamRec.zoomRatio())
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
        box.addView(choice(stabOptions().map { (k, name, about) -> k to "$name – ${if (about.startsWith("SUPER")) about else about.replaceFirstChar { it.lowercase() }}" }, Prefs.stabChoice) { m ->
            if (CamRec.recording != null) { Notifier.toast("Zatrzymaj nagrywanie, aby zmienić stabilizację"); return@choice }
            Prefs.stabChoice = m
            Haptic.tick(); refresh(); CamRec.rebind()
        }, lp())
        if (Prefs.follow) box.addView(text("W trybach SUPER, SUPER+H i HORYZONT dotknij zawodnika w trakcie nagrania, a kadr będzie go trzymał na środku. " +
            "Ponowne dotknięcie go puszcza.", 12f, col(R.color.mut)), lp(top = dp(4)))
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
        box.addView(head("ILE JESZCZE NAGRAM"), lp(top = dp(14)))
        box.addView(text(Budget.details(), 15f), lp(top = dp(4)))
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

    private fun updateRecTime() {
        if (!::shutter.isInitialized) return
        val r = CamRec.recording != null
        if (r) {
            val t = (System.currentTimeMillis() - CamRec.recStartedAt) / 1000
            shutter.recText = if (t >= 3600) String.format(Locale.US, "%d:%02d:%02d", t / 3600, t / 60 % 60, t % 60) else String.format(Locale.US, "%d:%02d", t / 60, t % 60)
        }
        shutter.recording = r
        savePill.visibility = if (!r && CamRec.muxing) View.VISIBLE else View.GONE
        val p = FilmSound.progress; val st = if (p >= 0) "Wyciszam wiatr… $p%" else "Zapis filmu…"
        if (savePill.text.toString() != st) savePill.text = st
        val note = VoiceNote.recording
        noteBtn.active = note
        noteBtn.label = if (note) { val t = (System.currentTimeMillis() - VoiceNote.startedAt) / 1000; String.format(Locale.US, "%d:%02d", t / 60, t % 60) } else "Notatka"
        updateVol()
    }

    private fun updateVol() {
        val v = Vol.pct(this)
        val t = if (orient == 0) " $v%" else "$v%"
        if (volPill.text.toString() != t) volPill.text = t
        volScale.pct = v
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
        gravity = Gravity.CENTER; typeface = Fonts.extra; textSize = 13f; isClickable = true
        setTextColor(TXT)
    }

    private fun refresh() {
        if (!::shutter.isInitialized) return
        val all = Engine.athletesView
        val ptt = Prefs.talkMode == "ptt"
        val talking = if (ptt) Engine.pttActive else Engine.micOn
        micBtn.icon = if (talking && !Engine.fullMute) R.drawable.ic_mic else R.drawable.ic_mic_off
        micBtn.label = if (ptt) "Mów" else "Wyciszenie"
        micBtn.active = Engine.fullMute || (if (ptt) Engine.pttActive else !Engine.micOn)
        pontonBtn.active = Engine.allMute
        val stab = Prefs.stabChoice
        stabBtn.active = stab != "off"; stabBtn.label = stabName(stab)
        stabBtn.contentDescription = "Stabilizacja obrazu: ${if (stab == "off") "wyłączona" else stabName(stab)}, wybierz tryb (przytrzymaj: szczegóły obrazu)"
        stabBtn.dim = CamRec.recording != null
        val wind = Prefs.filmWind
        noiseBtn.active = wind != Wind.NONE; noiseBtn.label = if (wind == Wind.NONE) "Szum: wył." else "Szum: ${wind.label.lowercase()}"
        noiseBtn.contentDescription = "Wyciszanie: wiatr w filmie ${wind.label.lowercase()}, otwórz menu"
        sourceBtn.icon = if (Prefs.speaker) R.drawable.ic_volume_up else R.drawable.ic_headset; sourceBtn.label = if (Prefs.speaker) "Głośnik" else "Słuchawki"
        sourceBtn.contentDescription = "Źródło dźwięku: ${sourceBtn.label}, przełącz"
        applyMode()
        val on = all.count { it.status == "online" }
        val pt = if (orient == 0) " $on/${all.size}" else "$on/${all.size}"
        if (peoplePill.text.toString() != pt) peoplePill.text = pt
        peoplePill.contentDescription = "Połączeni: $on z ${all.size}, otwórz"
        brandName.text = roomName()
        brandSub.text = statusLine(); brandSub.setTextColor(0xE0FFFFFF.toInt())
        brand.contentDescription = "Panel pokoju" + if (Prefs.budgetShow && Budget.min >= 0) ". Nagrasz jeszcze ok. ${Budget.min} min" else ""
        val solo1 = if (Engine.soloCid != null) Engine.soloName else null
        banner(if (Engine.allMute) "PONTON – wyciszono wszystkich · dotknij, aby przywrócić" else if (Engine.fullMute) "Wyciszono wszystko · dotknij, aby przywrócić"
            else if (solo1 != null) (if (Engine.soloUp) "Mówisz tylko do: $solo1 · dotknij, aby wrócić" else "$solo1 bez połączenia, nikt Cię nie słyszy · dotknij, aby mówić do wszystkich") else null)
        updateRecTime()
        // kwadraty osób – przebudowa tylko przy zmianie (odświeżanie co 2 s gubiłoby dotknięcia)
        val sig = roomCode() + "#" + Engine.soloCid + "#" + Engine.signalOpen + "#" + all.joinToString("|") { "${it.cid}:${it.name}:${it.status}:${it.muted}:${it.sendOn}" }
        if (sig == listSig) return
        listSig = sig
        athBox.removeAllViews()
        val vertical = orient != 0
        val size = dp(42)
        val items = ArrayList<View>()
        // pokój: liczba połączonych (dotknij – panel pokoju)
        items.add(square().apply {
            text = "$on"; compoundDrawablePadding = 0; includeFontPadding = false
            setCompoundDrawables(null, ContextCompat.getDrawable(context, R.drawable.ic_group)?.mutate()?.apply { setBounds(0, 0, dp(18), dp(18)) }, null, null)
            textSize = 11f; setPadding(0, dp(2), 0, dp(2))
            compoundDrawableTintList = ColorStateList.valueOf(if (Engine.signalOpen) TXT else ACCENT)
            background = roundBg(GLASS, dp(12).toFloat())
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
                        cornerRadius = dp(12).toFloat()
                        if (off) { setColor(Color.TRANSPARENT); setStroke(dp(1), if (solo) ACCENT else LINE, dp(4).toFloat(), dp(3).toFloat()) } else setColor(if (solo) ACCENT else TILE)
                    }
                    setTextColor(if (off) (if (solo) ACCENT else MUT) else if (solo) INK else TXT)
                    contentDescription = "${a.name}${if (off) " – brak połączenia" else ""}: dotknij, aby wyciszyć; przytrzymaj, aby mówić tylko do tej osoby"
                    setOnClickListener { val m = a.muted; Engine.toggleAthleteMute(a.cid); if (m) Haptic.on() else Haptic.off() }
                    setOnLongClickListener { Engine.setSolo(if (solo) null else a.cid); Haptic.heavy(); true }
                }, FrameLayout.LayoutParams(-1, -1))
                if (warn) addView(View(context).apply { background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(ACCENT); setStroke(dp(2), BG) } },
                    FrameLayout.LayoutParams(dp(12), dp(12), Gravity.BOTTOM or Gravity.END))
            })
        }
        items.add(square().apply {
            setCompoundDrawablesWithIntrinsicBounds(0, R.drawable.ic_plus, 0, 0); setPadding(0, dp(8), 0, 0)
            compoundDrawableTintList = ColorStateList.valueOf(TXT)
            background = GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setStroke(dp(1), LINE) }
            contentDescription = "Zaproś zawodnika"
            setOnClickListener { inviteDialog() }
        })
        for (v in ordered(items)) athBox.addView(v, LinearLayout.LayoutParams(size, size).apply { if (vertical) { topMargin = dp(3); bottomMargin = dp(3) } else { marginStart = dp(3); marginEnd = dp(3) } })
    }

    private fun toggleRec() {
        if (CamRec.recording != null) { CamRec.stopRec() } else CamRec.startRec(this)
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
                row.send.imageTintList = ColorStateList.valueOf(if (a.sendOn) Color.WHITE else ACCENT)
                row.recv.setImageResource(if (a.muted) R.drawable.ic_volume_off else R.drawable.ic_volume_up)
                row.recv.imageTintList = ColorStateList.valueOf(if (a.muted) ACCENT else Color.WHITE)
                val solo = Engine.soloCid == a.cid
                row.solo.text = if (solo) "Mówisz tylko do tej osoby – dotknij, aby wrócić do wszystkich" else "Mów tylko do tej osoby"
                row.solo.background = roundBg(if (solo) ACCENT else col(R.color.card), dp(12).toFloat())
                row.solo.setTextColor(if (solo) INK else col(R.color.txt))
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
