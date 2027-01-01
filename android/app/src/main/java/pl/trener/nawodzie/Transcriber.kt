package pl.trener.nawodzie

import java.io.File
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Zamiana notatki na tekst: model Parakeet w telefonie.
 * Błędy są zgłaszane wyjątkiem z pełnym opisem (widać go w Ustawienia → Notatki głosowe → Kolejka).
 */
object Transcriber {
    class NotReady(msg: String) : Exception(msg)

    fun run(pcm16k: File): String {
        if (Parakeet.ready) return Parakeet.transcribe(split(readPcm(pcm16k)))
        throw NotReady(if (Parakeet.downloading) "czeka na pobranie modelu rozpoznawania mowy" else "model rozpoznawania mowy nie jest pobrany")
    }

    fun readPcm(f: File): ShortArray {
        val b = java.nio.ByteBuffer.wrap(f.readBytes()).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        return ShortArray(b.remaining()).also { b.get(it) }
    }

    /**
     * Głośność mowy w dBFS: najgłośniejszy fragment 0,1 s. Progi z nagrań z telefonu: cisza −69, za cicho na rozpoznanie −30,
     * notatka jeszcze czytelna −22, normalna −10.
     */
    fun speechLevel(s: ShortArray): Double {
        val n = s.size / 1600
        if (n == 0) return -120.0
        return (0 until n).maxOf { i ->
            var e = 0.0
            for (k in i * 1600 until (i + 1) * 1600) { val x = s[k] / 32768.0; e += x * x }
            20 * log10(sqrt(e / 1600) + 1e-6)
        }
    }

    /** Miesza do mono i zmniejsza próbkowanie do 16 kHz (średnia z okna – bez pisków z wysokich tonów). */
    fun to16k(pcm: File, rate: Int, ch: Int): ShortArray {
        val src = readPcm(pcm)
        val frames = src.size / ch
        val mono = FloatArray(frames)
        for (i in 0 until frames) { var a = 0f; for (c in 0 until ch) a += src[i * ch + c]; mono[i] = a / ch }
        if (rate == 16000) return ShortArray(frames) { mono[it].toInt().toShort() }
        val step = rate / 16000.0
        val n = (frames / step).toInt()
        val half = (step / 2).coerceAtLeast(0.5)
        return ShortArray(n) { i ->
            val c = i * step
            val a = Math.ceil(c - half).toInt().coerceAtLeast(0); val b = Math.floor(c + half).toInt().coerceAtMost(frames - 1)
            var e = 0f; for (k in a..b) e += mono[k]
            (e / (b - a + 1).coerceAtLeast(1)).toInt().coerceIn(-32768, 32767).toShort()
        }
    }

    /** Dzieli długie nagranie na fragmenty do 40 s, tnąc w najcichszym miejscu. */
    private fun split(s: ShortArray): List<ShortArray> {
        val max = 16000 * 40; val minLen = 16000 * 20; val win = 3200
        val res = ArrayList<ShortArray>()
        var start = 0
        while (start < s.size) {
            var end = minOf(start + max, s.size)
            if (end < s.size) {
                var best = end; var bestE = Long.MAX_VALUE
                var p = start + minLen
                while (p + win <= end) { var e = 0L; for (k in p until p + win step 8) e += abs(s[k].toInt()); if (e < bestE) { bestE = e; best = p + win / 2 }; p += win / 2 }
                end = best
            }
            res.add(s.copyOfRange(start, end)); start = end
        }
        return res
    }
}
