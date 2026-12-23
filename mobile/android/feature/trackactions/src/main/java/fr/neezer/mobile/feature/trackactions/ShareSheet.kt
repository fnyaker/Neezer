package fr.neezer.mobile.feature.trackactions

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import fr.neezer.mobile.designsystem.CoverImage
import fr.neezer.mobile.designsystem.Icon
import fr.neezer.mobile.designsystem.NzButton
import fr.neezer.mobile.designsystem.NzButtonKind
import fr.neezer.mobile.designsystem.NzChip
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzIconButton
import fr.neezer.mobile.designsystem.NzMinTouchTarget
import fr.neezer.mobile.designsystem.NzRadius
import fr.neezer.mobile.designsystem.NzSheet
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.designsystem.nzDangerInk
import fr.neezer.mobile.designsystem.nzDuration

/** The label a device test waits for (the web's dialog name). */
const val SHARE_MARKER = "Partager"

/** What the sheet's controls do. */
class ShareSheetActions(
    val setMode: (ShareSheetModel.Mode) -> Unit = {},
    val setFormat: (ShareSheetModel.Format) -> Unit = {},
    val copy: () -> Unit = {},
    val shareLink: () -> Unit = {},
    val askRevoke: () -> Unit = {},
    val cancelRevoke: () -> Unit = {},
    val revoke: () -> Unit = {},
    val download: () -> Unit = {},
    val send: () -> Unit = {},
    val dismiss: () -> Unit = {},
    val setClipFormat: (ShareSheetModel.Format) -> Unit = {},
    val setSelection: (ClipSelection) -> Unit = {},
    val setCursor: (Double) -> Unit = {},
    val edgeToCursor: (Boolean) -> Unit = {},
    val togglePreview: () -> Unit = {},
)

/**
 * `ShareSheet.svelte`, drawn: the title, the tabs (« Lien », « Extrait »,
 * « Fichier complet »), the pane, and the footer's two buttons. [preparing] is the
 * process's file job for this title (the footer's « Préparation… »).
 */
@Composable
fun ShareSheet(
    model: ShareSheetModel,
    state: ShareSheetModel.State,
    preparing: Boolean,
    actions: ShareSheetActions,
    modifier: Modifier = Modifier,
) {
    val row = model.row
    val colors = Sillon.colors
    NzSheet(
        visible = !state.closed,
        onDismiss = actions.dismiss,
        modifier = modifier,
        backdrop = { CoverImage(url = row.cover, sizeDp = 640.dp, seed = row.id, art = null) },
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 560.dp)
                .fillMaxWidth()
                .align(Alignment.CenterHorizontally)
                .semantics { contentDescription = SHARE_MARKER },
            verticalArrangement = Arrangement.spacedBy(NzSpacing.m),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CoverImage(url = row.cover, sizeDp = 46.dp, seed = row.id)
                Column(modifier = Modifier.weight(1f).padding(start = NzSpacing.m)) {
                    Text(
                        row.title,
                        style = Sillon.type.rowTitle,
                        color = colors.tx,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (row.artists.isNotBlank()) {
                        Text(
                            row.artists,
                            style = Sillon.type.rowSub,
                            color = colors.dim,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                NzIconButton(glyph = NzGlyph.Close, contentDescription = "Fermer", onClick = actions.dismiss)
            }

            BoxWithConstraints(Modifier.fillMaxWidth()) {
                // Three tabs with their glyphs need ~370 dp: a phone shows the words.
                val wide = maxWidth >= 400.dp
                Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.m)) {
                    ShareModes(podcast = state.podcast, mode = state.mode, glyphs = wide, onSelect = actions.setMode)
                    when (state.mode) {
                        ShareSheetModel.Mode.Link -> LinkPane(state, actions)
                        ShareSheetModel.Mode.Clip -> ClipPane(model, state.clip, actions, wide)
                        ShareSheetModel.Mode.Full -> FullPane(model, state, actions, wide)
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(NzSpacing.s, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                when (state.mode) {
                    ShareSheetModel.Mode.Link -> {
                        val idle = !state.linkBusy && !state.linkLoading
                        if (state.link != null) {
                            NzButton(
                                text = "Copier",
                                onClick = actions.copy,
                                kind = NzButtonKind.Ghost,
                                glyph = NzGlyph.Copy,
                                enabled = idle,
                            )
                        }
                        if (state.linkBusy && !state.confirmRevoke) {
                            Preparing()
                        } else {
                            NzButton(
                                text = "Partager le lien",
                                onClick = actions.shareLink,
                                glyph = NzGlyph.Share,
                                enabled = idle,
                            )
                        }
                    }
                    ShareSheetModel.Mode.Clip, ShareSheetModel.Mode.Full -> {
                        NzButton(
                            text = "Télécharger",
                            onClick = actions.download,
                            kind = NzButtonKind.Ghost,
                            glyph = NzGlyph.Download,
                            enabled = !preparing,
                        )
                        if (preparing) {
                            Preparing()
                        } else {
                            NzButton(text = "Partager", onClick = actions.send, glyph = NzGlyph.Share)
                        }
                    }
                }
            }
        }
    }
}

/** The web's `.modes`: content-sized pills (with a glyph where they fit), in one well. */
@Composable
private fun ShareModes(
    podcast: Boolean,
    mode: ShareSheetModel.Mode,
    glyphs: Boolean,
    onSelect: (ShareSheetModel.Mode) -> Unit,
) {
    val colors = Sillon.colors
    Row(
        modifier = Modifier
            .background(colors.s2, RoundedCornerShape(NzRadius.pill))
            .padding(NzSpacing.xxs),
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.xxs),
    ) {
        if (!podcast) {
            ModeTab("Lien", NzGlyph.Link.takeIf { glyphs }, mode == ShareSheetModel.Mode.Link) {
                onSelect(ShareSheetModel.Mode.Link)
            }
        }
        ModeTab("Extrait", NzGlyph.Scissors.takeIf { glyphs }, mode == ShareSheetModel.Mode.Clip) {
            onSelect(ShareSheetModel.Mode.Clip)
        }
        ModeTab("Fichier complet", NzGlyph.Music.takeIf { glyphs }, mode == ShareSheetModel.Mode.Full) {
            onSelect(ShareSheetModel.Mode.Full)
        }
    }
}

@Composable
private fun ModeTab(label: String, glyph: NzGlyph?, on: Boolean, onClick: () -> Unit) {
    val colors = Sillon.colors
    val ink = if (on) colors.onac else colors.dim
    Row(
        modifier = Modifier
            .sizeIn(minHeight = 40.dp)
            .background(if (on) colors.ac else Color.Transparent, RoundedCornerShape(NzRadius.pill))
            .clickable(role = Role.Tab, onClick = onClick)
            .semantics { selected = on }
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        if (glyph != null) Icon(glyph = glyph, size = 15.dp, tint = ink)
        Text(label, style = Sillon.type.label, color = ink, maxLines = 1)
    }
}

@Composable
private fun LinkPane(state: ShareSheetModel.State, actions: ShareSheetActions) {
    val colors = Sillon.colors
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        val link = state.link
        when {
            state.linkLoading -> Row(
                modifier = Modifier.heightIn(min = NzMinTouchTarget),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
            ) {
                Spinner()
                Text("Lecture du lien…", style = Sillon.type.bodySmall, color = colors.dim)
            }
            link != null -> {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = NzMinTouchTarget)
                        .background(colors.s2, RoundedCornerShape(NzRadius.chip))
                        .border(1.dp, colors.ln, RoundedCornerShape(NzRadius.chip))
                        .padding(horizontal = NzSpacing.m),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
                ) {
                    Icon(glyph = NzGlyph.Link, size = 17.dp, tint = colors.dim)
                    Text(
                        link.url,
                        style = Sillon.type.mono,
                        color = colors.tx,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f).semantics { contentDescription = "Lien de partage" },
                    )
                }
                // Each half keeps its words together: a line breaks at the « · »,
                // never inside « Dernière écoute le 01/12/2026 » (seen at 360 dp).
                Text(
                    "${link.expiry.unbroken()} · ${link.listened.unbroken()}",
                    style = Sillon.type.bodySmall,
                    color = colors.dim,
                )
                if (state.confirmRevoke) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
                    ) {
                        Text(
                            "Révoquer ce lien ?",
                            style = Sillon.type.bodySmall,
                            color = colors.dim,
                            modifier = Modifier.weight(1f),
                        )
                        NzButton(
                            text = "Annuler",
                            onClick = actions.cancelRevoke,
                            kind = NzButtonKind.Ghost,
                            enabled = !state.linkBusy,
                        )
                        NzButton(
                            text = "Révoquer",
                            onClick = actions.revoke,
                            kind = NzButtonKind.Danger,
                            enabled = !state.linkBusy,
                        )
                    }
                } else {
                    NzButton(
                        text = "Révoquer ce lien",
                        onClick = actions.askRevoke,
                        kind = NzButtonKind.Ghost,
                        glyph = NzGlyph.Trash,
                        enabled = !state.linkBusy,
                        // A ghost's glyph lines up with the text above it; its
                        // 48 dp target keeps its padding.
                        modifier = Modifier.offset(x = -NzSpacing.l),
                    )
                }
            }
            else -> Text(
                "Ce titre n'a pas encore de lien public.",
                style = Sillon.type.bodySmall,
                color = colors.dim,
                modifier = Modifier.padding(vertical = NzSpacing.s),
            )
        }
        state.linkError?.let {
            Text(
                it,
                style = Sillon.type.bodySmall,
                color = nzDangerInk(),
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FullPane(
    model: ShareSheetModel,
    state: ShareSheetModel.State,
    actions: ShareSheetActions,
    wide: Boolean,
) {
    val colors = Sillon.colors
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        // The web's « Fichier complet » draws the timeline too, and previews the
        // whole title from the playhead.
        WaveCard(clip = state.clip, actions = actions, wide = wide, inClip = false)
        val what = if (state.podcast) "Épisode complet" else "Titre complet"
        val length = model.row.durationS.toInt()
        Text(
            if (length > 0) "$what · ${nzDuration(length)}" else what,
            style = Sillon.type.bodySmall,
            color = colors.dim,
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs),
            verticalArrangement = Arrangement.spacedBy(NzSpacing.xs),
            modifier = Modifier.semantics { contentDescription = "Format" },
        ) {
            model.formats.forEach { format ->
                NzChip(
                    text = format.label,
                    onClick = { actions.setFormat(format) },
                    selected = format == state.format,
                    onSheet = true,
                )
            }
        }
    }
}

@Composable
private fun Preparing() {
    val colors = Sillon.colors
    Row(
        modifier = Modifier
            .sizeIn(minHeight = NzMinTouchTarget)
            .background(colors.s2, RoundedCornerShape(NzRadius.pill))
            .padding(horizontal = NzSpacing.l)
            .semantics { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        Spinner()
        Text("Préparation…", style = Sillon.type.label, color = colors.dim, maxLines = 1)
    }
}

@Composable
private fun Spinner() {
    val colors = Sillon.colors
    if (Sillon.motion.moves) {
        CircularProgressIndicator(
            modifier = Modifier.size(16.dp),
            color = colors.acText,
            trackColor = colors.s2,
            strokeWidth = 2.dp,
        )
    } else {
        // Eco / reduced motion: the ring holds still (a status, not a movement).
        CircularProgressIndicator(
            progress = { 0.3f },
            modifier = Modifier.size(16.dp),
            color = colors.acText,
            trackColor = colors.s2,
            strokeWidth = 2.dp,
        )
    }
}

/** Spaces that do not break: a phrase that wraps as one piece. */
private fun String.unbroken(): String = replace(' ', '\u00A0')
