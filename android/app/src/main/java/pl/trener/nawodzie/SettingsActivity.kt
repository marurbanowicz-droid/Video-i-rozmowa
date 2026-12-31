package pl.trener.nawodzie

import android.content.SharedPreferences
import android.os.Bundle
import android.text.InputType
import androidx.appcompat.app.AppCompatActivity
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat

class SettingsActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        applyAccent()
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null)
            supportFragmentManager.beginTransaction().replace(android.R.id.content, SettingsFragment()).commit()
    }
}

class SettingsFragment : PreferenceFragmentCompat(), SharedPreferences.OnSharedPreferenceChangeListener {
    companion object {
        val SECTIONS = listOf(
            Triple("rec", "Nagrywanie i obraz", "Jakość, proporcje, stabilizacja, synchronizacja dźwięku"),
            Triple("extra", "Trzymanie zawodnika i ostrzeżenia", "Kadr za zawodnikiem, zapas nagrań, przegrzanie, mikrofon, udostępnianie"),
            Triple("look", "Wygląd i dotyk", "Przyciski na dole ekranu, kolor akcentu, wibracje"),
            Triple("talk", "Rozmowa i przyciski", "Tryb rozmowy, przyciski głośności i słuchawek"),
            Triple("snd", "Dźwięk i notatki", "Wiatr i głos zawodników w filmie, mikrofon, głośność, redukcja szumów, notatki głosowe"),
            Triple("net", "Połączenie i powiadomienia", "Jakość rozmowy, zużycie danych, sygnały, czuwanie w tle"),
            Triple("app", "Aplikacja", "Aktualizacja, bateria, zamykanie"),
            Triple("dev", "Narzędzia i diagnostyka", "Dla rozwoju aplikacji: kalibracja stabilizacji, zużycie procesora"))
    }
    private var coach = true
    private var updPref: Preference? = null
    private var dataPref: Preference? = null
    private var treePref: Preference? = null
    private var modelPref: Preference? = null
    private var queuePref: Preference? = null
    private var windPref: Preference? = null
    private var dockPref: Preference? = null
    private var whoPref: Preference? = null
    private val pickTree = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree()) { u ->
        if (u != null) { NoteStore.setTree(requireContext(), u); refreshNotes() }
    }
    private val notesTick = object : Runnable { override fun run() { refreshNotes(); mainHandler.postDelayed(this, 1500) } }
    private var stabPref: ListPreference? = null
    private val ui = Engine.Ui { refreshDynamic() }
    private val camR = Runnable { if (CamRec.recording != null) Notifier.toast("Zmiana zadziała po zakończeniu nagrania"); CamRec.rebind() }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        coach = activity?.intent?.getBooleanExtra("coach", true) ?: true
        val ctx = preferenceManager.context
        val screen: PreferenceScreen = preferenceManager.createPreferenceScreen(ctx)
        preferenceScreen = screen

        val sec = arguments?.getString("sec")
        val cats = ArrayList<Pair<PreferenceCategory, String>>()
        fun cat(t: String, s: String) = PreferenceCategory(ctx).apply { title = t; isIconSpaceReserved = false }
            .also { screen.addPreference(it); cats.add(it to s) }
        fun PreferenceCategory.sw(k: String, t: String, s: String?, def: Boolean) = SwitchPreferenceCompat(ctx).apply {
            key = k; title = t; summary = s; setDefaultValue(def); isIconSpaceReserved = false
        }.also { addPreference(it) }
        fun PreferenceCategory.list(k: String, t: String, names: Array<String>, values: Array<String>, def: String) = ListPreference(ctx).apply {
            key = k; title = t; entries = names; entryValues = values; setDefaultValue(def); isIconSpaceReserved = false
            summaryProvider = ListPreference.SimpleSummaryProvider.getInstance()
        }.also { addPreference(it) }
        fun PreferenceCategory.edit(k: String, t: String, def: String, numeric: Boolean = false) = EditTextPreference(ctx).apply {
            key = k; title = t; setDefaultValue(def); isIconSpaceReserved = false
            summaryProvider = Preference.SummaryProvider<EditTextPreference> { p -> p.text?.ifEmpty { "—" } ?: "—" }
            if (numeric) setOnBindEditTextListener { it.inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED }
        }.also { addPreference(it) }
        fun PreferenceCategory.action(t: String, s: String?, click: () -> Unit) = Preference(ctx).apply {
            title = t; summary = s; isIconSpaceReserved = false; setOnPreferenceClickListener { click(); true }
        }.also { addPreference(it) }

        if (coach) {
            val img = cat("Obraz i nagrywanie", "rec")
            img.list("quality", "Jakość nagrania", arrayOf("HD 720p (~45 MB/min)", "Full HD 1080p (~105 MB/min)", "4K (~300 MB/min)"), arrayOf("HD", "FHD", "UHD"), "FHD")
            run {
                val ch = CamRec.fpsChoices()
                img.list("fps", "Klatki na sekundę (FPS)", (listOf("Automatycznie (zwykle 30)") + ch.map { "$it kl./s" + if (it > 30) " – plik większy, telefon grzeje się szybciej" else "" }).toTypedArray(),
                    (listOf("0") + ch.map { "$it" }).toTypedArray(), "0")
                img.action("8K", if (CamRec.maxSizeText.isEmpty()) "Otwórz ekran nagrywania, żeby sprawdzić możliwości aparatu."
                    else "Aparat udostępnia aplikacjom najwyżej ${CamRec.maxSizeText}. " + (if (CamRec.maxSizeText.split("×").firstOrNull()?.toIntOrNull() ?: 0 >= 7680)
                        "Biblioteka kamery Androida (CameraX) nagrywa jednak najwyżej 4K, więc 8K nie jest jeszcze dostępne w aplikacji."
                        else "8K nagrywa tylko aparat Samsunga – innym aplikacjom telefon go nie udostępnia.")) {}
            }
            img.list("aspect", "Proporcje obrazu", arrayOf("4:3", "16:9 (panoramiczne, jak aparat Samsunga)"), arrayOf("4:3", "16:9"), "16:9")
            img.sw("watermark", "Czas GPS i odliczanie na nagraniu", "Czas każdej klatki (z GPS, co do milisekundy) w lewym górnym rogu i odliczanie ostatniej minuty w prawym – do synchronizacji z GPX.", true)
            img.sw("mp4_time", "Czas także w pliku MP4", "Czas pierwszej klatki i dane odliczania zapisane w samym filmie – do GPX-analyzera wystarczy sam plik wideo. Plik JSON obok filmu powstaje zawsze, jako kopia.", true)
            // ta sama lista, co po dotknięciu przycisku stabilizacji na ekranie trenera
            stabPref = ListPreference(ctx).apply {
                key = "stab_pick"; title = "Stabilizacja obrazu"; isPersistent = false; isIconSpaceReserved = false
                val o = listOfNotNull("off" to "Wyłączona – tylko optyczna (OIS)", if (CamRec.eisSupported || Prefs.stabChoice == "eis") "eis" to "EIS – elektroniczna, systemu telefonu" else null,
                    "super" to "SUPER – tłumi drgania i kołysanie", "superh" to "SUPER+H – SUPER i poziomy horyzont", "horizon" to "HORYZONT – SUPER+H i stała wysokość horyzontu")
                entries = o.map { it.second }.toTypedArray(); entryValues = o.map { it.first }.toTypedArray(); value = Prefs.stabChoice
                setOnPreferenceChangeListener { _, v -> Prefs.stabChoice = v as String; refreshDynamic(); true }
            }.also { img.addPreference(it) }        // opis ustawiamy sami w refreshDynamic()
            img.list("stab_stand", "SUPER: kiedy kadr się przesuwa", arrayOf("Szybciej (średnia z 3 s)", "Normalnie (średnia z 5 s)", "Później (średnia z 8 s)", "Od razu za telefonem"), arrayOf("3", "5", "8", "0"), "5").apply {
                summaryProvider = Preference.SummaryProvider<ListPreference> { p -> "${p.entry ?: "Normalnie (średnia z 5 s)"}. Przy bujaniu kadr stoi, a rusza dopiero, gdy średnie położenie telefonu się zmieni." }
            }
            img.list("stab_smooth", "SUPER: siła wygładzania", arrayOf("Słaba – szybko podąża za ruchem", "Średnia", "Mocna", "Bardzo mocna – „pływający” obraz"),
                arrayOf("0.2", "0.35", "0.6", "1.0"), "0.35")
            val cal = cat("Kalibracja stabilizacji SUPER", "dev")
            cal.sw("stab_log", "Zapisuj dane kalibracji", "Plik z danymi żyroskopu obok każdego nagrania SUPER (Dokumenty/TrenerNaWodzie/Kalibracja). Włącz tylko do testów.", false)
            cal.sw("stab_rawcal", "Nagranie kalibracyjne (bez stabilizacji)", "Tryb SUPER nagrywa ten sam kadr bez korekty – do wyliczenia dokładnych parametrów. Pamiętaj, żeby potem wyłączyć.", false)
            cal.edit("stab_t_ms", "Korekta czasu żyroskopu (ms)", "0", numeric = true).apply {
                summaryProvider = Preference.SummaryProvider<EditTextPreference> { p -> "${p.text ?: "0"} ms – zostaw 0, chyba że kalibracja wskaże inną wartość." }
            }
            cal.sw("stab_invert", "Odwróć kierunek korekty", "Tylko jeśli w trybie SUPER drgania na podglądzie są wyraźnie większe niż w trybie OIS.", false)
            cal.list("stab_rs", "Korekta odczytu matrycy („galaretka”)", arrayOf("Włączona (od góry kadru)", "Włączona (odwrócona)", "Wyłączona"), arrayOf("1", "-1", "0"), "1")
            cal.edit("stab_fscale", "Korekta ogniskowej (proc.)", "100", numeric = true).apply {
                summaryProvider = Preference.SummaryProvider<EditTextPreference> { p -> "${p.text ?: "100"} – zostaw 100, chyba że kalibracja wskaże inną wartość." }
            }
            img.edit("audio_offset", "Korekta synchronizacji dźwięku (ms)", "0", numeric = true).apply {
                summaryProvider = Preference.SummaryProvider<EditTextPreference> { p -> "${p.text ?: "0"} ms – dodatnia: dźwięk później, ujemna: wcześniej. Sprawdź klaśnięciem w kadrze." }
            }
            img.action("Gdzie są nagrania?", "Galeria → Filmy / TrenerNaWodzie. Dźwięk jest dołączany po zatrzymaniu nagrania.") {}
        }

        if (coach) {
            val fol = cat("Trzymanie zawodnika w kadrze", "extra")
            fol.sw("follow", "Trzymaj zawodnika po dotknięciu", "W trakcie nagrania w SUPER, SUPER+H i HORYZONT. Wyłączone: dotknięcie obrazu nic nie robi.", true)
            fol.list("follow_speed", "Jak szybko kadr nadąża", arrayOf("Spokojnie", "Normalnie", "Szybko"), arrayOf("0.25", "0.45", "0.9"), "0.45")
            fol.list("follow_vert", "W pionie", arrayOf("Prowadzę sam, zawodnik nie wyjdzie poza krawędź", "Zawodnik na środku także w pionie", "Prowadzę całkiem sam"), arrayOf("0.36", "0", "9"), "0.36")
            fol.list("follow_lost", "Gdy zawodnik zniknie, szukaj przez", arrayOf("2 sekundy", "3 sekundy", "5 sekund", "10 sekund"), arrayOf("2", "3", "5", "10"), "3")
            fol.sw("follow_arrows", "Strzałki przy ramce", "Podpowiadają, w którą stronę obrócić telefon, gdy kończy się zapas kadru.", true)
            for (k in listOf("follow_speed", "follow_vert", "follow_lost", "follow_arrows")) fol.findPreference<Preference>(k)?.dependency = "follow"
            val wr = cat("Zapas nagrań i ostrzeżenia", "extra")
            wr.sw("budget_show", "Pokazuj, ile jeszcze nagram", "Minuty pod nazwą pokoju, według miejsca i baterii.", true)
            wr.list("budget_warn", "Ostrzegaj o małym zapasie", arrayOf("Przy 10 i 3 minutach", "Tylko przy 3 minutach", "Nigdy"), arrayOf("10", "3", "0"), "10")
            wr.sw("heat_warn", "Ostrzegaj o przegrzaniu telefonu", null, true)
            wr.list("mic_warn", "Ostrzegaj, gdy mikrofon milczy", arrayOf("Po 5 s", "Po 10 s", "Po 30 s", "Nigdy"), arrayOf("5", "10", "30", "0"), "10").apply {
                summaryProvider = Preference.SummaryProvider<ListPreference> { p -> "${p.entry ?: "Po 10 s"}. W czasie nagrywania filmu i notatki, gdy mikrofon nie łapie zupełnie nic (np. rozładowane słuchawki)." }
            }
            wr.sw("warn_voice", "Ostrzeżenia także głosem", "Dotyczy zapasu nagrań, przegrzania i mikrofonu.", true)
            val sh = cat("Udostępnianie", "extra")
            sh.sw("share_btn", "Przycisk na ekranie startowym", "„Udostępnij dzisiejsze nagrania”. Skrót po przytrzymaniu ikony aplikacji zostaje zawsze, bo Android nie pozwala go ukryć.", true)
        }

        val ui0 = cat("Wygląd i dotyk", "look")
        if (coach) dockPref = ui0.action("Przyciski na dole ekranu", "—") { startActivity(android.content.Intent(requireContext(), DockActivity::class.java)) }
        ui0.list("accent", "Kolor akcentu", arrayOf("Malinowy", "Szałwia", "Terakota", "Ciepła szarość", "Żółty", "Własny kolor"),
            arrayOf("#D4707C", "#94AE97", "#C4907A", "#C9C2B8", "#F1E65C", "own"), "#D4707C")
        ui0.edit("accent_own", "Własny kolor", "").apply {
            summaryProvider = Preference.SummaryProvider<EditTextPreference> { p -> (if (p.text.isNullOrBlank()) "Kod HEX, np. #D46E7A." else p.text!!) + " Działa po wybraniu „Własny kolor” powyżej." }
        }
        ui0.sw("haptics", "Wibracje przycisków", "Krótka wibracja przy przełączaniu: włączenie i wyłączenie czuć inaczej.", true)
        if (!coach) ui0.list("ath_lock", "Blokada ekranu", arrayOf("Po 5 s", "Po 10 s", "Po 30 s", "Po 1 minucie", "Wyłączona"), arrayOf("5", "10", "30", "60", "0"), "10").apply {
            summaryProvider = Preference.SummaryProvider<ListPreference> { p -> "${p.entry ?: "Po 10 s"}. Ekran gaśnie i nie reaguje na przypadkowe dotknięcia. Aby go odblokować, dotknij i zakręć kołem. W trybie push-to-talk nie działa." }
        }
        if (!coach) {
            ui0.sw("ath_lock_key", "Koło zamiast blokady telefonu", "W czasie sesji boczny klawisz pokazuje od razu koło, bez kodu i odcisku palca. Wyłączone: najpierw zwykła blokada telefonu.", true)
            ui0.list("ath_lock_turn", "Obrót koła", arrayOf("Pół obrotu (łatwiej w rękawiczkach)", "Prawie cały obrót"), arrayOf("170", "290"), "290")
        }

        val talk = cat("Rozmowa i przyciski", "talk")
        talk.list("talk_mode", "Tryb rozmowy", arrayOf("Rozmowa ciągła", "Push-to-talk (naciśnij, aby mówić)"), arrayOf("open", "ptt"), "open")
        val acts = if (coach) arrayOf("Wycisz wszystko (wysyłanie i odbiór)", "Wycisz mikrofon", "Push-to-talk", "Nagrywanie start / stop", "Notatka głosowa start / stop", "Ponton: wycisz wszystkich")
                   else arrayOf("Wycisz wszystko (wysyłanie i odbiór)", "Wycisz mikrofon", "Push-to-talk")
        val actVals = if (coach) arrayOf("mute_all", "mute_mic", "ptt", "record", "note", "mute_everyone") else arrayOf("mute_all", "mute_mic", "ptt")
        talk.list("headset_action", "Środkowy przycisk słuchawek", acts + "Nic (tylko przywróć dźwięk)", actVals + "none", "mute_all")
        talk.list("vol_up", "Przycisk głośności +", arrayOf("Zwykła głośność") + acts, arrayOf("volume") + actVals, if (coach) "mute_all" else "volume")
        talk.list("vol_down", "Przycisk głośności −", arrayOf("Zwykła głośność") + acts, arrayOf("volume") + actVals, if (coach) "record" else "volume")
        talk.action("Jak działają przyciski", "Działają też przy zgaszonym ekranie. Push-to-talk: przytrzymaj, aby mówić; w słuchawkach Bluetooth – kliknij, aby zacząć i kliknij ponownie, aby skończyć.") {}

        if (coach) {
            val fs = cat("Dźwięk filmu", "snd")
            fs.list("film_wind", "Wycisz wiatr w filmie", arrayOf("Mocno", "Łagodnie", "Wcale"), arrayOf("strong", "light", "none"), "strong").apply {
                summaryProvider = Preference.SummaryProvider<ListPreference> { p -> "${p.entry ?: "Mocno"}. Działa po zatrzymaniu nagrania, przed zapisem w Galerii. To samo menu może być przyciskiem na ekranie nagrywania (Wygląd i dotyk)." }
            }
            fs.sw("film_signals", "Zostaw gwizdek, trąbkę i pikanie", "Wyciszanie nie rusza stałych tonów.", true)
            fs.action("Dźwięk nagrań", "Posłuchaj filmów z ostatnich 2 dni z wyciszaniem i bez, i zapisz wybraną wersję jako nowy film.") { startActivity(android.content.Intent(requireContext(), SoundActivity::class.java)) }
            windPref = fs.action("Plik do wyciszania", "—") { if (!FilmSound.ready) FilmSound.fetch() }
        }
        if (coach) {
            val vo = cat("Głos zawodników w filmie", "snd")
            vo.sw("voice_on", "Dodawaj głos zawodników", "Telefon zawodnika nagrywa jego głos i dosyła go do filmu, także po powrocie zasięgu. Działa z aplikacją na Androida.", true)
            whoPref = vo.action("Czyj głos", "—") { whoDialog() }
            vo.list("voice_where", "Gdzie go zapisać", arrayOf("W dźwięku filmu", "Osobny plik (Dokumenty/TrenerNaWodzie/Głosy)", "W filmie i w osobnym pliku"), arrayOf("mix", "file", "both"), "mix")
            vo.list("voice_gain", "Głośność zawodników", arrayOf("Ciszej ode mnie", "Równo ze mną", "Głośniej ode mnie"), arrayOf("0.6", "1", "1.7"), "1")
            for (k in listOf("voice_where", "voice_gain")) vo.findPreference<Preference>(k)?.dependency = "voice_on"
            whoPref?.dependency = "voice_on"
        }
        val snd = cat("Dźwięk", "snd")
        if (!coach) snd.sw("voice_ok", "Pozwól nagrywać mój głos w filmach trenera", "Nagrywa się tylko wtedy, gdy masz włączony mikrofon.", true)
        snd.list("mic_gain", "Wzmocnienie mikrofonu (Mic Gain)", arrayOf("0,5×", "0,75×", "1× (bez zmian)", "1,5×", "2×", "3×", "4× (może przesterowywać)"),
            arrayOf("0.5", "0.75", "1", "1.5", "2", "3", "4"), "1")
        snd.list("gain", "Głośność odbieranego głosu (wzmocnienie)", arrayOf("1× (bez wzmocnienia)", "2×", "3× (zalecane)", "4×", "6×", "8× (może przesterowywać)"), arrayOf("1", "2", "3", "4", "6", "8"), "3")
        if (coach) {
            snd.sw("coach_noise", "Redukcja szumów w rozmowie", "Dotyczy tego, co słyszą zawodnicy. Dźwięk filmu ustawiasz wyżej.", false)
            snd.sw("rec_raw", "Nagranie bez redukcji szumów systemu", "Mikrofon bez filtrów telefonu – sygnał startu nie jest tłumiony. Działa po ponownym rozpoczęciu sesji. Używaj w słuchawkach (bez głośnika), żeby nie było echa.", false)
            snd.sw("coach_wind", "Filtr niskich tonów (wiatr)", "Tłumi dudnienie wiatru i silnika.", true)
            snd.sw("crosstalk", "Zawodnicy słyszą się nawzajem", "Każdy zawodnik łączy się z każdym – działa też z zawodnikami na stronie (iPhone).", true)
        } else {
            snd.sw("ath_noise", "Redukcja szumów", null, true)
            snd.sw("ath_wind", "Filtr niskich tonów (wiatr)", "Tłumi dudnienie wiatru.", true)
        }
        snd.action("Próba dźwięku", if (coach) "20 s nagrania ze słuchawek i z mikrofonu telefonu naraz. Pokaże, czy telefon może łapać gwizdek i pikanie własnym mikrofonem." else "20 s nagrania z wyciszaniem szumów i bez. Pokaże, ile telefon wycisza sam.") { activity?.let { MicTest.ask(it, coach) } }

        if (coach) {
            val nt = cat("Notatki głosowe", "snd")
            nt.list("note_what", "Domyślnie zapisuj", arrayOf("Tekst", "Nagranie", "Tekst i nagranie"), arrayOf(NoteStore.TEXT, NoteStore.AUDIO, NoteStore.BOTH), NoteStore.TEXT)
            nt.list("note_dest", "Domyślne miejsce", arrayOf("W Obsidianie", "Na telefonie (Dokumenty/TrenerNaWodzie/Notatki)", "Na telefonie i w Obsidianie"), arrayOf(NoteStore.OBSIDIAN, NoteStore.PHONE, NoteStore.ALL), NoteStore.OBSIDIAN)
            treePref = nt.action("Folder w Obsidianie", "—") { try { pickTree.launch(null) } catch (_: Exception) { Notifier.toast("Telefon nie ma okna wyboru folderu") } }
            modelPref = nt.action("Rozpoznawanie mowy w telefonie", "—") { modelClick() }
            queuePref = nt.action("Kolejka notatek", "—") { queueDialog() }
            nt.edit("openai_key", "Klucz OpenAI (opcjonalnie)", "").apply {
                setOnBindEditTextListener { it.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD }
                summaryProvider = Preference.SummaryProvider<EditTextPreference> { p ->
                    if (p.text.isNullOrBlank()) "Brak. Klucz jest używany tylko, dopóki model w telefonie nie jest pobrany." else "Ustawiony – używany tylko, dopóki model w telefonie nie jest pobrany (wymaga internetu)."
                }
            }
        }

        val net = cat("Połączenie", "net")
        if (coach) {
            net.list("kbps", "Jakość rozmowy (dla wszystkich)", arrayOf("Oszczędna – 16 kb/s (słaby zasięg)", "Standardowa – 32 kb/s", "Wysoka – 64 kb/s"), arrayOf("16", "32", "64"), "32")
        }
        dataPref = net.action("Dane w tej sesji", "—") {}
        if (coach) {
            net.edit("turn_url", "Adres danych TURN (opcjonalnie)", "")
            net.edit("web_url", "Adres strony (do zaproszeń)", BuildConfig.WEB_URL)
        }

        val notif = cat("Powiadomienia o dołączeniu i rozłączeniu", "net")
        notif.sw("n_sound", "Sygnał dźwiękowy", null, true)
        notif.sw("n_text", "Komunikat na ekranie", null, true)
        notif.sw("n_voice", "Komunikat głosowy", "Np. „Ola – utracono połączenie”.", false)

        val sb = cat("Czuwanie w tle (poza sesją)", "net")
        sb.sw("standby_coach", "Powiadamiaj, gdy ktoś łączy się z moim pokojem",
            "Działa dla zapisanych pokoi, gdy nie prowadzisz sesji. Dotknięcie powiadomienia rozpoczyna sesję.", true)
        sb.sw("standby_ath", "Pozwól trenerowi do mnie dzwonić",
            "Trener może wywołać Cię z listy osób, które były w jego pokoju (tylko aplikacja Android).", true)
        sb.action("Czas czuwania", "Czuwanie wyłącza się samo 2 godziny po zakończeniu ostatniej sesji, żeby nie zużywać baterii. Wcześniej możesz je zatrzymać przez „Zamknij aplikację”.") {}

        val appCat = cat("Aplikacja", "app")
        appCat.action("Praca w tle bez ograniczeń baterii", "Zalecane – system nie zamknie sesji") { requireContext().askBatteryOnce(force = true) }
        updPref = appCat.action("Wersja ${BuildConfig.VERSION_NAME}", "Dotknij, aby sprawdzić aktualizację") { checkUpdate() }
        appCat.action("Aktualizacja zachowuje dane", "Pokoje, ustawienia i nagrania zostają. Trwająca sesja wznawia się jednym dotknięciem po instalacji.") {}
        appCat.action("Zamknij aplikację", "Kończy sesję, wyłącza działanie w tle i powiadomienie – do następnego otwarcia aplikacji") {
            activity?.let { AppExit.confirm(it) }
        }
        if (Engine.role != Engine.Role.NONE) {
            appCat.action("Zakończ sesję", "Rozłącza wszystkich i zatrzymuje nagrywanie") {
                SessionService.endSession(requireContext()); activity?.finish()
            }
        }
        cat("Diagnostyka", "dev").action("Zużycie procesora i połączenia", "Które części aplikacji pracują najwięcej oraz dziennik zerwań połączeń z zawodnikami") { showCpu() }
        if (sec == null) {
            // ekran główny: lista działów, każdy otwiera się osobno
            for ((c, _) in cats) screen.removePreference(c)
            val top = PreferenceCategory(ctx).apply { isIconSpaceReserved = false }.also { screen.addPreference(it) }
            for ((id, t, sum) in SECTIONS) {
                if (cats.none { it.second == id }) continue
                top.addPreference(Preference(ctx).apply {
                    title = t; summary = if (coach) sum else when (id) { "look" -> "Kolor akcentu, wibracje, blokada ekranu"; "snd" -> "Mikrofon, głośność, redukcja szumów"; else -> sum }; isIconSpaceReserved = false
                    setOnPreferenceClickListener {
                        parentFragmentManager.beginTransaction()
                            .replace(android.R.id.content, SettingsFragment().apply { arguments = Bundle().apply { putString("sec", id) } })
                            .addToBackStack(null).commit()
                        true
                    }
                })
            }
            if (Engine.role != Engine.Role.NONE) top.action("Zakończ sesję", "Rozłącza wszystkich i zatrzymuje nagrywanie") {
                SessionService.endSession(requireContext()); activity?.finish()
            }
            top.action("Wersja ${BuildConfig.VERSION_NAME}", "Sprawdzanie aktualizacji – w dziale Aplikacja") {}
        } else {
            for ((c, id) in cats) if (id != sec) screen.removePreference(c)
        }
        refreshDynamic()
    }

    private fun showCpu() {
        val ctx = requireContext()
        val txt = CpuDiag.report()
        com.google.android.material.dialog.MaterialAlertDialogBuilder(ctx)
            .setTitle("Zużycie procesora")
            .setMessage(txt + "\nZrób zrzut ekranu albo skopiuj i wyślij. „Zeruj” zaczyna liczenie od teraz – zrób to na początku sesji.")
            .setPositiveButton("Kopiuj") { _, _ ->
                ctx.getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(android.content.ClipData.newPlainText("cpu", txt))
                Notifier.toast("Skopiowano")
            }
            .setNeutralButton("Zeruj") { _, _ -> CpuDiag.reset(); Notifier.toast("Liczenie od teraz") }
            .setNegativeButton("Zamknij", null).show()
    }

    private fun checkUpdate() {
        updPref?.summary = "Sprawdzam…"
        Updater.check { rel, err ->
            when {
                err != null -> updPref?.summary = "Nie udało się sprawdzić ($err)"
                rel == null -> updPref?.summary = "Masz najnowszą wersję"
                else -> {
                    updPref?.summary = "Dostępna wersja ${rel.version} – dotknij, aby zainstalować"
                    updPref?.setOnPreferenceClickListener { activity?.showUpdateDialog(rel); true }
                    activity?.showUpdateDialog(rel)
                }
            }
        }
    }

    private fun refreshNotes() {
        treePref?.summary = NoteStore.treeLabel().ifEmpty { "Nie wybrano. Wskaż w magazynie Obsidiana folder na notatki z wody (np. „Notatki z wody”)." }
        modelPref?.summary = Parakeet.status()
        windPref?.summary = FilmSound.status()
        whoPref?.summary = people().let { p -> val off = p.filter { it.first in Prefs.voiceOff }; if (off.isEmpty()) "Wszyscy" else if (off.size == p.size && p.isNotEmpty()) "Nikt z listy" else "Wszyscy oprócz: " + off.joinToString(", ") { it.second } }
        dockPref?.summary = Prefs.dock.joinToString(", ") { DockItem.of(it).label }
        val q = NoteStore.list
        queuePref?.summary = if (q.isEmpty()) "Pusta – wszystkie notatki są zapisane." else "Czeka: ${q.size}. Dotknij, aby zobaczyć powód."
    }

    /** Zawodnicy z aplikacją: połączeni teraz i ci, którzy byli już w tym pokoju. */
    private fun people(): List<Pair<String, String>> = (Engine.athletesView.filter { it.app && !it.coach }.map { it.cid to it.name } +
        Prefs.history(Prefs.currentRoom().code).filter { it.app && !it.name.startsWith("Trener ") }.map { it.cid to it.name }).distinctBy { it.first }
    private fun whoDialog() {
        val a = activity ?: return; val p = people()
        if (p.isEmpty()) { Notifier.toast("W tym pokoju nie było jeszcze zawodnika z aplikacją. Każdy nowy będzie nagrywany."); return }
        val on = BooleanArray(p.size) { p[it].first !in Prefs.voiceOff }
        com.google.android.material.dialog.MaterialAlertDialogBuilder(a).setTitle("Czyj głos dodać do filmu")
            .setMultiChoiceItems(p.map { it.second }.toTypedArray(), on) { _, i, c -> on[i] = c }
            .setPositiveButton("Zapisz") { _, _ -> Prefs.voiceOff = Prefs.voiceOff - p.map { it.first }.toSet() + p.filterIndexed { i, _ -> !on[i] }.map { it.first }; refreshNotes() }
            .setNegativeButton("Anuluj", null).show()
    }

    private fun modelClick() {
        val a = activity ?: return
        if (!Parakeet.ready) { Parakeet.askDownload(a); return }
        com.google.android.material.dialog.MaterialAlertDialogBuilder(a).setTitle("Usunąć model rozpoznawania mowy?")
            .setMessage("Zwolni się ${fmtBytes(Parakeet.totalBytes)}. Tekst z notatek nie powstanie, dopóki nie pobierzesz go ponownie.")
            .setPositiveButton("Usuń") { _, _ -> Parakeet.delete(); refreshNotes() }.setNegativeButton("Anuluj", null).show()
    }

    /** Notatki, które jeszcze nie trafiły na miejsce, z pełnym opisem błędu. */
    private fun queueDialog() {
        val a = activity ?: return
        val q = NoteStore.list
        if (q.isEmpty()) return
        val txt = q.joinToString("\n\n") { n ->
            n.time("dd.MM HH:mm:ss") + " (${n.ms / 1000} s)\n" + (if (n.error.isNotEmpty()) n.error else if (!n.chosen) "czeka na wybór" else "czeka na swoją kolej (np. na koniec nagrywania filmu)") +
                (n.text?.let { "\nTekst: $it" } ?: "")
        }
        com.google.android.material.dialog.MaterialAlertDialogBuilder(a).setTitle("Kolejka notatek").setMessage(txt)
            .setPositiveButton("Spróbuj ponownie") { _, _ -> NoteStore.retryAll() }
            .setNeutralButton("Nagrania na telefon") { _, _ -> NoteStore.rescue() }
            .setNegativeButton("Zamknij", null).show()
    }

    private fun refreshDynamic() {
        val tot = Engine.bytesSent + Engine.bytesRecv
        val mins = if (Engine.sessionStart > 0) maxOf(1.0, (System.currentTimeMillis() - Engine.sessionStart) / 60000.0) else 1.0
        dataPref?.summary = if (Engine.role == Engine.Role.NONE) "Brak aktywnej sesji"
            else "Wysłane ${fmtBytes(Engine.bytesSent)} · odebrane ${fmtBytes(Engine.bytesRecv)} · razem ${fmtBytes(tot)} (${fmtBytes((tot / mins).toLong())}/min)"
        stabPref?.summary = when (Prefs.stabChoice) {
            "eis" -> "EIS: elektroniczna stabilizacja systemu telefonu razem z optyczną."
            "super" -> "SUPER: duży zapas kadru i korekta z żyroskopu, w nagraniu z wyprzedzeniem do 0,5 s."
            "superh" -> "SUPER+H: jak SUPER, a horyzont zawsze poziomo."
            "horizon" -> "HORYZONT: jak SUPER+H, a horyzont stoi też na stałej wysokości. Kadr idzie w górę lub w dół dopiero, gdy wyraźnie przechylisz telefon."
            else -> "Wyłączona: drgania tłumi tylko stabilizacja optyczna obiektywu, bez przycinania kadru."
        }
    }

    override fun onResume() {
        super.onResume()
        val sec = arguments?.getString("sec")
        activity?.title = SECTIONS.firstOrNull { it.first == sec }?.second ?: "Ustawienia"
        preferenceManager.sharedPreferences?.registerOnSharedPreferenceChangeListener(this)
        Engine.addUi(ui)
        mainHandler.post(notesTick)
    }

    override fun onPause() {
        preferenceManager.sharedPreferences?.unregisterOnSharedPreferenceChangeListener(this)
        Engine.removeUi(ui)
        mainHandler.removeCallbacks(notesTick)
        super.onPause()
    }

    override fun onSharedPreferenceChanged(sp: SharedPreferences?, key: String?) {
        key ?: return
        when (key) {
            "vol_up", "vol_down" -> { Controls.applyVolumeMode(); Engine.reportSettings() }
            "headset_action" -> Engine.reportSettings()
            "note_what", "note_dest", "obsidian_tree", "parakeet_dl", "film_signals", "dock", "noise_all", "voice_on", "voice_off", "voice_where", "voice_gain", "voice_ok" -> {}
            "film_wind" -> if (Prefs.filmWind != Wind.NONE) FilmSound.fetch()
            "openai_key" -> NoteStore.kick()
            "accent", "accent_own" -> {
                if (Prefs.sp.getString("accent", "") == "own") {
                    val c = (Prefs.sp.getString("accent_own", "") ?: "").trim()
                    if (!Regex("#[0-9A-Fa-f]{6}").matches(c)) Notifier.toast("Wpisz własny kolor w postaci #D46E7A – do tego czasu jest malinowy")
                }
                activity?.recreate()
            }
            "follow" -> if (!Prefs.follow) CamRec.unfollow()
            "follow_speed", "follow_vert", "follow_lost", "follow_arrows", "budget_show", "budget_warn", "heat_warn", "mic_warn", "warn_voice", "share_btn", "ath_lock_key", "ath_lock_turn" -> {}
            "rec_raw" -> Notifier.toast("Zmiana zadziała od następnej sesji")
            "standby_coach", "standby_ath" -> StandbyService.ensure(requireContext())
            "sport_inv_h", "sport_inv_v", "sport_inv_roll" -> {}
            "quality", "fps", "stab_mode", "stab_hlock", "aspect", "watermark", "stab_smooth", "stab_stand", "stab_t_ms", "stab_rs", "stab_fscale", "stab_invert", "stab_rawcal" -> {
                if (key == "quality" || key == "fps") CamRec.resetFps()
                mainHandler.removeCallbacks(camR); mainHandler.post(camR)       // zmiana trybu to czasem dwa ustawienia naraz – kamera startuje raz
            }
            else -> Engine.onSettingChanged(key)
        }
    }
}
