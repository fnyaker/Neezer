package fr.neezer.mobile.feature.trackactions

import fr.neezer.mobile.bridge.NzErrors
import fr.neezer.mobile.designsystem.NzToasts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.nz_ffi.NzException
import uniffi.nz_ffi.Screens
import uniffi.nz_ffi.TrackRow
import uniffi.nz_ffi.TrackShareData

/** What the share sheet asks of the core (`nz-ffi/src/actions.rs`). */
interface SharePort {
    /** `GET /api/track/<id>/share`: the live link, or `null`. Nothing is minted. */
    suspend fun link(key: String): TrackShareData?

    /** `POST /api/track/<id>/share`: mints the link (or hands back the live one). */
    suspend fun createLink(key: String): TrackShareData

    /** `DELETE /api/track-shares/<id>`: the public page stops answering. */
    suspend fun revoke(linkId: String)

    /** `GET /api/share/file/<id>?fmt=` into [path], on the `Bulk` lane. */
    suspend fun downloadFile(key: String, fmt: String?, path: String): Long
}

class NzSharePort(private val screens: Screens) : SharePort {
    override suspend fun link(key: String): TrackShareData? = screens.trackShare(key)
    override suspend fun createLink(key: String): TrackShareData = screens.createTrackShare(key)
    override suspend fun revoke(linkId: String) = screens.revokeSharedLink(linkId)
    override suspend fun downloadFile(key: String, fmt: String?, path: String): Long =
        screens.downloadShareFile(key, fmt, path).toLong()
}

/**
 * The share sheet (`ShareSheet.svelte`, PORTED): « Lien » first — a small public
 * page with a player and a rich preview, because an audio file is heavy and often
 * refused by a chat — then « Fichier complet ».
 *
 * - **Lien**: ONE `GET` when the sheet opens, nothing minted; « Partager le
 *   lien » mints it on the first press (one `POST`) and hands the address to the
 *   system's sheet; « Révoquer ce lien » asks first, then one `DELETE`.
 * - **Fichier complet**: the archive as it is (« Original », FLAC, or a
 *   podcast's « MP3 d'origine ») or a transcode (MP3 320, AAC), saved where the
 *   person chooses or handed to another app — through [ShareFileJobs], which the
 *   PROCESS owns (a download outlives the sheet, rule 2).
 *
 * A podcast episode is not a `Track` row: it has no public page, so its sheet
 * opens on the file.
 */
class ShareSheetModel(
    val row: TrackRow,
    private val port: SharePort,
    private val files: ShareFileJobs,
    private val sharer: TrackActionSharer,
    private val copy: (String) -> Boolean,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val toast: (String) -> Unit = { NzToasts.show(it) },
    private val causeText: (Throwable) -> String = { NzErrors.text(it) },
) {
    enum class Mode { Link, Full }

    /** One « Format » choice: what the server is asked for (`null`: the archive). */
    data class Format(val fmt: String?, val label: String)

    data class State(
        val mode: Mode,
        val podcast: Boolean,
        val link: TrackShareData? = null,
        val linkLoading: Boolean = false,
        /** A mint or a revocation is on its way. */
        val linkBusy: Boolean = false,
        val linkError: String? = null,
        val confirmRevoke: Boolean = false,
        val format: Format,
        val closed: Boolean = false,
    )

    val podcast: Boolean = row.source == "podcast"

    /** `ShareSheet.svelte`'s `.fmt` of the whole file: no MP3 320 of an MP3. */
    val formats: List<Format> = if (podcast) {
        listOf(Format(null, "MP3 d'origine"), Format("m4a", "AAC"))
    } else {
        listOf(Format(null, "Original"), Format("mp3", "MP3 320"), Format("m4a", "AAC"))
    }

    private val _state = MutableStateFlow(
        State(
            mode = if (podcast) Mode.Full else Mode.Link,
            podcast = podcast,
            linkLoading = !podcast,
            format = formats.first(),
        ),
    )
    val state: StateFlow<State> = _state.asStateFlow()

    /** The file job running for THIS title, if any (the footer says « Préparation… »). */
    val fileJob: StateFlow<ShareFileJobs.Running?> get() = files.state

    private var linkJob: Job? = null

    init {
        if (!podcast) loadLink()
    }

    fun setMode(mode: Mode) {
        if (mode == Mode.Link && podcast) return
        _state.update { it.copy(mode = mode, confirmRevoke = false) }
    }

    fun setFormat(format: Format) {
        if (format in formats) _state.update { it.copy(format = format) }
    }

    fun close() {
        linkJob?.cancel()
        _state.update { it.copy(closed = true) }
    }

    // -- the public link --------------------------------------------------------

    private fun loadLink() {
        linkJob?.cancel()
        _state.update { it.copy(linkLoading = true, linkError = null) }
        linkJob = scope.launch {
            try {
                val link = withContext(io) { port.link(row.id) }
                _state.update { it.copy(link = link, linkLoading = false, confirmRevoke = false) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(link = null, linkLoading = false, linkError = linkFailure(e)) }
            }
        }
    }

    /** « Copier »: the address on the clipboard. */
    fun copyLink() {
        val url = _state.value.link?.url ?: return
        toast(if (copy(url)) "Lien copié" else "Copie impossible")
    }

    /** « Partager le lien »: the live link, or one minted now, to the system's sheet. */
    fun shareLink() {
        val now = _state.value
        if (now.linkBusy || now.linkLoading) return
        val existing = now.link
        if (existing != null) {
            hand(existing)
            return
        }
        _state.update { it.copy(linkBusy = true, linkError = null) }
        scope.launch {
            try {
                val link = withContext(io) { port.createLink(row.id) }
                _state.update { it.copy(link = link, linkBusy = false) }
                hand(link)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val cause = linkFailure(e)
                _state.update { it.copy(linkBusy = false, linkError = cause) }
                toast(cause)
            }
        }
    }

    private fun hand(link: TrackShareData) {
        sharer.share(link.url, "Partager « ${row.title} »")
    }

    fun askRevoke() {
        if (_state.value.link != null && !_state.value.linkBusy) _state.update { it.copy(confirmRevoke = true) }
    }

    fun cancelRevoke() {
        _state.update { it.copy(confirmRevoke = false) }
    }

    /** « Révoquer », confirmed: one `DELETE`, and the page is dead on its next request. */
    fun revoke() {
        val now = _state.value
        val link = now.link ?: return
        if (now.linkBusy) return
        _state.update { it.copy(linkBusy = true) }
        scope.launch {
            try {
                withContext(io) { port.revoke(link.id) }
                _state.update { it.copy(link = null, linkBusy = false, confirmRevoke = false) }
                toast("Lien révoqué")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(linkBusy = false) }
                toast(linkFailure(e))
            }
        }
    }

    // -- the whole file ---------------------------------------------------------

    /** The name a saved or sent file takes (`ShareSheet.svelte#fallbackName`). */
    fun fileName(): String = shareFileName(row, _state.value.format.fmt)

    /** « Télécharger », once the person chose where: the process's job saves it there. */
    fun save(destination: String) {
        files.save(port, row.id, _state.value.format.fmt, fileName(), destination)
    }

    /** « Partager »: the file, fetched, then handed to another app. */
    fun send() {
        files.send(port, row.id, _state.value.format.fmt, fileName(), "Partager « ${row.title} »")
    }

    private fun linkFailure(e: Throwable): String = shareFailure(e) ?: causeText(e).ifBlank {
        "Lien de partage indisponible."
    }
}

/**
 * The web's words for a refused share (`ShareSheet.svelte#linkFailure`), by
 * status; `null` when the status says nothing more than the core's own sentence.
 */
internal fun shareFailure(e: Throwable): String? {
    val status = (e as? NzException.Server)?.status?.toInt() ?: return null
    return when {
        status == 404 -> "Ce titre ne vous est plus accessible."
        status == 409 -> "Ce titre n'est pas encore archivé : lancez-le une fois, puis réessayez."
        status == 429 -> "Trop de demandes — réessayez dans un instant."
        status >= 500 -> "Le serveur n'a pas pu préparer le titre. Réessayez plus tard."
        else -> null
    }
}

/**
 * `artist - title.ext`, without the characters a file system refuses
 * (`ShareSheet.svelte#fallbackName`): « Original » is what the archive holds
 * (FLAC, or a podcast's MP3), a named format is its own extension.
 */
internal fun shareFileName(row: TrackRow, fmt: String?): String {
    val base = (if (row.artists.isNotBlank()) row.artists + " - " else "") + row.title.ifBlank { "audio" }
    val ext = fmt ?: if (row.source == "podcast") "mp3" else "flac"
    val clean = base.map { c -> if (c.code < 32 || c in "\\/:*?\"<>|") '_' else c }.joinToString("").trim()
    return clean.take(MAX_FILE_NAME).trim().ifEmpty { "audio" } + "." + ext
}

/** The MIME type of a shared file, from its extension. */
internal fun shareMime(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
    "flac" -> "audio/flac"
    "mp3" -> "audio/mpeg"
    "m4a" -> "audio/mp4"
    else -> "application/octet-stream"
}

private const val MAX_FILE_NAME = 120
