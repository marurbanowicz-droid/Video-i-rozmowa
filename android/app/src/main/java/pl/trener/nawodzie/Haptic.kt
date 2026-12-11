package pl.trener.nawodzie

import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/**
 * Krótkie wibracje potwierdzające przełączniki – włączenie i wyłączenie czuć inaczej, więc nie trzeba patrzeć na ekran.
 * Systemowe efekty Androida (czyste i krótkie); wyłączane w ustawieniach („Wibracje przycisków”).
 */
object Haptic {
    private var vib: Vibrator? = null
    fun init(ctx: android.content.Context) {
        vib = try {
            if (Build.VERSION.SDK_INT >= 31) ctx.getSystemService(VibratorManager::class.java)?.defaultVibrator
            else @Suppress("DEPRECATION") ctx.getSystemService(Vibrator::class.java)
        } catch (_: Throwable) { null }
    }

    private fun play(predef: Int, fallback: LongArray) {
        if (!Prefs.haptics) return
        val v = vib ?: return
        try {
            if (Build.VERSION.SDK_INT >= 29) v.vibrate(VibrationEffect.createPredefined(predef))
            else v.vibrate(VibrationEffect.createWaveform(fallback, -1))
        } catch (_: Throwable) {}
    }

    /** Włączenie (mikrofon, stabilizacja, szum…). */
    fun on() = play(if (Build.VERSION.SDK_INT >= 29) VibrationEffect.EFFECT_CLICK else 0, longArrayOf(0, 20))
    /** Wyłączenie / anulowanie. */
    fun off() = play(if (Build.VERSION.SDK_INT >= 29) VibrationEffect.EFFECT_DOUBLE_CLICK else 0, longArrayOf(0, 20, 60, 20))
    /** Ważne: wycisz wszystko, „Ostatnia minuta”. */
    fun heavy() = play(if (Build.VERSION.SDK_INT >= 29) VibrationEffect.EFFECT_HEAVY_CLICK else 0, longArrayOf(0, 45))
    /** Drobne: zmiana trybu, źródło dźwięku, synchronizacja 0:30 / 0:15, przeskok obiektywu. */
    fun tick() = play(if (Build.VERSION.SDK_INT >= 29) VibrationEffect.EFFECT_TICK else 0, longArrayOf(0, 10))
    /** Trener: zawodnik stracił połączenie (3 × 40 ms). */
    fun lost() {
        if (!Prefs.haptics) return
        try { vib?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 40, 80, 40, 80, 40), -1)) } catch (_: Throwable) {}
    }
}
