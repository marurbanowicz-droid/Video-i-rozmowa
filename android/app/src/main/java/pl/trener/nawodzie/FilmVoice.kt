package pl.trener.nawodzie

import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Głos zawodników w filmie. W trakcie nagrania telefon każdego wybranego zawodnika zapisuje jego mikrofon i dosyła go do trenera
 * kanałem danych; po zerwaniu łączności nagrywa dalej, a resztę dosyła po powrocie. Film zapisuje się z tym, co już dotarło,
 * a gdy przyjdzie reszta, w Galerii zastępuje go wersja z kompletem głosów.
 *
 * Wiadomości: vr – nagrywaj / koniec, vs – zgoda albo odmowa, vc – porównanie zegarów, va – potwierdzenie odbioru; dźwięk leci ramkami [VoicePiece].
 * Metody z dopiskiem „silnik” wywołuje wątek [Engine.exec].
 */
object FilmVoice {
    private const val TAG = "FilmVoice"
    private fun now() = SystemClock.elapsedRealtime()
    private fun ns() = SystemClock.elapsedRealtimeNanos()

    // =====================================================================  trener
    private class Take(val id: Long, val dir: File) {
        val who = ConcurrentHashMap<String, VoiceIn>()
        val names = ConcurrentHashMap<String, String>()
        @Volatile var endNs = 0L            // koniec nagrania (zegar trenera); 0 – trwa
        @Volatile var busy = false
        @Volatile var tries = 0
        val complete get() = who.values.all { it.ended }
        fun save() { try { File(dir, "info.json").writeText(JSONObject().put("end", endNs).put("boot", boot()).put("names", JSONObject(names as Map<*, *>)).put("gaps", JSONObject().also { g -> for (c in names.keys) best(c)?.let { g.put(c, org.json.JSONArray().put(it.first).put(it.second)) } }).toString()) } catch (e: Exception) { Log.w(TAG, "save", e) } }
        var oldGaps: JSONObject? = null
        fun gapOf(c: String): Long? = best(c)?.first
        /** Różnica zegarów i jej niepewność: dokładniejsza z zapisanej przy filmie i mierzonej teraz (po ponownym włączeniu telefonu obowiązuje zapisana). */
        fun best(c: String): Pair<Long, Long>? {
            val old = oldGaps?.optJSONArray(c)?.let { it.getLong(0) to it.getLong(1) }
            val new = gaps[c]?.let { g -> g.gap?.let { it to g.error } }
            return if (old == null) new else if (new == null || new.second >= old.second || kotlin.math.abs(new.first - old.first) > 5_000_000_000L) old else new
        }
    }
    /** Chwila włączenia telefonu – zegar, na którym opierają się czasy, zaczyna się wtedy od zera. */
    private fun boot() = (System.currentTimeMillis() - now()) / 60_000

    private val takes = ConcurrentHashMap<Long, Take>()
    private val gaps = ConcurrentHashMap<String, ClockGap>()
    @Volatile private var live: Take? = null
    @Volatile private var lastCall = 0L
    private val worker = Executors.newSingleThreadExecutor()
    private fun root() = File(Engine.app.filesDir, "voices")

    fun filmStarted(id: Long) {
        if (!Prefs.voiceOn || Engine.role != Engine.Role.COACH) return
        val t = Take(id, File(root(), "$id").apply { mkdirs() })
        takes[id] = t; live = t; lastCall = 0
        Engine.exec.execute { tickCoach() }
    }
    fun filmStopped(id: Long) {
        val t = takes[id] ?: return
        if (t.endNs != 0L) return
        t.endNs = ns(); if (live === t) live = null
        t.save(); lastCall = 0
        Engine.exec.execute { tickCoach() }
    }

    /** Silnik, co 0,2 s. */
    fun tickCoach() {
        if (now() - lastCall < 2500) return
        lastCall = now()
        val open = takes.values.filter { it === live || (it.endNs != 0L && !it.complete) }
        if (open.isNotEmpty()) for (a in Engine.athletesView) {
            if (a.status != "online" || !a.app || a.coach) continue
            var any = false
            for (t in open) {
                if (t === live) { if (a.cid !in Prefs.voiceOff) { Engine.voiceMsg(a.cid, JSONObject().put("t", "vr").put("id", t.id).put("on", true)); any = true } }
                else if (t.who[a.cid]?.ended == false) { Engine.voiceMsg(a.cid, JSONObject().put("t", "vr").put("id", t.id).put("on", false).put("end", t.gapOf(a.cid)?.takeIf { t.endNs > 1 }?.let { t.endNs + it } ?: 0L)); any = true }
            }
            if (any) Engine.voiceMsg(a.cid, JSONObject().put("t", "vc").put("a", ns()))
        }
        later()
    }

    /** Silnik: odpowiedzi zawodnika. */
    fun fromAthlete(cid: String, name: String, o: JSONObject) {
        when (o.optString("t")) {
            "vc" -> gaps.getOrPut(cid) { ClockGap() }.add(o.optLong("a"), o.optLong("b"), ns())
            "vs" -> { val t = takes[o.optLong("id")] ?: return; if (o.optBoolean("ok")) join(t, cid, name) }
        }
    }
    private fun join(t: Take, cid: String, name: String) {
        if (t.who.containsKey(cid)) return
        t.names[cid] = name; t.who[cid] = VoiceIn(File(t.dir, "$cid.v")); t.save()
        Log.i(TAG, "film ${t.id}: nagrywa się głos $name")
        Engine.changed()
    }
    /** Silnik: kawałek głosu. */
    fun piece(cid: String, raw: ByteArray) {
        val id = java.nio.ByteBuffer.wrap(raw).getLong(4)
        val t = takes[id]
        if (t == null) { Engine.voiceMsg(cid, JSONObject().put("t", "va").put("id", id).put("drop", true)); return }        // filmu już nie ma – zawodnik może skasować resztę
        val v = t.who[cid] ?: return
        val to = try { v.add(raw) } catch (e: Exception) { Log.w(TAG, "zapis", e); return }
        Engine.voiceMsg(cid, JSONObject().put("t", "va").put("id", id).put("to", to))
    }
    /** Czy do filmu [id] ktoś nagrywał głos. */
    fun any(id: Long) = takes[id]?.who?.isNotEmpty() ?: false
    /** Czyj głos nagrywa się teraz. */
    fun nowNames(): List<String> = live?.names?.values?.toList() ?: emptyList()

    /** Zapis filmu: krótko czeka na końcówkę głosów. */
    fun await(id: Long, ms: Long) {
        val t = takes[id] ?: return; val s = now()
        while (now() - s < ms && !t.complete) {
            val here = Engine.athletesView.filter { it.status == "online" }.map { it.cid }
            if (t.who.none { !it.value.ended && it.key in here }) break        // brakuje tylko tych bez zasięgu
            Thread.sleep(200)
        }
        Log.i(TAG, "film $id: głosy ${t.who.size}, komplet ${t.complete}, czekanie ${now() - s} ms")
    }

    class Made(val names: List<String>, val complete: Boolean)
    /**
     * Ścieżka głosów (16 kHz, na osi dźwięku filmu) w pliku [out]; null – nie ma czego dodać. [n] – próbek 16 kHz, [t0] – zegar pierwszej próbki filmu,
     * [coach] – mowa trenera oddzielona od szumu (do pomijania echa).
     */
    fun make(id: Long, n: Long, t0: Long, coach: File?, out: File): Made? {
        val t = takes[id] ?: return null
        if (t.who.isEmpty() || n <= 0 || t0 <= 0 || !FilmSound.ready) return null
        t.save()
        val all = t.complete; val names = ArrayList<String>()
        val sum = File(t.dir, "sum.tmp"); VoiceTrack.empty(sum, n)
        try {
            for ((cid, v) in t.who) {
                val gap = t.gapOf(cid); if (gap == null) { Log.w(TAG, "brak porównania zegarów: $cid"); continue }
                val x = File(t.dir, "x.tmp"); val d = File(t.dir, "d.tmp")
                try {
                    if (!VoiceTrack.lay(v.f, x, n, t0, gap)) continue
                    FilmSound.analyse(x, Clean.SR, 1, d) {}
                    val s = VoiceTrack.add(if (Prefs.athletesNoise == false) x else d, d, coach, sum, Prefs.voiceGain)
                    Log.i(TAG, "${t.names[cid]}: %.1f s mowy, zegar ±%d ms".format(s, (t.best(cid)?.second ?: 0) / 1_000_000))
                    if (s > 0) names.add(t.names[cid] ?: "Zawodnik")
                } finally { x.delete(); d.delete() }
            }
            if (names.isEmpty()) return Made(names, all)
            VoiceTrack.finish(sum, out, n)
            return Made(names, all)
        } finally { sum.delete() }
    }

    /** Dokańcza filmy zapisane bez kompletu głosów. */
    private fun later() {
        if (CamRec.recording != null || CamRec.muxing || !FilmSound.ready) return
        for (t in takes.values) {
            if (t.endNs == 0L || t.busy || !t.complete || t.who.isEmpty() || t.tries >= 3) continue
            val i = FilmSound.item(t.id) ?: continue
            if (i.o.optBoolean("voices_done", true)) continue
            t.busy = true; t.tries++
            worker.execute { try { FilmSound.addVoices(i) } catch (e: Throwable) { Log.e(TAG, "later", e) } finally { t.busy = false } }
        }
    }

    /** Start aplikacji: głosy z ostatnich 2 dni, starsze znikają. */
    @Synchronized fun load() {
        for (d in root().listFiles() ?: return) try {
            val id = d.name.toLong()
            if (System.currentTimeMillis() - id > FilmSound.KEEP_MS) { takes.remove(id); d.deleteRecursively(); continue }
            if (takes.containsKey(id)) continue
            val o = JSONObject(File(d, "info.json").readText()); val t = Take(id, d)
            t.endNs = o.optLong("end").takeIf { it > 0 } ?: 1L
            // po ponownym włączeniu telefonu zegar liczy od nowa: czasy nowych kawałków do niego nie pasują, ale stare różnice zegarów nadal są dobre
            t.oldGaps = o.optJSONObject("gaps")
            o.optJSONObject("names")?.let { m -> for (c in m.keys()) { t.names[c] = m.getString(c); t.who[c] = VoiceIn(File(d, "$c.v")) } }
            takes[id] = t
        } catch (e: Exception) { Log.w(TAG, "load ${d.name}", e); if (System.currentTimeMillis() - d.lastModified() > FilmSound.KEEP_MS) d.deleteRecursively() }
    }
    /** Osoby, na których głos film jeszcze czeka. */
    fun waiting(id: Long): List<String> = takes[id]?.let { t -> t.who.filter { !it.value.ended }.mapNotNull { t.names[it.key] } } ?: emptyList()

    // =====================================================================  zawodnik
    private val outs = ConcurrentHashMap<Long, VoiceOut>()
    @Volatile private var rec: VoiceOut? = null
    private val enc = Executors.newSingleThreadExecutor()
    /** Czy trener właśnie nagrywa film z głosem tego zawodnika. */
    val recordingMe: Boolean get() = rec?.let { now() - it.heard < 12_000 } ?: false

    /** Silnik: polecenia trenera. */
    fun fromCoach(o: JSONObject, reply: (JSONObject) -> Unit) {
        val id = o.optLong("id")
        when (o.optString("t")) {
            "vc" -> reply(JSONObject().put("t", "vc").put("a", o.optLong("a")).put("b", ns()))
            "va" -> { val v = outs[id] ?: return; if (o.optBoolean("drop")) { if (rec === v) stopMic(); outs.remove(id) } else { v.ack(o.optInt("to", -1), now()); if (v.done) outs.remove(id) } }
            "vr" -> if (o.optBoolean("on")) {
                val ok = Prefs.voiceOk && android.os.Build.VERSION.SDK_INT >= 26
                reply(JSONObject().put("t", "vs").put("id", id).put("ok", ok))
                if (!ok) { stopMic(); return }
                var v = outs[id]
                if (v == null) { stopMic(); v = VoiceOut(id); outs[id] = v; startMic(v); Engine.changed() }
                else if (rec !== v && !v.ended) { stopMic(); startMic(v); Engine.changed() }       // po powrocie do pokoju albo ponownej zgodzie
                v.heard = now()
            } else {
                val v = outs[id] ?: return
                if (rec === v) stopMic()
                val end = o.optLong("end"); enc.execute { v.end(end) }
            }
        }
    }
    private fun startMic(v: VoiceOut) {
        rec = v
        Engine.voiceSink = { b, sr, ch ->
            val t = ns() - b.size / (2L * ch) * 1_000_000_000L / sr; val open = Engine.talking
            if (now() - v.heard > 300_000) stopMic()          // 5 minut bez wiadomości od trenera
            else enc.execute { try { v.mic(b, sr, ch, t, open) } catch (e: Throwable) { Log.w(TAG, "mic", e) } }
        }
    }
    private fun stopMic() { val v = rec; rec = null; Engine.voiceSink = null; if (v != null) { enc.execute { v.pause() }; Engine.changed() } }

    /** Silnik, co 0,2 s: wysyła, ile łącze przyjmie. [send] zwraca false, gdy nie ma kanału albo jest zapchany. */
    fun tickAthlete(send: (ByteArray) -> Boolean, room: () -> Boolean) {
        for (v in outs.values.sortedBy { it.id }) {
            if (now() - v.heard > 6 * 3600_000L) { outs.remove(v.id); continue }
            while (room()) { val p = v.next(now()) ?: break; if (!send(p)) return }
        }
    }
    fun sessionEnd() { stopMic() }
}
