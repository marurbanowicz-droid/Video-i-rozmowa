package pl.trener.nawodzie

import android.content.Context
import android.media.AudioManager
import android.os.SystemClock
import java.nio.ShortBuffer

/**
 * Pilnuje, czy w czasie nagrywania filmu albo notatki mikrofon naprawdę coś łapie. Rozładowane słuchawki, rozmowa telefoniczna albo inna
 * aplikacja, która zajęła mikrofon, dają idealną ciszę: same zera albo brak próbek. Prawdziwy mikrofon zawsze łapie choć trochę szumu.
 */
object MicWatch {
    private const val FLOOR = 4            // próbki do tej wartości (z 32768) to cisza
    private const val AGAIN = 60_000L      // przypomnienie, dopóki nic się nie zmieni
    @Volatile private var sound = 0L
    private var since = 0L; private var told = 0L

    /** Porcja dźwięku z mikrofonu (wątek dźwięku). */
    fun feed(s: ShortBuffer) {
        for (i in 0 until s.limit()) { val v = s.get(i).toInt(); if (v > FLOOR || v < -FLOOR) { sound = SystemClock.elapsedRealtime(); return } }
    }

    /** Wywoływane co 2 sekundy w czasie sesji trenera. */
    fun tick(ctx: Context) {
        val sec = Prefs.micWarn
        if (sec == 0 || (CamRec.recording == null && !VoiceNote.recording)) { since = 0; told = 0; return }
        val now = SystemClock.elapsedRealtime()
        if (since == 0L) since = now
        val quiet = now - maxOf(since, sound)
        if (quiet < sec * 1000L) {
            if (told != 0L && quiet < 3000) { told = 0; Budget.alert("Mikrofon znów działa", null, false) }
            return
        }
        if (told != 0L && now - told < AGAIN) return
        told = now
        val call = try { ctx.getSystemService(AudioManager::class.java).mode == AudioManager.MODE_IN_CALL } catch (_: Exception) { false }
        Budget.alert("Mikrofon milczy od ${quiet / 1000} s, nagranie jest bez dźwięku. " + if (call) "Trwa rozmowa telefoniczna" else "Sprawdź słuchawki", "Mikrofon nic nie nagrywa", true)
    }
}
