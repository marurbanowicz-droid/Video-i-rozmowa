package pl.trener.nawodzie

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.DragEvent
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/** Przyciski, które można położyć w dolnym rzędzie ekranu trenera. */
object DockItem {
    class Info(val key: String, val icon: Int, val label: String, val about: String)
    val ALL = listOf(
        Info("note", R.drawable.ic_note, "Notatka", "Notatka głosowa: start i koniec."),
        Info("mic", R.drawable.ic_mic, "Wyciszenie", "Wycisza Twój mikrofon. Przytrzymanie wycisza wszystko."),
        Info("ponton", R.drawable.ic_ponton, "Ponton", "Wycisza wszystkich naraz."),
        Info("stab", R.drawable.ic_stab, "Stabilizacja", "Menu trybów stabilizacji."),
        Info("noise", R.drawable.ic_noise, "Szum", "Menu wyciszania: wiatr w filmie i szum u zawodników."),
        Info("source", R.drawable.ic_headset, "Źródło", "Przełącza dźwięk między słuchawkami i głośnikiem."),
        Info("gallery", R.drawable.ic_gallery, "Galeria", "Otwiera ostatnie nagranie."),
        Info("settings", R.drawable.ic_settings, "Ustawienia", "Otwiera ustawienia aplikacji."))
    val KEYS = ALL.map { it.key }
    val DEFAULT = listOf("note", "mic", "ponton", "stab")
    fun of(k: String) = ALL.first { it.key == k }
}

/** Ustawianie dolnego rzędu jak doku w launcherze: podgląd na górze, pod nim wszystkie przyciski. Dotknięcie albo przeciągnięcie, zapis od razu. */
class DockActivity : AppCompatActivity() {
    private val slots = ArrayList<FrameLayout>()
    private lateinit var grid: LinearLayout
    private lateinit var hint: TextView
    private var sel = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        applyAccent()
        super.onCreate(savedInstanceState)
        sel = savedInstanceState?.getInt("sel") ?: 0
        val col = column(16).apply { gravity = Gravity.START }
        col.addView(text("Dotknij miejsca w podglądzie, a potem przycisku z listy. Możesz też przytrzymać przycisk i go przeciągnąć.", 15f, col(R.color.mut)), lp())
        // podgląd dolnej części ekranu nagrywania
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; clipChildren = false; setPadding(dp(6), 0, dp(6), 0) }
        for (i in 0..4) {
            if (i == 2) { row.addView(ShutterPill(this).apply { label = "Nagraj"; isClickable = false; isFocusable = false; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }, LinearLayout.LayoutParams(dp(104), dp(66))); continue }
            val n = slots.size
            val s = FrameLayout(this).apply { setOnDragListener(drop(n)) }
            slots.add(s); row.addView(s, LinearLayout.LayoutParams(0, dp(66), 1f))
        }
        val panel = FrameLayout(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0xFF4A6470.toInt(), 0xFF223743.toInt(), 0xFF04090D.toInt())).apply { cornerRadius = dp(22).toFloat() }
            clipToOutline = true
            val tape = ZoomTape(context).apply { setRange(0.6f, 10f); setZoomValue(1f); importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
            addView(tape, FrameLayout.LayoutParams(-1, dp(122), Gravity.TOP))
            addView(View(context).apply { isClickable = true; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }, FrameLayout.LayoutParams(-1, dp(122), Gravity.TOP))     // taśma zoomu jest tu tylko obrazkiem
            addView(row, FrameLayout.LayoutParams(-1, dp(66), Gravity.TOP).apply { topMargin = dp(130) })
        }
        col.addView(panel, lp(h = dp(212), top = dp(14)))
        hint = text("", 14f, col(R.color.mut)).apply { minHeight = dp(44) }
        col.addView(hint, lp(top = dp(12)))
        col.addView(text("Wszystkie przyciski", 16f, bold = true), lp(top = dp(6)))
        grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(grid, lp(top = dp(8)))
        col.addView(button("Przywróć domyślne") { Prefs.dock = DockItem.DEFAULT; Haptic.on(); draw() }, lp(top = dp(16)))
        setContentView(ScrollView(this).apply { addView(col) })
        draw()
    }

    override fun onSaveInstanceState(o: Bundle) { super.onSaveInstanceState(o); o.putInt("sel", sel) }

    private fun tile(ctx: Context, k: String, on: Boolean) = DockItem.of(k).let { d ->
        TileButton(ctx, d.icon, d.label).apply { active = on; setOnLongClickListener { v -> Haptic.heavy(); v.startDragAndDrop(ClipData.newPlainText("k", k), View.DragShadowBuilder(v), k, 0) } }
    }

    private fun draw(say: String? = null) {
        val dock = Prefs.dock
        for ((i, s) in slots.withIndex()) {
            s.removeAllViews()
            s.background = if (i == sel) GradientDrawable().apply { cornerRadius = dp(20).toFloat(); setStroke(dp(2), TXT) } else null
            s.addView(tile(this, dock[i], false).apply {
                contentDescription = "Miejsce ${i + 1}: ${DockItem.of(dock[i]).label}" + if (i == sel) ", wybrane" else ""
                setOnClickListener { sel = i; Haptic.tick(); draw() }
            }, FrameLayout.LayoutParams(-1, -1))
        }
        grid.removeAllViews()
        for (part in DockItem.ALL.chunked(4)) grid.addView(LinearLayout(this).apply {
            for (d in part) addView(tile(context, d.key, d.key in dock).apply {
                contentDescription = "${d.label}. ${d.about}" + if (d.key in dock) " Jest w rzędzie." else ""
                setOnClickListener { put(sel, d.key) }
            }, LinearLayout.LayoutParams(0, dp(72), 1f))
        }, lp())
        val d = DockItem.of(dock[sel])
        hint.text = say ?: ("Miejsce ${sel + 1}: ${d.label}. ${d.about}" + if (Prefs.talkMode == "ptt" && "mic" !in dock) "\nMasz tryb push-to-talk, a w rzędzie nie ma przycisku „Mów” (Wyciszenie). Mówić można wtedy tylko przyciskami telefonu albo słuchawek." else "")
    }

    /** Wkłada przycisk [k] w miejsce [i]; jeśli był już w rzędzie, zamienia je miejscami. */
    private fun put(i: Int, k: String) {
        val d = Prefs.dock.toMutableList(); val old = d.indexOf(k)
        if (old >= 0) d[old] = d[i]
        d[i] = k; Prefs.dock = d; sel = i
        Haptic.on(); draw()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun drop(i: Int) = View.OnDragListener { v, e ->
        when (e.action) {
            DragEvent.ACTION_DRAG_STARTED -> e.localState is String
            DragEvent.ACTION_DRAG_ENTERED -> { Haptic.tick(); v.animate().scaleX(1.12f).scaleY(1.12f).setDuration(120).start(); true }
            DragEvent.ACTION_DRAG_EXITED, DragEvent.ACTION_DRAG_ENDED -> { v.animate().scaleX(1f).scaleY(1f).setDuration(120).start(); true }
            DragEvent.ACTION_DROP -> { val k = e.localState as? String; if (k != null) v.post { put(i, k) }; true }
            else -> true
        }
    }
}
