package fr.neezer.mobile.feature.trackactions

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.IOException

/** A document the person picked, copied where the core can read it. */
data class PickedFile(val path: String, val name: String)

/**
 * « Importer mon fichier »'s picked document (`<input type="file">` on the web):
 * the system picker answers a `content://` address the core cannot open, so it
 * is copied to an app-private file first, sent, then removed.
 */
interface PickedFiles {
    /** Copies [document] (the picker's answer) to an app-private file. */
    fun copy(document: String): PickedFile

    fun delete(path: String)
}

/** No picker in this host: the sheet offers no « Importer mon fichier ». */
object NoPickedFiles : PickedFiles {
    override fun copy(document: String): PickedFile = throw IOException("aucun sélecteur de fichier")
    override fun delete(path: String) = Unit
}

/** The real one, over the `ContentResolver`; the copy lives in `cache/upload/`. */
class AndroidPickedFiles(context: Context) : PickedFiles {
    private val app = context.applicationContext

    override fun copy(document: String): PickedFile {
        val uri = Uri.parse(document)
        val name = safeName(displayName(uri))
        val dir = File(app.cacheDir, "upload")
        dir.mkdirs()
        val target = File(dir, name)
        val input = app.contentResolver.openInputStream(uri)
            ?: throw IOException("le fichier choisi n'a pas pu être ouvert")
        input.use { source -> target.outputStream().use { source.copyTo(it, 64 * 1024) } }
        return PickedFile(target.path, name)
    }

    override fun delete(path: String) {
        File(path).delete()
    }

    private fun displayName(uri: Uri): String? = runCatching {
        app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { row ->
            if (row.moveToFirst()) row.getString(0) else null
        }
    }.getOrNull()
}

/**
 * The name the server is sent (its extension tells it the format): the picker's
 * own, never a path — a provider may answer `../x` — and never empty.
 */
internal fun safeName(name: String?): String {
    val base = name.orEmpty().substringAfterLast('/').substringAfterLast('\\')
        .filter { it >= ' ' && it != ':' }
        .trim()
        .trimStart('.')
    return base.take(180).ifEmpty { "fichier" }
}
