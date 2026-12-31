package pl.trener.nawodzie

import android.content.Context
import android.content.SharedPreferences
import androidx.preference.PreferenceManager
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom

data class Room(var code: String, var name: String)

/** Wszystkie ustawienia i zapisane dane aplikacji (przetrwają aktualizację). */
object Prefs {
    lateinit var sp: SharedPreferences

    fun init(ctx: Context) {
        sp = PreferenceManager.getDefaultSharedPreferences(ctx)
        if (!sp.contains("cid")) sp.edit().putString("cid", genCode(10)).apply()
        if (!sp.contains("web_url")) sp.edit().putString("web_url", BuildConfig.WEB_URL).apply()
        loadRooms()
    }

    private const val ALPH = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    private val rnd = SecureRandom()
    fun genCode(n: Int = 4) = (1..n).map { ALPH[rnd.nextInt(ALPH.length)] }.joinToString("")
    fun sanitizeCode(s: String) = s.uppercase().filter { it in 'A'..'Z' || it in '0'..'9' }.take(8)

    // ---------- ustawienia ----------
    val cid: String get() = sp.getString("cid", "") ?: ""
    /** Stały token tej instalacji dla serwera sygnalizacyjnego – pozwala wrócić pod własny identyfikator po zerwaniu sieci. */
    val sigToken: String get() = sp.getString("sig_token", null) ?: genCode(16).lowercase().also { sp.edit().putString("sig_token", it).apply() }
    /** Ostatnio ustawiona głośność rozmowy (-1 = jeszcze nie ustawiano). */
    var voiceVol: Int
        get() = sp.getInt("voice_vol", -1)
        set(v) = sp.edit().putInt("voice_vol", v).apply()
    var athName: String
        get() = sp.getString("ath_name", "") ?: ""
        set(v) = sp.edit().putString("ath_name", v).apply()
    var lastRoom: String
        get() = sp.getString("last_room", "") ?: ""
        set(v) = sp.edit().putString("last_room", v).apply()

    val coachNoise get() = sp.getBoolean("coach_noise", false)
    val coachWind get() = sp.getBoolean("coach_wind", true)
    val athNoise get() = sp.getBoolean("ath_noise", true)
    val athWind get() = sp.getBoolean("ath_wind", true)
    val crosstalk get() = sp.getBoolean("crosstalk", true)
    val quality: String get() = sp.getString("quality", "FHD") ?: "FHD"
    /** Liczba klatek na sekundę nagrania; 0 = automatycznie (zwykle 30). */
    val fps: Int get() = (sp.getString("fps", "0") ?: "0").toIntOrNull() ?: 0
    /** off | std (systemowa) | sport (duże kadrowanie + żyroskop) */
    /** off – optyczna (OIS); eis – systemowa elektroniczna; super – jak Super Steady; superh – super + poziomy horyzont. */
    val stabMode: String get() = (sp.getString("stab_mode", "off") ?: "off").let { if (it in setOf("off", "eis", "super", "superh")) it else "off" }
    /** SUPER+H ze stałą wysokością horyzontu (w menu: HORYZONT). */
    val stabHLock get() = sp.getBoolean("stab_hlock", true)
    /** Tryb stabilizacji tak, jak widzi go użytkownik: off | eis | super | superh | horizon. */
    var stabChoice: String
        get() = if (stabMode == "superh" && stabHLock) "horizon" else stabMode
        set(v) = sp.edit().putString("stab_mode", if (v == "horizon") "superh" else v).apply { if (v == "horizon" || v == "superh") putBoolean("stab_hlock", v == "horizon") }.apply()
    /** Siła wygładzania toru kamery (0,2 – słabe … 1,0 – mocne). */
    val stabSmooth: Double get() = (sp.getString("stab_smooth", "0.35") ?: "0.35").toDoubleOrNull()?.coerceIn(0.1, 1.5) ?: 0.35
    /** Z ilu sekund liczone jest średnie położenie telefonu, za którym przesuwa się kadr (0 – kadr podąża od razu). */
    val stabStand: Double get() = (sp.getString("stab_stand", "5") ?: "5").toDoubleOrNull()?.coerceIn(0.0, 15.0) ?: 5.0
    val stabTimeMs: Long get() = (sp.getString("stab_t_ms", "0") ?: "0").trim().toLongOrNull()?.coerceIn(-150, 150) ?: 0L
    /** Kierunek odczytu matrycy: 1 – od góry obrazu, -1 – od dołu, 0 – bez korekty „galaretki”. */
    val stabRs: Int get() = (sp.getString("stab_rs", "1") ?: "1").toIntOrNull()?.coerceIn(-1, 1) ?: 1
    val stabFScale: Double get() = ((sp.getString("stab_fscale", "100") ?: "100").trim().toDoubleOrNull() ?: 100.0).coerceIn(50.0, 200.0) / 100.0
    val stabLog get() = sp.getBoolean("stab_log", false)
    val stabRawCal get() = sp.getBoolean("stab_rawcal", false)
    val sportCrop: Float get() = (sp.getString("sport_crop", "1.6") ?: "1.6").toFloatOrNull() ?: 1.6f
    val sportInvH get() = sp.getBoolean("sport_inv_h", false)
    val sportInvV get() = sp.getBoolean("sport_inv_v", false)
    val sportInvRoll get() = sp.getBoolean("sport_inv_roll", false)
    /** Tryby Horyzont: przesunięcie czasu żyroskopu względem klatek (ms) i odwrócenie kierunku korekty. */
    val stabOffsetMs: Long get() = (sp.getString("stab_offset", "10") ?: "10").trim().toLongOrNull()?.coerceIn(-200, 200) ?: 10L
    val stabInvert get() = sp.getBoolean("stab_invert", false)
    /** open (rozmowa ciągła) | ptt (naciśnij, aby mówić) */
    val talkMode: String get() = sp.getString("talk_mode", "open") ?: "open"
    val headsetAction: String get() = sp.getString("headset_action", "mute_all") ?: "mute_all"
    fun volAction(up: Boolean, coach: Boolean): String =
        sp.getString(if (up) "vol_up" else "vol_down", null) ?: if (!coach) "volume" else if (up) "mute_all" else "record"
    /** Wzmocnienie mikrofonu (wysyłanego głosu). Nagranie zawsze dostaje surowy dźwięk. */
    val micGain: Float get() = (sp.getString("mic_gain", "1") ?: "1").toFloatOrNull() ?: 1f
    /** Wzmocnienie odbieranego głosu (WebRTC: 0–10). */
    val gain: Double get() = (sp.getString("gain", "3") ?: "3").toDoubleOrNull() ?: 3.0
    val kbps: Int get() = (sp.getString("kbps", "32") ?: "32").toIntOrNull() ?: 32
    val turnUrl: String get() = (sp.getString("turn_url", "") ?: "").trim()
    val webUrl: String get() = (sp.getString("web_url", BuildConfig.WEB_URL) ?: BuildConfig.WEB_URL).trim().ifEmpty { BuildConfig.WEB_URL }
    val audioOffsetMs: Long get() = (sp.getString("audio_offset", "0") ?: "0").trim().toLongOrNull() ?: 0L
    /** Notatki głosowe: opcjonalny klucz OpenAI (używany, dopóki model w telefonie nie jest pobrany). */
    /** Nagranie z surowego mikrofonu (bez redukcji szumów i AGC systemu) – przy starcie sesji. */
    val recRaw get() = sp.getBoolean("rec_raw", false)
    /** Wyciszanie wiatru w dźwięku filmu (po zatrzymaniu nagrania). */
    var filmWind: Wind
        get() = Wind.of(sp.getString("film_wind", "strong"))
        set(v) = sp.edit().putString("film_wind", v.key).apply()
    /** Gwizdek, trąbka i pikanie zegarka zostają w filmie mimo wyciszania. */
    val filmSignals get() = sp.getBoolean("film_signals", true)
    /** Wyciszanie szumów u zawodników z menu trenera (null – trener jeszcze go nie ustawiał, każdy ma swoje). */
    val athletesNoise: Boolean? get() = if (sp.contains("noise_all")) sp.getBoolean("noise_all", true) else null
    /** Głos zawodników w filmie: czy, kogo pominąć (domyślnie nagrywają się wszyscy), gdzie zapisać (mix | file | both) i jak głośno. */
    val voiceOn get() = sp.getBoolean("voice_on", true)
    var voiceOff: Set<String>
        get() = sp.getStringSet("voice_off", emptySet())?.toSet() ?: emptySet()
        set(v) = sp.edit().putStringSet("voice_off", v.toSet()).apply()
    val voiceWhere: String get() = sp.getString("voice_where", "mix") ?: "mix"
    val voiceGain: Float get() = (sp.getString("voice_gain", "1") ?: "1").toFloatOrNull()?.coerceIn(0.1f, 4f) ?: 1f
    /** Zawodnik: zgoda na nagrywanie głosu w filmach trenera. */
    val voiceOk get() = sp.getBoolean("voice_ok", true)
    /** Cztery przyciski na dole ekranu trenera, od lewej. */
    var dock: List<String>
        get() = (sp.getString("dock", "") ?: "").split(",").filter { it in DockItem.KEYS }.distinct().takeIf { it.size == 4 } ?: DockItem.DEFAULT
        set(v) = sp.edit().putString("dock", v.joinToString(",")).apply()
    /** Domyślny zapis notatki: co (text | audio | both) i gdzie (obsidian | phone | all). */
    val noteWhat: String get() = (sp.getString("note_what", NoteStore.TEXT) ?: NoteStore.TEXT)
    val noteDest: String get() = (sp.getString("note_dest", NoteStore.OBSIDIAN) ?: NoteStore.OBSIDIAN)
    /** Folder w Obsidianie wybrany w systemowym oknie. */
    var obsidianTree: String
        get() = sp.getString("obsidian_tree", "") ?: ""
        set(v) = sp.edit().putString("obsidian_tree", v).apply()
    /** Kolor akcentu (Ustawienia → Wygląd). */
    val accent: Int get() {
        val v = sp.getString("accent", "#D4707C") ?: "#D4707C"
        return try { android.graphics.Color.parseColor(if (v == "own") (sp.getString("accent_own", "#D46E7A") ?: "#D46E7A").trim() else v) or (0xFF shl 24) } catch (_: Exception) { 0xFFD4707C.toInt() }
    }
    val openaiKey: String get() = (sp.getString("openai_key", "") ?: "").trim()
    val nSound get() = sp.getBoolean("n_sound", true)
    val nText get() = sp.getBoolean("n_text", true)
    val nVoice get() = sp.getBoolean("n_voice", false)
    /** Zawodnik: po ilu sekundach bez dotykania ekran gaśnie i się blokuje (0 – nigdy). */
    val athLock: Int get() = (sp.getString("ath_lock", "10") ?: "10").toIntOrNull()?.coerceIn(0, 600) ?: 10
    /** Zawodnik: boczny klawisz pokazuje od razu koło aplikacji zamiast blokady telefonu. */
    val athLockKey get() = sp.getBoolean("ath_lock_key", true)
    /** Zawodnik: o ile stopni trzeba obrócić koło. */
    val athLockTurn: Float get() = (sp.getString("ath_lock_turn", "290") ?: "290").toFloatOrNull()?.coerceIn(90f, 340f) ?: 290f

    // ---------- trzymanie zawodnika w kadrze ----------
    val follow get() = sp.getBoolean("follow", true)
    /** Jak szybko kadr nadąża za zawodnikiem (Hz). */
    val followSpeed: Double get() = (sp.getString("follow_speed", "0.45") ?: "0.45").toDoubleOrNull()?.coerceIn(0.1, 1.5) ?: 0.45
    /** Jak daleko od środka w pionie może być zawodnik (część wysokości kadru; 0 – na środku, 9 – bez ograniczenia). */
    val followEdge: Double get() = (sp.getString("follow_vert", "0.36") ?: "0.36").toDoubleOrNull()?.coerceIn(0.0, 9.0) ?: 0.36
    /** Po ilu sekundach bez zawodnika kadr przestaje go szukać. */
    val followLost: Double get() = (sp.getString("follow_lost", "3") ?: "3").toDoubleOrNull()?.coerceIn(1.0, 30.0) ?: 3.0
    val followArrows get() = sp.getBoolean("follow_arrows", true)

    // ---------- zapas nagrań, ostrzeżenia, udostępnianie ----------
    val budgetShow get() = sp.getBoolean("budget_show", true)
    /** Przy ilu minutach zapasu ostrzegać (0 – nigdy, 3 – tylko przy 3, 10 – przy 10 i 3). */
    val budgetWarn: Int get() = (sp.getString("budget_warn", "10") ?: "10").toIntOrNull() ?: 10
    val heatWarn get() = sp.getBoolean("heat_warn", true)
    val warnVoice get() = sp.getBoolean("warn_voice", true)
    /** Po ilu sekundach zupełnej ciszy z mikrofonu ostrzegać w czasie nagrywania (0 – nigdy). */
    val micWarn: Int get() = (sp.getString("mic_warn", "10") ?: "10").toIntOrNull()?.coerceIn(0, 300) ?: 10
    val shareBtn get() = sp.getBoolean("share_btn", true)

    var speaker: Boolean
        get() = sp.getBoolean("speaker", false)
        set(v) = sp.edit().putBoolean("speaker", v).apply()

    // ---------- kamera ----------
    val aspect: String get() = sp.getString("aspect", "16:9") ?: "16:9"
    val watermark get() = sp.getBoolean("watermark", true)
    /** Wibracje potwierdzające przełączniki. */
    val haptics get() = sp.getBoolean("haptics", true)
    /** Czas pierwszej klatki także w samym pliku MP4 (data utworzenia + blok z JSON). */
    val mp4Meta get() = sp.getBoolean("mp4_time", true)
    /** Korekta jasności pamiętana osobno dla trybów SUPER (obiektyw szeroki jest ciemniejszy) i dla pozostałych. */
    private val evSuper get() = stabMode == "super" || stabMode == "superh"
    var evSuperDefault = 0   // ustawiane przez kamerę: ok. +0,7 EV
    var evIndex: Int
        get() = if (evSuper) sp.getInt("ev_index_super", evSuperDefault) else sp.getInt("ev_index", 0)
        set(v) = sp.edit().putInt(if (evSuper) "ev_index_super" else "ev_index", v).apply()

    // ---------- głośności ustawione dla konkretnego zawodnika (1.0 = bez zmian) ----------
    fun athRecvVol(cid: String) = sp.getFloat("rv_$cid", 1f)
    fun athSendVol(cid: String) = sp.getFloat("sv_$cid", 1f)
    fun setAthRecvVol(cid: String, v: Float) = sp.edit().putFloat("rv_$cid", v).apply()
    fun setAthSendVol(cid: String, v: Float) = sp.edit().putFloat("sv_$cid", v).apply()

    // ---------- czuwanie w tle ----------
    const val STANDBY_MS = 2 * 3600_000L
    /** Koniec (lub początek) ostatniej sesji – czuwanie działa przez 2 godziny od tej chwili. */
    var lastSession: Long
        get() = sp.getLong("last_session", 0L)
        set(v) = sp.edit().putLong("last_session", v).apply()
    val standbyUntil: Long get() = lastSession + STANDBY_MS
    val standbyCoach get() = sp.getBoolean("standby_coach", true)
    val standbyAth get() = sp.getBoolean("standby_ath", true)
    /** Ustawiane przez „Zamknij aplikację” – czuwanie nie startuje, dopóki użytkownik nie otworzy aplikacji. */
    var standbyPaused: Boolean
        get() = sp.getBoolean("standby_paused", false)
        set(v) = sp.edit().putBoolean("standby_paused", v).commit().let { }
    var wasCoach: Boolean
        get() = sp.getBoolean("was_coach", false)
        set(v) = sp.edit().putBoolean("was_coach", v).apply()
    var wasAthlete: Boolean
        get() = sp.getBoolean("was_athlete", false)
        set(v) = sp.edit().putBoolean("was_athlete", v).apply()
    fun standbyId() = "tnw-a-" + cid.lowercase()

    // ---------- kto kogo NIE słyszy (pary „słuchacz|mówiący”, osobno dla każdego pokoju) ----------
    fun block(code: String): Set<String> = sp.getStringSet("block_$code", emptySet())?.toSet() ?: emptySet()
    fun setBlock(code: String, v: Set<String>) = sp.edit().putStringSet("block_$code", v.toSet()).apply()

    /** Wyciszeni trybem ponton, bez potwierdzonego przywrócenia dźwięku (patrz Engine). */
    var ponton: Set<String>
        get() = sp.getStringSet("ponton", emptySet())?.toSet() ?: emptySet()
        set(v) = sp.edit().putStringSet("ponton", v.toSet()).apply()

    // ---------- historia pokoju (kto już był) ----------
    data class Seen(val cid: String, val name: String, val last: Long, val app: Boolean)
    fun history(code: String): List<Seen> {
        val raw = sp.getString("hist_$code", null) ?: return emptyList()
        return try {
            val a = JSONArray(raw)
            (0 until a.length()).map { a.getJSONObject(it) }.map { Seen(it.getString("cid"), it.optString("name"), it.optLong("last"), it.optBoolean("app")) }
        } catch (_: Exception) { emptyList() }
    }
    fun addHistory(code: String, cid: String, name: String, app: Boolean) {
        val list = history(code).filter { it.cid != cid }.toMutableList()
        list.add(0, Seen(cid, name, System.currentTimeMillis(), app))
        val a = JSONArray(); list.take(30).forEach { a.put(JSONObject().put("cid", it.cid).put("name", it.name).put("last", it.last).put("app", it.app)) }
        sp.edit().putString("hist_$code", a.toString()).apply()
    }
    fun moveHistory(from: String, to: String) {
        val raw = sp.getString("hist_$from", null) ?: return
        sp.edit().putString("hist_$to", raw).remove("hist_$from").apply()
    }
    fun dropHistory(code: String) = sp.edit().remove("hist_$code").apply()
    fun removeHistory(code: String, cid: String) {
        val a = JSONArray(); history(code).filter { it.cid != cid }.forEach { a.put(JSONObject().put("cid", it.cid).put("name", it.name).put("last", it.last).put("app", it.app)) }
        sp.edit().putString("hist_$code", a.toString()).apply()
    }

    // ---------- pokoje ----------
    fun loadRooms(): MutableList<Room> {
        val raw = sp.getString("rooms", null)
        val list = mutableListOf<Room>()
        if (raw != null) try {
            val a = JSONArray(raw)
            for (i in 0 until a.length()) { val o = a.getJSONObject(i); list.add(Room(o.getString("code"), o.optString("name", "Pokój"))) }
        } catch (_: Exception) {}
        if (list.isEmpty()) {
            list.add(Room(genCode(4), "Mój pokój"))
            saveRooms(list); sp.edit().putString("current_room", list[0].code).apply()
        }
        return list
    }
    fun saveRooms(list: List<Room>) {
        val a = JSONArray(); list.forEach { a.put(JSONObject().put("code", it.code).put("name", it.name)) }
        sp.edit().putString("rooms", a.toString()).apply()
    }
    fun currentRoom(): Room {
        val rs = loadRooms(); val c = sp.getString("current_room", rs[0].code)
        return rs.firstOrNull { it.code == c } ?: rs[0]
    }
    fun setCurrentRoom(code: String) = sp.edit().putString("current_room", code).apply()

    // ---------- sesja (do wznowienia po zamknięciu / aktualizacji) ----------
    fun saveSession(role: String, room: String = "", name: String = "", asCoach: Boolean = false) {
        sp.edit().putString("session", JSONObject().put("role", role).put("room", room).put("name", name).put("asCoach", asCoach)
            .put("ts", System.currentTimeMillis()).toString()).apply()
    }
    fun touchSession() {
        val s = session() ?: return
        sp.edit().putString("session", s.put("ts", System.currentTimeMillis()).toString()).apply()
    }
    fun session(): JSONObject? {
        val raw = sp.getString("session", null) ?: return null
        return try {
            val o = JSONObject(raw)
            if (System.currentTimeMillis() - o.optLong("ts") > 12 * 3600_000L) null else o
        } catch (_: Exception) { null }
    }
    fun clearSession() = sp.edit().remove("session").remove("resume_after_update").apply()
    var resumeAfterUpdate: Boolean
        get() = sp.getBoolean("resume_after_update", false)
        set(v) = sp.edit().putBoolean("resume_after_update", v).apply()
}
