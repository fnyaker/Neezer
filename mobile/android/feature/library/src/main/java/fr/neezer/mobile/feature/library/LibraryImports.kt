package fr.neezer.mobile.feature.library

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import fr.neezer.mobile.bridge.NzErrors
import fr.neezer.mobile.bridge.NzWrites
import fr.neezer.mobile.bridge.pollBeat
import fr.neezer.mobile.designsystem.NzToasts
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.nz_ffi.NzException
import uniffi.nz_ffi.Screens
import uniffi.nz_ffi.UploadOutcomeData
import java.io.File

/** The three calls the « + » menu's long actions make (`api.upload`, `api.sync`). */
interface ImportPort {
    suspend fun uploadFile(path: String, name: String): UploadOutcomeData
    suspend fun deezerSyncStart()
    suspend fun deezerSyncRunning(): Boolean
}

class NzImportPort(private val screens: Screens) : ImportPort {
    override suspend fun uploadFile(path: String, name: String): UploadOutcomeData = screens.uploadFile(path, name)
    override suspend fun deezerSyncStart() = screens.deezerSyncStart()
    override suspend fun deezerSyncRunning(): Boolean = screens.deezerSyncRunning()
}

/** One picked file copied where the core can read it: a path, and its name. */
data class Staged(val path: String, val name: String)

/**
 * Turns what the picker handed over (a `content://` address) into a file the
 * core can stream. A `content://` is not a path: it is copied into the app's
 * cache, one file at a time, and removed once sent.
 */
interface UploadStaging {
    suspend fun stage(ref: String, index: Int): Staged
    fun discard(staged: Staged)

    /** Before a run: what a run the process did not live to finish left behind. */
    fun sweep() {}
}

class ContentStaging(context: Context) : UploadStaging {
    private val app = context.applicationContext
    private val dir = File(app.cacheDir, "uploads")

    override suspend fun stage(ref: String, index: Int): Staged {
        val uri = Uri.parse(ref)
        val name = displayName(uri) ?: "fichier-${index + 1}"
        dir.mkdirs()
        // The name on disk is ours (an index): the picked name only travels as
        // the form's `filename`, which the server sanitises itself.
        val file = File(dir, "pick-$index-${System.nanoTime()}")
        val input = app.contentResolver.openInputStream(uri)
            ?: throw java.io.IOException("le fichier n'a pas pu être ouvert")
        input.use { source -> file.outputStream().use { source.copyTo(it, 64 * 1024) } }
        return Staged(file.path, name)
    }

    override fun discard(staged: Staged) {
        File(staged.path).delete()
    }

    // A copy and its `.form` (the core's wrapper) survive a killed process;
    // only one run goes at a time, so whatever is here before one starts is stale.
    override fun sweep() {
        dir.listFiles()?.forEach { it.delete() }
    }

    private fun displayName(uri: Uri): String? = runCatching {
        app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull()?.takeIf { it.isNotBlank() }
}

/**
 * The « + » menu's two long actions, owned by the PROCESS (rule 2): leaving the
 * library does not stop an upload or the follow-up of a Deezer sync, and the
 * head says they are running wherever the person comes back.
 *
 * - **Importer des fichiers audio** (`Library.svelte#onFiles`): one file per
 *   request, « Import… 2 / 5 », then the web's toasts — how many were
 *   imported, the quota, the formats set aside — and, for a file that failed,
 *   its name and the CAUSE, never a bare count.
 * - **Synchroniser depuis Deezer** (`actions.js#runDeezerSync`, admin): one
 *   `POST /sync`, then `GET /sync/status` every 3 s until the server's job ends
 *   (five statuses that fail IN A ROW end the follow-up, as the SPA's do: one
 *   lost on a weak link says nothing about the sync).
 *
 * [changes] counts finished runs, so the screen re-reads what they touched.
 */
class LibraryImports(
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val toast: (String) -> Unit = { NzToasts.show(it) },
    private val syncPollMs: Long = 3_000,
) {
    /** An upload running: how many files are done, out of how many. */
    data class Upload(val done: Int, val total: Int)

    /** What changed when a run ended, for the screen to re-read. */
    enum class Change { Files, Account }

    data class State(
        val upload: Upload? = null,
        val syncing: Boolean = false,
        /** The last run that ended, with a counter so two alike are two. */
        val lastChange: Pair<Change, Int>? = null,
    ) {
        val busy: Boolean get() = upload != null || syncing
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()
    private var uploadJob: Job? = null
    private var syncJob: Job? = null
    private var runs = 0

    /** The picked files, in the picker's order. A second press while one runs is ignored. */
    fun upload(port: ImportPort, staging: UploadStaging, refs: List<String>) {
        if (refs.isEmpty() || uploadJob?.isActive == true) return
        _state.update { it.copy(upload = Upload(0, refs.size)) }
        uploadJob = scope.launch {
            try {
                withContext(io) { runCatching { staging.sweep() } }
                var imported = 0
                val skipped = mutableListOf<String>()
                var quota = false
                val failures = mutableListOf<String>()
                refs.forEachIndexed { index, ref ->
                    var staged: Staged? = null
                    try {
                        staged = withContext(io) { staging.stage(ref, index) }
                        val outcome = withContext(io) { port.uploadFile(staged.path, staged.name) }
                        imported += outcome.imported.toInt()
                        skipped += outcome.skipped
                        quota = quota || outcome.quotaExceeded
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        failures += failureLine(staged?.name, e)
                    } finally {
                        staged?.let { withContext(NonCancellable + io) { runCatching { staging.discard(it) } } }
                    }
                    _state.update { it.copy(upload = Upload(index + 1, refs.size)) }
                }
                uploadToasts(imported, skipped, quota, failures).forEach(toast)
                _state.update { it.copy(lastChange = Change.Files to ++runs) }
            } finally {
                _state.update { it.copy(upload = null) }
            }
        }
    }

    /** « Synchroniser depuis Deezer »: start the server's sync, follow it to its end. */
    fun syncDeezer(port: ImportPort) {
        if (syncJob?.isActive == true) return
        _state.update { it.copy(syncing = true) }
        syncJob = scope.launch {
            try {
                withContext(io) { port.deezerSyncStart() }
                toast("Synchronisation Deezer lancée…")
                var failed = 0
                while (true) {
                    pollBeat(syncPollMs)
                    val status = withContext(io) { runCatching { port.deezerSyncRunning() } }
                    val cause = status.exceptionOrNull()
                    if (cause is kotlinx.coroutines.CancellationException) throw cause
                    if (cause != null) {
                        if (++failed < SYNC_UNKNOWN_AFTER) continue
                        // Not knowing is not « done »: the sync goes on at the server.
                        toast("Synchronisation : état inconnu — ${NzErrors.text(cause)}")
                        return@launch
                    }
                    failed = 0
                    if (status.getOrDefault(false) == false) break
                }
                toast("Bibliothèque à jour")
                _state.update { it.copy(lastChange = Change.Account to ++runs) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                toast("Échec de la synchronisation : ${NzErrors.text(e)}")
            } finally {
                _state.update { it.copy(syncing = false) }
            }
        }
    }

    private companion object {
        /** `actions.js#SYNC_UNKNOWN_AFTER`. */
        const val SYNC_UNKNOWN_AFTER = 5
    }

    private fun failureLine(name: String?, e: Exception): String {
        val cause = when {
            e is NzException.Server && e.status.toInt() == 413 -> "fichier trop volumineux (limite du serveur)"
            e is java.io.IOException -> e.message ?: "le fichier n'a pas pu être lu"
            else -> NzErrors.text(e)
        }
        return if (name != null) "« $name » : $cause" else cause
    }
}

/**
 * The web's toasts after an upload (`Library.svelte#onFiles`), plus one per file
 * that failed with its cause (the web's lone « Échec de l'import » said none).
 */
internal fun uploadToasts(
    imported: Int,
    skipped: List<String>,
    quotaExceeded: Boolean,
    failures: List<String>,
): List<String> = buildList {
    if (imported > 0) add("$imported fichier${if (imported > 1) "s" else ""} importé${if (imported > 1) "s" else ""}")
    if (quotaExceeded) {
        add("Quota d'upload atteint : certains fichiers ont été refusés.")
    } else if (skipped.isNotEmpty()) {
        add("${skipped.size} ignoré${if (skipped.size > 1) "s" else ""} (format non géré)")
    }
    when {
        failures.size == 1 -> add("Échec de l'import de ${failures[0]}")
        failures.size > 1 -> add("Échec de l'import de ${failures.size} fichiers. ${failures.joinToString(" · ")}")
    }
}

/** The one [LibraryImports] (the library screen comes and goes), its runs the account's ([NzWrites]). */
object LibraryImportsHost {
    @Volatile
    private var shared: LibraryImports? = null

    fun get(): LibraryImports = shared ?: synchronized(this) {
        shared ?: LibraryImports(NzWrites.scope).also { shared = it }
    }
}
