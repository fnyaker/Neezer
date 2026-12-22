package fr.neezer.mobile.feature.podcasts

import android.content.ActivityNotFoundException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import fr.neezer.mobile.bridge.NzBridge
import fr.neezer.mobile.bridge.NzErrors
import fr.neezer.mobile.designsystem.LoadFailed
import fr.neezer.mobile.designsystem.NzButton
import fr.neezer.mobile.designsystem.NzButtonKind
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzIconButton
import fr.neezer.mobile.designsystem.NzSheet
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.NzToasts
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.feature.playlist.ArchiveExports
import fr.neezer.mobile.feature.playlist.ArchiveJob
import fr.neezer.mobile.feature.playlist.ArchiveProgress
import fr.neezer.mobile.feature.playlist.ChoiceRow
import fr.neezer.mobile.feature.playlist.ExportTarget
import fr.neezer.mobile.feature.playlist.ZIP_MIME
import fr.neezer.mobile.feature.playlist.archiveFileName
import fr.neezer.mobile.feature.trackactions.LastChoices
import fr.neezer.mobile.feature.trackactions.NoLastChoices
import fr.neezer.mobile.feature.trackactions.SharedLastChoices
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.nz_ffi.Screens
import uniffi.nz_ffi.TranscriptSeasonsData

/**
 * « Exporter les transcriptions » — `TranscriptExportSheet.svelte`: a season
 * (or the whole show) and a text format, then ONE ZIP saved where the person
 * chooses. The seasons are read once on open (the server derives them from the
 * titles), never retried in a storm; the ZIP goes through the process's one
 * [fr.neezer.mobile.feature.playlist.ArchiveExporter] (the `Bulk` lane, its
 * progress, « Annuler », the toast with its cause).
 */
interface TranscriptExportService {
    suspend fun seasons(showId: String): TranscriptSeasonsData

    /** The ZIP of [season] (`all` or a season's key) in [fmt], written at [path]. */
    suspend fun export(showId: String, season: String, fmt: String, path: String): ULong
}

class NzTranscriptExportService(private val screens: Screens) : TranscriptExportService {
    override suspend fun seasons(showId: String): TranscriptSeasonsData = screens.podcastTranscriptSeasons(showId)

    override suspend fun export(showId: String, season: String, fmt: String, path: String): ULong =
        screens.podcastExportTranscripts(showId, season, fmt, path)
}

/** The text formats (`TranscriptExportSheet.svelte`'s `FORMATS`), id → label, extension. */
val TRANSCRIPT_FORMATS: List<Triple<String, String, String>> = listOf(
    Triple("txt", "Texte", "txt"),
    Triple("srt", "Sous-titres (SubRip)", "srt"),
    Triple("vtt", "WebVTT", "vtt"),
    Triple("md", "Markdown", "md"),
)

/** The `all` season: the whole show. */
const val WHOLE_SHOW = "all"

/** What the sheet holds. */
data class TranscriptExportUi(
    val showId: String,
    val title: String,
    val loading: Boolean = true,
    val failure: String? = null,
    val seasons: TranscriptSeasonsData? = null,
    val season: String = WHOLE_SHOW,
    val fmt: String = "txt",
) {
    /** The ready transcripts of [key] (`readyFor`). */
    fun ready(key: String): Int {
        val data = seasons ?: return 0
        if (key == WHOLE_SHOW) return data.transcribed.toInt()
        return data.seasons.firstOrNull { it.key == key }?.transcribed?.toInt() ?: 0
    }

    /** « Télécharger le ZIP » is pressable (`canDownload`). */
    val canDownload: Boolean get() = !loading && failure == null && ready(season) > 0

    /** The chosen season's name, for the file: « Intégrale » as the server names it. */
    val seasonLabel: String
        get() = if (season == WHOLE_SHOW) {
            "Intégrale"
        } else {
            seasons?.seasons?.firstOrNull { it.key == season }?.label ?: season
        }
}

class TranscriptExportModel(
    private val service: TranscriptExportService,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val choices: LastChoices = NoLastChoices,
) {
    private val _state = MutableStateFlow<TranscriptExportUi?>(null)

    /** The open sheet, or `null`. */
    val state: StateFlow<TranscriptExportUi?> = _state.asStateFlow()

    fun open(showId: String, title: String) {
        val kept = choices.read(LastChoices.EXPORT_TRANSCRIPT)?.takeIf { id -> TRANSCRIPT_FORMATS.any { it.first == id } }
        _state.value = TranscriptExportUi(showId = showId, title = title, fmt = kept ?: "txt")
        load()
    }

    fun close() {
        _state.value = null
    }

    /** « Réessayer » after a failed read: one request, on the person's tap. */
    fun retry() = load()

    fun chooseSeason(key: String) = _state.update { ui ->
        if (ui == null || ui.ready(key) == 0) ui else ui.copy(season = key)
    }

    fun chooseFormat(fmt: String) {
        choices.keep(LastChoices.EXPORT_TRANSCRIPT, fmt)
        _state.update { it?.copy(fmt = fmt) }
    }

    private fun load() {
        val showId = _state.value?.showId ?: return
        _state.update { it?.copy(loading = true, failure = null) }
        scope.launch {
            val answer = try {
                Result.success(withContext(io) { service.seasons(showId) })
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Result.failure(e)
            }
            _state.update { ui ->
                if (ui == null || ui.showId != showId) return@update ui
                answer.fold(
                    onSuccess = { data ->
                        val loaded = ui.copy(loading = false, seasons = data)
                        // A season with nothing ready cannot stay chosen: the whole
                        // show if it has a text, else the first season that has one.
                        if (loaded.ready(loaded.season) > 0) {
                            loaded
                        } else {
                            val first = data.seasons.firstOrNull { it.transcribed > 0u }?.key
                            loaded.copy(season = if (data.transcribed > 0u || first == null) WHOLE_SHOW else first)
                        }
                    },
                    onFailure = { e -> ui.copy(loading = false, failure = NzErrors.text(e)) },
                )
            }
        }
    }
}

/** What the sheet's buttons do. */
data class TranscriptExportActions(
    val close: () -> Unit = {},
    val retry: () -> Unit = {},
    val chooseSeason: (String) -> Unit = {},
    val chooseFormat: (String) -> Unit = {},
    val download: () -> Unit = {},
    val cancel: () -> Unit = {},
)

/** The ZIP of a show's transcripts as the exporter's job names it. */
fun transcriptTarget(ui: TranscriptExportUi): ExportTarget =
    ExportTarget(kind = "transcripts", id = ui.showId, title = "${ui.title} — ${ui.seasonLabel}")

@Composable
fun TranscriptExportSheet(ui: TranscriptExportUi, actions: TranscriptExportActions, archive: ArchiveJob? = null) {
    val colors = Sillon.colors
    NzSheet(visible = true, onDismiss = actions.close) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Exporter les transcriptions", style = Sillon.type.titleSmall, color = colors.tx)
                Text(
                    ui.title.ifBlank { "Cette émission" },
                    style = Sillon.type.bodySmall,
                    color = colors.dim,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            NzIconButton(glyph = NzGlyph.Close, contentDescription = "Fermer", onClick = actions.close)
        }
        val data = ui.seasons
        when {
            ui.loading -> Text("Chargement des saisons…", style = Sillon.type.bodySmall, color = colors.dim)
            ui.failure != null -> LoadFailed(cause = ui.failure, onRetry = actions.retry)
            data == null || data.episodes == 0u -> Text(
                "Cette émission n'a pas encore d'épisode.",
                style = Sillon.type.bodySmall,
                color = colors.dim,
            )
            else -> Column(
                modifier = Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(NzSpacing.s),
            ) {
                val running = archive?.takeIf { it.target.kind == "transcripts" && it.target.id == ui.showId }
                Text("Épisodes", style = Sillon.type.labelSmall, color = colors.dim)
                ChoiceRow(
                    label = "Toute l'émission",
                    detail = "${data.transcribed}/${data.episodes} transcrits",
                    selected = ui.season == WHOLE_SHOW,
                    enabled = running == null && data.transcribed > 0u,
                    onClick = { actions.chooseSeason(WHOLE_SHOW) },
                )
                data.seasons.forEach { season ->
                    ChoiceRow(
                        label = season.label,
                        detail = "${season.transcribed}/${season.episodes} transcrits",
                        selected = ui.season == season.key,
                        enabled = running == null && season.transcribed > 0u,
                        onClick = { actions.chooseSeason(season.key) },
                    )
                }
                Spacer(Modifier.heightIn(min = NzSpacing.xxs))
                Text("Format", style = Sillon.type.labelSmall, color = colors.dim)
                TRANSCRIPT_FORMATS.forEach { (id, label, ext) ->
                    ChoiceRow(
                        label = label,
                        detail = ".$ext",
                        selected = ui.fmt == id,
                        enabled = running == null,
                        onClick = { actions.chooseFormat(id) },
                    )
                }
            }
        }
        val running = archive?.takeIf { it.target.kind == "transcripts" && it.target.id == ui.showId }
        if (running != null) {
            ArchiveProgress(running, actions.cancel)
        } else {
            Row(
                horizontalArrangement = Arrangement.spacedBy(NzSpacing.s, Alignment.End),
                modifier = Modifier.fillMaxWidth(),
            ) {
                NzButton(text = "Annuler", onClick = actions.close, kind = NzButtonKind.Ghost)
                NzButton(
                    text = "Télécharger le ZIP",
                    onClick = actions.download,
                    glyph = NzGlyph.Download,
                    // Another ZIP running (a list's audio) waits: one Bulk export at a time.
                    enabled = ui.canDownload && archive == null,
                )
            }
        }
    }
}

/** A page's « Exporter les transcriptions »: [open], then [Sheet] composed after the page. */
class TranscriptExport internal constructor(
    val open: (showId: String, title: String) -> Unit,
    private val sheet: @Composable () -> Unit,
) {
    @Composable
    fun Sheet() = sheet()
}

/**
 * The show page's [TranscriptExport], or `null` when the core is missing. The
 * picker is registered here, outside the sheet: its answer survives the sheet
 * being closed while it is open.
 */
@Composable
fun rememberTranscriptExport(): TranscriptExport? {
    val core = NzBridge.core
    val screens = remember(core) { core?.screens() }
    val service = remember(screens) { screens?.let(::NzTranscriptExportService) } ?: return null
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val model = remember(service, scope) {
        TranscriptExportModel(service, scope, choices = SharedLastChoices(context))
    }
    val exporter = remember(context) { ArchiveExports.get(context) }
    val job by exporter.state.collectAsState()
    val currentService by rememberUpdatedState(service)
    // showId, title, season, fmt — saved, so a recreated activity still knows
    // what the picker it launched was for.
    val pending = rememberSaveable { mutableStateOf<List<String>?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(ZIP_MIME)) { uri ->
        val asked = pending.value
        pending.value = null
        if (uri == null || asked == null || asked.size != 4) return@rememberLauncherForActivityResult
        val (showId, title, season, fmt) = asked
        val port = currentService
        exporter.start(ExportTarget(kind = "transcripts", id = showId, title = title), "$season:$fmt", uri.toString()) { path ->
            port.export(showId, season, fmt, path)
        }
    }
    val actions = remember(model, launcher, exporter) {
        TranscriptExportActions(
            close = model::close,
            retry = model::retry,
            chooseSeason = model::chooseSeason,
            chooseFormat = model::chooseFormat,
            download = download@{
                val ui = model.state.value ?: return@download
                if (!ui.canDownload || exporter.state.value != null) return@download
                val target = transcriptTarget(ui)
                pending.value = listOf(ui.showId, target.title, ui.season, ui.fmt)
                try {
                    launcher.launch(archiveFileName(target.title))
                } catch (e: ActivityNotFoundException) {
                    pending.value = null
                    NzToasts.show("Aucune application ne peut enregistrer le fichier sur cet appareil.")
                }
            },
            cancel = exporter::cancel,
        )
    }
    return TranscriptExport(
        open = { showId, title -> model.open(showId, title) },
        sheet = {
            val ui by model.state.collectAsState()
            ui?.let { TranscriptExportSheet(it, actions, job) }
        },
    )
}
