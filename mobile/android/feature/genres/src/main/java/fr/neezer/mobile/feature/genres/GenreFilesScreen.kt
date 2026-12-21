package fr.neezer.mobile.feature.genres

import android.content.ActivityNotFoundException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import fr.neezer.mobile.designsystem.Icon
import fr.neezer.mobile.designsystem.NzAppear
import fr.neezer.mobile.designsystem.NzButton
import fr.neezer.mobile.designsystem.NzButtonKind
import fr.neezer.mobile.designsystem.NzCard
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzIconButton
import fr.neezer.mobile.designsystem.NzRadius
import fr.neezer.mobile.designsystem.NzSheet
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.NzSwitch
import fr.neezer.mobile.designsystem.NzToasts
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.designsystem.nzDangerInk

/**
 * The three system pickers the studio opens, and the files they hand over.
 * A capture has none: every action is then a no-op.
 */
class GenreFileActions(
    /** « Exporter » : `CreateDocument("application/json")`, `modele-genres-<date>.nsgenre.json`. */
    val export: () -> Unit = {},
    /** « Importer un fichier » : `OpenDocument` (JSON). */
    val pickShare: () -> Unit = {},
    /** « Importer le modèle .onnx » / « Remplacer » : `OpenDocument`. */
    val pickExtractor: () -> Unit = {},
    val files: GenreFiles = NoGenreFiles,
)

/**
 * The real pickers (SAF): « Exporter » asks where to write
 * `modele-genres-<date>.nsgenre.json` (the page's own `a.download`), the two
 * « Importer » open a document. A device with no picker says so instead of a
 * button that does nothing.
 */
@Composable
fun rememberGenreFileActions(model: GenresModel): GenreFileActions {
    val context = LocalContext.current
    val files = remember(context) { ContentGenreFiles(context.applicationContext) }
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) model.exportShare(files, uri.toString())
    }
    val sharePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) model.pickShare(files, uri.toString())
    }
    val extractorPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) model.uploadExtractor(files, uri.toString())
    }
    return remember(files, exporter, sharePicker, extractorPicker) {
        GenreFileActions(
            export = {
                try {
                    exporter.launch(GenreFilesCopy.exportName())
                } catch (_: ActivityNotFoundException) {
                    NzToasts.show(GenreFilesCopy.NO_SAVER)
                }
            },
            pickShare = {
                try {
                    sharePicker.launch(arrayOf("application/json", "text/plain", "application/octet-stream"))
                } catch (_: ActivityNotFoundException) {
                    NzToasts.show(GenreFilesCopy.NO_PICKER)
                }
            },
            pickExtractor = {
                try {
                    extractorPicker.launch(arrayOf("*/*"))
                } catch (_: ActivityNotFoundException) {
                    NzToasts.show(GenreFilesCopy.NO_PICKER)
                }
            },
            files = files,
        )
    }
}

/** No files at all: what a capture (or a missing core) gets. */
object NoGenreFiles : GenreFiles {
    override fun name(ref: String): String? = null
    override fun stage(ref: String, kind: String, maxBytes: Long): StagedFile =
        throw java.io.IOException("aucun fichier")
    override fun exportPath(): String = throw java.io.IOException("aucun fichier")
    override fun deliver(path: String, ref: String) = Unit
    override fun discard(path: String) = Unit
    override fun discardDocument(ref: String) = Unit
}

@Composable
private fun CardTitle(glyph: NzGlyph, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs)) {
        Icon(glyph, size = 18.dp, tint = Sillon.colors.tx)
        Text(text, style = Sillon.type.label, color = Sillon.colors.tx)
    }
}

@Composable
private fun Bar(fraction: Double) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(4.dp)
            .clip(RoundedCornerShape(NzRadius.pill))
            .background(Sillon.colors.s2),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(fraction.coerceIn(0.0, 1.0).toFloat())
                .height(4.dp)
                .background(Sillon.colors.ac),
        )
    }
}

// --- the extractor (`GenreExtractor.svelte`) ------------------------------------

/**
 * The extractor card, as `GenreExtractor.svelte` lays it out: what is missing
 * on the server, the model in place (its file, its size, where it comes from)
 * with « Vérifier », « Remplacer » and the bin, or « Aucun extracteur
 * installé » with « Importer le modèle .onnx » and the file to fetch.
 */
@Composable
internal fun ExtractorCard(model: GenresModel, state: GenresModel.State, actions: GenreFileActions) {
    val extractor = state.studio.data?.extractor ?: return
    val colors = Sillon.colors
    val bad = nzDangerInk()
    NzCard(modifier = Modifier.fillMaxWidth().testTag("genre-extractor")) {
        Column(Modifier.padding(NzSpacing.m), verticalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
            CardTitle(NzGlyph.Activity, GenresCopy.EXTRACTOR)
            if (!extractor.runtime) {
                Notice(GenreFilesCopy.EXTRACTOR_NO_RUNTIME, bad)
            }
            extractor.sessionError?.let { Notice(GenreFilesCopy.extractorBroken(it), bad) }
            val file = extractor.model
            if (file != null) {
                Text(file, style = Sillon.type.body, color = colors.tx, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                    text = GenreFilesCopy.bytes(extractor.modelSize.toLong()) + " · " +
                        if (extractor.modelSource == "config") GenreFilesCopy.EXTRACTOR_FROM_CONFIG else GenreFilesCopy.EXTRACTOR_FROM_UPLOAD,
                    style = Sillon.type.labelSmall,
                    color = colors.dim,
                )
                val testing = state.extractorTest?.running == true
                Row(horizontalArrangement = Arrangement.spacedBy(NzSpacing.s), verticalAlignment = Alignment.CenterVertically) {
                    if (extractor.runtime) {
                        NzButton(
                            text = if (testing) GenreFilesCopy.EXTRACTOR_CHECKING else GenreFilesCopy.EXTRACTOR_CHECK,
                            onClick = { model.testExtractor() },
                            kind = NzButtonKind.Secondary,
                            glyph = if (testing) NzGlyph.Refresh else NzGlyph.Check,
                            enabled = !testing,
                        )
                    }
                    if (extractor.uploadable) {
                        NzButton(
                            text = if (state.extractorUploading) GenreFilesCopy.EXTRACTOR_SENDING else GenreFilesCopy.EXTRACTOR_REPLACE,
                            onClick = actions.pickExtractor,
                            kind = NzButtonKind.Secondary,
                            glyph = NzGlyph.Upload,
                            enabled = !state.extractorUploading,
                        )
                    }
                    if (extractor.modelSource != "config") {
                        NzIconButton(
                            glyph = NzGlyph.Trash,
                            contentDescription = GenreFilesCopy.EXTRACTOR_REMOVE,
                            onClick = { model.askRemoveExtractor() },
                            enabled = !state.extractorRemoving,
                            tint = bad,
                        )
                    }
                }
                val test = state.extractorTest
                NzAppear(visible = test != null) {
                    if (test != null) {
                        val verdict = when {
                            test.running -> GenreFilesCopy.EXTRACTOR_CHECKING
                            test.ok == true -> GenresCopy.EXTRACTOR_OK
                            else -> test.error ?: GenresCopy.EXTRACTOR_BROKEN
                        }
                        Text(
                            verdict,
                            style = Sillon.type.labelSmall,
                            color = if (test.ok == false) bad else colors.dim,
                        )
                    }
                }
            } else {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(vertical = NzSpacing.s),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(NzSpacing.s),
                ) {
                    Icon(NzGlyph.Upload, size = 26.dp, tint = colors.dim)
                    Text(GenreFilesCopy.EXTRACTOR_NONE, style = Sillon.type.body, color = colors.dim)
                    if (extractor.uploadable) {
                        NzButton(
                            text = if (state.extractorUploading) GenreFilesCopy.EXTRACTOR_SENDING else GenreFilesCopy.EXTRACTOR_IMPORT,
                            onClick = actions.pickExtractor,
                            kind = NzButtonKind.Primary,
                            glyph = NzGlyph.Upload,
                            enabled = !state.extractorUploading,
                        )
                        extractor.modelUrl?.let { url ->
                            val uri = LocalUriHandler.current
                            NzButton(
                                text = GenreFilesCopy.EXTRACTOR_LINK,
                                onClick = { runCatching { uri.openUri(url) } },
                                kind = NzButtonKind.Ghost,
                            )
                        }
                    } else {
                        Text(GenreFilesCopy.EXTRACTOR_NO_CACHE, style = Sillon.type.labelSmall, color = colors.dim)
                    }
                }
            }
        }
    }
}

@Composable
private fun Notice(text: String, tint: androidx.compose.ui.graphics.Color) {
    Row(horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs), verticalAlignment = Alignment.Top) {
        Icon(NzGlyph.Alert, size = 16.dp, tint = tint)
        Text(text, style = Sillon.type.labelSmall, color = tint)
    }
}

/** `confirmDialog({ title: "Supprimer l'extracteur importé ?", confirm: "Supprimer", danger: true })`. */
@Composable
internal fun ExtractorRemoveSheet(model: GenresModel, state: GenresModel.State) {
    NzSheet(visible = state.extractorConfirm, onDismiss = { model.dismissRemoveExtractor() }) {
        Text(GenreFilesCopy.EXTRACTOR_REMOVE_TITLE, style = Sillon.type.titleSmall, color = Sillon.colors.tx)
        Row(horizontalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
            NzButton(text = GenreFilesCopy.SHARE_CANCEL, onClick = { model.dismissRemoveExtractor() }, kind = NzButtonKind.Secondary)
            NzButton(
                text = GenreFilesCopy.EXTRACTOR_REMOVE,
                onClick = { model.removeExtractor() },
                kind = NzButtonKind.Danger,
                glyph = NzGlyph.Trash,
            )
        }
    }
}

// --- « Exploration automatique » (`GenreLibrary.svelte`) -------------------------

@Composable
internal fun ExplorerCard(model: GenresModel, state: GenresModel.State) {
    val explorer = state.explorer
    NzAppear(visible = explorer != null) {
        if (explorer == null) return@NzAppear
        NzCard(modifier = Modifier.fillMaxWidth().testTag("genre-explorer")) {
            Column(Modifier.padding(NzSpacing.m), verticalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
                CardTitle(NzGlyph.Compass, GenreFilesCopy.EXPLORER_TITLE)
                NzSwitch(
                    checked = explorer.enabled,
                    onCheckedChange = { model.setExplorerEnabled(it) },
                    label = GenreFilesCopy.EXPLORER_ENABLED,
                )
                NzSwitch(
                    checked = explorer.archive,
                    onCheckedChange = { model.setExplorerArchive(it) },
                    enabled = explorer.enabled,
                    label = GenreFilesCopy.EXPLORER_ARCHIVE,
                )
                Text(GenreFilesCopy.explorerFoot(explorer), style = Sillon.type.labelSmall, color = Sillon.colors.dim)
                explorer.lastError?.let {
                    Text(it, style = Sillon.type.labelSmall, color = nzDangerInk())
                }
            }
        }
    }
}

// --- « Partager le modèle » (`Genres.svelte`) ------------------------------------

/**
 * The model as a file: « Exporter » and « Importer un fichier », then the
 * picked file's review — its name, « Utiliser ce modèle » and « Ajouter les
 * étiquettes » with the server's own counts, « Importer » / « Annuler » — and
 * the labels' job with its progress and its outcome.
 */
@Composable
internal fun ShareCard(model: GenresModel, state: GenresModel.State, actions: GenreFileActions) {
    val colors = Sillon.colors
    val bad = nzDangerInk()
    NzCard(modifier = Modifier.fillMaxWidth().testTag("genre-share")) {
        Column(Modifier.padding(NzSpacing.m), verticalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
            CardTitle(NzGlyph.Share, GenreFilesCopy.SHARE_TITLE)
            val preview = state.sharePreview
            if (preview != null) {
                Row(horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs), verticalAlignment = Alignment.CenterVertically) {
                    Icon(NzGlyph.Archive, size = 15.dp, tint = colors.tx)
                    Text(preview.name, style = Sillon.type.label, color = colors.tx, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                val head = preview.head
                ShareOption(
                    checked = state.shareHead,
                    enabled = head?.compatible == true && !state.shareBusy,
                    title = GenreFilesCopy.SHARE_USE_HEAD,
                    line = GenreFilesCopy.headLine(preview, activeModel = state.studio.data?.model != null),
                    refusal = GenreFilesCopy.headRefusal(preview),
                    onChange = { model.setShareHead(it) },
                )
                ShareOption(
                    checked = state.shareTags,
                    enabled = preview.tagsTotal > 0u && !state.shareBusy,
                    title = GenreFilesCopy.SHARE_ADD_TAGS,
                    line = GenreFilesCopy.tagsLine(preview),
                    refusal = null,
                    onChange = { model.setShareTags(it) },
                )
                Row(horizontalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
                    NzButton(
                        text = if (state.shareBusy) GenreFilesCopy.SHARE_IMPORTING else GenreFilesCopy.SHARE_IMPORT,
                        onClick = { model.importShare(actions.files) },
                        kind = NzButtonKind.Primary,
                        glyph = NzGlyph.Upload,
                        enabled = !state.shareBusy && (state.shareHead || state.shareTags),
                    )
                    NzButton(
                        text = GenreFilesCopy.SHARE_CANCEL,
                        onClick = { model.cancelShare(actions.files) },
                        kind = NzButtonKind.Ghost,
                        enabled = !state.shareBusy,
                    )
                }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
                    NzButton(
                        text = GenreFilesCopy.SHARE_EXPORT,
                        onClick = actions.export,
                        kind = NzButtonKind.Ghost,
                        glyph = NzGlyph.Download,
                        enabled = state.canExport,
                    )
                    NzButton(
                        text = GenreFilesCopy.SHARE_PICK,
                        onClick = actions.pickShare,
                        kind = NzButtonKind.Ghost,
                        glyph = NzGlyph.Upload,
                        enabled = !state.shareBusy && state.shareJob?.running != true,
                    )
                }
            }
            val job = state.shareJob
            NzAppear(visible = job != null && (job.running || job.done > 0u)) {
                if (job == null) return@NzAppear
                Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.xs)) {
                    if (job.running) {
                        Bar(if (job.total > 0u) job.done.toDouble() / job.total.toDouble() else 0.0)
                    }
                    Text(GenreFilesCopy.jobLine(job), style = Sillon.type.labelSmall, color = colors.dim)
                    GenreFilesCopy.jobFailed(job)?.let {
                        Text(it.removePrefix(" · "), style = Sillon.type.labelSmall, color = bad)
                    }
                }
            }
        }
    }
}

@Composable
private fun ShareOption(
    checked: Boolean,
    enabled: Boolean,
    title: String,
    line: String,
    refusal: String?,
    onChange: (Boolean) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(NzRadius.field))
            .background(Sillon.colors.s1)
            .padding(NzSpacing.s),
        verticalArrangement = Arrangement.spacedBy(NzSpacing.xs),
    ) {
        NzSwitch(checked = checked, onCheckedChange = onChange, enabled = enabled, label = title)
        Text(line, style = Sillon.type.labelSmall, color = Sillon.colors.dim)
        refusal?.let { Text(it, style = Sillon.type.labelSmall, color = nzDangerInk()) }
    }
}

/** `confirmDialog({ title: "Remplacer le modèle actif ?", message: …, confirm: "Remplacer" })`. */
@Composable
internal fun ShareReplaceSheet(model: GenresModel, state: GenresModel.State, actions: GenreFileActions) {
    NzSheet(visible = state.shareConfirm, onDismiss = { model.dismissShareConfirm() }) {
        Text(GenreFilesCopy.SHARE_REPLACE_TITLE, style = Sillon.type.titleSmall, color = Sillon.colors.tx)
        Text(GenreFilesCopy.SHARE_REPLACE_MESSAGE, style = Sillon.type.bodySmall, color = Sillon.colors.dim)
        Row(horizontalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
            NzButton(text = GenreFilesCopy.SHARE_CANCEL, onClick = { model.dismissShareConfirm() }, kind = NzButtonKind.Secondary)
            NzButton(
                text = GenreFilesCopy.SHARE_REPLACE,
                onClick = { model.confirmShareImport(actions.files) },
                kind = NzButtonKind.Primary,
            )
        }
    }
}
