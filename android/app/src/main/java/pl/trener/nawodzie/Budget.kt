package pl.trener.nawodzie

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock

/**
 * Ile jeszcze nagram: minuty filmu według wolnego miejsca i baterii oraz ostrzeżenia o małym zapasie i przegrzaniu telefonu.
 * Zużycie baterii i rozmiar minuty filmu aplikacja mierzy w czasie nagrywania, osobno dla każdej jakości, i pamięta. Pierwsze wartości są szacunkowe.
 */
object Budget {
    @Volatile var spaceMin = -1; private set
    /** -1 – telefon się ładuje. */
    @Volatile var batteryMin = -1; private set
    @Volatile var level = -1; private set
    @Volatile var free = 0L; private set
    /** Mniejsza z obu wartości (minuty) albo -1. */
    val min: Int get() = if (batteryMin < 0) spaceMin else if (spaceMin < 0) batteryMin else minOf(spaceMin, batteryMin)
    /** Ostrzeżenie na ekranie trenera. */
    var onWarn: ((String) -> Unit)? = null

    private var lastT = 0L; private var lastPct = 0.0; private var lastRec = false; private var lastKey = ""
    private var accT = 0.0; private var accP = 0.0
    private var full = 0.0                       // pojemność w µAh, wyliczona z licznika ładunku
    private var toldLow = Int.MAX_VALUE; private var toldHot = 0L

    private fun key() = Prefs.quality + if (CamRec.fpsActive > 30) "_${CamRec.fpsActive}" else ""
    private fun num(k: String, d: Double) = Prefs.sp.getFloat(k, d.toFloat()).toDouble()
    private fun learn(k: String, v: Double) {
        val old = if (Prefs.sp.contains(k)) num(k, v) else v
        Prefs.sp.edit().putFloat(k, (old * 0.6 + v * 0.4).toFloat()).apply()
    }
    /** Procent baterii na minutę nagrywania (z rozmową, stabilizacją i jasnym ekranem). */
    private fun drain(): Double = num("drain_" + key(), when (Prefs.quality) { "HD" -> 0.5; "UHD" -> 0.75; else -> 0.6 } * if (CamRec.fpsActive > 30) 1.25 else 1.0)
    /** Bajty na minutę filmu razem z dźwiękiem. */
    private fun perMin(): Double = num("mbmin_" + key(), when (Prefs.quality) { "HD" -> 45.0; "UHD" -> 300.0; else -> 105.0 } * maxOf(1.0, CamRec.fpsActive / 30.0)) * 1048576.0 + 7e6

    /** Wywoływane co kilkanaście sekund w czasie sesji trenera. */
    fun tick(ctx: Context) {
        val now = SystemClock.elapsedRealtime()
        val b = try { ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) } catch (_: Exception) { null } ?: return
        val lv = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) * 100.0 / b.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        val plugged = b.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
        val temp = b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10f
        level = lv.toInt()
        // licznik ładunku ma dużo drobniejszy krok niż cały procent
        val cnt = try { ctx.getSystemService(BatteryManager::class.java).getLongProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER) } catch (_: Exception) { 0L }
        val fine = cnt in 100_000L..30_000_000L && lv >= 5
        if (fine) { val f = cnt * 100.0 / lv; full = if (full == 0.0) f else full * 0.95 + f * 0.05 }
        val pct = if (fine) cnt * 100.0 / full else lv

        val rec = CamRec.recording != null; val k = key(); val dt = (now - lastT) / 60_000.0
        if (rec && lastRec && !plugged && k == lastKey && dt < 2) {
            accT += dt; accP += (lastPct - pct).coerceIn(0.0, 5.0)
            if (accT >= 4 && accP >= (if (fine) 1.0 else 3.0)) { learn("drain_$k", (accP / accT).coerceIn(0.1, 3.0)); accT = 0.0; accP = 0.0 }
        } else if (plugged || k != lastKey) { accT = 0.0; accP = 0.0 }
        val sec = if (rec) (System.currentTimeMillis() - CamRec.recStartedAt) / 1000.0 else 0.0
        if (rec && sec > 20) CamRec.recFile?.length()?.takeIf { it > 0 }?.let { size -> if (dt > 0 && dt < 2) learn("mbmin_$k", (size / 1048576.0 / (sec / 60)).coerceIn(10.0, 2000.0)) }
        lastT = now; lastPct = pct; lastRec = rec; lastKey = k

        free = try { ctx.filesDir.usableSpace } catch (_: Exception) { 0L }
        val all = ((free - 500e6) / perMin()).coerceAtLeast(0.0)
        // zapis w Galerii potrzebuje na chwilę drugiej kopii filmu – odkładamy na nią 10 minut
        var s = maxOf(all - 10, all / 2)
        if (rec) { val one = (all - sec / 60) / 2; if (one < 5) s = minOf(s, one.coerceAtLeast(0.0)) }
        spaceMin = s.toInt()
        batteryMin = if (plugged) -1 else ((pct - 3) / drain()).coerceAtLeast(0.0).toInt()

        val thermal = if (Build.VERSION.SDK_INT >= 29) try { ctx.getSystemService(PowerManager::class.java).currentThermalStatus } catch (_: Exception) { 0 } else 0
        warn(rec, temp, thermal, now)
        Engine.changed()
    }

    private fun warn(rec: Boolean, temp: Float, thermal: Int, now: Long) {
        val m = min
        if (m > 15) toldLow = Int.MAX_VALUE
        if (m in 0..Prefs.budgetWarn && Prefs.budgetWarn > 0 && (rec || onWarn != null)) {
            val stage = if (m <= 3) 3 else 10
            if (stage < toldLow) {
                toldLow = stage
                val why = if (batteryMin in 0..m) "bateria $level%" else "mało miejsca w telefonie"
                tell("Zostało ok. ${maxOf(1, m)} min nagrań: $why", if (stage == 3) "Kończy się " + (if (batteryMin in 0..m) "bateria" else "miejsce na nagrania") else null)
            }
        }
        if (Prefs.heatWarn && (thermal >= 3 || temp >= 45f) && (rec || onWarn != null) && (toldHot == 0L || now - toldHot > 5 * 60_000)) {
            toldHot = now
            tell("Telefon jest gorący (${Math.round(temp)}°C). Schowaj go w cień, bo może przerwać nagranie", "Telefon się przegrzewa")
        }
    }

    private fun tell(text: String, voice: String?) = alert(text, voice, true)
    /** Ostrzeżenie na ekranie trenera (albo w dymku, gdy jest schowany), z wibracją i głosem. */
    fun alert(text: String, voice: String?, buzz: Boolean) {
        onWarn?.invoke(text) ?: Notifier.toast(text)
        if (buzz) Haptic.lost()
        if (voice != null && Prefs.warnVoice) Notifier.say(voice)
    }

    fun details(): String {
        if (spaceMin < 0) return "Obliczam…"
        fun f(m: Int) = if (m >= 120) "ok. ${m / 60} godz. ${m % 60} min" else "ok. $m min"
        return "Miejsce: ${f(spaceMin)} (wolne ${fmtBytes(free).replace('.', ',')})\nBateria $level%: " + if (batteryMin < 0) "ładuje się" else f(batteryMin)
    }
}
