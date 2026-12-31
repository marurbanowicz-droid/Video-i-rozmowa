package pl.trener.nawodzie

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Kopie oryginalnego dźwięku filmów z 2 ostatnich dni: odsłuch każdej wersji i zapis wybranej jako kolejny film. */
class SoundActivity : AppCompatActivity() {
    private lateinit var list: LinearLayout
    private var open = 0L                       // otwarty film (chwila nagrania)
    private var ver = Wind.STRONG
    private var player: Player? = null
    private var busy = false                    // trwa zapis filmu
    @Volatile private var alive = true
    @Volatile private var job = 0               // numer ostatniego przygotowania dźwięku
    private var refs: Refs? = null
    private class Refs(val item: FilmSound.Item, val play: TextView, val seek: SeekBar, val time: TextView, val state: TextView, val save: TextView, val seg: List<Pair<Wind, TextView>>)
    private val tick = object : Runnable { override fun run() { showPos(); mainHandler.postDelayed(this, 100) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        applyAccent()
        super.onCreate(savedInstanceState)
        list = column(16).apply { gravity = Gravity.START }
        setContentView(ScrollView(this).apply { addView(list) })
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        build()
    }
    override fun onStart() { super.onStart(); mainHandler.post(tick) }
    override fun onStop() { mainHandler.removeCallbacks(tick); player?.pause(); super.onStop() }
    override fun onDestroy() { alive = false; job++; player?.close(); player = null; if (isFinishing) Thread { FilmSound.clearPreviews() }.start(); super.onDestroy() }

    private fun mmss(s: Double) = "${s.toInt() / 60}:%02d".format(Locale.US, s.toInt() % 60)
    private fun left(ms: Long): String { val h = ms / 3600_000; return if (h >= 1) "$h h" else "${maxOf(1, ms / 60_000)} min" }

    private fun build() {
        list.removeAllViews(); refs = null
        val items = FilmSound.items()
        list.addView(text("Oryginalny dźwięk każdego filmu zostaje w aplikacji przez 2 dni. Posłuchaj obu wersji i zapisz tę, którą wolisz. Film, który już jest w Galerii, zostaje bez zmian.", 15f, col(R.color.mut)), lp())
        if (items.isEmpty()) { list.addView(text(if (CamRec.muxing) "Ostatni film jeszcze się zapisuje. Wróć tu za chwilę." else "Nie ma jeszcze żadnego filmu z ostatnich 2 dni.", 16f), lp(top = dp(24))); return }
        for (i in items) {
            val sv = i.saved(this)
            list.addView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; background = roundBg(col(R.color.card2), dp(18).toFloat()); setPadding(dp(16), dp(14), dp(16), dp(14))
                addView(text(SimpleDateFormat("dd.MM, HH:mm:ss", Locale.US).format(Date(i.taken)) + "  ·  " + mmss(i.secs), 17f, bold = true), lp())
                addView(text((if (sv.isEmpty()) "Filmu nie ma już w Galerii" else "W Galerii: " + sv.keys.joinToString(", ") { it.label.lowercase() }) + "  ·  kopia zniknie za ${left(i.left)}" +
                    (if (i.voices.isNotEmpty()) "\nZ głosem: " + i.voices.joinToString(", ") else "") + (FilmVoice.waiting(i.taken).let { if (it.isEmpty()) "" else "\nCzeka na głos: " + it.joinToString(", ") }), 13.5f, col(R.color.mut)), lp(top = dp(3)))
                if (i.taken == open) addView(panel(i, sv), lp(top = dp(12)))
                else { isClickable = true; contentDescription = "Film z ${SimpleDateFormat("dd.MM HH:mm", Locale.US).format(Date(i.taken))}, otwórz odsłuch"; setOnClickListener { Haptic.tick(); show(i) } }
            }, lp(top = dp(12)))
        }
        refresh()
    }

    private fun show(i: FilmSound.Item) {
        job++; player?.close(); player = null
        open = i.taken; ver = i.saved(this).keys.firstOrNull() ?: Prefs.filmWind
        player = Player(i.sr, i.ch, i.pcm)
        build(); pick(ver)
    }

    private fun panel(i: FilmSound.Item, sv: Map<Wind, *>): View {
        fun pill(t: String, bg: Int, fg: Int) = text(t, 15f, fg, bold = true).apply { gravity = Gravity.CENTER; background = roundBg(bg, dp(22).toFloat()); setTag(R.id.bg_color, bg); isClickable = true; maxLines = 1 }
        val seg = listOf(Wind.NONE, Wind.LIGHT, Wind.STRONG).map { w -> w to pill(w.label, TILE, TXT).apply { contentDescription = "Wyciszanie: ${w.label}"; setOnClickListener { Haptic.on(); pick(w) } } }
        val play = pill("Odtwórz", TXT, 0xFF0B1217.toInt()).apply { setOnClickListener { Haptic.tick(); player?.let { p -> if (p.playing) p.pause() else p.play() }; refresh() } }
        val time = text("", 13.5f, col(R.color.mut))
        val state = text("", 13.5f, col(R.color.mut)).apply { visibility = View.GONE }
        val seek = SeekBar(this).apply {
            max = 1000; contentDescription = "Miejsce w nagraniu"
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, u: Boolean) { if (u) { player?.seek(p / 1000.0); showPos() } }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {}
            })
        }
        val save = pill("", ACCENT, INK).apply { setOnClickListener { save(i) } }
        refs = Refs(i, play, seek, time, state, save, seg)
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(text("Wyciszanie wiatru", 13.5f, col(R.color.mut)), lp())
            addView(LinearLayout(context).apply { for ((k, s) in seg.withIndex()) addView(s.second, LinearLayout.LayoutParams(0, dp(44), 1f).apply { if (k > 0) marginStart = dp(6) }) }, lp(top = dp(6)))
            addView(seek, lp(top = dp(14)))
            addView(LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL; addView(play, LinearLayout.LayoutParams(dp(130), dp(48))); addView(time, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(14) }) }, lp(top = dp(6)))
            addView(state, lp(top = dp(10)))
            addView(save, lp(h = dp(50), top = dp(8)))
        }
    }

    /** Wybór wersji: oryginał gra od razu, wyciszona po krótkim przygotowaniu (raz na film). */
    private fun pick(w: Wind) {
        val i = refs?.item ?: return
        ver = w; val n = ++job
        for ((k, v) in refs!!.seg) { val s = k == w; v.animBg(if (s) ACCENT else TILE); v.setTextColor(if (s) INK else TXT) }
        if (w == Wind.NONE) { player?.src = i.pcm; say(""); refresh(); return }
        say("Przygotowuję dźwięk…"); refresh()
        Thread {
            val f = FilmSound.preview(i, w) { p -> onMain { if (n == job && alive) say("Przygotowuję dźwięk… ${(p * 100).toInt()}%") }; n == job && alive }
            onMain {
                if (n != job || !alive) return@onMain
                if (f != null) { player?.src = f; say("") }
                else { if (!FilmSound.ready) FilmSound.fetch(); say(if (FilmSound.ready) "Nie udało się przygotować tej wersji." else "Pobieram plik potrzebny do wyciszania (10 MB). Wybierz tę wersję ponownie za chwilę.") }
                refresh()
            }
        }.start()
    }

    private fun say(t: String) { refs?.state?.apply { text = t; visibility = if (t.isEmpty()) View.GONE else View.VISIBLE } }

    private fun refresh() {
        val r = refs ?: return
        r.play.text = if (player?.playing == true) "Pauza" else "Odtwórz"
        val sv = r.item.saved(this); val has = ver in sv
        r.save.text = when { busy -> "Zapisuję…"; has -> "Ta wersja jest już w Galerii"; sv.isEmpty() -> "Brak filmu w Galerii"; else -> "Zapisz jako nowy film" }
        val on = !busy && !has && sv.isNotEmpty()
        r.save.isEnabled = on; r.save.animBg(if (on) ACCENT else TILE); r.save.setTextColor(if (on) INK else MUT)
        showPos()
    }

    private fun showPos() {
        val r = refs ?: return; val p = player ?: return
        r.time.text = "${mmss(p.sec)} / ${mmss(r.item.secs)}"
        if (!r.seek.isPressed) r.seek.progress = (1000 * p.sec / maxOf(0.1, r.item.secs)).toInt()
        val t = if (p.playing) "Pauza" else "Odtwórz"; if (r.play.text != t) r.play.text = t
    }

    private fun save(i: FilmSound.Item) {
        if (busy) return
        val w = ver; busy = true; Haptic.on(); refresh()
        Thread {
            val msg = try { "Nowy film jest w Galerii: " + FilmSound.saveFilm(i, w) { true } } catch (e: Throwable) { android.util.Log.e("SoundActivity", "save", e); e.message ?: "Nie udało się zapisać filmu" }
            Notifier.toast(msg)
            onMain { busy = false; if (alive) { val t = player?.sec; build(); refs?.let { r -> for ((k, v) in r.seg) { val s = k == ver; v.animBg(if (s) ACCENT else TILE); v.setTextColor(if (s) INK else TXT) } }; if (t != null) refresh() } }
        }.start()
    }

    /** Odtwarza PCM z pliku; plik można podmienić w trakcie, miejsce zostaje to samo. */
    private class Player(private val sr: Int, private val ch: Int, first: File) {
        @Volatile var src: File = first
        @Volatile var playing = false; private set
        @Volatile private var pos = 0L
        @Volatile private var run: Thread? = null
        private val total = first.length() / (2L * ch)
        val sec get() = pos.toDouble() / sr
        fun seek(u: Double) { pos = (u * total).toLong().coerceIn(0, total) }
        fun pause() { playing = false }
        fun close() { playing = false }
        fun play() {
            if (playing) return
            if (pos >= total - sr / 10) pos = 0
            playing = true
            run?.join(500)
            run = Thread { loop() }.also { it.start() }
        }
        private fun loop() {
            val mask = if (ch == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
            val fmt = AudioFormat.Builder().setSampleRate(sr).setChannelMask(mask).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()
            var at: AudioTrack? = null; var f: RandomAccessFile? = null; var cur: File? = null
            try {
                val n = sr / 50                 // porcje po 20 ms: zmiana wersji słychać od razu
                val t = AudioTrack.Builder().setAudioFormat(fmt).setTransferMode(AudioTrack.MODE_STREAM)
                    .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    .setBufferSizeInBytes(maxOf(AudioTrack.getMinBufferSize(sr, mask, AudioFormat.ENCODING_PCM_16BIT), n * 2 * ch * 4)).build()
                at = t; t.play()
                val b = ByteArray(n * 2 * ch)
                while (playing) {
                    if (src != cur) { f?.close(); cur = src; f = RandomAccessFile(cur, "r") }
                    val p = pos
                    f!!.seek(p * 2 * ch); val k = f.read(b)
                    if (k <= 0 || p >= total) break
                    if (t.write(b, 0, k) < 0) break
                    if (pos == p) pos = p + k / (2 * ch)          // w międzyczasie mogło być przewinięcie
                    if (!playing) break
                }
            } catch (e: Throwable) { android.util.Log.w("Player", "loop", e) }
            finally { playing = false; try { at?.stop() } catch (_: Throwable) {}; at?.release(); try { f?.close() } catch (_: Throwable) {} }
        }
    }
}
