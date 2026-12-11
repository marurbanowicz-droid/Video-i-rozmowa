package pl.trener.nawodzie

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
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
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * Ekran zawodnika (widok „G”): strefy – kto jest połączony, duży przycisk „Mówisz – dotknij, aby wyciszyć”,
 * głośność − / % / +, źródło dźwięku i wycisz wszystko, rozłącz.
 */
class AthleteActivity : AppCompatActivity(), Engine.Ui {
    private lateinit var title: TextView
    private lateinit var status: TextView
    private lateinit var roster: LinearLayout
    private lateinit var talk: FrameLayout
    private lateinit var talkIcon: ImageView
    private lateinit var talkTitle: TextView
    private lateinit var talkHint: TextView
    private lateinit var ripple: Ripple
    private lateinit var volPct: TextView
    private lateinit var volBar: View
    private lateinit var srcBtn: LinearLayout
    private lateinit var srcIcon: ImageView
    private lateinit var srcText: TextView
    private lateinit var allBtn: LinearLayout
    private lateinit var allIcon: ImageView
    private lateinit var allText: TextView
    private lateinit var dataTxt: TextView
    private var rosterSig = ""

    override fun dispatchKeyEvent(event: KeyEvent): Boolean = Controls.dispatch(event) || super.dispatchKeyEvent(event)

    private fun zone() = LinearLayout(this).apply { background = roundBg(ZONE, dp(16).toFloat()); setPadding(dp(6), dp(6), dp(6), dp(6)) }

    private fun tile(icon: Int, label: String, onClick: () -> Unit): Triple<LinearLayout, ImageView, TextView> {
        val ic = ImageView(this).apply { setImageResource(icon); imageTintList = ColorStateList.valueOf(TXT) }
        val tx = text(label, 11f, TXT, bold = true).apply { gravity = Gravity.CENTER; letterSpacing = 0.04f }
        val box = object : LinearLayout(this) {
            override fun setPressed(pressed: Boolean) {
                if (pressed != isPressed) animate().scaleX(if (pressed) 0.95f else 1f).scaleY(if (pressed) 0.95f else 1f).setDuration(120).start()
                super.setPressed(pressed)
            }
        }.apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; isClickable = true
            background = roundBg(TILE, dp(12).toFloat()); setTag(R.id.bg_color, TILE)
            addView(ic, LinearLayout.LayoutParams(dp(22), dp(22)))
            addView(tx, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(4) })
            setOnClickListener { onClick() }
        }
        return Triple(box, ic, tx)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = BG; window.navigationBarColor = BG
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(BG)
            setPadding(dp(10), dp(12), dp(10), dp(14))
        }

        // nagłówek: pokój, stan połączenia, ustawienia
        title = text("Pokój", 22f, TXT, bold = true).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
        status = text("Łączenie…", 13f, MUT)
        val (setBtn, _, _) = tile(R.drawable.ic_settings, "USTAWIENIA") { startActivity(Intent(this, SettingsActivity::class.java).putExtra("coach", false)) }
        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(6), 0, 0, 0)
            addView(LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; addView(title); addView(status) }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(setBtn, LinearLayout.LayoutParams(dp(84), dp(56)))
        }, lp())

        // kto jest połączony
        roster = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(zone().apply { orientation = LinearLayout.VERTICAL; addView(roster, LinearLayout.LayoutParams(-1, -2)) }, lp(top = dp(10)))

        // duży przycisk mówienia
        ripple = Ripple(this)
        talkIcon = ImageView(this)
        talkTitle = text("", 26f, INK, bold = true).apply { gravity = Gravity.CENTER }
        talkHint = text("", 14f, INK, bold = true).apply { gravity = Gravity.CENTER }
        val face = object : LinearLayout(this) {
            override fun setPressed(pressed: Boolean) {
                if (pressed != isPressed) animate().scaleX(if (pressed) 0.94f else 1f).scaleY(if (pressed) 0.94f else 1f).setDuration(if (pressed) 90 else 200).start()
                super.setPressed(pressed)
            }
        }.apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; isClickable = true
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(ACCENT) }; setTag(R.id.bg_color, ACCENT)
            addView(talkIcon, LinearLayout.LayoutParams(dp(48), dp(48)))
            addView(talkTitle, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(6) })
            addView(talkHint, LinearLayout.LayoutParams(dp(180), -2).apply { topMargin = dp(2) })
            setOnClickListener {
                if (Prefs.talkMode == "ptt") return@setOnClickListener
                if (Engine.fullMute) { Engine.toggleFullMute(); Haptic.on(); return@setOnClickListener }
                val m = !Engine.athMuted; Engine.setAthMuted(m); if (m) Haptic.off() else Haptic.on()
            }
            setOnTouchListener { v, e ->
                if (Prefs.talkMode != "ptt") return@setOnTouchListener false
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { Engine.setPtt(true); Notifier.beep("ptt"); Haptic.on(); v.isPressed = true }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { Engine.setPtt(false); Notifier.beep("ptt_off"); Haptic.tick(); v.isPressed = false }
                }
                true
            }
        }
        talk = FrameLayout(this).apply {
            addView(ripple, FrameLayout.LayoutParams(dp(280), dp(280), Gravity.CENTER))
            addView(face, FrameLayout.LayoutParams(dp(236), dp(236), Gravity.CENTER))
        }
        root.addView(talk, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(8); bottomMargin = dp(8) })

        // głośność − % +
        fun volBtn(t: String, up: Boolean) = PressText(this).apply {
            text = t; setTextColor(TXT); textSize = 30f; gravity = Gravity.CENTER; isClickable = true
            background = roundBg(TILE, dp(12).toFloat())
            contentDescription = if (up) "Głośniej" else "Ciszej"
            setOnClickListener { if (up) Vol.up(this@AthleteActivity) else Vol.down(this@AthleteActivity); Haptic.tick(); refresh() }
        }
        volPct = text("", 28f, TXT, bold = true).apply { gravity = Gravity.CENTER }
        volBar = View(this).apply { background = roundBg(TXT, dp(2).toFloat()) }
        val track = FrameLayout(this).apply {
            background = roundBg(LINE, dp(2).toFloat())
            addView(volBar, FrameLayout.LayoutParams(0, -1))
        }
        root.addView(zone().apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(volBtn("−", false), LinearLayout.LayoutParams(dp(84), dp(64)))
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
                addView(volPct)
                addView(track, LinearLayout.LayoutParams(-1, dp(4)).apply { topMargin = dp(6); marginStart = dp(16); marginEnd = dp(16) })
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(volBtn("+", true), LinearLayout.LayoutParams(dp(84), dp(64)))
        }, lp(top = dp(4)))

        // źródło dźwięku i wycisz wszystko
        tile(R.drawable.ic_headset, "") { Prefs.speaker = !Prefs.speaker; AudioRouter.apply(); Haptic.tick(); refresh(); Engine.reportSettings() }
            .let { srcBtn = it.first; srcIcon = it.second; srcText = it.third }
        tile(R.drawable.ic_volume_off, "") { val was = Engine.fullMute; Engine.toggleFullMute(); if (was) Haptic.on() else Haptic.heavy() }
            .let { allBtn = it.first; allIcon = it.second; allText = it.third }
        root.addView(zone().apply {
            orientation = LinearLayout.HORIZONTAL
            addView(srcBtn, LinearLayout.LayoutParams(0, dp(60), 1f).apply { marginEnd = dp(3) })
            addView(allBtn, LinearLayout.LayoutParams(0, dp(60), 1f).apply { marginStart = dp(3) })
        }, lp(top = dp(10)))

        // rozłącz
        root.addView(PressText(this).apply {
            text = "Rozłącz"; setTextColor(ROSE); textSize = 15f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER; isClickable = true
            setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_power, 0, 0, 0); compoundDrawablePadding = dp(8)
            compoundDrawableTintList = ColorStateList.valueOf(ROSE)
            background = GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setStroke(dp(1), LINE) }
            setOnClickListener { leave() }
        }, lp(h = dp(50), top = dp(10)).apply { gravity = Gravity.CENTER })
        dataTxt = text("", 11f, MUT).apply { gravity = Gravity.CENTER }
        root.addView(dataTxt, lp(top = dp(6)))

        setContentView(ScrollView(this).apply { isFillViewport = true; setBackgroundColor(BG); addView(root) })
        root.minimumHeight = resources.displayMetrics.heightPixels - dp(60)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { moveTaskToBack(true); Notifier.toast("Połączenie działa w tle") }
        })
        askBatteryOnce()
    }

    override fun onStart() { super.onStart(); Engine.addUi(this); refresh() }
    override fun onStop() { Engine.removeUi(this); ripple.running = false; super.onStop() }

    override fun onEngineChanged() {
        if (!Engine.active) { finish(); return }
        refresh()
    }

    private fun person(name: String, state: Int): View {
        // state: 0 połączony, 1 mówi / trener na łączu, 2 brak połączenia
        val off = state == 2
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(12), 0, dp(10), 0)
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                if (off) { setColor(Color.TRANSPARENT); setStroke(dp(1), LINE, dp(4).toFloat(), dp(3).toFloat()) } else setColor(TILE)
            }
            addView(View(context).apply { background = GradientDrawable().apply { shape = GradientDrawable.OVAL; if (off) setStroke(dp(1), MUT) else setColor(ACCENT) } },
                LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(8) })
            addView(text(name, 14f, if (off) MUT else TXT, bold = true).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }, LinearLayout.LayoutParams(0, -2, 1f))
            if (off) addView(text("brak", 11f, MUT))
        }
    }

    private fun refresh() {
        if (!::title.isInitialized) return
        title.text = Engine.athRoomName.ifEmpty { "Pokój" }
        status.text = (if (Engine.athLink) "Połączono" else Engine.athStatus) + " · kod ${Engine.athCode}"
        status.setTextColor(if (Engine.athLink) ACCENT else if (Engine.athStatus.contains("Utracono")) ROSE else MUT)

        // osoby: 2 kolumny
        val people = ArrayList<Pair<String, Int>>()
        people.add("Trener" to if (Engine.athLink) 0 else 2)
        for (x in Engine.athRoster) {
            val label = when {
                x.id == Prefs.cid -> "${x.name} (Ty)"
                Engine.athCross && x.id in Engine.meshUp -> "${x.name} · słychać"
                else -> x.name
            }
            people.add(label to if (x.on) 0 else 2)
        }
        val sig = people.joinToString("|") { "${it.first}:${it.second}" }
        if (sig != rosterSig) {
            rosterSig = sig
            roster.removeAllViews()
            people.chunked(2).forEachIndexed { i, row ->
                roster.addView(LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    row.forEachIndexed { j, (n, s) -> addView(person(n, s), LinearLayout.LayoutParams(0, dp(44), 1f).apply { if (j == 0) marginEnd = dp(3) else marginStart = dp(3) }) }
                    if (row.size == 1) addView(View(context), LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginStart = dp(3) })
                }, LinearLayout.LayoutParams(-1, -2).apply { if (i > 0) topMargin = dp(6) })
            }
        }

        // duży przycisk
        val ptt = Prefs.talkMode == "ptt"
        val talking = !Engine.fullMute && (if (ptt) Engine.pttActive else !Engine.athMuted)
        val face = talk.getChildAt(1)
        val bg = when { talking -> ACCENT; else -> ZONE }
        face.animBg(bg, 220)
        (face.background as? GradientDrawable)?.setStroke(if (talking) 0 else dp(2), if (talking) Color.TRANSPARENT else ROSE)
        val fg = if (talking) INK else ROSE
        talkIcon.setImageResource(if (talking) R.drawable.ic_mic else R.drawable.ic_mic_off)
        talkIcon.imageTintList = ColorStateList.valueOf(fg)
        talkTitle.setTextColor(fg); talkHint.setTextColor(if (talking) INK else TXT)
        when {
            Engine.fullMute -> { talkTitle.text = "Wyciszono"; talkHint.text = "wszystko – dotknij, aby przywrócić" }
            ptt -> { talkTitle.text = if (Engine.pttActive) "Mówisz" else "Przytrzymaj"; talkHint.text = if (Engine.pttActive) "puść, aby skończyć" else "aby mówić" }
            Engine.athMuted -> { talkTitle.text = "Wyciszony"; talkHint.text = "– dotknij, aby mówić" }
            else -> { talkTitle.text = "Mówisz"; talkHint.text = "– dotknij, aby wyciszyć" }
        }
        ripple.running = talking

        // głośność
        val pct = Vol.pct(this)
        volPct.text = "$pct%"
        (volBar.parent as? View)?.let { tr -> tr.post { volBar.layoutParams = FrameLayout.LayoutParams((tr.width * pct / 100f).toInt(), FrameLayout.LayoutParams.MATCH_PARENT) } }

        // źródło i wycisz wszystko
        srcIcon.setImageResource(if (Prefs.speaker) R.drawable.ic_volume_up else R.drawable.ic_headset)
        srcText.text = if (Prefs.speaker) "ŹRÓDŁO · GŁOŚNIK" else "ŹRÓDŁO · SŁUCHAWKI"
        allBtn.animBg(if (Engine.fullMute) ROSE else TILE)
        allIcon.setImageResource(if (Engine.fullMute) R.drawable.ic_volume_up else R.drawable.ic_volume_off)
        allIcon.imageTintList = ColorStateList.valueOf(if (Engine.fullMute) INK else TXT)
        allText.setTextColor(if (Engine.fullMute) INK else TXT)
        allText.text = if (Engine.fullMute) "PRZYWRÓĆ DŹWIĘK" else "WYCISZ WSZYSTKO"

        val tot = Engine.bytesSent + Engine.bytesRecv
        dataTxt.text = "Dane w tej sesji: ${fmtBytes(tot)} · działa też przy zgaszonym ekranie"
    }

    private fun leave() {
        MaterialAlertDialogBuilder(this).setMessage("Rozłączyć się z trenerem?")
            .setPositiveButton("Rozłącz") { _, _ -> SessionService.endSession(this) }
            .setNegativeButton("Anuluj", null).show()
    }

    /** Fale wokół przycisku, gdy mikrofon jest włączony. */
    private class Ripple(ctx: Context) : View(ctx) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2f * ctx.resources.displayMetrics.density; color = ACCENT }
        private var t = 0f
        private val anim = ValueAnimator.ofFloat(0f, 1f).setDuration(2000).apply {
            repeatCount = ValueAnimator.INFINITE; interpolator = LinearInterpolator()
            addUpdateListener { t = it.animatedValue as Float; invalidate() }
        }
        var running = false
            set(v) { if (field == v) return; field = v; if (v) anim.start() else { anim.cancel(); invalidate() } }
        override fun onDraw(c: Canvas) {
            if (!running) return
            val base = width * 0.42f; val max = width * 0.5f
            for (k in 0..1) {
                val f = (t + k * 0.5f) % 1f
                p.alpha = ((1f - f) * 150).toInt()
                c.drawCircle(width / 2f, height / 2f, base + (max - base) * f, p)
            }
        }
    }
}
