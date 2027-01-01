package pl.trener.nawodzie

import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.DecelerateInterpolator
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * Ustawienia: lista działów w kafelkach (podobne tematy razem), każdy dział na osobnym ekranie.
 * Wiersz pokazuje bieżącą wartość w kolorze akcentu; [ups] odświeża wartości i widoczność wierszy bez budowania ekranu od nowa.
 */
class SettingsActivity : AppCompatActivity(), SharedPreferences.OnSharedPreferenceChangeListener {
    private class Page(val id: String, val icon: Int, val color: Int, val title: String, val sub: String, val foot: String? = null, val body: () -> Unit)

    private var coach = true
    private var sec: String? = null
    private var homeY = 0
    private lateinit var host: FrameLayout
    private lateinit var tiles: List<List<Page>>
    private val ups = ArrayList<() -> Unit>()
    private var box: LinearLayout? = null           // ekran w budowie
    private var card: LinearLayout? = null          // kafelek w budowie
    private var updText: String? = null

    private val pickTree = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree()) { u ->
        if (u != null) { NoteStore.setTree(this, u); update() }
    }
    private val tick = object : Runnable { override fun run() { update(); mainHandler.postDelayed(this, 1500) } }
    private val ui = Engine.Ui { update() }
    private val camR = Runnable { if (CamRec.recording != null) Notifier.toast("Zmiana zadziała po zakończeniu nagrania"); CamRec.rebind() }
    private val recolor = Runnable { if (!isFinishing) recreate() }

    override fun onCreate(savedInstanceState: Bundle?) {
        applyAccent()
        super.onCreate(savedInstanceState)
        coach = intent?.getBooleanExtra("coach", true) ?: true
        sec = savedInstanceState?.getString("sec"); homeY = savedInstanceState?.getInt("homeY") ?: 0
        tiles = if (coach) coachPages() else athletePages()
        host = FrameLayout(this).apply { setBackgroundColor(col(R.color.bg)) }
        setContentView(host)
        show(sec, 0)
        savedInstanceState?.getInt("y")?.let { y -> scroll()?.post { scroll()?.scrollTo(0, y) } }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) { override fun handleOnBackPressed() = back() })
    }
    override fun onSaveInstanceState(o: Bundle) { super.onSaveInstanceState(o); o.putString("sec", sec); o.putInt("homeY", homeY); o.putInt("y", scroll()?.scrollY ?: 0) }
    override fun onResume() { super.onResume(); Prefs.sp.registerOnSharedPreferenceChangeListener(this); Engine.addUi(ui); mainHandler.post(tick) }
    override fun onPause() { Prefs.sp.unregisterOnSharedPreferenceChangeListener(this); Engine.removeUi(ui); mainHandler.removeCallbacks(tick); super.onPause() }

    private fun scroll() = host.getChildAt(host.childCount - 1) as? ScrollView
    private fun back() { if (sec == null) finish() else { Haptic.tick(); sec = null; show(null, -1) } }
    private fun open(p: Page) { Haptic.tick(); homeY = scroll()?.scrollY ?: 0; sec = p.id; show(p.id, 1) }
    private fun update() { for (u in ups) u() }

    // ================================================================ ekran
    /** [dir] 1 – wejście do działu, -1 – powrót do listy, 0 – bez animacji. */
    private fun show(id: String?, dir: Int) {
        ups.clear()
        val b = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(10), dp(12), dp(20)) }
        box = b
        val p = tiles.flatten().firstOrNull { it.id == id }
        if (p == null) home() else { header(p.title, p); p.body(); p.foot?.let { b.addView(tv(it, 13f, Fonts.semi, MUT), lp(top = dp(12)).apply { marginStart = dp(18); marginEnd = dp(18) }) } }
        update()
        val s = ScrollView(this).apply { isVerticalScrollBarEnabled = false; isFillViewport = true; addView(b) }
        val old = scroll()
        host.addView(s, FrameLayout.LayoutParams(-1, -1))
        if (p == null && homeY > 0) s.post { s.scrollTo(0, homeY) }
        if (old == null || dir == 0) { host.removeAllViews(); host.addView(s, FrameLayout.LayoutParams(-1, -1)); return }
        val w = host.width.toFloat()
        s.translationX = dir * w * 0.25f; s.alpha = 0f
        s.animate().translationX(0f).alpha(1f).setDuration(220).setInterpolator(DecelerateInterpolator()).start()
        for (i in 0 until host.childCount - 1) host.getChildAt(i).let { v -> v.animate().alpha(0f).setDuration(120).withEndAction { host.removeView(v) }.start() }
    }

    private fun home() {
        header("Ustawienia", null)
        for (t in tiles) tile { for (p in t) row(disc(p.icon, p.color, 42, 22), p.title, { p.sub }, 72, 66) { open(p) } }
        if (coach) tile {
            val d = ImageView(this).apply { setImageResource(R.drawable.ic_power); imageTintList = ColorStateList.valueOf(ACCENT); scaleType = ImageView.ScaleType.CENTER_INSIDE; setPadding(dp(10), dp(10), dp(10), dp(10))
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setStroke(dp(2), ACCENT) }; layoutParams = LinearLayout.LayoutParams(dp(42), dp(42)) }
            row(d, "Zakończ sesję", { "Rozłącza wszystkich i kończy nagranie" }, 72, 66, ACCENT, { Engine.role != Engine.Role.NONE }) { confirmEnd() }
        }
    }

    private fun confirmEnd() {
        Haptic.tick()
        MaterialAlertDialogBuilder(this).setMessage(if (CamRec.recording != null) "Zakończyć sesję? Trwające nagranie zostanie zapisane, a wszyscy zostaną rozłączeni." else "Zakończyć sesję i rozłączyć wszystkich?")
            .setPositiveButton("Zakończ") { _, _ -> SessionService.endSession(this); finish() }.setNegativeButton("Anuluj", null).show()
    }

    private fun tv(t: String, sp: Float, f: Typeface, c: Int) = TextView(this).apply { text = t; textSize = sp; typeface = f; setTextColor(c); includeFontPadding = false; setLineSpacing(dp(3).toFloat(), 1f) }

    private fun header(t: String, p: Page?) = box!!.addView(LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        addView(ImageView(context).apply {
            setImageResource(R.drawable.ic_back); imageTintList = ColorStateList.valueOf(TXT); scaleType = ImageView.ScaleType.CENTER
            background = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), null, roundBg(Color.WHITE, dp(24).toFloat())); contentDescription = "Wróć"; setOnClickListener { back() }
        }, LinearLayout.LayoutParams(dp(48), dp(48)))
        if (p != null) addView(disc(p.icon, p.color, 36, 19).apply { (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(10) })
        addView(tv(t, if (p == null) 25f else 21f, Fonts.extra, TXT).apply { if (android.os.Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true }, LinearLayout.LayoutParams(0, -2, 1f))
    }, lp(h = dp(56)))

    private fun disc(icon: Int, color: Int, size: Int, ic: Int) = ImageView(this).apply {
        setImageResource(icon); imageTintList = ColorStateList.valueOf(0xFF10161A.toInt()); val m = dp((size - ic) / 2); setPadding(m, m, m, m)
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) }; layoutParams = LinearLayout.LayoutParams(dp(size), dp(size))
    }

    // ================================================================ kafelki i wiersze
    private fun tile(head: String? = null, rows: () -> Unit) {
        if (head != null) box!!.addView(tv(head, 13f, Fonts.bold, MUT), lp(top = dp(18)).apply { marginStart = dp(18); marginEnd = dp(18) })
        val c = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = roundBg(col(R.color.card2), dp(24).toFloat()); clipToOutline = true }
        card = c; rows(); card = null
        box!!.addView(c, lp(top = if (head != null) dp(8) else dp(12)))
        // kreska tylko między widocznymi wierszami; pusty kafelek znika
        ups.add { var first = true; for (i in 0 until c.childCount) { val r = c.getChildAt(i) as LinearLayout; if (r.visibility == View.VISIBLE) { r.getChildAt(0).visibility = if (first) View.GONE else View.VISIBLE; first = false } }
            c.visibility = if (first) View.GONE else View.VISIBLE }
    }

    /** Wspólny szkielet: kreska u góry, pod nią [lead] · napisy · [end]. Zwraca wiersz z treścią. */
    private fun frame(lead: View?, t: String, tc: Int, lines: List<Pair<Int, () -> String?>>, end: View?, inset: Int, minH: Int, on: (() -> Boolean)?, vis: (() -> Boolean)?): LinearLayout {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(tv(t, if (lead != null) 17f else 16f, Fonts.bold, tc)) }
        for ((c, get) in lines) {
            val v = tv("", if (c == MUT) 13f else 14f, Fonts.semi, c); col.addView(v, lp(top = dp(3)))
            ups.add { val s = get(); v.visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE; if (s != null && v.text.toString() != s) v.text = s }
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = dp(minH)
            setPadding(dp(if (lead != null) 16 else 18), dp(11), dp(18), dp(11))
            if (lead != null) { addView(lead); (lead.layoutParams as LinearLayout.LayoutParams).marginEnd = dp(14) }
            addView(col, LinearLayout.LayoutParams(0, -2, 1f))
            if (end != null) { addView(end); (end.layoutParams as LinearLayout.LayoutParams).marginStart = dp(14) }
        }
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(View(context).apply { setBackgroundColor(0x14FFFFFF) }, LinearLayout.LayoutParams(-1, dp(1)).apply { marginStart = dp(inset); marginEnd = dp(18) })
            addView(body, lp())
        }
        card!!.addView(wrap, lp())
        if (vis != null) ups.add { wrap.visibility = if (vis()) View.VISIBLE else View.GONE }
        if (on != null) ups.add { val e = on(); body.isEnabled = e; body.alpha = if (e) 1f else 0.45f }
        return body
    }
    private fun LinearLayout.tap(f: () -> Unit) { background = RippleDrawable(ColorStateList.valueOf(0x24FFFFFF), null, ColorDrawable(Color.WHITE)); setOnClickListener { f() } }

    private fun row(lead: View, t: String, sub: () -> String, inset: Int, minH: Int, tc: Int = TXT, vis: (() -> Boolean)? = null, f: () -> Unit) = frame(lead, t, tc, listOf(MUT to sub), null, inset, minH, null, vis).tap(f)
    private fun chevron() = ImageView(this).apply { setImageResource(R.drawable.ic_chevron); imageTintList = ColorStateList.valueOf(0xFF7F8E98.toInt()); layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)) }

    /** Otwiera inny ekran, okno albo coś uruchamia. */
    private fun nav(t: String, v: (() -> String?)? = null, d: String? = null, on: (() -> Boolean)? = null, vis: (() -> Boolean)? = null, f: () -> Unit) =
        frame(null, t, TXT, listOfNotNull(v?.let { ACCENT to it }, d?.let { MUT to { it } }), chevron(), 18, 64, on, vis).tap { Haptic.tick(); f() }

    private fun sw(k: String, t: String, d: String?, def: Boolean, on: (() -> Boolean)? = null) {
        val g = Toggle(this).apply { layoutParams = LinearLayout.LayoutParams(dp(52), dp(30)) }
        val get = { Prefs.sp.getBoolean(k, def) }
        val r = frame(null, t, TXT, listOfNotNull(d?.let { MUT to { it } }), g, 18, 64, on, null)
        r.tap { val n = !get(); Prefs.sp.edit().putBoolean(k, n).apply(); if (n) Haptic.on() else Haptic.off(); update() }
        r.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(v: View, i: AccessibilityNodeInfo) { super.onInitializeAccessibilityNodeInfo(v, i); i.className = "android.widget.Switch"; i.isCheckable = true; @Suppress("DEPRECATION") i.isChecked = get() }
        }
        r.contentDescription = t + (d?.let { ". $it" } ?: "")
        ups.add { g.set(get()) }
    }

    /** Wybór z listy; [o] – wartość i nazwa. */
    private fun list(t: String, o: () -> List<Pair<String, String>>, get: () -> String, set: (String) -> Unit, d: (() -> String?)? = null, on: (() -> Boolean)? = null) =
        frame(null, t, TXT, listOfNotNull(ACCENT to { val v = get(); o().firstOrNull { it.first == v }?.second ?: v }, d?.let { MUT to it }), null, 18, 64, on, null).tap {
            Haptic.tick(); val l = o()
            MaterialAlertDialogBuilder(this).setTitle(t).setSingleChoiceItems(l.map { it.second }.toTypedArray(), l.indexOfFirst { it.first == get() }) { dlg, i -> Haptic.on(); set(l[i].first); dlg.dismiss(); update() }
                .setNegativeButton("Anuluj", null).show()
        }
    private fun list(k: String, t: String, def: String, vararg o: Pair<String, String>, d: String? = null, on: (() -> Boolean)? = null) =
        list(t, { o.toList() }, { Prefs.sp.getString(k, def) ?: def }, { Prefs.sp.edit().putString(k, it).apply() }, d?.let { s -> { s } }, on)

    private fun input(t: String, now: String, hint: String, type: Int, ok: (String) -> String?) {
        val e = EditText(this).apply { setText(now); this.hint = hint; inputType = type; setTextColor(col(R.color.txt)); setHintTextColor(col(R.color.mut)); setSelection(text.length) }
        val w = FrameLayout(this).apply { setPadding(dp(22), dp(8), dp(22), 0); addView(e) }
        val dlg = MaterialAlertDialogBuilder(this).setTitle(t).setView(w).setPositiveButton("Zapisz", null).setNegativeButton("Anuluj", null).create()
        // zła wartość nie zamyka okna
        dlg.setOnShowListener { dlg.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener { val err = ok(e.text.toString().trim()); if (err == null) { dlg.dismiss(); update() } else e.error = err } }
        dlg.show()
    }

    /** Przełącznik rysowany w kolorze akcentu. */
    private class Toggle(c: Context) : View(c) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG); private var x = -1f; private var on = false; private var an: ValueAnimator? = null
        init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }
        fun set(v: Boolean) {
            val to = if (v) 1f else 0f
            if (x < 0) { on = v; x = to; invalidate(); return }
            if (v == on) return
            on = v; an?.cancel(); an = ValueAnimator.ofFloat(x, to).apply { duration = 180; addUpdateListener { x = it.animatedValue as Float; invalidate() }; start() }
        }
        private fun mix(a: Int, b: Int) = androidx.core.graphics.ColorUtils.blendARGB(a, b, x.coerceIn(0f, 1f))
        override fun onDraw(c: Canvas) {
            val h = height.toFloat(); val r = h / 2; val k = h * 11 / 30
            p.color = mix(0xFF42525D.toInt(), ACCENT); c.drawRoundRect(0f, 0f, width.toFloat(), h, r, r, p)
            p.color = mix(Color.WHITE, INK); c.drawCircle(r + (width - h) * x.coerceIn(0f, 1f), r, k, p)
        }
    }

    // ================================================================ działy
    private fun str(k: String, d: String) = Prefs.sp.getString(k, d) ?: d
    private val acts = listOf("mute_all" to "Wycisz wszystko (wysyłanie i odbiór)", "mute_mic" to "Wycisz mikrofon", "ptt" to "Push-to-talk")
    private val coachActs = listOf("record" to "Nagrywanie start / stop", "note" to "Notatka głosowa start / stop", "mute_everyone" to "Ponton: wycisz wszystkich")

    private fun coachPages() = listOf(
        listOf(
            Page("rec", R.drawable.ic_video, 0xFFD4707C.toInt(), "Obraz", "Jakość, klatki, proporcje, czas GPS", "Filmy są w Galerii: Filmy / TrenerNaWodzie. 8K nagrywa tylko aparat Samsunga, ta aplikacja najwyżej 4K.") {
                tile {
                    list("quality", "Jakość nagrania", "FHD", "HD" to "HD 720p, ok. 45 MB/min", "FHD" to "Full HD 1080p, ok. 105 MB/min", "UHD" to "4K, ok. 300 MB/min")
                    list("Klatki na sekundę", { (CamRec.fpsChoices() + Prefs.fps).filter { it > 0 }.distinct().sorted().let { l -> listOf("0" to "Automatycznie (zwykle 30)") + l.map { "$it" to "$it kl./s" + if (it > 30) " (większy plik, telefon szybciej się grzeje)" else "" } } },
                        { "${Prefs.fps}" }, { Prefs.sp.edit().putString("fps", it).apply() })
                    list("aspect", "Proporcje obrazu", "16:9", "4:3" to "4:3", "16:9" to "16:9 (panoramiczne)")
                }
                tile("Czas na filmie") {
                    sw("watermark", "Czas GPS i odliczanie na obrazie", "Do synchronizacji z GPX.", true)
                    sw("mp4_time", "Czas zapisany w pliku MP4", "GPX-analyzer potrzebuje wtedy tylko filmu.", true)
                }
            },
            Page("stab", R.drawable.ic_stab, 0xFFC4907A.toInt(), "Stabilizacja i kadr", "Tryb, bujanie, trzymanie zawodnika") {
                tile {
                    list("Stabilizacja obrazu", { listOfNotNull("off" to "Wyłączona", if (CamRec.eisSupported || Prefs.stabChoice == "eis") "eis" to "EIS" else null, "super" to "SUPER", "superh" to "SUPER+H", "horizon" to "HORYZONT") },
                        { Prefs.stabChoice }, { Prefs.stabChoice = it }, { when (Prefs.stabChoice) {
                            "eis" -> "Elektroniczna, systemu telefonu."; "super" -> "Tłumi drgania i kołysanie."; "superh" -> "SUPER i poziomy horyzont."
                            "horizon" -> "SUPER+H, a horyzont stoi też na stałej wysokości."; else -> "Tylko optyczna, w obiektywie." } })
                    list("stab_stand", "Kiedy kadr się przesuwa", "5", "3" to "Szybciej (średnia z 3 s)", "5" to "Normalnie (średnia z 5 s)", "8" to "Później (średnia z 8 s)", "0" to "Od razu za telefonem", d = "W trybach SUPER. Przy bujaniu kadr stoi.")
                }
                tile("Trzymanie zawodnika") {
                    val on = { Prefs.follow }
                    sw("follow", "Trzymaj zawodnika po dotknięciu", "W trakcie nagrania, w trybach SUPER.", true)
                    list("follow_speed", "Jak szybko kadr nadąża", "0.45", "0.25" to "Spokojnie", "0.45" to "Normalnie", "0.9" to "Szybko", on = on)
                    list("follow_vert", "Ruch w pionie", "0.36", "0.36" to "Prowadzę sam, zawodnik nie wyjdzie poza krawędź", "0" to "Zawodnik na środku także w pionie", "9" to "Prowadzę całkiem sam", on = on)
                    list("follow_lost", "Gdy zawodnik zniknie, szukaj przez", "3", "2" to "2 sekundy", "3" to "3 sekundy", "5" to "5 sekund", "10" to "10 sekund", on = on)
                    sw("follow_arrows", "Strzałki przy ramce", "Podpowiadają, w którą stronę obrócić telefon.", true, on)
                }
            },
            Page("film", R.drawable.ic_noise, 0xFFBE88AB.toInt(), "Dźwięk filmu", "Wiatr, głos zawodników, odsłuch") {
                tile("Wiatr") {
                    list("film_wind", "Wycisz wiatr w filmie", "strong", "strong" to "Mocno", "light" to "Łagodnie", "none" to "Wcale")
                    sw("film_signals", "Zostaw gwizdek, trąbkę i pikanie", null, true)
                    nav("Dźwięk nagrań", d = "Odsłuch obu wersji z ostatnich 2 dni.") { startActivity(Intent(this, SoundActivity::class.java)) }
                    nav("Plik do wyciszania", { FilmSound.status() }, vis = { !FilmSound.ready }) { FilmSound.fetch() }
                }
                tile("Głos zawodników") {
                    val on = { Prefs.voiceOn }
                    sw("voice_on", "Dodawaj głos zawodników", "Także nagrany bez zasięgu. Potrzebna aplikacja na Androida.", true)
                    nav("Czyj głos", { people().let { p -> val off = p.filter { it.first in Prefs.voiceOff }; if (off.isEmpty()) "Wszyscy" else if (off.size == p.size) "Nikt z listy" else "Wszyscy oprócz: " + off.joinToString(", ") { it.second } } }, on = on) { whoDialog() }
                    list("voice_where", "Gdzie go zapisać", "mix", "mix" to "W dźwięku filmu", "file" to "Osobny plik (Dokumenty/TrenerNaWodzie/Głosy)", "both" to "W filmie i w osobnym pliku", on = on)
                    list("voice_gain", "Głośność zawodników", "1", "0.6" to "Ciszej ode mnie", "1" to "Równo ze mną", "1.7" to "Głośniej ode mnie", on = on)
                }
                tile("Mikrofon i synchronizacja") {
                    sw("rec_raw", "Nagranie bez filtrów telefonu", "Nie tłumi sygnału startu. Tylko w słuchawkach, od następnej sesji.", false)
                    nav("Przesunięcie dźwięku", { "${Prefs.audioOffsetMs} ms" }, "Plus: później, minus: wcześniej. Sprawdź klaśnięciem w kadrze.") {
                        input("Przesunięcie dźwięku (ms)", "${Prefs.audioOffsetMs}", "0", InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED) { s ->
                            val v = s.ifEmpty { "0" }.toLongOrNull(); if (v == null || v !in -5000L..5000L) "Od −5000 do 5000" else { Prefs.sp.edit().putString("audio_offset", "$v").apply(); null } }
                    }
                    nav("Próba dźwięku", d = "20 s ze słuchawek i z telefonu naraz.") { MicTest.ask(this, true) }
                }
            },
            Page("warn", R.drawable.ic_alert, 0xFFCFA965.toInt(), "Zapas i ostrzeżenia", "Ile jeszcze nagram, przegrzanie") {
                tile {
                    sw("budget_show", "Pokazuj, ile jeszcze nagram", "Minuty pod nazwą pokoju, według miejsca i baterii.", true)
                    list("budget_warn", "Ostrzegaj o małym zapasie", "10", "10" to "Przy 10 i 3 minutach", "3" to "Tylko przy 3 minutach", "0" to "Nigdy")
                    sw("heat_warn", "Ostrzegaj o przegrzaniu telefonu", null, true)
                    list("mic_warn", "Ostrzegaj, gdy mikrofon milczy", "10", "5" to "Po 5 s", "10" to "Po 10 s", "30" to "Po 30 s", "0" to "Nigdy", d = "Np. gdy rozładują się słuchawki.")
                    sw("warn_voice", "Ostrzeżenia także głosem", null, true)
                }
            }),
        listOf(
            Page("talk", R.drawable.ic_chat, 0xFF94AE97.toInt(), "Rozmowa", "Tryb, głośność, redukcja szumów") {
                tile {
                    talkMode()
                    sw("crosstalk", "Zawodnicy słyszą się nawzajem", "Działa też z zawodnikami na iPhonie.", true)
                    sw("coach_noise", "Redukcja szumów w rozmowie", "Dotyczy tego, co słyszą zawodnicy.", false)
                }
                volumes()
            },
            Page("keys", R.drawable.ic_headset, 0xFF74B0A7.toInt(), "Przyciski i słuchawki", "Głośność + i −, środkowy przycisk", KEYS) {
                tile {
                    val a = (listOf("volume" to "Zwykła głośność") + acts + coachActs).toTypedArray()
                    list("vol_up", "Przycisk głośności +", "mute_all", *a); list("vol_down", "Przycisk głośności −", "record", *a)
                    list("headset_action", "Środkowy przycisk słuchawek", "mute_all", *(acts + coachActs + ("none" to "Nic (tylko przywróć dźwięk)")).toTypedArray())
                }
            },
            Page("net", R.drawable.ic_net, 0xFF74A5C6.toInt(), "Połączenie", "Jakość rozmowy, dane, serwer TURN") {
                tile {
                    list("kbps", "Jakość rozmowy dla wszystkich", "32", "16" to "Oszczędna, 16 kb/s (słaby zasięg)", "32" to "Standardowa, 32 kb/s", "64" to "Wysoka, 64 kb/s")
                    fun mb(n: Long) = fmtBytes(n).replace('.', ',')
                    val live = { Engine.role != Engine.Role.NONE }; val sum = { Engine.bytesSent + Engine.bytesRecv }
                    frame(null, "Dane w tej sesji", TXT, listOf(0xFFE3E9EC.toInt() to { if (live()) "Wysłane ${mb(Engine.bytesSent)}, odebrane ${mb(Engine.bytesRecv)}" else "Brak aktywnej sesji" },
                        MUT to { if (live() && Engine.sessionStart > 0) "Razem ${mb(sum())}, czyli ${mb((sum() / maxOf(1.0, (System.currentTimeMillis() - Engine.sessionStart) / 60000.0)).toLong())} na minutę." else null }), null, 18, 64, null, null)
                    nav("Adres danych TURN", { Prefs.turnUrl.ifEmpty { "Nie ustawiono" } }, "Twój serwer, gdy zwykłe połączenie się nie udaje.") {
                        input("Adres danych TURN", Prefs.turnUrl, "https://…", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI) { s ->
                            if (s.isNotEmpty() && !s.startsWith("https://") && !s.startsWith("http://")) "Adres zaczyna się od https://" else { Prefs.sp.edit().putString("turn_url", s).apply(); null } }
                    }
                }
            },
            notif("standby_coach", "Powiadom, gdy ktoś wchodzi do pokoju", "Kto dołącza i znika, czas po sesji")),
        listOf(
            Page("notes", R.drawable.ic_note, 0xFFA68ED0.toInt(), "Notatki głosowe", "Tekst i nagranie, Obsidian") {
                tile {
                    list("note_what", "Domyślnie zapisuj", NoteStore.TEXT, NoteStore.TEXT to "Tekst", NoteStore.AUDIO to "Nagranie", NoteStore.BOTH to "Tekst i nagranie")
                    list("note_dest", "Domyślne miejsce", NoteStore.OBSIDIAN, NoteStore.OBSIDIAN to "W Obsidianie", NoteStore.PHONE to "Na telefonie (Dokumenty/TrenerNaWodzie/Notatki)", NoteStore.ALL to "Na telefonie i w Obsidianie")
                    nav("Folder w Obsidianie", { NoteStore.treeLabel().ifEmpty { "Nie wybrano. Wskaż folder na notatki z wody." } }) { try { pickTree.launch(null) } catch (_: Exception) { Notifier.toast("Telefon nie ma okna wyboru folderu") } }
                    nav("Rozpoznawanie mowy w telefonie", { Parakeet.status() }) { modelClick() }
                    nav("Kolejka notatek", { "Czeka: ${NoteStore.list.size}. Dotknij, aby zobaczyć powód." }, vis = { NoteStore.list.isNotEmpty() }) { queueDialog() }
                }
            }),
        listOf(
            Page("look", R.drawable.ic_palette, 0xFFC9C2B8.toInt(), "Wygląd i dotyk", "Przyciski na dole, kolor, wibracje") {
                tile {
                    nav("Przyciski na dole ekranu", { Prefs.dock.joinToString(", ") { DockItem.of(it).label } }) { startActivity(Intent(this, DockActivity::class.java)) }
                    colors(); haptics()
                    sw("share_btn", "Udostępnianie na ekranie startowym", "Przycisk „Udostępnij dzisiejsze nagrania”.", true)
                }
            },
            app(true)))

    private fun athletePages() = listOf(
        listOf(
            Page("talk", R.drawable.ic_chat, 0xFF94AE97.toInt(), "Rozmowa", "Tryb, głośność, szum, głos w filmach") {
                tile {
                    talkMode()
                    sw("ath_noise", "Redukcja szumów", null, true)
                    sw("voice_ok", "Pozwól nagrywać mój głos w filmach trenera", "Tylko gdy masz włączony mikrofon.", true)
                }
                volumes()
                tile { nav("Próba dźwięku", d = "20 s nagrania z wyciszaniem szumów i bez.") { MicTest.ask(this, false) } }
            },
            Page("keys", R.drawable.ic_headset, 0xFF74B0A7.toInt(), "Przyciski i słuchawki", "Głośność + i −, środkowy przycisk", KEYS) {
                tile {
                    val a = (listOf("volume" to "Zwykła głośność") + acts).toTypedArray()
                    list("ath_vol_up", "Przycisk głośności +", "volume", *a); list("ath_vol_down", "Przycisk głośności −", "volume", *a)
                    list("Środkowy przycisk słuchawek", { acts + ("none" to "Nic (tylko przywróć dźwięk)") }, { Prefs.headsetAction.let { h -> if (h == "none" || h in Prefs.ATH_ACTS) h else "mute_all" } }, { Prefs.sp.edit().putString("headset_action", it).apply() })
                }
            },
            notif("standby_ath", "Pozwól trenerowi do mnie dzwonić", "Kto dołącza i znika, telefon od trenera")),
        listOf(
            Page("lock", R.drawable.ic_lock, 0xFFC4907A.toInt(), "Blokada ekranu", "Po ilu sekundach, koło, boczny klawisz", "Aby odblokować, dotknij i zakręć kołem. W trybie push-to-talk blokada nie działa.") {
                tile {
                    val on = { Prefs.athLock > 0 }
                    list("ath_lock", "Blokuj ekran", "10", "5" to "Po 5 s", "10" to "Po 10 s", "30" to "Po 30 s", "60" to "Po 1 minucie", "0" to "Nigdy", d = "Ekran gaśnie i nie reaguje na przypadkowe dotknięcia.")
                    sw("ath_lock_key", "Koło zamiast blokady telefonu", "Boczny klawisz pokazuje od razu koło, bez kodu i odcisku palca.", true, on)
                    list("ath_lock_turn", "Obrót koła", "290", "170" to "Pół obrotu (łatwiej w rękawiczkach)", "290" to "Prawie cały obrót", on = on)
                }
            },
            Page("look", R.drawable.ic_palette, 0xFFC9C2B8.toInt(), "Wygląd i dotyk", "Kolor, wibracje") { tile { colors(); haptics() } }),
        listOf(app(false)))

    private fun talkMode() = list("talk_mode", "Tryb rozmowy", "open", "open" to "Rozmowa ciągła", "ptt" to "Push-to-talk (naciśnij, aby mówić)")
    private fun haptics() = sw("haptics", "Wibracje przycisków", "Inne przy włączaniu i wyłączaniu.", true)
    private fun volumes() = tile("Głośność") {
        list("gain", "Głośność odbieranego głosu", "3", "1" to "1× (bez wzmocnienia)", "2" to "2×", "3" to "3× (zalecane)", "4" to "4×", "6" to "6×", "8" to "8× (może przesterowywać)")
        list("mic_gain", "Wzmocnienie mojego mikrofonu", "1", "0.5" to "0,5×", "0.75" to "0,75×", "1" to "1× (bez zmian)", "1.5" to "1,5×", "2" to "2×", "3" to "3×", "4" to "4× (może przesterowywać)")
    }
    private fun notif(key: String, t: String, sub: String) = Page("notif", R.drawable.ic_bell, 0xFF939FD1.toInt(), "Powiadomienia i czuwanie", sub) {
        tile("Gdy ktoś dołącza albo traci połączenie") {
            sw("n_sound", "Sygnał dźwiękowy", null, true); sw("n_text", "Komunikat na ekranie", null, true); sw("n_voice", "Komunikat głosowy", "Np. „Ola – utracono połączenie”.", false)
        }
        tile("Po sesji") { sw(key, t, "Przez 2 godziny od końca sesji, potem czuwanie wyłącza się samo.", true) }
    }
    private fun app(coach: Boolean) = Page("app", R.drawable.ic_sail, 0xFF9DB0BC.toInt(), "Aplikacja", "Wersja ${BuildConfig.VERSION_NAME}, bateria, diagnostyka") {
        tile {
            nav("Wersja ${BuildConfig.VERSION_NAME}", { updText ?: Updater.available?.let { "Dostępna wersja ${it.version}" } }, "Dotknij, aby sprawdzić aktualizację.") { checkUpdate() }
            nav("Praca w tle bez ograniczeń baterii", { if (getSystemService(android.os.PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)) "Włączona" else "Wyłączona. Dotknij, aby włączyć." }) { askBatteryOnce(force = true) }
        }
        tile("Gdy coś nie działa") {
            if (coach) sw("stab_log", "Zapisuj dane stabilizacji", "Plik z czujników obok filmu, do analizy.", false)
            nav("Zużycie procesora i połączenia", d = "Co pracuje najwięcej i kiedy zrywało łączność.") { showCpu() }
        }
        tile { nav("Zamknij aplikację", d = "Kończy sesję i działanie w tle.") { AppExit.confirm(this) } }
    }

    // ---------------- kolor akcentu ----------------
    private val palette = listOf("#D4707C" to "Malinowy", "#94AE97" to "Szałwia", "#C4907A" to "Terakota", "#C9C2B8" to "Ciepła szarość", "#F1E65C" to "Żółty")
    private fun colors() {
        val cur = { str("accent", "#D4707C") }; val own = { str("accent_own", "").trim().uppercase().takeIf { HEX.matches(it) } }
        val body = frame(null, "Kolor akcentu", TXT, listOf(ACCENT to { palette.firstOrNull { it.first == cur() }?.second ?: "Własny ${own() ?: ""}" }), null, 18, 64, null, null)
        val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(12), 0, dp(12), dp(12)) }
        for ((v, n) in palette + ("own" to "Własny kolor")) {
            val c = if (v == "own") own() else v; val sel = cur() == v
            val cell = FrameLayout(this).apply {
                addView(FrameLayout(context).apply {
                    if (sel) background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setStroke(dp(2), TXT) }
                    addView((if (c == null) ImageView(context).apply { setImageResource(R.drawable.ic_plus); imageTintList = ColorStateList.valueOf(TXT); setPadding(dp(8), dp(8), dp(8), dp(8)) } else View(context)).apply {
                        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; if (c != null) setColor(Color.parseColor(c)) else setStroke(dp(2), 0xFF7F8E98.toInt(), dp(4).toFloat(), dp(3).toFloat()) }
                    }, FrameLayout.LayoutParams(dp(32), dp(32), Gravity.CENTER))
                }, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.CENTER))
                contentDescription = n + if (sel) ", wybrany" else ""
                setOnClickListener { Haptic.on(); if (v != "own") Prefs.sp.edit().putString("accent", v).apply() else input("Własny kolor", own() ?: "#", "#D46E7A", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS) { s ->
                    val h = if (s.startsWith("#")) s else "#$s"; if (!HEX.matches(h)) "Wpisz kolor w postaci #D46E7A" else { Prefs.sp.edit().putString("accent_own", h.uppercase()).putString("accent", "own").apply(); null } } }
            }
            r.addView(cell, LinearLayout.LayoutParams(0, dp(48), 1f))
        }
        (body.parent as LinearLayout).addView(r, lp())
    }

    // ================================================================ okna
    private fun checkUpdate() {
        Updater.available?.let { showUpdateDialog(it); return }
        updText = "Sprawdzam…"; update()
        Updater.check { rel, err ->
            if (isFinishing || isDestroyed) return@check
            updText = when { err != null -> "Nie udało się sprawdzić ($err)"; rel == null -> "Masz najnowszą"; else -> null }
            update(); if (rel != null) showUpdateDialog(rel)
        }
    }

    private fun showCpu() {
        val txt = CpuDiag.report()
        MaterialAlertDialogBuilder(this).setTitle("Zużycie procesora")
            .setMessage(txt + "\nZrób zrzut ekranu albo skopiuj i wyślij. „Zeruj” zaczyna liczenie od teraz – zrób to na początku sesji.")
            .setPositiveButton("Kopiuj") { _, _ ->
                getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(android.content.ClipData.newPlainText("cpu", txt)); Notifier.toast("Skopiowano")
            }
            .setNeutralButton("Zeruj") { _, _ -> CpuDiag.reset(); Notifier.toast("Liczenie od teraz") }
            .setNegativeButton("Zamknij", null).show()
    }

    /** Zawodnicy z aplikacją: połączeni teraz i ci, którzy byli już w tym pokoju. */
    private fun people(): List<Pair<String, String>> = (Engine.athletesView.filter { it.app && !it.coach }.map { it.cid to it.name } +
        Prefs.history(Prefs.currentRoom().code).filter { it.app && !it.name.startsWith("Trener ") }.map { it.cid to it.name }).distinctBy { it.first }
    private fun whoDialog() {
        val p = people()
        if (p.isEmpty()) { Notifier.toast("W tym pokoju nie było jeszcze zawodnika z aplikacją. Każdy nowy będzie nagrywany."); return }
        val on = BooleanArray(p.size) { p[it].first !in Prefs.voiceOff }
        MaterialAlertDialogBuilder(this).setTitle("Czyj głos dodać do filmu")
            .setMultiChoiceItems(p.map { it.second }.toTypedArray(), on) { _, i, c -> on[i] = c }
            .setPositiveButton("Zapisz") { _, _ -> Prefs.voiceOff = Prefs.voiceOff - p.map { it.first }.toSet() + p.filterIndexed { i, _ -> !on[i] }.map { it.first }; update() }
            .setNegativeButton("Anuluj", null).show()
    }

    private fun modelClick() {
        if (!Parakeet.ready) { Parakeet.askDownload(this); return }
        MaterialAlertDialogBuilder(this).setTitle("Usunąć model rozpoznawania mowy?")
            .setMessage("Zwolni się ${fmtBytes(Parakeet.totalBytes)}. Tekst z notatek nie powstanie, dopóki nie pobierzesz go ponownie.")
            .setPositiveButton("Usuń") { _, _ -> Parakeet.delete(); update() }.setNegativeButton("Anuluj", null).show()
    }

    /** Notatki, które jeszcze nie trafiły na miejsce, z pełnym opisem błędu. */
    private fun queueDialog() {
        val q = NoteStore.list
        if (q.isEmpty()) return
        val txt = q.joinToString("\n\n") { n ->
            n.time("dd.MM HH:mm:ss") + " (${n.ms / 1000} s)\n" + (if (n.error.isNotEmpty()) n.error else if (!n.chosen) "czeka na wybór" else "czeka na swoją kolej (np. na koniec nagrywania filmu)") +
                (n.text?.let { "\nTekst: $it" } ?: "")
        }
        MaterialAlertDialogBuilder(this).setTitle("Kolejka notatek").setMessage(txt)
            .setPositiveButton("Spróbuj ponownie") { _, _ -> NoteStore.retryAll() }
            .setNeutralButton("Nagrania na telefon") { _, _ -> NoteStore.rescue() }
            .setNegativeButton("Zamknij", null).show()
    }

    // ================================================================ skutki zmian
    override fun onSharedPreferenceChanged(sp: SharedPreferences?, key: String?) {
        when (key ?: return) {
            "vol_up", "vol_down", "ath_vol_up", "ath_vol_down" -> { Controls.applyVolumeMode(); Engine.reportSettings() }
            "headset_action" -> Engine.reportSettings()
            "film_wind" -> if (Prefs.filmWind != Wind.NONE) FilmSound.fetch()
            "accent", "accent_own" -> { mainHandler.removeCallbacks(recolor); mainHandler.post(recolor) }
            "follow" -> if (!Prefs.follow) CamRec.unfollow()
            "rec_raw" -> Notifier.toast("Zmiana zadziała od następnej sesji")
            "standby_coach", "standby_ath" -> StandbyService.ensure(this)
            "quality", "fps", "stab_mode", "stab_hlock", "aspect", "watermark", "stab_stand" -> {
                if (key == "quality" || key == "fps") CamRec.resetFps()
                mainHandler.removeCallbacks(camR); mainHandler.post(camR)       // zmiana trybu to czasem dwa ustawienia naraz – kamera startuje raz
            }
            "coach_noise", "ath_noise", "kbps", "turn_url", "crosstalk", "talk_mode", "gain", "mic_gain" -> Engine.onSettingChanged(key)
        }
        update()
    }

    private companion object {
        val HEX = Regex("#[0-9A-Fa-f]{6}")
        const val KEYS = "Działają też przy zgaszonym ekranie. Push-to-talk: przytrzymaj, aby mówić. W słuchawkach Bluetooth kliknij, aby zacząć, i jeszcze raz, aby skończyć."
    }
}
