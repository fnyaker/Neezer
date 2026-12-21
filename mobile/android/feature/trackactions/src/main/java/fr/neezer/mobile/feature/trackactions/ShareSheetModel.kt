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
import uniffi.nz_ffi.ShareWaveformData
import uniffi.nz_ffi.TrackRow
import uniffi.nz_ffi.TrackShareData

/** What the share sheet asks of the core (`nz-ffi/src/actions.rs`). */
interface SharePort {
    /** `GET /api/track/<id>/share`: the live link, or `null`. Nothing is minted. */
    suspend fun link(key: String): TrackShareData?

    /** `POST /api/track/<id>/share`: mints the link (or hands back the live one). */
    suspend fun createLink(key: String): TrackShareData

    /**
     * `DELETE /api/track/<id>/share`: every live link of the title stops
     * answering — the SPA's route (`ShareSheet.svelte#revokeLink`), named by
     * the title, not by the link.
     */
    suspend fun revoke(key: String)

    /** `GET /api/share/file/<id>?fmt=` into [path], on the `Bulk` lane. */
    suspend fun downloadFile(key: String, fmt: String?, path: String): Long

    /** `GET /api/share/waveform/<id>`: « Extrait »'s peaks and duration. */
    suspend fun waveform(key: String): ShareWaveformData

    /** `GET /api/share/clip/<id>?start=&end=&fmt=` into [path] (`User` lane for a preview). */
    suspend fun downloadClip(key: String, start: Double, end: Double, fmt: String, path: String, preview: Boolean): Long

    /**
     * `GET /api/podcast/episode/<id>/markers`: the episode's markers, in seconds,
     * ticked along the top of « Extrait » (`ShareSheet.svelte#loadEpisodeMarkers`).
     */
    suspend fun episodeMarkers(episodeId: String): List<Double>
}

class NzSharePort(private val screens: Screens) : SharePort {
    override suspend fun link(key: String): TrackShareData? = screens.trackShare(key)
    override suspend fun createLink(key: String): TrackShareData = screens.createTrackShare(key)
    override suspend fun revoke(key: String) = screens.revokeTrackShare(key)
    override suspend fun downloadFile(key: String, fmt: String?, path: String): Long =
        screens.downloadShareFile(key, fmt, path).toLong()
    override suspend fun waveform(key: String): ShareWaveformData = screens.shareWaveform(key)
    override suspend fun downloadClip(
        key: String,
        start: Double,
        end: Double,
        fmt: String,
        path: String,
        preview: Boolean,
    ): Long = screens.downloadShareClip(key, start, end, fmt, path, preview).toLong()
    override suspend fun episodeMarkers(episodeId: String): List<Double> =
        screens.podcastLoadEpisodeMarkers(episodeId).map { it.positionMs.toDouble() / 1000.0 }
}

/**
 * The share sheet (`ShareSheet.svelte`, PORTED): « Lien » first — a small public
 * page with a player and a rich preview, because an audio file is heavy and often
 * refused by a chat — then « Fichier complet ».
 *
 * - **Lien**: ONE `GET` when the sheet opens, nothing minted; « Partager le
 *   lien » mints it on the first press (one `POST`) and hands the address to the
 *   system's sheet; « Révoquer ce lien » asks first, then one `DELETE`.
 * - **Extrait**: the clip cut on a zoomable waveform ([ClipSelection]), heard
 *   before it is sent ([ClipPreview]) and saved or handed over like the file.
 *   The timeline costs one request, asked only when the tab opens.
 * - **Fichier complet**: the archive as it is (« Original », FLAC, or a
 *   podcast's « MP3 d'origine ») or a transcode (MP3 320, AAC), saved where the
 *   person chooses or handed to another app — through [ShareFileJobs], which the
 *   PROCESS owns (a download outlives the sheet, rule 2).
 *
 * A podcast episode is not a `Track` row: it has no public page, so its sheet
 * opens on « Extrait » (the web's own default for an episode).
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
    /** The preview's own player (never the app's queue). */
    private val preview: ClipPreview = NoClipPreview,
    /** Where this title's playhead is, when it is the one playing (the default clip's centre). */
    private val playhead: () -> Double? = { null },
    /** Pauses the app's player: the preview and the music never sound together. */
    private val pauseMain: () -> Unit = {},
    /** How often the preview's position is read while it plays. */
    private val previewTickMs: Long = 50,
) {
    enum class Mode { Link, Clip, Full }

    /** « Extrait »'s state: the timeline, the selection, the preview. */
    data class Clip(
        val peaks: List<Float>? = null,
        val waveLoading: Boolean = false,
        val waveError: Boolean = false,
        val selection: ClipSelection,
        /** The preview's playhead (seconds), what « Début » / « Fin » snap to. */
        val cursor: Double? = null,
        val previewing: Boolean = false,
        /** The clip is being cut for the preview. */
        val previewLoading: Boolean = false,
        val format: Format,
        /** A podcast episode's markers (seconds): ticks along the top of the timeline. */
        val markers: List<Double> = emptyList(),
    )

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
        val clip: Clip,
        val closed: Boolean = false,
    )

    val podcast: Boolean = row.source == "podcast"

    /** `ShareSheet.svelte`'s `.fmt` of the whole file: no MP3 320 of an MP3. */
    val formats: List<Format> = if (podcast) {
        listOf(Format(null, "MP3 d'origine"), Format("m4a", "AAC"))
    } else {
        listOf(Format(null, "Original"), Format("mp3", "MP3 320"), Format("m4a", "AAC"))
    }

    /** `ShareSheet.svelte`'s clip formats. */
    val clipFormats: List<Format> = listOf(Format("mp3", "MP3 320"), Format("m4a", "AAC"), Format("flac", "FLAC"))

    private val _state = run {
        // When this title is the one playing, its playhead is the clip's centre
        // and what « Début » / « Fin » snap to (the web reads the player's time).
        val at = runCatching(playhead).getOrNull()?.takeIf { it.isFinite() && it >= 0 }
        MutableStateFlow(
            State(
                mode = if (podcast) Mode.Clip else Mode.Link,
                podcast = podcast,
                linkLoading = !podcast,
                format = formats.first(),
                clip = Clip(
                    selection = ClipSelection.initial(row.durationS.toDouble(), at),
                    cursor = at,
                    format = clipFormats.first(),
                ),
            ),
        )
    }
    val state: StateFlow<State> = _state.asStateFlow()

    /** The file job running for THIS title, if any (the footer says « Préparation… »). */
    val fileJob: StateFlow<ShareFileJobs.Running?> get() = files.state

    private var linkJob: Job? = null
    private var waveJob: Job? = null
    private var previewJob: Job? = null
    private var waveAsked = false

    /** The range the preview file holds, so a second play costs nothing. */
    private var previewed: Pair<Double, Double>? = null

    init {
        if (podcast) {
            loadWave()
            loadMarkers()
        } else {
            loadLink()
        }
    }

    /**
     * One read when an episode's sheet opens, the web's. Markers are a nicety: a
     * failure leaves the timeline as it is, without a word (`markers.js`).
     */
    private fun loadMarkers() {
        scope.launch {
            val marks = try {
                withContext(io) { port.episodeMarkers(row.id) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@launch
            }
            _state.update { it.copy(clip = it.clip.copy(markers = marks.filter { m -> m.isFinite() && m >= 0 })) }
        }
    }

    fun setMode(mode: Mode) {
        if (mode == Mode.Link && podcast) return
        if (mode != Mode.Clip) stopPreview()
        _state.update { it.copy(mode = mode, confirmRevoke = false) }
        if (mode == Mode.Clip) loadWave()
    }

    fun setFormat(format: Format) {
        if (format in formats) _state.update { it.copy(format = format) }
    }

    fun close() {
        linkJob?.cancel()
        waveJob?.cancel()
        stopPreview()
        runCatching { preview.release() }
        _state.update { it.copy(closed = true) }
    }

    // -- the clip ---------------------------------------------------------------

    /** « Réessayer » after a failed timeline: one more request (audit MOBILEKT09-05). */
    fun retryWave() {
        if (_state.value.clip.waveLoading) return
        waveAsked = false
        loadWave()
    }

    /** The timeline: one request, the first time « Extrait » opens (`loadWave`). */
    private fun loadWave() {
        if (waveAsked) return
        waveAsked = true
        _state.update { it.copy(clip = it.clip.copy(waveLoading = true, waveError = false)) }
        waveJob = scope.launch {
            try {
                val wave = withContext(io) { port.waveform(row.id) }
                _state.update { state ->
                    val known = wave.duration.takeIf { it > 0 } ?: state.clip.selection.duration
                    val before = state.clip.selection
                    // The server's duration is the file's: the selection follows it.
                    val selection = if (known != before.duration) {
                        before.copy(duration = known).withEnd(before.end).withStart(before.start)
                    } else {
                        before
                    }
                    state.copy(clip = state.clip.copy(peaks = wave.peaks, waveLoading = false, selection = selection))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(clip = it.clip.copy(waveLoading = false, waveError = true)) }
            }
        }
    }

    /** A drag, a pinch, a zoom button: the new selection or view. */
    fun setSelection(selection: ClipSelection) {
        val before = _state.value.clip.selection
        val rangeMoved = selection.start != before.start || selection.end != before.end
        // The preview file holds the OLD range: it stops rather than play a lie.
        if (rangeMoved) stopPreview()
        _state.update { it.copy(clip = it.clip.copy(selection = selection)) }
    }

    /** A tap on the timeline: the preview's playhead moves there. */
    fun setCursor(t: Double) {
        val clip = _state.value.clip
        val at = t.coerceIn(0.0, clip.selection.duration)
        _state.update { it.copy(clip = it.clip.copy(cursor = at)) }
        if (clip.previewing) {
            stopPreview()
            togglePreview()
        }
    }

    /** « Début » / « Fin »: the edge snaps to the preview's playhead (`setEdgeToPlayhead`). */
    fun edgeToCursor(start: Boolean) {
        val clip = _state.value.clip
        val t = clip.cursor ?: return
        setSelection(if (start) clip.selection.withStart(t) else clip.selection.withEnd(t))
    }

    fun setClipFormat(format: Format) {
        if (format in clipFormats) _state.update { it.copy(clip = it.clip.copy(format = format)) }
    }

    /**
     * « Pré-écoute »: the clip itself, cut once by the server (the `User` lane:
     * it is what the person just pressed) and played by the sheet's own player,
     * from the playhead when it sits inside the clip. The app's player pauses
     * first: never two streams at once.
     */
    @Volatile
    private var previewGeneration = 0

    fun togglePreview() {
        val clip = _state.value.clip
        if (clip.previewing || clip.previewLoading) {
            stopPreview()
            return
        }
        val selection = clip.selection
        if (selection.duration <= 0) return
        val range = selection.start to selection.end
        val cursor = clip.cursor
        val from = if (cursor != null && cursor >= selection.start && cursor < selection.end - 0.25) {
            cursor - selection.start
        } else {
            0.0
        }
        runCatching(pauseMain)
        // Loading from the first instant, cached range or not: the guard above is
        // what makes a second tap a STOP rather than a second concurrent play
        // (audit MOBILEKT09-04).
        _state.update { it.copy(clip = it.clip.copy(previewLoading = true)) }
        // A stop can land before `previewJob` is even assigned (a dispatcher that
        // runs the launch in place): the generation tells it apart from the job.
        val generation = ++previewGeneration
        previewJob = scope.launch {
            try {
                val path = withContext(io) { files.previewFile() }
                if (previewed != range) {
                    withContext(io) { port.downloadClip(row.id, range.first, range.second, "mp3", path, true) }
                    previewed = range
                }
                val started = try {
                    withContext(io) { preview.play(path, from) }
                } catch (e: CancellationException) {
                    // `play` blocks (prepare, then start) and the player it creates is
                    // only reachable AFTER it returns: a stop or a close that came
                    // meanwhile paused nothing. The clip is playing now — stop it.
                    runCatching { preview.pause() }
                    if (_state.value.closed) runCatching { preview.release() }
                    throw e
                }
                if (generation != previewGeneration) {
                    // Stopped while `play` was still opening: the clip it started is
                    // playing, and nobody else can reach it — pause it here.
                    runCatching { preview.pause() }
                    if (_state.value.closed) runCatching { preview.release() }
                    return@launch
                }
                if (!started) {
                    _state.update { it.copy(clip = it.clip.copy(previewLoading = false)) }
                    toast("La pré-écoute n'a pas pu démarrer.")
                    return@launch
                }
                _state.update { it.copy(clip = it.clip.copy(previewLoading = false, previewing = true)) }
                while (true) {
                    kotlinx.coroutines.delay(previewTickMs)
                    val at = preview.position() ?: break
                    _state.update { it.copy(clip = it.clip.copy(cursor = range.first + at)) }
                }
                // The clip played to its end.
                _state.update { it.copy(clip = it.clip.copy(previewing = false, cursor = range.second)) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                previewed = null
                _state.update { it.copy(clip = it.clip.copy(previewLoading = false, previewing = false)) }
                toast("Pré-écoute impossible : ${fileFailure(e)}")
            }
        }
    }

    private fun stopPreview() {
        previewGeneration++
        previewJob?.cancel()
        previewJob = null
        runCatching { preview.pause() }
        if (_state.value.clip.previewing || _state.value.clip.previewLoading) {
            _state.update { it.copy(clip = it.clip.copy(previewing = false, previewLoading = false)) }
        }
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
        if (now.link == null || now.linkBusy) return
        _state.update { it.copy(linkBusy = true) }
        scope.launch {
            try {
                withContext(io) { port.revoke(row.id) }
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

    /** The name a saved or sent file takes (`ShareSheet.svelte#fallbackName`, the server's clip tag). */
    fun fileName(): String {
        val state = _state.value
        return if (state.mode == Mode.Clip) {
            val selection = state.clip.selection
            shareFileName(row, state.clip.format.fmt, tag = "${clipLabel(selection.start)}-${clipLabel(selection.end)}")
        } else {
            shareFileName(row, state.format.fmt)
        }
    }

    /** « Télécharger », once the person chose where: the process's job saves it there. */
    fun save(destination: String) {
        files.save(row.id, fileName(), destination, fetcher())
    }

    /** « Partager »: the file, fetched, then handed to another app. */
    fun send() {
        files.send(row.id, fileName(), "Partager « ${row.title} »", fetcher())
    }

    /** What the job fetches: the clip as selected NOW, or the whole file. */
    private fun fetcher(): suspend (String) -> Long {
        val state = _state.value
        val id = row.id
        return if (state.mode == Mode.Clip) {
            val selection = state.clip.selection
            val fmt = state.clip.format.fmt ?: "mp3"
            val start = selection.start
            val end = selection.end
            ({ path -> port.downloadClip(id, start, end, fmt, path, false) })
        } else {
            val fmt = state.format.fmt
            ({ path -> port.downloadFile(id, fmt, path) })
        }
    }

    private fun fileFailure(e: Throwable): String = shareFailure(e)
        ?: (e as? java.io.IOException)?.message?.takeIf { it.isNotBlank() }
        ?: causeText(e)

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
internal fun shareFileName(row: TrackRow, fmt: String?, tag: String? = null): String {
    val base = (if (row.artists.isNotBlank()) row.artists + " - " else "") + row.title.ifBlank { "audio" }
    val ext = fmt ?: if (row.source == "podcast") "mp3" else "flac"
    val clean = base.map { c -> if (c.code < 32 || c in "\\/:*?\"<>|") '_' else c }.joinToString("").trim()
    val named = clean.take(MAX_FILE_NAME).trim().ifEmpty { "audio" }
    return (if (tag != null) "$named ($tag)" else named) + "." + ext
}

/** The MIME type of a shared file, from its extension. */
internal fun shareMime(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
    "flac" -> "audio/flac"
    "mp3" -> "audio/mpeg"
    "m4a" -> "audio/mp4"
    else -> "application/octet-stream"
}

private const val MAX_FILE_NAME = 120
