package fr.neezer.mobile.feature.genres

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import uniffi.nz_ffi.GenreExplorer
import uniffi.nz_ffi.GenreShareJob
import uniffi.nz_ffi.GenreSharePreview
import java.io.File
import java.io.IOException
import java.util.Locale

/** A picked document copied where the core can read it: a path, and the picked name. */
data class StagedFile(val path: String, val name: String)

/** A picked file over the size the page accepts (`SHARE_MAX_BYTES`). */
class FileTooLargeException : IOException(GenreFilesCopy.SHARE_TOO_LARGE)

/**
 * The studio's files: what the system picker hands over (`content://`) copied
 * where the core can stream it, and a file the core wrote copied into the
 * document the person created (`CreateDocument`).
 *
 * An interface, so `GenresModelTest` runs the model on the JVM with a fake;
 * [ContentGenreFiles] is the one real implementation. Every call runs on the
 * model's I/O dispatcher.
 */
interface GenreFiles {
    /** The picked document's name, read BEFORE any copy (the page checks `.onnx` first). */
    fun name(ref: String): String?

    /** Copies the picked document into the app's cache; past [maxBytes] it throws [FileTooLargeException]. */
    fun stage(ref: String, kind: String, maxBytes: Long): StagedFile

    /** A fresh path in the app's own files for the core to write an export into. */
    fun exportPath(): String

    /** Copies [path] into the created document [ref], then removes [path]. */
    fun deliver(path: String, ref: String)

    /** Removes a staged or exported file (and its `.part`). */
    fun discard(path: String)

    /** Removes the document an export that failed had created (left empty otherwise). */
    fun discardDocument(ref: String)
}

/**
 * The real files: picks are staged in `cacheDir/genres/` (one per kind: a new
 * pick sweeps what a killed process left of the previous one), exports are
 * written in `filesDir/exports/` (never `cacheDir`, which Android may empty
 * while 48 MB arrive) and copied into the chosen document.
 */
class ContentGenreFiles(context: Context) : GenreFiles {
    private val app = context.applicationContext
    private val staging = File(app.cacheDir, "genres")
    private val exports = File(app.filesDir, "exports")

    override fun name(ref: String): String? = runCatching {
        app.contentResolver.query(Uri.parse(ref), arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull()?.takeIf { it.isNotBlank() }

    override fun stage(ref: String, kind: String, maxBytes: Long): StagedFile {
        val uri = Uri.parse(ref)
        val name = name(ref) ?: "fichier"
        val announced = runCatching {
            app.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else null
            }
        }.getOrNull()
        if (announced != null && announced > maxBytes) throw FileTooLargeException()
        staging.mkdirs()
        staging.listFiles()?.filter { it.name.startsWith("$kind-") }?.forEach { it.delete() }
        // The name on disk is ours: the picked name only travels as a label
        // (the form's `filename`, the review's title).
        val file = File(staging, "$kind-${System.nanoTime()}")
        val input = app.contentResolver.openInputStream(uri)
            ?: throw IOException("le fichier n'a pas pu être ouvert")
        try {
            input.use { source ->
                file.outputStream().use { sink ->
                    val buffer = ByteArray(COPY_BUFFER)
                    var total = 0L
                    while (true) {
                        val read = source.read(buffer)
                        if (read < 0) break
                        total += read
                        // A provider may not announce a size: the count is the check.
                        if (total > maxBytes) throw FileTooLargeException()
                        sink.write(buffer, 0, read)
                    }
                }
            }
        } catch (e: Exception) {
            file.delete()
            throw e
        }
        return StagedFile(file.path, name)
    }

    override fun exportPath(): String {
        exports.mkdirs()
        return File(exports, "genres-${System.nanoTime()}.json").path
    }

    override fun deliver(path: String, ref: String) {
        val out = app.contentResolver.openOutputStream(Uri.parse(ref), "wt")
            ?: throw IOException("le dossier choisi refuse l'écriture")
        out.use { sink -> File(path).inputStream().use { it.copyTo(sink, COPY_BUFFER) } }
        File(path).delete()
    }

    override fun discard(path: String) {
        File(path).delete()
        File("$path.part").delete()
    }

    override fun discardDocument(ref: String) {
        runCatching { DocumentsContract.deleteDocument(app.contentResolver, Uri.parse(ref)) }
    }

    private companion object {
        const val COPY_BUFFER = 256 * 1024
    }
}

/**
 * The web's words for the model file, the extractor file and the explorer
 * (`Genres.svelte`, `GenreExtractor.svelte`, `GenreLibrary.svelte`), word for
 * word, and the lines those pages build from a preview or a job.
 */
object GenreFilesCopy {
    // -- « Partager le modèle » ----------------------------------------------
    const val SHARE_TITLE = "Partager le modèle"
    const val NO_PICKER = "Aucune application ne peut choisir de fichier sur cet appareil."
    const val NO_SAVER = "Aucune application ne peut enregistrer le fichier sur cet appareil."
    const val SHARE_EXPORT = "Exporter"
    const val SHARE_PICK = "Importer un fichier"
    const val SHARE_IMPORT = "Importer"
    const val SHARE_IMPORTING = "Import…"
    const val SHARE_CANCEL = "Annuler"
    const val SHARE_EXPORTED = "Modèle exporté"
    const val SHARE_TOO_LARGE = "Fichier trop volumineux"
    const val SHARE_USE_HEAD = "Utiliser ce modèle"
    const val SHARE_NO_HEAD = "Le fichier n'en contient pas."
    const val SHARE_ADD_TAGS = "Ajouter les étiquettes"
    const val SHARE_HEAD_IMPORTED = "Modèle importé — il est appliqué à toute la bibliothèque"
    const val SHARE_REPLACE_TITLE = "Remplacer le modèle actif ?"
    const val SHARE_REPLACE_MESSAGE = "Le modèle du fichier remplacera le modèle actif."
    const val SHARE_REPLACE = "Remplacer"
    const val SHARE_JOB_RUNNING = "Import des étiquettes…"
    const val SHARE_JOB_DONE = "Étiquettes importées :"

    /** 48 MB, `Genres.svelte#SHARE_MAX_BYTES`. */
    const val SHARE_MAX_BYTES = 48L * 1024 * 1024

    /** `modele-genres-YYYY-MM-DD.nsgenre.json`, the date the page's `toISOString()` gives (UTC). */
    fun exportName(epochMs: Long = System.currentTimeMillis()): String {
        val day = java.time.Instant.ofEpochMilli(epochMs).atZone(java.time.ZoneOffset.UTC).toLocalDate()
        return "modele-genres-$day.nsgenre.json"
    }

    /** `pct`: `Math.round((v || 0) * 100)`. */
    fun pct(value: Double?): Int = Math.round((value ?: 0.0) * 100).toInt()

    private fun plural(count: Int, one: String, many: String) = if (count > 1) many else one

    /** « Utiliser ce modèle »'s line, without its « inutilisable ici » tail. */
    fun headLine(preview: GenreSharePreview, activeModel: Boolean): String {
        val head = preview.head ?: return SHARE_NO_HEAD
        return listOfNotNull(
            "${head.labels} genres",
            if (head.kind == "linear") "linéaire" else "réseau",
            head.balanced?.takeIf { it != 0.0 }?.let { "${pct(it)} % équilibré" },
            head.examples?.takeIf { it > 0u }?.let { "$it exemples" },
            if (head.compatible && activeModel) "remplace le modèle actif" else null,
        ).joinToString(" · ")
    }

    /** The head's refusal, `inutilisable ici : <raison>`, or `null`. */
    fun headRefusal(preview: GenreSharePreview): String? {
        val head = preview.head ?: return null
        return if (head.compatible) null else "inutilisable ici : ${head.reason ?: ""}"
    }

    /** « Ajouter les étiquettes »'s line. */
    fun tagsLine(preview: GenreSharePreview): String = buildString {
        val total = preview.tagsTotal.toInt()
        append("$total ${plural(total, "titre", "titres")} : ${preview.tagsLocal} déjà dans la bibliothèque")
        if (preview.tagsDeezer > 0u) append(", ${preview.tagsDeezer} à récupérer sur Deezer")
        val unknown = preview.tagsUnknown.toInt()
        if (unknown > 0) append(", $unknown ${plural(unknown, "introuvable", "introuvables")} ici")
        append(".")
        val already = preview.tagsAlready.toInt()
        if (already > 0) append(" $already ${plural(already, "porte", "portent")} déjà ce genre.")
        val kept = preview.tagsKept.toInt()
        if (kept > 0) {
            append(" $kept ${plural(kept, "a", "ont")} déjà un autre genre et le ${plural(kept, "garde", "gardent")}.")
        }
        val fresh = preview.newGenres.size
        if (fresh > 0) append(" $fresh ${plural(fresh, "genre", "genres")} ${plural(fresh, "nouveau", "nouveaux")}.")
    }

    /** The job's line, without its « non récupéré » tail. */
    fun jobLine(job: GenreShareJob): String {
        val head = if (job.running) SHARE_JOB_RUNNING else SHARE_JOB_DONE
        val tagged = job.tagged.toInt()
        val kept = job.kept.toInt()
        val missing = job.notFound.toInt()
        val parts = listOfNotNull(
            "${job.done} / ${job.total}",
            "$tagged ${plural(tagged, "ajoutée", "ajoutées")}",
            if (job.already > 0u) "${job.already} déjà là" else null,
            if (kept > 0) "$kept ${plural(kept, "garde", "gardent")} son genre" else null,
            if (missing > 0) "$missing ${plural(missing, "introuvable", "introuvables")}" else null,
        )
        return head + " " + parts.joinToString(" · ")
    }

    /** ` · N non récupéré(s) (Deezer injoignable)`, or `null`. */
    fun jobFailed(job: GenreShareJob): String? {
        val failed = job.failed.toInt()
        if (failed <= 0) return null
        return " · $failed ${plural(failed, "non récupéré", "non récupérés")} (Deezer injoignable)"
    }

    // -- the extractor (`GenreExtractor.svelte`) ------------------------------
    const val EXTRACTOR_NOT_ONNX = "Il faut un fichier .onnx"
    const val EXTRACTOR_INSTALLED = "Extracteur installé"
    const val EXTRACTOR_REMOVED = "Extracteur supprimé"
    const val EXTRACTOR_VERIFIED = "Extracteur vérifié"
    const val EXTRACTOR_REMOVE_TITLE = "Supprimer l'extracteur importé ?"
    const val EXTRACTOR_REMOVE = "Supprimer"
    const val EXTRACTOR_CHECK = "Vérifier"
    const val EXTRACTOR_CHECKING = "Vérification…"
    const val EXTRACTOR_REPLACE = "Remplacer"
    const val EXTRACTOR_SENDING = "Envoi…"
    const val EXTRACTOR_IMPORT = "Importer le modèle .onnx"
    const val EXTRACTOR_NONE = "Aucun extracteur installé"
    const val EXTRACTOR_NO_RUNTIME = "onnxruntime n'est pas installé sur le serveur (neezer[embedding])."
    const val EXTRACTOR_NO_CACHE = "cache_dir manquant dans [webapp]."
    const val EXTRACTOR_LINK = "discogs-effnet-bsdynamic-1.onnx (≈ 18 Mo)"
    const val EXTRACTOR_FROM_CONFIG = "défini par embed_model"
    const val EXTRACTOR_FROM_UPLOAD = "importé sur ce serveur"

    fun extractorBroken(cause: String) = "Le modèle ne se charge pas : $cause"

    /** `lib/format.js#bytes`, its units and its one decimal under 10. */
    fun bytes(count: Long): String {
        val units = listOf("o", "Ko", "Mo", "Go", "To")
        var n = count.coerceAtLeast(0).toDouble()
        var i = 0
        while (n >= 1024 && i < units.size - 1) {
            n /= 1024
            i++
        }
        val number = if (n < 10 && i > 0) String.format(Locale.FRENCH, "%.1f", n) else Math.round(n).toString()
        return "$number ${units[i]}"
    }

    // -- « Exploration automatique » (`GenreLibrary.svelte`) ------------------
    const val EXPLORER_TITLE = "Exploration automatique"
    const val EXPLORER_ENABLED = "Chercher de nouveaux sons en arrière-plan"
    const val EXPLORER_ARCHIVE = "Archiver tout ce qui est trouvé"

    /** `GenreLibrary.svelte#WHY`. */
    private val WHY = mapOf(
        "listening" to "quelqu'un écoute de la musique",
        "download" to "un téléchargement est en cours",
        "load" to "le serveur est occupé",
    )

    /** The card's foot, without the error (drawn in its own colour). */
    fun explorerFoot(explorer: GenreExplorer): String = buildString {
        val now = explorer.poolNow.toInt()
        append("$now ${plural(now, "découverte", "découvertes")} en réserve")
        if (explorer.running) append(" · recherche en cours")
        explorer.paused?.let { append(" · en pause : ${WHY[it] ?: it}") }
    }
}
