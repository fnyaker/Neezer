package fr.neezer.mobile.feature.playlist

import fr.neezer.mobile.bridge.NzErrors
import fr.neezer.mobile.bridge.pollBeat
import fr.neezer.mobile.designsystem.NzToasts
import fr.neezer.mobile.feature.trackactions.LastChoices
import fr.neezer.mobile.feature.trackactions.NoLastChoices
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
import uniffi.nz_ffi.PlaylistExportFormat
import uniffi.nz_ffi.PlaylistExportFormats
import uniffi.nz_ffi.PlaylistExportJob
import uniffi.nz_ffi.PlaylistService as PlaylistServiceRow
import uniffi.nz_ffi.PlaylistServices
import uniffi.nz_ffi.PlaylistShareLink

/** The export sheet's four tabs (`ExportSheet.svelte`'s `mode`). */
enum class ExportTab { Service, Audio, List, Link }

/**
 * What the export sheet exports — `ExportSheet.svelte`'s `target`: a `kind` and an
 * `id` the server's `/api/export/<kind>/<id>` and `/api/services/…` routes take
 * (`playlist:42`, `favorites:me`), and the title the sheet shows.
 *
 * [link] is the « Lien » tab: the public read-only link exists for a playlist the
 * caller may manage, never for the favourites (the SPA's `linkable`).
 */
data class ExportTarget(
    val kind: String,
    val id: String,
    val title: String,
    val link: Boolean = false,
) {
    /**
     * Whether the « Service » and « Liste » tabs exist: the server's
     * `/api/services/…` routes take a playlist, an album or the favourites, never
     * a podcast, whose sheet is the ZIP alone (the SPA's `listable`).
     */
    val listable: Boolean get() = kind != "podcast"

    /** « Cet album », « Vos favoris »… — the sheet's subject (the SPA's `label`). */
    val subject: String get() = when (kind) {
        "album" -> "Cet album"
        "favorites" -> "Vos favoris"
        "podcast" -> "Ce podcast"
        else -> "Cette playlist"
    }

    companion object {
        /** The Library's « Favoris » (`Library.svelte`: `openExport("favorites", "me", "Favoris")`). */
        val Favorites = ExportTarget(kind = "favorites", id = "me", title = "Favoris")

        /** `Album.svelte`: `openExport("album", id, data.album.title)`. */
        fun album(id: String, title: String) = ExportTarget(kind = "album", id = id, title = title)

        /** `Show.svelte`: `openExport("podcast", id, data.title)` — the ZIP alone. */
        fun podcast(id: String, title: String) = ExportTarget(kind = "podcast", id = id, title = title)
    }
}

/** What the export sheet holds (`ExportSheet.svelte`). */
data class ExportUi(
    val target: ExportTarget = ExportTarget(kind = "playlist", id = "", title = ""),
    val tab: ExportTab = ExportTab.Audio,
    val formats: List<PlaylistExportFormat> = emptyList(),
    val defaultFormat: String? = null,
    val fmt: String? = null,
    val formatsLoading: Boolean = true,
    val formatsFailure: String? = null,
    val services: List<PlaylistServiceRow>? = null,
    val servicesFailure: String? = null,
    val listFormats: List<PlaylistExportFormat> = DEFAULT_LIST_FORMATS,
    val listFmt: String = "csv",
    val service: String? = null,
    val name: String = "",
    val isPublic: Boolean = false,
    val job: PlaylistExportJob? = null,
    val sending: Boolean = false,
    val missingShown: Boolean = false,
    val link: PlaylistShareLink? = null,
    val linkLoading: Boolean = false,
    val linkBusy: Boolean = false,
    val linkFailure: String? = null,
) {
    /** The title the sheet shows under « Exporter ». */
    val title: String get() = target.title

    /** Whether the « Lien » tab is drawn. */
    val linkable: Boolean get() = target.link

    companion object {
        /** The list formats the sheet offers when the server names none. */
        val DEFAULT_LIST_FORMATS = listOf(
            PlaylistExportFormat("csv", "CSV (TuneMyMusic, Soundiiz…)", "csv"),
            PlaylistExportFormat("xspf", "XSPF (VLC, lecteurs)", "xspf"),
            PlaylistExportFormat("txt", "Texte « Artiste - Titre »", "txt"),
        )
    }
}

/**
 * What the export sheet asks of the core: the formats, the linked services, the
 * service job and the list file — all keyed by a target's `kind` and `id` — and
 * the public link (playlists only). [PlaylistService] extends it, so the one
 * real implementation stays [NZPlaylistService].
 */
interface ExportService {
    suspend fun exportFormats(): PlaylistExportFormats

    suspend fun services(): PlaylistServices

    suspend fun export(service: String, kind: String, id: String, name: String, isPublic: Boolean): String

    suspend fun exportJob(job: String): PlaylistExportJob

    /** The list file (CSV/XSPF/text) as text, for the share sheet. */
    suspend fun exportListFile(kind: String, id: String, fmt: String): String

    /** The audio ZIP, written to [path] on the Bulk lane; answers the bytes. */
    suspend fun exportArchive(kind: String, id: String, fmt: String, path: String): ULong

    suspend fun shareLink(id: String): PlaylistShareLink?

    suspend fun createShare(id: String): PlaylistShareLink

    suspend fun revokeShare(id: String)
}

/**
 * The export flow (`ExportSheet.svelte`), for ANY target: the playlist page and
 * the Library's favourites drive the same code, only the [ExportTarget] differs.
 *
 * It owns no state of its own: it reads and writes an [ExportUi] through [read]
 * and [write], so [PlaylistModel] keeps the sheet in its own `State.export` (its
 * tests read it there) while [ExportModel] gives a screen without a model of its
 * own a standalone flow.
 *
 * Nothing here blocks a screen: every call is one request on [io], the service
 * job is followed every [POLL_MS] (the SPA's beat), and a failure says its cause
 * with « Réessayer » (rule 3).
 */
class ExportController(
    private val service: ExportService,
    private val sharer: PlaylistSharer,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val choices: LastChoices = NoLastChoices,
    private val toast: (String, (() -> Unit)?) -> Unit,
    private val read: () -> ExportUi?,
    private val write: ((ExportUi?) -> ExportUi?) -> Unit,
) {
    private var pollJob: Job? = null

    private fun edit(change: (ExportUi) -> ExportUi) = write { it?.let(change) }

    /** Opens the sheet on [target], « Audio » first; [name] seeds the service export's name. */
    fun open(target: ExportTarget, name: String = target.title) {
        val list = choices.read(LastChoices.EXPORT_LIST)?.takeIf { it in LIST_FORMATS } ?: "csv"
        write { ExportUi(target = target, tab = ExportTab.Audio, name = name, link = null, listFmt = list) }
        loadFormats()
        // A podcast has no service route: no request for a tab it never shows.
        if (target.listable) loadServices()
        if (target.link) loadLink()
    }

    fun close() {
        stop()
        write { null }
    }

    /** Stops following the job (the screen is going away). */
    fun stop() {
        pollJob?.cancel()
        pollJob = null
    }

    fun chooseTab(tab: ExportTab) = edit { it.copy(tab = tab) }

    fun chooseFormat(fmt: String) {
        choices.keep(LastChoices.EXPORT_AUDIO, fmt)
        edit { it.copy(fmt = fmt) }
    }

    fun chooseListFormat(fmt: String) {
        choices.keep(LastChoices.EXPORT_LIST, fmt)
        edit { it.copy(listFmt = fmt) }
    }

    fun chooseService(id: String) {
        choices.keep(LastChoices.EXPORT_SERVICE, id)
        edit { it.copy(service = id) }
    }

    fun onName(text: String) = edit { it.copy(name = text) }

    fun togglePublic() = edit { it.copy(isPublic = !it.isPublic) }

    private fun loadFormats() {
        scope.launch {
            try {
                val answer = withContext(io) { service.exportFormats() }
                edit { export ->
                    // The sheet's own pick, else the last one: while the server still offers it.
                    val chosen = listOf(export.fmt, choices.read(LastChoices.EXPORT_AUDIO))
                        .firstOrNull { fmt -> answer.formats.any { it.id == fmt } }
                        ?: answer.default.ifEmpty { answer.formats.firstOrNull()?.id }
                    export.copy(
                        formats = answer.formats,
                        defaultFormat = answer.default,
                        fmt = chosen,
                        formatsLoading = false,
                        formatsFailure = null,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                edit { it.copy(formatsLoading = false, formatsFailure = NzErrors.text(e)) }
            }
        }
    }

    private fun loadServices() {
        scope.launch {
            try {
                val answer = withContext(io) { service.services() }
                edit { export ->
                    val usable = answer.services.filter { row -> row.linked }
                    export.copy(
                        services = answer.services,
                        listFormats = answer.formats.ifEmpty { ExportUi.DEFAULT_LIST_FORMATS },
                        service = listOf(export.service, choices.read(LastChoices.EXPORT_SERVICE))
                            .firstOrNull { id -> usable.any { it.id == id } }
                            ?: usable.firstOrNull()?.id,
                        servicesFailure = null,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                edit { it.copy(servicesFailure = NzErrors.text(e)) }
            }
        }
    }

    /** « Exporter vers … » — one `POST`, then the job is followed every 800 ms. */
    fun send() {
        val export = read() ?: return
        val serviceId = export.service ?: return
        if (export.sending || export.job?.running == true) return
        val target = export.target
        edit { it.copy(sending = true, job = null, missingShown = false) }
        scope.launch {
            try {
                val job = withContext(io) {
                    service.export(serviceId, target.kind, target.id, export.name.trim(), export.isPublic)
                }
                edit { it.copy(sending = false, job = pendingJob(serviceId)) }
                follow(job)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                edit { it.copy(sending = false) }
                toast("L'export n'a pas pu démarrer : ${NzErrors.text(e)}") { send() }
                // A `409` means the other service must be linked again.
                loadServices()
            }
        }
    }

    private fun follow(job: String) {
        pollJob?.cancel()
        pollJob = scope.launch {
            var failures = 0
            while (true) {
                val result = runCatching { withContext(io) { service.exportJob(job) } }
                val answer = result.getOrNull()
                if (answer != null) {
                    failures = 0
                    edit { it.copy(job = answer) }
                    if (!answer.running) {
                        if (answer.relink) loadServices()
                        return@launch
                    }
                } else {
                    val cause = result.exceptionOrNull()
                    if (cause is CancellationException) throw cause
                    val gone = cause is uniffi.nz_ffi.NzException.Server &&
                        cause.status.toInt() in intArrayOf(401, 403, 404)
                    if (gone) {
                        // The server forgot the job (it restarted): say so, stop asking
                        // (the SPA's `jobpoll`: before, 150 requests in two minutes).
                        edit {
                            it.copy(
                                job = (it.job ?: pendingJob("")).copy(
                                    running = false,
                                    error = "Le suivi de cet export est perdu : le serveur a redémarré pendant l'export. Relancez-le.",
                                ),
                            )
                        }
                        return@launch
                    }
                    failures += 1
                }
                // One poll every 800 ms (the SPA's beat); a missed poll is not the
                // export's failure — the next one catches up, farther apart each time.
                pollBeat(pollDelay(failures))
            }
        }
    }

    private fun pollDelay(failures: Int): Long =
        if (failures == 0) POLL_MS else minOf(POLL_MAX_MS, POLL_MS shl minOf(failures, 5))

    fun resetJob() {
        pollJob?.cancel()
        edit { it.copy(job = null, missingShown = false) }
    }

    fun toggleMissing() = edit { it.copy(missingShown = !it.missingShown) }

    /** « Télécharger la liste »: the CSV/XSPF text goes to the share sheet. */
    fun downloadList() {
        val export = read() ?: return
        val target = export.target
        scope.launch {
            try {
                val text = withContext(io) { service.exportListFile(target.kind, target.id, export.listFmt) }
                sharer.share(text, "${target.title}.${export.listFmt}")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast("La liste n'a pas pu être exportée : ${NzErrors.text(e)}") { downloadList() }
            }
        }
    }

    fun copyMissing() {
        val job = read()?.job ?: return
        val text = job.missing.joinToString("\n") { missing ->
            listOf(missing.artist, missing.title).filter { it.isNotEmpty() }.joinToString(" - ")
        }
        sharer.copy(text, "Liste copiée")
    }

    private fun loadLink() {
        val id = read()?.target?.id ?: return
        scope.launch {
            edit { it.copy(linkLoading = true) }
            val link = runCatching { withContext(io) { service.shareLink(id) } }
            edit {
                it.copy(
                    link = link.getOrNull(),
                    linkLoading = false,
                    linkFailure = link.exceptionOrNull()?.let(NzErrors::text),
                )
            }
        }
    }

    fun createLink() {
        val export = read() ?: return
        if (export.linkBusy || !export.target.link) return
        edit { it.copy(linkBusy = true, linkFailure = null) }
        scope.launch {
            try {
                val link = withContext(io) { service.createShare(export.target.id) }
                edit { it.copy(link = link, linkBusy = false) }
                toast("Lien public créé", null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                edit {
                    it.copy(linkBusy = false, linkFailure = "Lien public indisponible : ${NzErrors.text(e)}")
                }
            }
        }
    }

    /** The share sheet takes the whole URL, origin included. */
    fun shareLink() {
        val export = read() ?: return
        val link = export.link ?: return
        val origin = runCatching {
            fr.neezer.mobile.bridge.NzBridge.core?.server()?.origin
        }.getOrNull()
        val url = if (origin.isNullOrEmpty()) link.url else origin + link.url
        sharer.share(url, export.target.title)
    }

    /** Revokes the link — the caller asked its confirmation first. */
    fun revokeLink() {
        val export = read() ?: return
        if (!export.target.link) return
        edit { it.copy(linkBusy = true) }
        scope.launch {
            try {
                withContext(io) { service.revokeShare(export.target.id) }
                edit { it.copy(link = null, linkBusy = false) }
                toast("Lien révoqué", null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                edit { it.copy(linkBusy = false) }
                toast("Le lien n'a pas été révoqué : ${NzErrors.text(e)}") { revokeLink() }
            }
        }
    }

    /** The job the sheet shows before its first poll lands (stage « match »). */
    private fun pendingJob(serviceId: String): PlaylistExportJob = PlaylistExportJob(
        service = serviceId,
        stage = "match",
        running = true,
        total = 0u,
        done = 0u,
        matched = 0u,
        missingCount = 0u,
        missing = emptyList(),
        url = null,
        error = null,
        relink = false,
        percent = 0u,
    )

    /** The presses [ExportSheet] reports, wired to this flow. */
    fun actions(onClose: () -> Unit = ::close, onRevoke: () -> Unit = ::revokeLink): ExportActions = ExportActions(
        close = onClose,
        chooseTab = ::chooseTab,
        chooseFormat = ::chooseFormat,
        chooseListFormat = ::chooseListFormat,
        chooseService = ::chooseService,
        exportName = ::onName,
        togglePublic = ::togglePublic,
        sendExport = ::send,
        resetJob = ::resetJob,
        toggleMissing = ::toggleMissing,
        downloadList = ::downloadList,
        copyMissing = ::copyMissing,
        createLink = ::createLink,
        shareLink = ::shareLink,
        revokeLink = onRevoke,
    )

    companion object {
        /** The export job's poll period (`ExportSheet.svelte`: 800 ms). */
        const val POLL_MS = 800L
        const val POLL_MAX_MS = 15_000L

        /** The list formats every server writes (`listfile.py`): what a kept one is checked against. */
        private val LIST_FORMATS = setOf("csv", "xspf", "txt")
    }
}

/**
 * A standalone export flow, for a screen that has no model of its own to keep the
 * sheet in (the Library's favourites). The playlist page keeps its sheet in
 * [PlaylistModel]'s state and drives an [ExportController] directly.
 */
class ExportModel(
    service: ExportService,
    sharer: PlaylistSharer,
    scope: CoroutineScope,
    io: CoroutineDispatcher = Dispatchers.IO,
    choices: LastChoices = NoLastChoices,
    toast: (String, (() -> Unit)?) -> Unit = { text, retry ->
        NzToasts.show(text, if (retry != null) "Réessayer" else null, retry)
    },
) {
    private val _state = MutableStateFlow<ExportUi?>(null)

    /** The open sheet, or `null` when it is closed. */
    val state: StateFlow<ExportUi?> = _state.asStateFlow()

    val flow = ExportController(
        service = service,
        sharer = sharer,
        scope = scope,
        io = io,
        toast = toast,
        read = { _state.value },
        write = { change -> _state.update(change) },
        choices = choices,
    )

    fun open(target: ExportTarget) = flow.open(target)

    fun close() = flow.close()
}
