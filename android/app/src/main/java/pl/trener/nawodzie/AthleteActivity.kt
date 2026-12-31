package pl.trener.nawodzie

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * Ekran zawodnika (makieta J4): kto jest połączony, duży przycisk „Mówisz – dotknij, aby wyciszyć”, głośność − / % / +,
 * źródło dźwięku, wycisz wszystko, rozłącz. Poziomo duży przycisk stoi po lewej, reszta po prawej.
 * Po chwili bez dotykania ekran gaśnie i blokuje się ([LockView]).
 */
class AthleteActivity : AppCompatActivity(), Engine.Ui {
    private lateinit var title: TextView
    private lateinit var status: TextView
    private lateinit var roster: LinearLayout
    private lateinit var face: LinearLayout
    private lateinit var talkIcon: ImageView
    private lateinit var talkTitle: TextView
    private lateinit var talkHint: TextView
    private lateinit var ripple: Ripple
    private lateinit var volPct: TextView
    private lateinit var volTicks: Ticks
    private lateinit var phonesBtn: TextView
    private lateinit var spkBtn: TextView
    private lateinit var allBtn: TextView
    private lateinit var dataTxt: TextView
    private var rosterSig = ""
    private var builtAccent = 0

    // ---------------- blokada ekranu ----------------
    private lateinit var lock: LockView
    private var resumed = false
    private var pausedAt = 0L
    private val lockR = Runnable { if (mayLock()) { locked = true; lock.lock(1800); Haptic.tick(); lockMode() } }
    /** Sekundy bez dotykania do blokady (0 – wyłączona). W trybie push-to-talk przycisk na ekranie musi być stale pod ręką. */
    private fun lockSec() = if (Prefs.talkMode == "ptt") 0 else Prefs.athLock
    private fun mayLock() = !locked && resumed && hasWindowFocus() && lockSec() > 0 && Engine.active
    private fun armLock() { mainHandler.removeCallbacks(lockR); if (mayLock()) mainHandler.postDelayed(lockR, lockSec() * 1000L) }

    /** Paski systemu, jasność i obracanie zależnie od blokady. */
    private fun lockMode() {
        val black = locked && lock.dark
        window.attributes = window.attributes.apply { screenBrightness = if (black) 0.01f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE }
        androidx.core.view.WindowInsetsControllerCompat(window, window.decorView).apply {
            systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (locked) hide(androidx.core.view.WindowInsetsCompat.Type.systemBars()) else show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        }
        // w kieszeni telefon się obraca – czarny ekran nie ma czego przebudowywać
        requestedOrientation = if (black) android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LOCKED else android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        ripple.running = talkingNow() && !locked
    }

    /** Z włączoną blokadą aplikacji boczny klawisz pokazuje od razu ten ekran, a nie blokadę telefonu z kodem. */
    @Suppress("DEPRECATION")
    private fun overKeyguard(on: Boolean) {
        if (android.os.Build.VERSION.SDK_INT >= 27) setShowWhenLocked(on)
        else if (on) window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED) else window.clearFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
    }
    private val screenRx = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            // tylko gdy to ten ekran był przed chwilą na wierzchu
            if (lockSec() > 0 && Prefs.athLockKey && Engine.active && (resumed || android.os.SystemClock.elapsedRealtime() - pausedAt < 2000)) { locked = true; lock.darkNow(); lockMode() }
        }
    }
    private fun talkingNow() = !Engine.fullMute && (if (Prefs.talkMode == "ptt") Engine.pttActive else !Engine.athMuted)

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean { if (!locked) armLock(); return super.dispatchTouchEvent(ev) }
    override fun onWindowFocusChanged(hasFocus: Boolean) { super.onWindowFocusChanged(hasFocus); if (hasFocus && !locked) armLock() else mainHandler.removeCallbacks(lockR) }
    override fun onResume() {
        super.onResume(); resumed = true; overKeyguard(lockSec() > 0 && Prefs.athLockKey)
        if (locked) { if (lock.visibility != View.VISIBLE) lock.lock(4000) else lock.wake(); lockMode() } else armLock()
    }
    override fun onPause() { resumed = false; pausedAt = android.os.SystemClock.elapsedRealtime(); mainHandler.removeCallbacks(lockR); super.onPause() }
    override fun onDestroy() {
        try { unregisterReceiver(screenRx) } catch (_: Exception) {}
        if (isFinishing) locked = false
        super.onDestroy()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean = Controls.dispatch(event) || super.dispatchKeyEvent(event)

    private fun label(t: String, sp: Float, color: Int = TXT, face: Typeface = Fonts.extra) = PressText(this).apply {
        text = t; textSize = sp; typeface = face; setTextColor(color); gravity = Gravity.CENTER; includeFontPadding = false; maxLines = 1
    }
    private fun TextView.icon(id: Int, color: Int) {
        val d = ContextCompat.getDrawable(context, id)?.mutate()?.apply { setBounds(0, 0, dp(18), dp(18)); setTint(color) }
        setCompoundDrawables(d, null, null, null); compoundDrawablePadding = dp(6)
    }
    /** Przycisk z ikoną i napisem razem na środku. */
    private fun mid(v: TextView) = FrameLayout(this).apply {
        background = roundBg(SOFT, dp(26).toFloat()); setTag(R.id.bg_color, SOFT)
        v.isClickable = false; addView(v, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER)); isClickable = true
    }
    private fun bgOf(v: TextView) = v.parent as View

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        applyAccent()
        super.onCreate(savedInstanceState)
        builtAccent = ACCENT
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = TOP; window.navigationBarColor = BG
        val wide = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

        // nagłówek: pokój, stan połączenia, ustawienia
        title = label("Pokój", 17f).apply { gravity = Gravity.START; ellipsize = android.text.TextUtils.TruncateAt.END }
        status = label("Łączenie…", 11f, MUT, Fonts.bold).apply { maxLines = 2; gravity = Gravity.START; ellipsize = android.text.TextUtils.TruncateAt.END }
        val leaveBtn = label("Rozłącz", 14f, ACCENT).apply { icon(R.drawable.ic_power, ACCENT); setPadding(dp(16), 0, dp(16), 0); isClickable = true; setOnClickListener { Haptic.tick(); leave() } }
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(ImageView(context).apply { setImageResource(R.drawable.ic_sail); imageTintList = ColorStateList.valueOf(ACCENT) }, LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(9) })
            addView(LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; addView(title); addView(status, lp(top = dp(4))) }, LinearLayout.LayoutParams(0, -2, 1f))
            if (wide) addView(leaveBtn, LinearLayout.LayoutParams(-2, dp(46)))
            addView(FrameLayout(context).apply {
                background = roundBg(TILE, dp(23).toFloat()); isClickable = true; contentDescription = "Ustawienia"
                addView(ImageView(context).apply { setImageResource(R.drawable.ic_settings); imageTintList = ColorStateList.valueOf(TXT) }, FrameLayout.LayoutParams(dp(21), dp(21), Gravity.CENTER))
                setOnClickListener { Haptic.tick(); startActivity(Intent(this@AthleteActivity, SettingsActivity::class.java).putExtra("coach", false)) }
            }, LinearLayout.LayoutParams(dp(46), dp(46)))
        }
        roster = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // duży przycisk mówienia
        val scr = resources.displayMetrics
        val orb = if (wide) minOf(dp(296), scr.heightPixels - dp(56)) else dp(280)
        ripple = Ripple(this)
        talkIcon = ImageView(this)
        talkTitle = label("", 28f, INK); talkHint = label("", 14f, INK, Fonts.bold).apply { maxLines = 2 }
        face = object : LinearLayout(this) {
            override fun setPressed(pressed: Boolean) {
                if (pressed != isPressed) animate().scaleX(if (pressed) 0.94f else 1f).scaleY(if (pressed) 0.94f else 1f).setDuration(if (pressed) 90 else 200).start()
                super.setPressed(pressed)
            }
        }.apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; isClickable = true
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(ACCENT) }; setTag(R.id.bg_color, ACCENT)
            addView(talkIcon, LinearLayout.LayoutParams(dp(46), dp(46)))
            addView(talkTitle, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(8) })
            addView(talkHint, LinearLayout.LayoutParams(dp(180), -2).apply { topMargin = dp(6) })
            setOnClickListener {
                if (Prefs.talkMode == "ptt") return@setOnClickListener
                if (Engine.fullMute) { Engine.toggleFullMute(); Haptic.on(); return@setOnClickListener }
                val m = !Engine.athMuted; Engine.setAthMuted(m); if (m) Haptic.off() else Haptic.on()
            }
            setOnTouchListener { v, e ->
                if (Prefs.talkMode != "ptt") return@setOnTouchListener false
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { v.parent.requestDisallowInterceptTouchEvent(true); Engine.setPtt(true); Notifier.beep("ptt"); Haptic.on(); v.isPressed = true }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { Engine.setPtt(false); Notifier.beep("ptt_off"); Haptic.tick(); v.isPressed = false }
                }
                true
            }
        }
        val talk = FrameLayout(this).apply {
            clipChildren = false
            addView(ripple, FrameLayout.LayoutParams(orb, orb, Gravity.CENTER))
            addView(face, FrameLayout.LayoutParams((orb * 0.815f).toInt(), (orb * 0.815f).toInt(), Gravity.CENTER))
        }

        // głośność − % +
        fun volBtn(t: String, up: Boolean) = label(t, 30f, face = Fonts.semi).apply {
            isClickable = true; background = roundBg(SOFT, dp(34).toFloat()); contentDescription = if (up) "Głośniej" else "Ciszej"
            setOnClickListener { if (up) Vol.up(this@AthleteActivity) else Vol.down(this@AthleteActivity); Haptic.on(); refresh() }
        }
        volPct = label("", 32f).apply { fontFeatureSettings = "tnum" }
        volTicks = Ticks(this)
        val vol = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(volBtn("−", false), LinearLayout.LayoutParams(dp(68), dp(68)))
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
                addView(label("GŁOŚNOŚĆ", 10f, MUT, Fonts.bold).apply { letterSpacing = 0.1f })
                addView(volPct, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(4) })
                addView(volTicks, LinearLayout.LayoutParams(dp(170), dp(14)).apply { topMargin = dp(8) })
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(volBtn("+", true), LinearLayout.LayoutParams(dp(68), dp(68)))
        }

        // źródło dźwięku i wycisz wszystko
        fun src(spk: Boolean) { if (Prefs.speaker == spk) return; Prefs.speaker = spk; AudioRouter.apply(); Haptic.on(); refresh(); Engine.reportSettings() }
        phonesBtn = label("Słuchawki", 13f); spkBtn = label("Głośnik", 13f); allBtn = label("", 13f)
        val source = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; background = roundBg(SOFT, dp(26).toFloat()); setPadding(dp(4), dp(4), dp(4), dp(4))
            addView(mid(phonesBtn).apply { setOnClickListener { src(false) } }, LinearLayout.LayoutParams(0, -1, 1.15f))
            addView(mid(spkBtn).apply { setOnClickListener { src(true) } }, LinearLayout.LayoutParams(0, -1, 1f))
        }
        val all = mid(allBtn).apply { setOnClickListener { val was = Engine.fullMute; Engine.toggleFullMute(); if (was) Haptic.on() else Haptic.heavy() } }
        dataTxt = label("", 11f, MUT, Fonts.semi).apply { maxLines = 2 }

        val shell: View
        if (wide) {
            val right = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                addView(head, lp()); addView(roster, lp(top = dp(10)))
                addView(View(context), LinearLayout.LayoutParams(1, 0, 1f))
                addView(vol, lp(top = dp(10)))
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    addView(source, LinearLayout.LayoutParams(0, dp(52), 1.35f).apply { marginEnd = dp(8) }); addView(all, LinearLayout.LayoutParams(0, dp(52), 1f))
                }, lp(top = dp(10)))
                addView(dataTxt, lp(top = dp(8)))
            }
            shell = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(24), dp(10), dp(28), dp(10))
                addView(talk, LinearLayout.LayoutParams(orb, orb).apply { marginEnd = dp(28) })
                addView(ScrollView(context).apply { isFillViewport = true; isVerticalScrollBarEnabled = false; addView(right) }, LinearLayout.LayoutParams(0, -1, 1f))
            }
        } else {
            shell = ScrollView(this).apply {
                isFillViewport = true; isVerticalScrollBarEnabled = false
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(12), dp(20), dp(14))
                    addView(head, lp()); addView(roster, lp(top = dp(18)))
                    addView(talk, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(10); bottomMargin = dp(10) }); talk.minimumHeight = orb
                    addView(vol, lp())
                    addView(source, lp(h = dp(52), top = dp(16)))
                    addView(LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                        addView(all, LinearLayout.LayoutParams(0, dp(52), 1.2f)); addView(leaveBtn, LinearLayout.LayoutParams(-2, dp(52)).apply { marginStart = dp(12) })
                    }, lp(top = dp(10)))
                    addView(dataTxt, lp(top = dp(10)))
                })
            }
        }
        shell.background = GradientDrawable(if (wide) GradientDrawable.Orientation.LEFT_RIGHT else GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(TOP, BG))
        setContentView(shell)
        lock = LockView(this).apply {
            onDark = { lockMode() }
            onOpen = { locked = false; lockMode(); armLock() }
        }
        (window.decorView as android.view.ViewGroup).addView(lock, android.view.ViewGroup.LayoutParams(-1, -1))
        if (locked) lock.cover()
        androidx.core.content.ContextCompat.registerReceiver(this, screenRx, android.content.IntentFilter(Intent.ACTION_SCREEN_OFF), androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { if (locked) { lock.wake(); return }; moveTaskToBack(true); Notifier.toast("Połączenie działa w tle") }
        })
        askBatteryOnce()
    }

    override fun onStart() { super.onStart(); if (builtAccent != ACCENT) { recreate(); return }; Engine.addUi(this); refresh() }
    override fun onStop() { Engine.removeUi(this); ripple.running = false; super.onStop() }

    override fun onEngineChanged() {
        if (!Engine.active) { finish(); return }
        refresh()
    }

    private fun initials(n: String): String {
        val p = n.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        return (if (p.size >= 2) "${p[0][0]}${p[1][0]}" else p.firstOrNull()?.take(2) ?: "?").uppercase()
    }

    private fun person(name: String, sub: String, on: Boolean, lead: Boolean): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        addView(label(initials(name), 12f, if (!on) MUT else if (lead) INK else TXT).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(11).toFloat()
                if (on) setColor(if (lead) ACCENT else TILE) else { setColor(Color.TRANSPARENT); setStroke(dp(1), MUT, dp(4).toFloat(), dp(3).toFloat()) }
            }
        }, LinearLayout.LayoutParams(dp(38), dp(38)).apply { marginEnd = dp(10) })
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(label(name, 15f, if (on) TXT else MUT, Fonts.bold).apply { gravity = Gravity.START; ellipsize = android.text.TextUtils.TruncateAt.END })
            addView(label(sub, 9.5f, MUT, Fonts.bold).apply { gravity = Gravity.START; letterSpacing = 0.08f }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(3) })
        }, LinearLayout.LayoutParams(0, -2, 1f))
    }

    private fun refresh() {
        if (!::dataTxt.isInitialized) return
        title.text = Engine.athRoomName.ifEmpty { "Pokój" }
        status.text = (if (Engine.athLink) "Połączono z trenerem" else Engine.athStatus) + " · kod ${Engine.athCode}" + if (FilmVoice.recordingMe) "\nTrener nagrywa film z Twoim głosem" else ""
        status.setTextColor(if (!Engine.athLink && Engine.athStatus.contains("Utracono")) ACCENT else MUT)

        // osoby: 2 kolumny
        class P(val name: String, val sub: String, val on: Boolean, val lead: Boolean)
        val people = ArrayList<P>()
        fun st(on: Boolean) = if (on) "POŁĄCZONO" else "BRAK POŁĄCZENIA"
        people.add(P("Trener", st(Engine.athLink), Engine.athLink, true))
        for (x in Engine.athRoster) {
            val me = x.id == Prefs.cid
            people.add(P(if (me) "${x.name} (Ty)" else x.name, if (!me && x.on && Engine.athCross && x.id in Engine.meshUp) "SŁYCHAĆ" else st(x.on), x.on, false))
        }
        val sig = people.joinToString("|") { "${it.name}:${it.sub}" }
        if (sig != rosterSig) {
            rosterSig = sig
            roster.removeAllViews()
            people.chunked(2).forEachIndexed { i, row ->
                roster.addView(LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    for (p in row) addView(person(p.name, p.sub, p.on, p.lead), LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
                    if (row.size == 1) addView(View(context), LinearLayout.LayoutParams(0, 1, 1f).apply { marginEnd = dp(8) })
                }, lp(top = if (i > 0) dp(12) else 0))
            }
        }

        // duży przycisk
        val ptt = Prefs.talkMode == "ptt"
        val talking = talkingNow()
        face.animBg(if (talking) ACCENT else 0xFF0E1B23.toInt(), 220)
        (face.background as? GradientDrawable)?.setStroke(if (talking) 0 else dp(3), if (talking) Color.TRANSPARENT else ACCENT)
        val fg = if (talking) INK else ACCENT
        talkIcon.setImageResource(if (talking) R.drawable.ic_mic else R.drawable.ic_mic_off)
        talkIcon.imageTintList = ColorStateList.valueOf(fg)
        talkTitle.setTextColor(fg); talkHint.setTextColor(if (talking) INK else TXT)
        when {
            Engine.fullMute -> { talkTitle.text = "Wyciszono"; talkHint.text = "wszystko – dotknij,\naby przywrócić" }
            ptt -> { talkTitle.text = if (Engine.pttActive) "Mówisz" else "Przytrzymaj"; talkHint.text = if (Engine.pttActive) "puść, aby skończyć" else "aby mówić" }
            Engine.athMuted -> { talkTitle.text = "Wyciszony"; talkHint.text = "dotknij, aby mówić" }
            else -> { talkTitle.text = "Mówisz"; talkHint.text = "dotknij, aby wyciszyć" }
        }
        ripple.running = talking && !locked
        lock.state(if (Engine.fullMute) "Wyciszono" else if (talking) "Mówisz" else "Wyciszony", talking,
            if (Engine.athLink) "Połączono z trenerem" else Engine.athStatus, !Engine.athLink)
        if (locked && ptt) { locked = false; lock.release(); lockMode() }     // trener włączył push-to-talk

        val pct = Vol.pct(this)
        volPct.text = "$pct%"; volTicks.pct = pct

        fun seg(v: TextView, icon: Int, on: Boolean) { bgOf(v).animBg(if (on) ACCENT else SOFT); v.setTextColor(if (on) INK else TXT); v.icon(icon, if (on) INK else TXT) }
        seg(phonesBtn, R.drawable.ic_headset, !Prefs.speaker); seg(spkBtn, R.drawable.ic_volume_up, Prefs.speaker)
        allBtn.text = if (Engine.fullMute) "Przywróć dźwięk" else "Wycisz wszystko"
        seg(allBtn, if (Engine.fullMute) R.drawable.ic_volume_up else R.drawable.ic_volume_off, Engine.fullMute)

        dataTxt.text = "Dane w tej sesji: ${fmtBytes(Engine.bytesSent + Engine.bytesRecv)} · działa też przy zgaszonym ekranie"
    }

    private fun leave() {
        MaterialAlertDialogBuilder(this).setMessage("Rozłączyć się z trenerem?")
            .setPositiveButton("Rozłącz") { _, _ -> SessionService.endSession(this) }
            .setNegativeButton("Anuluj", null).show()
    }

    /** Podziałka wokół przycisku i rozchodzący się pierścień, gdy mikrofon jest włączony. */
    private class Ripple(ctx: Context) : View(ctx) {
        private val d = ctx.resources.displayMetrics.density
        private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2f * d; color = ACCENT }
        private val tk = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.4f * d; strokeCap = Paint.Cap.ROUND; color = TXT }
        private var t = 0f
        private val anim = ValueAnimator.ofFloat(0f, 1f).setDuration(1900).apply {
            repeatCount = ValueAnimator.INFINITE; interpolator = DecelerateInterpolator()
            addUpdateListener { t = it.animatedValue as Float; invalidate() }
        }
        var running = false
            set(v) { if (field == v) return; field = v; if (v) anim.start() else { anim.cancel(); invalidate() } }
        override fun onDetachedFromWindow() { anim.cancel(); super.onDetachedFromWindow() }
        override fun onDraw(c: Canvas) {
            val m = width / 2f
            for (i in 0 until 72) {
                val big = i % 6 == 0
                tk.alpha = if (big) 217 else 102
                c.save(); c.rotate(i * 5f, m, m); c.drawLine(m, d, m, (if (big) 10 else 6) * d, tk); c.restore()
            }
            if (running) { p.alpha = ((1f - t) * 170).toInt(); c.drawCircle(m, m, m * (0.815f + 0.13f * t), p) }
        }
    }

    /** Pozioma podziałka głośności. */
    private class Ticks(ctx: Context) : View(ctx) {
        private val d = ctx.resources.displayMetrics.density
        private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
        var pct = 0
            set(v) { if (field != v) { field = v; invalidate() } }
        override fun onDraw(c: Canvas) {
            for (i in 0..20) {
                val x = 2 * d + (width - 4 * d) * i / 20f; val m = i % 5 == 0
                p.color = if (i * 5 <= pct) ACCENT else TXT; p.alpha = if (i * 5 <= pct) 255 else 120; p.strokeWidth = (if (m) 2.2f else 1.5f) * d
                c.drawLine(x, if (m) d else 4 * d, x, height - d, p)
            }
        }
    }

    private companion object {
        /** Blokada przeżywa przebudowę ekranu po obróceniu telefonu; znika z końcem sesji. */
        var locked = false
        const val SOFT = 0xFF1C2A33.toInt()
        const val TOP = 0xFF122430.toInt()
    }
}
