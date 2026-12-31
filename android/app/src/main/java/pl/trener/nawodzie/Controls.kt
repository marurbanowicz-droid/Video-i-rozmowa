package pl.trener.nawodzie

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.SystemClock
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.view.KeyEvent
import androidx.media.VolumeProviderCompat

/**
 * Sterowanie przyciskami: środkowy przycisk słuchawek i klawisze głośności.
 * Akcje: mute_all (wycisz wszystko), mute_mic (wycisz mikrofon), ptt (mów), record (nagrywanie), volume (zwykła głośność).
 */
object Controls {
    private var pttDownAt = 0L
    private var lastVol = LongArray(2)
    private lateinit var app: Context

    private fun isCoach() = Engine.coachUi

    fun run(action: String, down: Boolean, holdCapable: Boolean) {
        if (Engine.role == Engine.Role.NONE) return
        // przy „wycisz wszystko” przycisk mikrofonu / mówienia najpierw przywraca dźwięk – inaczej wyglądałby na niedziałający
        if (down && (action == "mute_mic" || action == "ptt") && Engine.fullMute) {
            if (Engine.allMute && isCoach()) Engine.setAllMute(false) else Engine.toggleFullMute()
            return
        }
        when (action) {
            "mute_all" -> if (down) Engine.toggleFullMute()
            "mute_everyone" -> if (down) { if (isCoach()) Engine.toggleAllMute() else Notifier.toast("Tryb ponton jest dostępny na ekranie trenera") }
            "mute_mic" -> if (down) toggleMic()
            "ptt" -> if (Prefs.talkMode != "ptt") { if (down) toggleMic() } else ptt(down, holdCapable)
            "note" -> if (down) { if (isCoach()) VoiceNote.toggle(app) else Notifier.toast("Notatki głosowe są dostępne na ekranie trenera") }
            "record" -> if (down) {
                if (isCoach()) {
                    val rec = CamRec.recording != null
                    if (rec) CamRec.stopRec() else CamRec.startRec(app)
                    SessionService.refresh(app)
                } else Notifier.toast("Nagrywanie jest dostępne u trenera")
            }
        }
    }

    private fun toggleMic() {
        if (isCoach()) { val on = !Engine.micOn; Engine.setMic(on); Notifier.beep(if (on) "join" else "leave") }
        else { val m = !Engine.athMuted; Engine.setAthMuted(m); Notifier.beep(if (m) "leave" else "join") }
    }

    /** Trzymanie przycisku = mówienie. Krótkie kliknięcie (np. słuchawki Bluetooth) = przełączenie. */
    private fun ptt(down: Boolean, holdCapable: Boolean) {
        if (down) {
            if (Engine.pttActive) { Engine.setPtt(false); Notifier.beep("ptt_off") }
            else { Engine.setPtt(true); pttDownAt = SystemClock.elapsedRealtime(); Notifier.beep("ptt") }
        } else if (holdCapable && Engine.pttActive && SystemClock.elapsedRealtime() - pttDownAt > 450) {
            Engine.setPtt(false); Notifier.beep("ptt_off")
        }
    }

    private fun isHeadsetKey(code: Int) = code == KeyEvent.KEYCODE_HEADSETHOOK || code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ||
        code == KeyEvent.KEYCODE_MEDIA_PLAY || code == KeyEvent.KEYCODE_MEDIA_PAUSE

    /** Obsługa klawiszy, gdy ekran aplikacji jest widoczny. Zwraca true, jeśli klawisz został przejęty. */
    fun dispatch(ev: KeyEvent): Boolean {
        if (Engine.role == Engine.Role.NONE) return false
        val code = ev.keyCode
        if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN) {
            val a = Prefs.volAction(code == KeyEvent.KEYCODE_VOLUME_UP, isCoach())
            if (a == "volume") return false
            if (ev.action == KeyEvent.ACTION_DOWN && ev.repeatCount == 0) run(a, true, true)
            else if (ev.action == KeyEvent.ACTION_UP) run(a, false, true)
            return true
        }
        if (isHeadsetKey(code)) { headsetKey(ev); return true }
        return false
    }

    fun headsetKey(ev: KeyEvent) {
        if (ev.repeatCount > 0) return
        when (ev.action) {
            KeyEvent.ACTION_DOWN -> run(Prefs.headsetAction, true, true)
            KeyEvent.ACTION_UP -> { run(Prefs.headsetAction, false, true); reclaimSoon() }
        }
    }

    // Po naciśnięciu przycisku system może oddać kolejne naciśnięcia innej aplikacji z muzyką – odbieramy je z powrotem.
    private val reclaimR = Runnable { if (Engine.role != Engine.Role.NONE) claimMediaButtons() }
    private fun reclaimSoon() { mainHandler.removeCallbacks(reclaimR); mainHandler.postDelayed(reclaimR, 900) }
    /** Wywoływane po przywróceniu dźwięku do słuchawek. */
    fun reclaim() = onMain { reclaimSoon() }

    /** Klawisze głośności przy zgaszonym ekranie / w tle (przez sesję multimediów). */
    private fun volumeFromSession(direction: Int) {
        if (direction == 0) return
        val up = direction > 0
        val i = if (up) 0 else 1
        val now = SystemClock.elapsedRealtime()
        if (now - lastVol[i] < 350) { lastVol[i] = now; return }   // przytrzymanie generuje serię zdarzeń
        lastVol[i] = now
        val a = Prefs.volAction(up, isCoach())
        if (a == "volume") app.getSystemService(AudioManager::class.java)
            .adjustStreamVolume(Vol.stream(app), if (up) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
        else run(a, true, false)
    }

    // ---------------- sesja multimediów ----------------
    private var session: MediaSessionCompat? = null
    private val volProvider by lazy {
        object : VolumeProviderCompat(VOLUME_CONTROL_RELATIVE, 100, 50) {
            override fun onAdjustVolume(direction: Int) { onMain { volumeFromSession(direction) } }
        }
    }

    // Słuchawki Bluetooth (np. Sony) zmieniają głośność bezpośrednio w systemie – aplikacja nie dostaje klawiszy głośności.
    // Wykrywamy zmianę głośności, wykonujemy przypisaną funkcję i przywracamy poprzednią głośność.
    private val base = HashMap<Int, Int>()
    private var ignoreUntil = 0L
    private var volRx: android.content.BroadcastReceiver? = null

    private fun am() = app.getSystemService(AudioManager::class.java)
    private fun watchedStreams() = setOf(AudioManager.STREAM_VOICE_CALL, AudioManager.STREAM_MUSIC, Vol.stream(app))
    private fun keysUsed() = Prefs.volAction(true, isCoach()) != "volume" || Prefs.volAction(false, isCoach()) != "volume"

    /** Najbliższe zmiany głośności robi aplikacja albo przełączane słuchawki – to nie są naciśnięcia klawiszy. */
    fun quiet(ms: Long) { ignoreUntil = maxOf(ignoreUntil, SystemClock.elapsedRealtime() + ms) }

    /**
     * Najwyższy stopień głośności dostępny z ekranu. Gdy klawisze głośności mają inną funkcję, ostatni stopień telefonu zostaje wolny:
     * z niego naciśnięcie „głośniej” niczego by nie zmieniło i nie dałoby się go wykryć.
     */
    fun topVolume(st: Int): Int { val mx = am().getStreamMaxVolume(st); return if (volRx != null && mx > 2 && keysUsed()) mx - 1 else mx }

    /** Zapamiętuje bieżącą głośność jako punkt odniesienia (wywoływane też po zmianie z ekranu aplikacji). */
    fun rebase() {
        if (!::app.isInitialized) return
        val a = am()
        for (st in watchedStreams()) try {
            var v = a.getStreamVolume(st); val mx = a.getStreamMaxVolume(st)
            // na skrajnych wartościach kolejne naciśnięcie nie zmieniłoby głośności i nie dałoby się go wykryć
            if (keysUsed()) {
                if (v >= mx && mx > 2) { v = mx - 1; quiet(600); a.setStreamVolume(st, v, 0) }
                else if (v <= 0 && mx > 2) { v = 1; quiet(600); a.setStreamVolume(st, v, 0) }
            }
            base[st] = v
        } catch (_: Exception) {}
    }

    private fun onSystemVolume(stream: Int, value: Int) {
        if (Engine.role == Engine.Role.NONE) return
        if (stream !in watchedStreams()) return
        val a = am()
        val prev = base[stream] ?: run { base[stream] = value; return }
        if (value == prev) return
        if (SystemClock.elapsedRealtime() < ignoreUntil) { base[stream] = value; return }
        val up = value > prev
        val act = Prefs.volAction(up, isCoach())
        if (act == "volume") { base[stream] = value; return }
        // przycisk ma wykonać funkcję, a nie zmienić głośność – przywracamy poprzednią wartość
        quiet(500)
        try { a.setStreamVolume(stream, prev, 0) } catch (_: Exception) {}
        volumeFromSession(if (up) 1 else -1)
    }

    private fun startVolumeWatch() {
        if (volRx != null) return
        val rx = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                val st = i.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1)
                val v = i.getIntExtra("android.media.EXTRA_VOLUME_STREAM_VALUE", -1)
                if (st >= 0 && v >= 0) onSystemVolume(st, v)
            }
        }
        volRx = rx
        androidx.core.content.ContextCompat.registerReceiver(app, rx, android.content.IntentFilter("android.media.VOLUME_CHANGED_ACTION"),
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
        quiet(3000)   // za chwilę AudioRouter włączy tryb rozmowy i ustawi zapamiętaną głośność
        rebase()
    }

    fun start(ctx: Context) {
        app = ctx.applicationContext
        startVolumeWatch()
        if (session != null) return
        val s = MediaSessionCompat(app, "TrenerNaWodzie")
        s.setCallback(object : MediaSessionCompat.Callback() {
            override fun onMediaButtonEvent(mediaButtonEvent: Intent): Boolean {
                @Suppress("DEPRECATION")
                val ev = mediaButtonEvent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT) ?: return false
                if (!isHeadsetKey(ev.keyCode)) return false
                headsetKey(ev); return true
            }
        })
        s.setPlaybackState(PlaybackStateCompat.Builder()
            .setActions(PlaybackStateCompat.ACTION_PLAY_PAUSE or PlaybackStateCompat.ACTION_PLAY or PlaybackStateCompat.ACTION_PAUSE)
            .setState(PlaybackStateCompat.STATE_PLAYING, 0, 1f).build())
        session = s
        applyVolumeMode()
        s.isActive = true
        claimMediaButtons()
    }

    fun init(ctx: Context) { app = ctx.applicationContext }

    fun applyVolumeMode() {
        val s = session ?: return
        val coach = isCoach()
        if (Prefs.volAction(true, coach) == "volume" && Prefs.volAction(false, coach) == "volume") s.setPlaybackToLocal(AudioManager.STREAM_VOICE_CALL)
        else s.setPlaybackToRemote(volProvider)
    }

    fun stop() {
        session?.let { it.isActive = false; it.release() }
        session = null
        volRx?.let { try { app.unregisterReceiver(it) } catch (_: Exception) {} }; volRx = null
    }

    /** Krótka cisza odtworzona jako „multimedia” – system kieruje wtedy przyciski słuchawek do tej aplikacji. */
    private fun claimMediaButtons() {
        Thread {
            try {
                val sr = 44100; val n = sr / 5
                val t = AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                    .setAudioFormat(AudioFormat.Builder().setSampleRate(sr).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setBufferSizeInBytes(n * 2).setTransferMode(AudioTrack.MODE_STATIC).build()
                t.write(ShortArray(n), 0, n); t.play(); Thread.sleep(400); t.stop(); t.release()
            } catch (_: Exception) {}
        }.start()
    }

    @Suppress("unused") private val sdk = Build.VERSION.SDK_INT
}

/** Głośność rozmowy (kanał „Połączenie”), wzmocnienie odbioru i mikrofonu – przyciski + / − na ekranie. */
object Vol {
    private const val STREAM_BT_SCO = 6   // AudioManager.STREAM_BLUETOOTH_SCO – osobna głośność rozmowy w słuchawkach Bluetooth

    /** Strumień, którym faktycznie gra rozmowa: w słuchawkach Bluetooth ma on osobną głośność niż „Połączenie”. */
    fun stream(ctx: Context): Int {
        val a = am(ctx)
        val bt = try {
            if (Build.VERSION.SDK_INT >= 31) a.communicationDevice?.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO
            else @Suppress("DEPRECATION") a.isBluetoothScoOn
        } catch (_: Exception) { false }
        if (!bt) return AudioManager.STREAM_VOICE_CALL
        return try { if (a.getStreamMaxVolume(STREAM_BT_SCO) > 0) STREAM_BT_SCO else AudioManager.STREAM_VOICE_CALL } catch (_: Exception) { AudioManager.STREAM_VOICE_CALL }
    }
    private val GAINS = listOf(1f, 2f, 3f, 4f, 6f, 8f)
    private val MIC = listOf(0.5f, 0.75f, 1f, 1.5f, 2f, 3f, 4f)
    private fun fmt(v: Float) = if (v == v.toInt().toFloat()) v.toInt().toString() else v.toString()
    private fun am(ctx: Context) = ctx.getSystemService(AudioManager::class.java)

    fun up(ctx: Context) {
        val a = am(ctx); val st = stream(ctx); val cur = a.getStreamVolume(st)
        if (cur < Controls.topVolume(st)) { try { a.setStreamVolume(st, cur + 1, 0) } catch (_: Exception) {}; remember(ctx) }
        else GAINS.firstOrNull { it > Prefs.gain.toFloat() + 0.01f }?.let { setGain(it); Notifier.toast(label(ctx)) }     // powyżej 100% rośnie wzmocnienie – skala na ekranie tego nie pokaże
    }

    fun down(ctx: Context) {
        val a = am(ctx); val g = Prefs.gain.toFloat()
        if (g > 3.01f) GAINS.lastOrNull { it < g - 0.01f }?.let { setGain(it); Notifier.toast(label(ctx)) }
        else { val st = stream(ctx); try { a.setStreamVolume(st, (a.getStreamVolume(st) - 1).coerceAtLeast(1), 0) } catch (_: Exception) {}; remember(ctx) }
    }

    /** Zapamiętuje głośność rozmowy ustawioną przez użytkownika – kolejna sesja zaczyna od niej, a nie od maksimum. */
    fun remember(ctx: Context) {
        try { Prefs.voiceVol = am(ctx).getStreamVolume(AudioManager.STREAM_VOICE_CALL) } catch (_: Exception) {}
        Controls.rebase()
    }

    private fun setGain(g: Float) { Prefs.sp.edit().putString("gain", fmt(g)).apply(); Engine.onSettingChanged("gain") }

    /** Ustawia głośność rozmowy z suwaka (procent zakresu telefonu). */
    fun set(ctx: Context, pct: Int) {
        val a = am(ctx); val st = stream(ctx); val top = Controls.topVolume(st).coerceAtLeast(1)
        val v = Math.round(pct * top / 100f).coerceIn(1, top)
        if (v != a.getStreamVolume(st)) { try { a.setStreamVolume(st, v, 0) } catch (_: Exception) {}; remember(ctx) }
    }

    /** Głośność rozmowy w procentach (0–100). */
    fun pct(ctx: Context): Int { val st = stream(ctx); return (am(ctx).getStreamVolume(st) * 100 / Controls.topVolume(st).coerceAtLeast(1)).coerceAtMost(100) }

    fun label(ctx: Context): String {
        val g = Prefs.gain.toFloat()
        return "Głośność ${pct(ctx)}%" + if (g > 3.01f) " + ${fmt(g)}×" else ""
    }

    fun micUp() { MIC.firstOrNull { it > Prefs.micGain + 0.01f }?.let { Prefs.sp.edit().putString("mic_gain", fmt(it)).apply() } }
    fun micDown() { MIC.lastOrNull { it < Prefs.micGain - 0.01f }?.let { Prefs.sp.edit().putString("mic_gain", fmt(it)).apply() } }
    fun micLabel() = "Mikrofon ${fmt(Prefs.micGain)}×"
}
