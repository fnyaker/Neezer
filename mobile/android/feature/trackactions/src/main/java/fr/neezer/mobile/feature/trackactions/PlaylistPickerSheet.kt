package fr.neezer.mobile.feature.trackactions

import fr.neezer.mobile.designsystem.NzArt
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import fr.neezer.mobile.designsystem.CoverImage
import fr.neezer.mobile.designsystem.Icon
import fr.neezer.mobile.designsystem.NzButton
import fr.neezer.mobile.designsystem.NzButtonKind
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzIconButton
import fr.neezer.mobile.designsystem.NzMinTouchTarget
import fr.neezer.mobile.designsystem.NzNameKeyboard
import fr.neezer.mobile.designsystem.NzRadius
import fr.neezer.mobile.designsystem.NzSearchKeyboard
import fr.neezer.mobile.designsystem.NzSheet
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.designsystem.nzCount
import fr.neezer.mobile.designsystem.nzKeyboardActions
import uniffi.nz_ffi.PlaylistChoice

/** The label the device test waits for. */
const val PICKER_MARKER = "Ajouter à une playlist"

/** Rows the sheet mounts at most (the SPA's own `LIST_MAX`): a sheet, not a page. */
private const val LIST_MAX = 200

/**
 * The playlist picker (`PlaylistPicker.svelte`, its "add a title" mode PORTED).
 *
 * * the copy paints first (`cachedMenuPlaylists`), the answer replaces it, and a
 *   dead link keeps it — « Hors ligne · version mémorisée » — instead of an empty
 *   sheet;
 * * **a tick is an action, not a membership**: the box shows what THIS opening
 *   added, and a refusal unticks it (the SPA's own note — a playlist's tracklist
 *   is not on this screen, so nothing is fetched per list);
 * * the filter only appears past six lists, and a list the person may not write
 *   to is never a target;
 * * the create form is one request, and only the server's answer closes it.
 */
@Composable
fun PlaylistPickerSheet(
    state: TrackActionsModel.State,
    onFilter: (String) -> Unit,
    onPick: (PlaylistChoice) -> Unit,
    onCreate: () -> Unit,
    onStartCreating: () -> Unit,
    onCancelCreating: () -> Unit,
    onName: (String) -> Unit,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val picker = state.picker ?: return
    val colors = Sillon.colors
    val queue = picker.queue
    NzSheet(visible = !state.closed, onDismiss = onDismiss, modifier = modifier) {
        Column(
            modifier = Modifier
                .widthIn(max = 560.dp)
                .fillMaxWidth()
                .align(Alignment.CenterHorizontally)
                .semantics { contentDescription = PICKER_MARKER },
            verticalArrangement = Arrangement.spacedBy(NzSpacing.m),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = when {
                            queue != null -> "Enregistrer la file en playlist"
                            picker.creating -> "Nouvelle playlist"
                            else -> PICKER_MARKER
                        },
                        // `PlaylistPicker.svelte`'s h2: display 24/700, -0.02em.
                        style = Sillon.type.title.copy(
                            fontSize = 24.sp,
                            lineHeight = 26.4.sp,
                            fontWeight = FontWeight.W700,
                            letterSpacing = (-0.02).em,
                        ),
                        color = colors.tx,
                    )
                    if (queue == null) {
                        Text(
                            text = state.row.title + if (state.row.artists.isBlank()) "" else " · ${state.row.artists}",
                            style = Sillon.type.bodySmall,
                            color = colors.dim,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                NzIconButton(
                    glyph = NzGlyph.Close,
                    contentDescription = "Fermer",
                    onClick = onDismiss,
                )
            }

            if (queue != null) {
                Text(
                    text = nzCount(queue.size, "titre") + " dans la file",
                    style = Sillon.type.mono,
                    color = colors.dim,
                )
                CreateForm(
                    name = picker.name,
                    suggestion = picker.suggestion,
                    busy = picker.busy || queue.isEmpty(),
                    onName = onName,
                    onCancel = onDismiss,
                    onCreate = onCreate,
                    createLabel = "Créer",
                )
                if (queue.isEmpty()) {
                    Text(text = "La file est vide.", style = Sillon.type.bodySmall, color = colors.dim)
                }
            } else if (picker.creating) {
                CreateForm(
                    name = picker.name,
                    suggestion = picker.suggestion,
                    busy = picker.busy,
                    onName = onName,
                    onCancel = onCancelCreating,
                    onCreate = onCreate,
                )
            } else {
                NewPlaylistButton(onClick = onStartCreating)
                if (picker.filterShown) {
                    SearchField(
                        value = picker.query,
                        placeholder = "Filtrer les playlists…",
                        label = "Filtrer les playlists",
                        onValue = onFilter,
                    )
                }
                Box(modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp)) {
                    val lists = picker.lists
                    when {
                        lists == null && picker.error != null -> StateLine(
                            text = "Impossible de charger tes playlists : ${picker.error}",
                            action = "Réessayer",
                            onAction = onRetry,
                        )
                        lists == null -> StateLine(text = "Chargement des playlists…")
                        picker.shown.isEmpty() && picker.query.isNotBlank() -> StateLine(
                            text = "Aucune playlist ne correspond à « ${picker.query.trim()} ».",
                        )
                        picker.shown.isEmpty() -> StateLine(
                            text = pickerEmptyText(hasAnyList = lists.orEmpty().isNotEmpty()),
                        )
                        else -> Column(
                            // The sheet mounts at most its own ceiling (the SPA's
                            // `LIST_MAX`, 200) and scrolls: a bounded list, so a
                            // plain column IS the window and it wraps its content
                            // (three playlists do not leave an empty tail).
                            modifier = Modifier
                                .fillMaxWidth()
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(NzSpacing.xxs),
                        ) {
                            picker.shown.take(LIST_MAX).forEach { choice ->
                                key(choice.id) {
                                    PlaylistRow(
                                        choice = choice,
                                        added = picker.added.contains(choice.id),
                                        onClick = { onPick(choice) },
                                    )
                                }
                            }
                        }
                    }
                }
                if (picker.stale) {
                    Text(
                        text = "Hors ligne · version mémorisée",
                        style = Sillon.type.labelSmall,
                        color = colors.dim,
                    )
                }
                NzButton(
                    text = "Terminé",
                    kind = NzButtonKind.Primary,
                    onClick = onDismiss,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

/** « Nouvelle playlist »: the web's `.newbtn`, a 52 dp dashed outline (1.5 dp, dim, radius 14). */
@Composable
private fun NewPlaylistButton(onClick: () -> Unit) {
    val colors = Sillon.colors
    val dim = colors.dim
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .clip(RoundedCornerShape(14.dp))
            .drawBehind {
                val stroke = 1.5.dp.toPx()
                val dash = 4.dp.toPx()
                drawRoundRect(
                    color = dim,
                    topLeft = Offset(stroke / 2, stroke / 2),
                    size = Size(size.width - stroke, size.height - stroke),
                    cornerRadius = CornerRadius(14.dp.toPx() - stroke / 2),
                    style = Stroke(width = stroke, pathEffect = PathEffect.dashPathEffect(floatArrayOf(dash, dash))),
                )
            }
            .clickable(role = Role.Button, onClick = onClick),
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(glyph = NzGlyph.Plus, size = 18.dp, tint = colors.tx, contentDescription = null)
        Text(text = "Nouvelle playlist", style = Sillon.type.rowTitle, color = colors.tx)
    }
}

@Composable
private fun PlaylistRow(
    choice: PlaylistChoice,
    added: Boolean,
    onClick: () -> Unit,
) {
    val colors = Sillon.colors
    val count = nzCount(choice.nbTracks, "titre")
    val subtitle = if (!choice.role.isNullOrEmpty() && choice.role != "owner" && !choice.owner.isNullOrEmpty()) {
        "$count · ${choice.owner}"
    } else {
        count
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .sizeIn(minHeight = NzMinTouchTarget + 8.dp)
            .selectable(selected = added, role = Role.Checkbox, onClick = onClick)
            .padding(horizontal = NzSpacing.s, vertical = NzSpacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.m),
    ) {
        CoverImage(url = choice.cover, sizeDp = 40.dp, seed = choice.id, art = NzArt.Playlist)
        Column(modifier = Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
            ) {
                Text(
                    text = choice.title,
                    style = Sillon.type.rowTitle,
                    color = colors.tx,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (choice.recent) {
                    Text(
                        text = "RÉCENTE",
                        style = Sillon.type.labelMono.copy(fontSize = 10.sp, lineHeight = 10.sp),
                        color = colors.dim,
                        modifier = Modifier
                            .border(1.dp, colors.ln, RoundedCornerShape(NzRadius.chip))
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
            }
            Text(text = subtitle, style = Sillon.type.mono, color = colors.dim, maxLines = 1)
        }
        // The web's `.box`: a 2 dp dim outline, filled with the accent once ticked.
        val box = RoundedCornerShape(7.dp)
        Box(
            modifier = Modifier
                .size(24.dp)
                .then(if (added) Modifier.background(colors.ac, box) else Modifier)
                .border(2.dp, if (added) colors.acText else colors.dim, box),
            contentAlignment = Alignment.Center,
        ) {
            if (added) {
                Icon(glyph = NzGlyph.Check, size = 14.dp, tint = colors.onac, contentDescription = null)
            }
        }
    }
}

@Composable
private fun CreateForm(
    name: String,
    suggestion: String,
    busy: Boolean,
    onName: (String) -> Unit,
    onCancel: () -> Unit,
    onCreate: () -> Unit,
    createLabel: String = "Créer et ajouter",
) {
    val colors = Sillon.colors
    Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.m)) {
        // `.label-mono`: the small mono capitals.
        Text(text = "NOM DE LA PLAYLIST", style = Sillon.type.labelMono, color = colors.dim)
        SearchField(
            value = name,
            placeholder = suggestion,
            label = "Nom de la playlist",
            onValue = onName,
            // A name is not a search: no magnifier (`PlaylistPicker.svelte`'s `.nameinput`).
            glyph = false,
            onDone = { if (!busy) onCreate() },
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(NzSpacing.s, Alignment.End),
        ) {
            NzButton(text = "Annuler", kind = NzButtonKind.Ghost, onClick = onCancel)
            NzButton(
                text = createLabel,
                kind = NzButtonKind.Primary,
                onClick = onCreate,
                enabled = !busy,
            )
        }
    }
}

@Composable
private fun SearchField(
    value: String,
    placeholder: String,
    label: String,
    onValue: (String) -> Unit,
    glyph: Boolean = true,
    /** Set for a name: the keyboard's « Terminé » creates, as Enter on the web. */
    onDone: (() -> Unit)? = null,
) {
    val colors = Sillon.colors
    // The web's `.searchbox` / `.nameinput`: a pill on the page's ground, a hairline.
    val pill = RoundedCornerShape(NzRadius.chip)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.bg, pill)
            .border(1.dp, colors.ln, pill)
            .sizeIn(minHeight = NzMinTouchTarget)
            .padding(horizontal = NzSpacing.m, vertical = NzSpacing.s),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        if (glyph) {
            Icon(glyph = NzGlyph.Search, size = 16.dp, tint = colors.dim, contentDescription = null)
        }
        BasicTextField(
            value = value,
            onValueChange = onValue,
            singleLine = true,
            textStyle = Sillon.type.body.copy(color = colors.tx),
            cursorBrush = SolidColor(colors.acText),
            keyboardOptions = if (onDone != null) NzNameKeyboard else NzSearchKeyboard,
            keyboardActions = nzKeyboardActions(onDone),
            modifier = Modifier
                .weight(1f)
                .semantics { contentDescription = label },
            decorationBox = { inner ->
                if (value.isEmpty()) {
                    Text(text = placeholder, style = Sillon.type.body, color = colors.dim)
                }
                inner()
            },
        )
    }
}

@Composable
private fun StateLine(text: String, action: String? = null, onAction: (() -> Unit)? = null) {
    val colors = Sillon.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = NzSpacing.l, horizontal = NzSpacing.s),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        Text(
            text = text,
            style = Sillon.type.bodySmall,
            color = colors.dim,
        )
        if (action != null && onAction != null) {
            NzButton(text = action, kind = NzButtonKind.Ghost, onClick = onAction)
        }
    }
}

/**
 * What an empty picker says: « pour l'instant » when the person has no playlist
 * at all, « que vous pouvez modifier » when they have some but none writable
 * (`PlaylistPicker.svelte` tests ALL the lists, not the writable ones).
 */
internal fun pickerEmptyText(hasAnyList: Boolean): String =
    if (hasAnyList) "Aucune playlist que tu peux modifier." else "Aucune playlist pour l'instant."
