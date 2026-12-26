package pl.trener.nawodzie

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Kolejka notatek głosowych. Każda notatka leży w pamięci aplikacji (dźwięk i opis), dopóki nie trafi tam, gdzie wybrał użytkownik:
 * nie ginie, gdy model mowy nie jest jeszcze pobrany, brakuje folderu Obsidiana albo coś się nie uda.
 * Rozpoznawanie czeka na koniec nagrywania filmu, bo potrzebuje dużo pamięci.
 */
object NoteStore {
    const val TEXT = "text"; const val AUDIO = "audio"; const val BOTH = "both"          // co zapisać
    const val OBSIDIAN = "obsidian"; const val PHONE = "phone"; const val ALL = "all"      // gdzie
    const val DECIDE_MS = 10_000L
    private const val MAX_TRIES = 3

    class Note(val id: Long) {
        var what = ""; var dest = ""            // puste = jeszcze nie wybrano
        var text: String? = null
        var tries = 0; var error = ""
        var ms = 0L; var quiet = false
        var onPhone = false; var inObsidian = false
        val chosen get() = what.isNotEmpty() && dest.isNotEmpty()
        fun time(fmt: String) = SimpleDateFormat(fmt, Locale.US).format(Date(id))
    }

    private lateinit var app: Context
    private val notes = ArrayList<Note>()       // chronione przez lock
    private val lock = Any()
    @Volatile private var working = false
    @Volatile private var again = false
    /** Ekran trenera: pokaż wybór dla notatki (null, gdy ekranu nie widać – wtedy zapis domyślny od razu). */
    var asker: ((Note) -> Unit)? = null

    private fun dir() = File(app.filesDir, "notes").apply { mkdirs() }
    fun pcm(n: Note) = File(dir(), "${n.id}.pcm")
    fun m4a(n: Note) = File(dir(), "${n.id}.m4a")
    private fun meta(n: Note) = File(dir(), "${n.id}.json")

    fun init(ctx: Context) {
        app = ctx.applicationContext
        try {
            dir().listFiles { f -> f.name.endsWith(".json") }?.sortedBy { it.name }?.forEach { f ->
                try {
                    val o = JSONObject(f.readText())
                    notes.add(Note(f.name.removeSuffix(".json").toLong()).apply {
                        what = o.optString("what"); dest = o.optString("dest"); text = if (o.has("text")) o.getString("text") else null
                        tries = o.optInt("tries"); error = o.optString("error"); ms = o.optLong("ms"); quiet = o.optBoolean("quiet")
                        onPhone = o.optBoolean("onPhone"); inObsidian = o.optBoolean("inObsidian")
                        if (!chosen) { what = Prefs.noteWhat; dest = Prefs.noteDest }   // aplikacja zamknięta w trakcie wyboru
                        if (tries >= MAX_TRIES && error.isEmpty()) error = "rozpoznawanie przerywało działanie aplikacji (za mało pamięci?)"
                    })
                } catch (e: Throwable) { Log.w("Notes", f.name, e) }
            }
        } catch (_: Throwable) {}
        if (notes.isNotEmpty()) mainHandler.postDelayed({ kick() }, 4000)
    }

    private fun save(n: Note) {
        val o = JSONObject().put("what", n.what).put("dest", n.dest).put("tries", n.tries).put("error", n.error).put("ms", n.ms)
            .put("quiet", n.quiet).put("onPhone", n.onPhone).put("inObsidian", n.inObsidian)
        n.text?.let { o.put("text", it) }
        val t = File(dir(), "${n.id}.tmp"); t.writeText(o.toString()); t.renameTo(meta(n))
    }

    val list: List<Note> get() = synchronized(lock) { notes.toList() }
    fun has(n: Note) = synchronized(lock) { notes.contains(n) }

    /** Nowa notatka (pliki pcm i m4a już leżą w katalogu). */
    fun add(n: Note) {
        synchronized(lock) { notes.add(n) }
        save(n)
        onMain {
            val a = asker
            if (a != null) a(n) else choose(n, Prefs.noteWhat, Prefs.noteDest)
        }
    }

    fun choose(n: Note, what: String, dest: String) {
        if (!has(n) || n.chosen) return
        n.what = what; n.dest = dest; save(n); kick()
    }

    fun drop(n: Note) {
        synchronized(lock) { notes.remove(n) }
        meta(n).delete(); pcm(n).delete(); m4a(n).delete()
    }

    fun retryAll() { list.forEach { it.tries = 0; it.error = ""; save(it) }; kick() }

    /** Zapisuje nagrania z kolejki jako pliki w telefonie (gdy tekst albo Obsidian się nie udaje). */
    fun rescue() { list.filter { it.chosen }.forEach { it.what = AUDIO; it.dest = PHONE; it.tries = 0; it.error = ""; save(it) }; kick() }

    fun kick() {
        synchronized(lock) { if (working) { again = true; return }; working = true }
        Thread {
            while (true) {
                again = false
                for (n in list) {
                    if (!n.chosen || !has(n)) continue
                    while (CamRec.recording != null || CamRec.muxing || VoiceNote.recording) Thread.sleep(2000)
                    try { process(n) } catch (e: Throwable) {
                        n.error = e.message ?: e.javaClass.simpleName
                        if (e is Transcriber.NotReady) n.tries = 0
                        save(n); Log.w("Notes", "note", e)
                        Notifier.toast("Notatka ${n.time("HH:mm")} czeka: ${n.error.take(60)}")
                    }
                }
                synchronized(lock) { if (!again) { working = false; return@Thread } }
            }
        }.start()
    }

    private fun process(n: Note) {
        if (n.tries >= MAX_TRIES && n.text == null) return      // tylko ręczne „Spróbuj ponownie”
        if (n.what != AUDIO && n.text == null) {
            n.tries++; n.error = ""; save(n)                    // licznik przed pracą – gdyby zabrakło pamięci, nie próbujemy w kółko
            val t = Transcriber.run(pcm(n), m4a(n))
            if (t.isBlank()) {
                n.what = AUDIO
                Notifier.toast("Nie rozpoznano słów – zapisuję samo nagranie")
            } else n.text = t
            save(n)
        }
        val withAudio = n.what != TEXT; val withText = n.what != AUDIO
        val base = "Notatka_" + n.time("yyyy-MM-dd_HH-mm-ss")
        if (n.dest != OBSIDIAN && !n.onPhone) {
            if (withAudio && VoiceNote.saveFile(app, "$base.m4a", "audio/mp4", m4a(n), audio = true) == null) throw IllegalStateException("nie udało się zapisać nagrania w telefonie")
            if (withText) {
                val f = File(app.cacheDir, "$base.txt")
                f.writeText("Notatka głosowa – " + n.time("dd.MM.yyyy HH:mm:ss") + "\n\n" + n.text + "\n")
                val ok = VoiceNote.saveFile(app, "$base.txt", "text/plain", f, audio = false) != null
                f.delete(); if (!ok) throw IllegalStateException("nie udało się zapisać tekstu w telefonie")
            }
            n.onPhone = true; save(n)
        }
        if (n.dest != PHONE && !n.inObsidian) {
            val tree = Prefs.obsidianTree
            if (tree.isEmpty()) throw IllegalStateException("wybierz folder w Obsidianie (Ustawienia → Dźwięk i notatki)")
            val audioName = n.time("yyyy-MM-dd HH.mm.ss") + " notatka.m4a"
            if (withAudio) put(tree, audioName, m4a(n).readBytes())
            val line = "- [ ] " + n.time("HH:mm:ss") + (if (withText) " " + n.text!!.replace(Regex("\\s+"), " ").trim() else "") + (if (withAudio) " ![[$audioName]]" else "")
            put(tree, n.time("yyyy-MM-dd HH.mm.ss") + " notatka.md",
                "---\ntyp: notatka-z-wody\ndata: ${n.time("yyyy-MM-dd")}\ngodzina: \"${n.time("HH:mm:ss")}\"\n---\n$line\n".toByteArray())
            n.inObsidian = true; save(n)
        }
        val where = when (n.dest) { OBSIDIAN -> "w Obsidianie"; PHONE -> "w telefonie"; else -> "w telefonie i Obsidianie" }
        Notifier.toast(if (withText) "Zapisano $where: ${n.text!!.take(70)}" else "Nagranie zapisane $where")
        drop(n)
    }

    /** Plik w wybranym folderze (dostęp nadany przez użytkownika w systemowym oknie). */
    private fun put(tree: String, name: String, data: ByteArray) {
        val t = Uri.parse(tree); val cr = app.contentResolver
        val parent = DocumentsContract.buildDocumentUriUsingTree(t, DocumentsContract.getTreeDocumentId(t))
        val doc = try { DocumentsContract.createDocument(cr, parent, "application/octet-stream", name) }
            catch (e: Exception) { throw IllegalStateException("folder Obsidiana jest niedostępny – wybierz go ponownie (${e.message})") }
            ?: throw IllegalStateException("nie udało się utworzyć pliku w folderze Obsidiana")
        try { cr.openOutputStream(doc, "w")!!.use { it.write(data) } }
        catch (e: Exception) { try { DocumentsContract.deleteDocument(cr, doc) } catch (_: Exception) {}; throw IllegalStateException("zapis w folderze Obsidiana: ${e.message}") }
    }

    fun setTree(ctx: Context, u: Uri) {
        try { ctx.contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
        catch (e: Exception) { Notifier.toast("System nie dał stałego dostępu do folderu"); return }
        Prefs.obsidianTree = u.toString()
        retryAll()
    }

    fun treeLabel(): String = Prefs.obsidianTree.let { if (it.isEmpty()) "" else try { DocumentsContract.getTreeDocumentId(Uri.parse(it)).substringAfter(':').ifEmpty { "pamięć telefonu" } } catch (_: Exception) { it } }
}
