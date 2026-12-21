package fr.neezer.mobile.feature.podcasts

import android.content.ActivityNotFoundException
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import fr.neezer.mobile.bridge.NzBridge
import fr.neezer.mobile.bridge.NzErrors
import fr.neezer.mobile.designsystem.NzButton
import fr.neezer.mobile.designsystem.NzButtonKind
import fr.neezer.mobile.designsystem.NzDur
import fr.neezer.mobile.designsystem.NzEase
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzMinTouchTarget
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzRadius
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.NzToasts
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.feature.playlist.ArchiveDestination
import fr.neezer.mobile.feature.playlist.ArchiveScratch
import fr.neezer.mobile.feature.playlist.ContentArchiveDestination
import fr.neezer.mobile.feature.playlist.FileArchiveScratch
import fr.neezer.mobile.feature.playlist.archiveFileName
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.nz_ffi.Screens

/**
 * « Exporter » in one episode's Transcription — `TranscriptPanel.svelte`'s
 * export menu: four formats, then ONE request
 * (`GET /api/podcast/episode/<id>/transcript/export?format=`, the core's `User`
 * lane: the person just tapped it and it is a few dozen kB of text), saved
 * where the person chooses through the Storage Access Framework.
 *
 * Not the show's [fr.neezer.mobile.feature.playlist.ArchiveExporter]: that one
 * runs ONE `Bulk` ZIP at a time, so a playlist's audio ZIP would hold this
 * small file for as long as it runs (rule 1a), and its copy speaks of a ZIP.
 * It shares that exporter's two ports ([ArchiveScratch], [ArchiveDestination])
 * and their file rules: the core writes an app-private file
 * (`filesDir/transcript-exports`, never `cacheDir`), which is copied into the
 * document and then deleted, `.part` included, whatever the outcome.
 */
interface EpisodeTranscriptExportService {
    /** The episode's transcript rendered in [fmt], written at [path]. */
    suspend fun export(episodeId: String, fmt: String, path: String): ULong
}

class NzEpisodeTranscriptExportService(private val screens: Screens) : EpisodeTranscriptExportService {
    override suspend fun export(episodeId: String, fmt: String, path: String): ULong =
        screens.podcastExportEpisodeTranscript(episodeId, fmt, path)
}

/** One choice of the menu: the server's format id and the web's label. */
data class EpisodeTranscriptFormat(val id: String, val label: String)

/** `TranscriptPanel.svelte`'s `EXPORT_FORMATS`, in its order and its words. */
val EPISODE_TRANSCRIPT_FORMATS: List<EpisodeTranscriptFormat> = listOf(
    EpisodeTranscriptFormat("txt", "Texte (.txt)"),
    EpisodeTranscriptFormat("srt", "Sous-titres (.srt)"),
    EpisodeTranscriptFormat("vtt", "WebVTT (.vtt)"),
    EpisodeTranscriptFormat("md", "Markdown (.md)"),
)

/**
 * The type the picker is asked for, whatever the format. A provider keeps the
 * suggested name only when the type maps back to its extension, else it
 * APPENDS the type's own (`FileUtils.splitFileName`: `text/plain` turned
 * `x.srt` into `x.srt.txt`, and `text/vtt` or `text/markdown` are not known
 * to every device's `MimeTypeMap`). `application/octet-stream` has no
 * extension of its own, so `<titre>.vtt` stays `<titre>.vtt` everywhere.
 */
const val TRANSCRIPT_FILE_MIME = "application/octet-stream"

/**
 * `<titre de l'épisode>.<fmt>`, without the characters a provider refuses
 * ([archiveFileName]'s own cleaning: the same 120-character cap, the same
 * fallback when nothing is left).
 */
fun episodeTranscriptFileName(title: String, fmt: String): String =
    archiveFileName(title).removeSuffix(".zip") + "." + fmt

/** The web's refusal toast: `Export impossible : <cause>.` */
fun episodeTranscriptRefusal(cause: String): String {
    val clean = cause.trim().trimEnd('.', ' ').ifBlank { "refusé par le serveur" }
    return "Export impossible : $clean."
}

/** What is being exported right now. */
data class EpisodeTranscriptJob(val episodeId: String, val fmt: String, val fileName: String)

/**
 * One episode's transcript export at a time, on its own scope (never the
 * panel's): closing the panel while the file is written does not lose it.
 */
class EpisodeTranscriptExporter(
    private val scratch: ArchiveScratch,
    private val destination: ArchiveDestination,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val toast: (String) -> Unit = { text -> NzToasts.show(text) },
) {
    private val _state = MutableStateFlow<EpisodeTranscriptJob?>(null)

    /** The running export, or `null`. */
    val state: StateFlow<EpisodeTranscriptJob?> = _state.asStateFlow()

    /**
     * Exports [episodeId] in [fmt] into the document [to] (the SAF `Uri` as a
     * string). Refused (`false`) while another one is written.
     */
    fun start(
        service: EpisodeTranscriptExportService,
        episodeId: String,
        fmt: String,
        fileName: String,
        to: String,
    ): Boolean {
        val pending = EpisodeTranscriptJob(episodeId = episodeId, fmt = fmt, fileName = fileName)
        if (!_state.compareAndSet(null, pending)) return false
        scope.launch { run(service, pending, to) }
        return true
    }

    private suspend fun run(service: EpisodeTranscriptExportService, pending: EpisodeTranscriptJob, to: String) {
        var path: String? = null
        try {
            val scratchPath = withContext(io) {
                scratch.clear()
                scratch.newFile()
            }
            path = scratchPath
            withContext(io) { service.export(pending.episodeId, pending.fmt, scratchPath) }
            withContext(io) { destination.copy(scratchPath, to) {} }
            val name = withContext(io) { runCatching { destination.name(to) }.getOrNull() }
                ?.takeIf { it.isNotBlank() } ?: pending.fileName
            toast("$name enregistré")
        } catch (e: CancellationException) {
            withContext(NonCancellable + io) { runCatching { destination.discard(to) } }
            throw e
        } catch (e: Exception) {
            // The picker created an EMPTY document: a refusal (409, offline)
            // must not leave it behind under the episode's name.
            withContext(NonCancellable + io) { runCatching { destination.discard(to) } }
            toast(episodeTranscriptRefusal(NzErrors.text(e)))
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
}

/** The ONE episode-transcript exporter of the process. */
object EpisodeTranscriptExports {
    @Volatile
    private var shared: EpisodeTranscriptExporter? = null

    fun get(context: Context): EpisodeTranscriptExporter = shared ?: synchronized(this) {
        shared ?: run {
            val app = context.applicationContext
            EpisodeTranscriptExporter(
                scratch = FileArchiveScratch(File(app.filesDir, "transcript-exports")),
                destination = ContentArchiveDestination(app.contentResolver),
                scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            ).also { shared = it }
        }
    }
}

/** What the Transcription segment's « Exporter » needs. */
class EpisodeTranscriptExport internal constructor(
    /** An export is being written: the control waits. */
    val busy: Boolean,
    /** The person chose [fmt] for [episodeId] titled [title]: the picker, then the request. */
    val export: (episodeId: String, title: String, fmt: String) -> Unit,
)

/**
 * The episode panel's [EpisodeTranscriptExport], or `null` when the core is
 * missing (no control is drawn). The picker is registered here, at the
 * panel's root: its answer is delivered even if the menu closed meanwhile.
 */
@Composable
fun rememberEpisodeTranscriptExport(): EpisodeTranscriptExport? {
    val core = NzBridge.core
    val screens = remember(core) { core?.screens() }
    val service = remember(screens) { screens?.let(::NzEpisodeTranscriptExportService) } ?: return null
    val context = LocalContext.current
    val exporter = remember(context) { EpisodeTranscriptExports.get(context) }
    val job by exporter.state.collectAsState()
    val currentService by rememberUpdatedState(service)
    // episodeId, fmt, fileName — saved, so a recreated activity still knows
    // what the picker it launched was for.
    val pending = rememberSaveable { mutableStateOf<List<String>?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(TRANSCRIPT_FILE_MIME)) { uri ->
        val asked = pending.value
        pending.value = null
        if (uri == null || asked == null || asked.size != 3) return@rememberLauncherForActivityResult
        val (episodeId, fmt, fileName) = asked
        exporter.start(currentService, episodeId, fmt, fileName, uri.toString())
    }
    val export: (String, String, String) -> Unit = remember(exporter, launcher) {
        export@{ episodeId: String, title: String, fmt: String ->
            if (EPISODE_TRANSCRIPT_FORMATS.none { it.id == fmt }) return@export
            if (exporter.state.value != null) return@export
            val fileName = episodeTranscriptFileName(title, fmt)
            pending.value = listOf(episodeId, fmt, fileName)
            try {
                launcher.launch(fileName)
            } catch (e: ActivityNotFoundException) {
                pending.value = null
                NzToasts.show("Aucune application ne peut enregistrer le fichier sur cet appareil.")
            }
        }
    }
    return EpisodeTranscriptExport(busy = job != null, export = export)
}

/**
 * The Transcription segment's « Exporter » (`TranscriptPanel.svelte`: a ghost
 * button with the download glyph, at the end of the header, only while the
 * transcript is `ready`), and the menu of the four formats hanging under it.
 * Choosing one closes the menu and opens the picker; nothing else is asked.
 */
@Composable
internal fun EpisodeTranscriptExportControl(
    episodeId: String,
    title: String,
    export: EpisodeTranscriptExport,
    modifier: Modifier = Modifier,
) {
    var open by remember(episodeId) { mutableStateOf(false) }
    Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        Box {
            NzButton(
                text = "Exporter",
                onClick = { open = !open },
                kind = NzButtonKind.Ghost,
                glyph = NzGlyph.Download,
                enabled = !export.busy,
            )
            TranscriptExportMenu(expanded = open, onDismiss = { open = false }) {
                EPISODE_TRANSCRIPT_FORMATS.forEach { format ->
                    TranscriptExportMenuRow(label = format.label) {
                        open = false
                        export.export(episodeId, title, format.id)
                    }
                }
            }
        }
    }
}

/**
 * The menu's surface — the player's popup lists (`PlayerMenus.kt#NzPopupList`,
 * `motion.js#pop`), under the button instead of over it: 200 ms in on the
 * enter curve from 0.96 at its top-end corner, 140 ms out on the exit curve,
 * the fade only under reduced motion, nothing at eco. Dismissed by a tap
 * anywhere else or by Back (the web's Escape).
 */
@Composable
private fun TranscriptExportMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    content: @Composable () -> Unit,
) {
    val presence = remember { MutableTransitionState(false) }
    presence.targetState = expanded
    if (!presence.currentState && !presence.targetState) return
    val colors = Sillon.colors
    val motion = Sillon.motion
    val origin = TransformOrigin(1f, 0f)
    val enter: EnterTransition = if (motion.level == NzMotionLevel.Off) {
        EnterTransition.None
    } else {
        fadeIn(motion.tween(NzDur.Base, NzEase.Enter)) +
            scaleIn(motion.tween(NzDur.Base, NzEase.Enter), initialScale = motion.scalePop, transformOrigin = origin)
    }
    val exit: ExitTransition = if (motion.level == NzMotionLevel.Off) {
        ExitTransition.None
    } else {
        fadeOut(motion.tween(NzDur.Fast, NzEase.Exit)) +
            scaleOut(motion.tween(NzDur.Fast, NzEase.Exit), targetScale = motion.scalePop, transformOrigin = origin)
    }
    val below = with(LocalDensity.current) { (NzMinTouchTarget + NzSpacing.xxs).roundToPx() }
    Popup(
        alignment = Alignment.TopEnd,
        offset = IntOffset(0, below),
        onDismissRequest = onDismiss,
        properties = PopupProperties(focusable = true),
    ) {
        AnimatedVisibility(visibleState = presence, enter = enter, exit = exit) {
            Column(
                Modifier
                    .widthIn(min = MENU_WIDTH, max = MENU_WIDTH)
                    .clip(RoundedCornerShape(NzRadius.card))
                    .background(colors.s2)
                    .padding(vertical = NzSpacing.s),
            ) {
                content()
            }
        }
    }
}

/** One format of the menu (`.menu button`): its label, the whole row a target. */
@Composable
private fun TranscriptExportMenuRow(label: String, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = NzMinTouchTarget)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = NzSpacing.m, vertical = NzSpacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = Sillon.type.body,
            color = Sillon.colors.tx,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private val MENU_WIDTH = 220.dp
