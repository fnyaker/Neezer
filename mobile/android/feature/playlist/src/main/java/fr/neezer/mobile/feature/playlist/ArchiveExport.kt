package fr.neezer.mobile.feature.playlist

import android.content.ActivityNotFoundException
import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import fr.neezer.mobile.bridge.NzErrors
import fr.neezer.mobile.bridge.NzWrites
import fr.neezer.mobile.designsystem.NzToasts
import fr.neezer.mobile.feature.offline.DownloadsModel
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The audio ZIP of a list, saved where the person chose — the native side of
 * `ExportSheet.svelte`'s « Télécharger le ZIP » (the web hands the URL to the
 * browser's download manager; a phone has none to hand it to).
 *
 * The path, in order:
 *
 * 1. the sheet asks the Storage Access Framework for a document
 *    (`ActivityResultContracts.CreateDocument("application/zip")`, `<titre>.zip`
 *    suggested): no storage permission, the person picks the folder;
 * 2. [ArchiveExporter] asks the core to write the archive into an APP-PRIVATE
 *    file (`filesDir/exports/<uuid>.zip` — not `cacheDir`, which the system may
 *    empty mid-download when storage runs low). The core streams the body on the
 *    `Bulk` lane into `<path>.part` and renames it only when complete, so the
 *    exporter reads that `.part`'s size every [ArchiveExporter.POLL_MS] for its
 *    « 12 Mo reçus » (rule 2: the job says where it is);
 * 3. the finished file is copied into the document on IO, then deleted — on
 *    success, failure and cancel alike, `.part` included.
 *
 * The exporter is PROCESS-scoped ([ArchiveExports]): it outlives the sheet and
 * the screen, one job at a time (one Bulk export never competes with another,
 * nor — through the core's lane — with what is playing, rule 1).
 */
data class ArchiveJob(
    val target: ExportTarget,
    val fmt: String,
    val fileName: String,
    val stage: Stage = Stage.Receiving,
    val bytes: Long = 0,
    val total: Long = 0,
) {
    enum class Stage { Receiving, Saving }

    /** Whether this job exports [other] (same `kind` and `id`; the title may have changed). */
    fun isFor(other: ExportTarget): Boolean = target.kind == other.kind && target.id == other.id

    /** The sheet's one progress line. */
    val label: String
        get() = when (stage) {
            Stage.Receiving ->
                if (bytes <= 0) "Préparation du ZIP…" else "${DownloadsModel.bytesLabel(bytes)} reçus"
            Stage.Saving ->
                "Enregistrement · ${DownloadsModel.bytesLabel(bytes)} sur ${DownloadsModel.bytesLabel(total)}"
        }
}

/** The app-private scratch the core writes the archive into. */
interface ArchiveScratch {
    /** A fresh absolute path in the scratch directory (the directory exists). */
    fun newFile(): String

    /** The file's size, `0` when it does not exist. */
    fun size(path: String): Long

    fun delete(path: String)

    /** Drops every leftover (a job a killed process never finished). */
    fun clear()
}

/** The document the person chose (a SAF `Uri`, as a string). */
interface ArchiveDestination {
    /** Copies [from] into [to], reporting the bytes written so far. */
    fun copy(from: String, to: String, progress: (Long) -> Unit)

    /** The name the provider gave the document (`Favoris (1).zip`), if it says. */
    fun name(to: String): String?

    /** Removes the empty document the picker created (the person cancelled). */
    fun discard(to: String)
}

/** `Favoris` → `Favoris.zip`, without the characters a provider refuses. */
fun archiveFileName(title: String): String {
    val clean = title
        .map { c -> if (c.code < 32 || c in "/\\:*?\"<>|") '_' else c }
        .joinToString("")
        .trim()
        .trim('.')
        .take(MAX_NAME)
        .trim()
    return clean.ifEmpty { "Export" } + ".zip"
}

private const val MAX_NAME = 120

/** The MIME type the picker is asked for. */
const val ZIP_MIME = "application/zip"

/**
 * One audio ZIP export at a time, on its own scope (never a screen's): what
 * [state] holds is what the sheet draws, whichever screen opens it.
 */
class ArchiveExporter(
    private val scratch: ArchiveScratch,
    private val destination: ArchiveDestination,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val pollMs: Long = POLL_MS,
    private val toast: (String, (() -> Unit)?) -> Unit = { text, retry ->
        NzToasts.show(text, if (retry != null) "Réessayer" else null, retry)
    },
) {
    private val _state = MutableStateFlow<ArchiveJob?>(null)

    /** The running job, or `null`. */
    val state: StateFlow<ArchiveJob?> = _state.asStateFlow()

    private var job: Job? = null

    /**
     * Exports [target] in [fmt] into the document [to]. Refused (`false`) while
     * another export runs: one Bulk export at a time.
     */
    fun start(service: ExportService, target: ExportTarget, fmt: String, to: String): Boolean =
        start(target, fmt, to) { path -> service.exportArchive(target.kind, target.id, fmt, path) }

    /**
     * Exports through [fetch] — the core writing a ZIP into the path it is
     * handed — into the document [to]: the same scratch, progress, copy and
     * cleanup for every ZIP the app saves (a list's audio, a show's
     * transcripts). Refused (`false`) while another export runs.
     */
    fun start(target: ExportTarget, fmt: String, to: String, fetch: suspend (String) -> ULong): Boolean {
        val pending = ArchiveJob(target = target, fmt = fmt, fileName = archiveFileName(target.title))
        if (!_state.compareAndSet(null, pending)) return false
        job = scope.launch { run(fetch, pending, to) }
        return true
    }

    /** « Annuler »: drops the core's download, the scratch files and the empty document. */
    fun cancel() {
        job?.cancel()
    }

    private suspend fun run(fetch: suspend (String) -> ULong, pending: ArchiveJob, to: String) {
        var path: String? = null
        try {
            val scratchPath = withContext(io) {
                scratch.clear()
                scratch.newFile()
            }
            path = scratchPath
            val part = "$scratchPath.part"
            coroutineScope {
                val poll = launch {
                    while (isActive) {
                        delay(pollMs)
                        val received = withContext(io) { scratch.size(part) }
                        _state.update { it?.copy(bytes = maxOf(it.bytes, received)) }
                    }
                }
                try {
                    withContext(io) { fetch(scratchPath) }
                } finally {
                    poll.cancel()
                }
            }
            val total = withContext(io) { scratch.size(scratchPath) }
            _state.update { it?.copy(stage = ArchiveJob.Stage.Saving, bytes = 0, total = total) }
            withContext(io) {
                destination.copy(scratchPath, to) { written ->
                    ensureActive()
                    _state.update { it?.copy(bytes = written) }
                }
            }
            val name = withContext(io) { runCatching { destination.name(to) }.getOrNull() }
                ?.takeIf { it.isNotBlank() } ?: pending.fileName
            toast("$name enregistré", null)
        } catch (e: CancellationException) {
            discard(to)
            throw e
        } catch (e: Exception) {
            // The document is empty or cut short: it goes, unless « Réessayer »,
            // which writes it again, is tapped while its toast is there.
            var retried = false
            val leftover = scope.launch {
                try {
                    delay(DISCARD_AFTER_MS)
                } finally {
                    if (!retried) discard(to)
                }
            }
            toast("Le ZIP n'a pas pu être enregistré : ${NzErrors.text(e)}") {
                retried = true
                leftover.cancel()
                if (!start(pending.target, pending.fmt, to, fetch)) scope.launch { discard(to) }
            }
        } finally {
            path?.let { scratchPath ->
                withContext(NonCancellable + io) {
                    runCatching { scratch.delete("$scratchPath.part") }
                    runCatching { scratch.delete(scratchPath) }
                }
            }
            _state.value = null
        }
    }

    private suspend fun discard(to: String) =
        withContext(NonCancellable + io) { runCatching { destination.discard(to) } }

    companion object {
        /** Longer than a toast stays ([NzToasts.LingerMs]), queue included. */
        const val DISCARD_AFTER_MS = 10_000L

        /** How often the `.part` size is read for the progress line. */
        const val POLL_MS = 500L
    }
}

/** `filesDir/exports`: private, and never purged by the system like `cacheDir`. */
class FileArchiveScratch(private val dir: File) : ArchiveScratch {
    override fun newFile(): String {
        dir.mkdirs()
        return File(dir, "${UUID.randomUUID()}.zip").absolutePath
    }

    override fun size(path: String): Long = File(path).length()

    override fun delete(path: String) {
        File(path).delete()
    }

    override fun clear() {
        dir.listFiles()?.forEach { it.delete() }
    }
}

/** The SAF document, written through the [ContentResolver]. */
class ContentArchiveDestination(private val resolver: ContentResolver) : ArchiveDestination {
    override fun copy(from: String, to: String, progress: (Long) -> Unit) {
        val out = resolver.openOutputStream(Uri.parse(to), "wt")
            ?: throw java.io.IOException("le dossier choisi refuse l'écriture")
        out.use { sink ->
            File(from).inputStream().use { source ->
                val buffer = ByteArray(COPY_BUFFER)
                var written = 0L
                var reported = 0L
                while (true) {
                    val read = source.read(buffer)
                    if (read < 0) break
                    sink.write(buffer, 0, read)
                    written += read
                    if (written - reported >= REPORT_EVERY) {
                        progress(written)
                        reported = written
                    }
                }
                progress(written)
            }
        }
    }

    override fun name(to: String): String? =
        resolver.query(Uri.parse(to), arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }

    override fun discard(to: String) {
        DocumentsContract.deleteDocument(resolver, Uri.parse(to))
    }

    private companion object {
        const val COPY_BUFFER = 256 * 1024
        const val REPORT_EVERY = 1024L * 1024L
    }
}

/** The ONE exporter (never a screen's): its work ends with the account's ([NzWrites]). */
object ArchiveExports {
    @Volatile
    private var shared: ArchiveExporter? = null

    fun get(context: Context): ArchiveExporter = shared ?: synchronized(this) {
        shared ?: run {
            val app = context.applicationContext
            ArchiveExporter(
                scratch = FileArchiveScratch(File(app.filesDir, "exports")),
                destination = ContentArchiveDestination(app.contentResolver),
                scope = NzWrites.scope,
            ).also { shared = it }
        }
    }
}

/** What the export sheet's Audio tab needs from the running export. */
class ArchiveDownload(
    val job: ArchiveJob?,
    val download: () -> Unit,
    val cancel: () -> Unit,
)

/**
 * The sheet's « Télécharger le ZIP » wiring: the SAF picker, then the process's
 * [ArchiveExporter]. [export] reads the open sheet at the press (its target and
 * its chosen format); the picker's cancel does nothing.
 */
@Composable
fun rememberArchiveDownload(service: ExportService?, export: () -> ExportUi?): ArchiveDownload {
    val context = LocalContext.current
    val exporter = remember(context) { ArchiveExports.get(context) }
    val job by exporter.state.collectAsState()
    val currentService by rememberUpdatedState(service)
    val currentExport by rememberUpdatedState(export)
    // kind, id, title, fmt — saved, so a recreated activity still knows what the
    // picker it launched was for.
    val pending = rememberSaveable { mutableStateOf<List<String>?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(ZIP_MIME)) { uri ->
        val asked = pending.value
        pending.value = null
        val port = currentService
        if (uri == null || asked == null || asked.size != 4 || port == null) return@rememberLauncherForActivityResult
        exporter.start(port, ExportTarget(kind = asked[0], id = asked[1], title = asked[2]), asked[3], uri.toString())
    }
    // Stable presses: the sheet's actions are remembered on them.
    val download: () -> Unit = remember(exporter, launcher) {
        download@{
            val ui = currentExport() ?: return@download
            val fmt = ui.fmt ?: return@download
            if (exporter.state.value != null) return@download
            pending.value = listOf(ui.target.kind, ui.target.id, ui.target.title, fmt)
            try {
                launcher.launch(archiveFileName(ui.title))
            } catch (e: ActivityNotFoundException) {
                pending.value = null
                NzToasts.show("Aucune application ne peut enregistrer le fichier sur cet appareil.")
            }
        }
    }
    val cancel: () -> Unit = remember(exporter) { exporter::cancel }
    return ArchiveDownload(job = job, download = download, cancel = cancel)
}
