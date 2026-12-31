package pl.trener.nawodzie

import android.app.Activity
import android.content.ClipData
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.util.Log
import java.util.Calendar

/** Wszystkie dzisiejsze filmy naraz w systemowym oknie udostępniania (np. Quick Share do komputera). */
object Today {
    class Films(val uris: ArrayList<Uri>, val bytes: Long) {
        val label: String get() {
            val n = uris.size
            val w = if (n == 1) "film" else if (n % 10 in 2..4 && n % 100 !in 12..14) "filmy" else "filmów"
            return "$n $w, ${fmtBytes(bytes).replace('.', ',')}"
        }
    }

    fun films(ctx: Context): Films {
        val day = Calendar.getInstance().apply { set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0) }.timeInMillis
        val out = ArrayList<Uri>(); var sum = 0L
        val coll = if (Build.VERSION.SDK_INT >= 29) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) else MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        @Suppress("DEPRECATION")
        val path = if (Build.VERSION.SDK_INT >= 29) MediaStore.Video.Media.RELATIVE_PATH else MediaStore.Video.Media.DATA
        val taken = MediaStore.Video.Media.DATE_TAKEN; val added = MediaStore.Video.Media.DATE_ADDED
        try {
            ctx.contentResolver.query(coll, arrayOf(MediaStore.Video.Media._ID, MediaStore.Video.Media.SIZE),
                "$path LIKE ? AND ($taken >= ? OR ($taken IS NULL AND $added >= ?))", arrayOf("%Movies/TrenerNaWodzie/%", "$day", "${day / 1000}"), "$added ASC")?.use { c ->
                while (c.moveToNext()) { out.add(ContentUris.withAppendedId(coll, c.getLong(0))); sum += c.getLong(1) }
            }
        } catch (e: Exception) { Log.w("Today", "query", e) }
        return Films(out, sum)
    }

    fun share(a: Activity) {
        val f = films(a)
        if (f.uris.isEmpty()) { Notifier.toast(if (CamRec.muxing) "Film jeszcze się zapisuje, spróbuj za chwilę" else "Dzisiaj nie ma jeszcze nagrań"); return }
        if (CamRec.muxing || CamRec.recording != null) Notifier.toast("Bez ostatniego filmu, bo jeszcze się zapisuje")
        val i = Intent(Intent.ACTION_SEND_MULTIPLE).setType("video/mp4").putParcelableArrayListExtra(Intent.EXTRA_STREAM, f.uris)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        i.clipData = ClipData.newUri(a.contentResolver, "Nagrania", f.uris[0]).apply { for (k in 1 until f.uris.size) addItem(ClipData.Item(f.uris[k])) }
        try { a.startActivity(Intent.createChooser(i, "Dzisiejsze nagrania: ${f.label}")) }
        catch (e: Exception) { Log.w("Today", "share", e); Notifier.toast("Nie udało się otworzyć okna udostępniania") }
    }
}

/** Skrót po przytrzymaniu ikony aplikacji: od razu okno udostępniania, bez otwierania aplikacji. */
class ShareTodayActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) { super.onCreate(savedInstanceState); Today.share(this); finish() }
}
