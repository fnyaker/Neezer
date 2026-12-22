package fr.neezer.mobile.feature.trackactions

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.IOException
import java.util.UUID

/** A document the person picked, copied where the core can read it. */
data class PickedFile(val path: String, val name: String)

/**
 * « Importer mon fichier »'s picked document (`<input type="file">` on the web):
 * the system picker answers a `content://` address the core cannot open, so it
 * is copied to an app-private file first, sent, then removed.
 */
interface PickedFiles {
    /** Copies [document] (the picker's answer) to an app-private file; a failure leaves nothing behind. */
    fun copy(document: String): PickedFile

    fun delete(path: String)
}

/** No picker in this host: the sheet offers no « Importer mon fichier ». */
object NoPickedFiles : PickedFiles {
    override fun copy(document: String): PickedFile = throw IOException("aucun sélecteur de fichier")
    override fun delete(path: String) = Unit
}

/**
 * The real one, over the `ContentResolver`; the copy lives in its own folder of
 * `cache/upload/`: two imports of files with one name never overwrite each other.
 */
class AndroidPickedFiles(context: Context) : PickedFiles {
    private val app = context.applicationContext

    override fun copy(document: String): PickedFile {
        val uri = Uri.parse(document)
        val name = safeName(displayName(uri))
        val input = app.contentResolver.openInputStream(uri)
            ?: throw IOException("le fichier choisi n'a pas pu être ouvert")
        val dir = File(app.cacheDir, "upload/${UUID.randomUUID()}")
        val target = File(dir, name)
        try {
            input.use { source ->
                dir.mkdirs()
                target.outputStream().use { source.copyTo(it, 64 * 1024) }
            }
        } catch (e: Throwable) {
            // Nobody else knows this path: a disk filled by the copy stays full otherwise.
            dir.deleteRecursively()
            throw e
        }
        return PickedFile(target.path, name)
    }

    override fun delete(path: String) {
        val file = File(path)
        file.delete()
        // The import's own folder, empty now (a folder that is not is left alone).
        file.parentFile?.delete()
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
