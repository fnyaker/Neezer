package fr.neezer.mobile.feature.library

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import fr.neezer.mobile.designsystem.CoverImage
import fr.neezer.mobile.designsystem.Icon
import fr.neezer.mobile.designsystem.ListWindow
import fr.neezer.mobile.designsystem.NzButton
import fr.neezer.mobile.designsystem.NzButtonKind
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzItemSpecs
import fr.neezer.mobile.designsystem.NzMinTouchTarget
import fr.neezer.mobile.designsystem.NzPaneEnter
import fr.neezer.mobile.designsystem.NzRowTitle
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.NzSwap
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.designsystem.itemKey
import fr.neezer.mobile.designsystem.nzCount
import fr.neezer.mobile.designsystem.nzDangerInk
import fr.neezer.mobile.designsystem.nzDuration
import fr.neezer.mobile.designsystem.nzIsPlaying
import fr.neezer.mobile.designsystem.nzPaneEnter
import uniffi.nz_ffi.ReplaceCandidate
import uniffi.nz_ffi.TrackRow

/** What « Indisponibles » does with its rows (`UnavailableList.svelte`). */
class DeadActions(
    val toggle: (String) -> Unit = {},
    val toggleAll: () -> Unit = {},
    val delete: () -> Unit = {},
    val cancel: () -> Unit = {},
    val replace: (TrackRow) -> Unit = {},
    val more: (TrackRow) -> Unit = {},
    /** A row reached the screen on a wide window: ask its stand-ins once. */
    val showSuggestions: (String) -> Unit = {},
    /** « Réessayer » of a row whose stand-ins could not be asked. */
    val retrySuggestions: (String) -> Unit = {},
    /** An inline stand-in's « Remplacer ». */
    val pick: (TrackRow, ReplaceCandidate) -> Unit = { _, _ -> },
    /** A title somewhere may have been replaced or deleted: look at the rows again. */
    val settled: () -> Unit = {},
)

/**
 * `UnavailableList.svelte`'s `DESKTOP` query, `(min-width: 1000px) and
 * (hover: hover) and (pointer: fine)`: the inline stand-ins are a desktop's —
 * a 1 000 dp window with a mouse (a tablet on a keyboard dock, ChromeOS, a
 * desktop mode). A phone shows none and asks none, exactly like the web's.
 */
internal const val DEAD_WIDE_DP = 1000

@Composable
private fun rememberDeadWide(): Boolean {
    val width = LocalConfiguration.current.screenWidthDp
    return remember(width) { width >= DEAD_WIDE_DP && hasFinePointer() }
}

/** A real (not virtual) mouse or touchpad is attached: `pointer: fine`. */
private fun hasFinePointer(): Boolean = runCatching {
    android.view.InputDevice.getDeviceIds().any { id ->
        android.view.InputDevice.getDevice(id)?.let { device ->
            !device.isVirtual && device.supportsSource(android.view.InputDevice.SOURCE_MOUSE)
        } == true
    }
}.getOrDefault(false)

/**
 * « Indisponibles » as the web's phone draws it (`UnavailableList.svelte`): a
 * bar with the select-all box and the count, then « Supprimer » (armed by a first
 * tap: « Confirmer : supprimer N titres ») and, while it runs, « Suppression…
 * done / total » over a bar; each row its box, sleeve, title with the dead mark,
 * « artiste · durée · dans {playlists} » and « Remplacer ».
 *
 * A row's TAP ticks it (the web's row has no tap; on a phone the row is the
 * box's natural target), a long press opens its menu.
 */
@OptIn(ExperimentalFoundationApi::class)
internal fun LazyListScope.deadRows(
    window: ListWindow,
    state: LibraryModel.State,
    actions: DeadActions,
    pane: NzPaneEnter?,
    specs: NzItemSpecs,
) {
    val enter = if (pane == null) Modifier else Modifier.nzPaneEnter(pane)
    item(key = "dead-bar", contentType = "dead-bar") {
        DeadBar(
            total = window.len - state.deadDropped.size,
            selected = state.deadSelected.size,
            confirming = state.deadConfirming,
            progress = state.deadProgress,
            stalled = state.deadStalled,
            actions = actions,
            modifier = enter,
        )
    }
    items(window.len, key = { index -> window.itemKey(index) }) { index ->
        val row = window.rowAt(index)
        if (row == null) {
            SkeletonRow(modifier = enter)
        } else if (row.key !in state.deadDropped) {
            // A dropped row (replaced inline, `drop`) draws nothing until the
            // list is read again at the end of its job.
            DeadRow(
                row = row,
                place = state.unavailablePlaces.getOrNull(row.position.toInt())
                    ?: state.unavailablePlaces.getOrNull(index).orEmpty(),
                checked = row.key in state.deadSelected,
                busy = state.deadProgress != null || row.key in state.deadReplacing,
                suggestions = state.deadSuggestions[row.key],
                pending = when {
                    row.key in state.deadReplacing -> "Remplacement…"
                    state.deadProgress != null && row.key in state.deadSelected -> "Suppression…"
                    else -> null
                },
                actions = actions,
                modifier = enter.animateItem(specs.fadeIn, specs.placement, specs.fadeOut),
            )
        }
    }
}

/** `.box`: an 18 dp mark in a 48 dp target; the accent when on (or partly on). */
@Composable
private fun DeadBox(state: ToggleableState, label: String, enabled: Boolean, onClick: () -> Unit) {
    val colors = Sillon.colors
    val on = state != ToggleableState.Off
    Box(
        Modifier
            .size(NzMinTouchTarget)
            .clip(RoundedCornerShape(10.dp))
            .combinedClickable(enabled = enabled, role = Role.Checkbox, onClick = onClick)
            .semantics {
                contentDescription = label
                toggleableState = state
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .size(18.dp)
                .clip(RoundedCornerShape(5.dp))
                .background(if (on) colors.ac else androidx.compose.ui.graphics.Color.Transparent)
                .border(1.5.dp, if (on) colors.ac else colors.dim, RoundedCornerShape(5.dp)),
            contentAlignment = Alignment.Center,
        ) {
            when (state) {
                ToggleableState.On -> Icon(NzGlyph.Check, size = 14.dp, tint = colors.onac)
                ToggleableState.Indeterminate -> Icon(NzGlyph.Minus, size = 14.dp, tint = colors.onac)
                ToggleableState.Off -> Unit
            }
        }
    }
}

@Composable
private fun DeadBar(
    total: Int,
    selected: Int,
    confirming: Boolean,
    progress: Pair<Int, Int>?,
    stalled: Boolean,
    actions: DeadActions,
    modifier: Modifier = Modifier,
) {
    val colors = Sillon.colors
    val all = total > 0 && selected >= total
    // `.bar.sel`: the accent wash once something is ticked.
    val wash = if (selected > 0) colors.ac.copy(alpha = 0.10f) else androidx.compose.ui.graphics.Color.Transparent
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .padding(horizontal = NzSpacing.xs)
            .clip(RoundedCornerShape(12.dp))
            .background(wash)
            .padding(horizontal = NzSpacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        DeadBox(
            state = when {
                all -> ToggleableState.On
                selected > 0 -> ToggleableState.Indeterminate
                else -> ToggleableState.Off
            },
            label = if (all) "Tout désélectionner" else "Tout sélectionner",
            enabled = progress == null,
            onClick = actions.toggleAll,
        )
        when {
            progress != null -> {
                Text(
                    if (stalled) {
                        "Connexion perdue, nouvelle tentative…"
                    } else {
                        "Suppression… ${progress.first} / ${progress.second}"
                    },
                    style = Sillon.type.label,
                    color = colors.tx,
                    maxLines = 1,
                )
                val fraction by animateFloatAsState(
                    targetValue = if (progress.second > 0) progress.first.toFloat() / progress.second else 0f,
                    animationSpec = Sillon.motion.displace(),
                    label = "dead-progress",
                )
                Box(
                    Modifier
                        .weight(1f)
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .background(colors.s2),
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .graphicsLayer {
                                scaleX = fraction
                                transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0f, 0.5f)
                            }
                            .background(colors.ac),
                    )
                }
            }
            selected > 0 -> {
                // Armed, the red button names the count: the line beside it
                // would only repeat it (and at 360 dp it does not fit).
                if (confirming) {
                    Box(Modifier.weight(1f))
                } else {
                    Text(
                        nzCount(selected, "sélectionné"),
                        style = Sillon.type.label,
                        color = colors.tx,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
                if (confirming) {
                    NzButton(text = "Annuler", onClick = actions.cancel, kind = NzButtonKind.Ghost)
                }
                DeleteButton(
                    text = if (confirming) "Supprimer ${nzCount(selected, "titre")}" else "Supprimer",
                    armed = confirming,
                    onClick = actions.delete,
                )
            }
            else -> Text(
                nzCount(total, "titre"),
                style = Sillon.type.label,
                color = colors.dim,
                maxLines = 1,
            )
        }
    }
}

/**
 * `.danger` / `.danger.armed`: the red hairline, then the red surface once the
 * first tap armed it — the second tap is the one that deletes.
 */
@Composable
private fun DeleteButton(text: String, armed: Boolean, onClick: () -> Unit) {
    val red = nzDangerInk()
    val colors = Sillon.colors
    // A 40 dp pill in a 48 dp target, so it sits inside the bar's wash.
    Box(
        Modifier
            .heightIn(min = NzMinTouchTarget)
            .combinedClickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier
                .heightIn(min = 40.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(if (armed) red else androidx.compose.ui.graphics.Color.Transparent)
                .border(1.dp, red, RoundedCornerShape(999.dp))
                .padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs),
        ) {
            Icon(NzGlyph.Trash, size = 16.dp, tint = if (armed) colors.bg else red)
            Text(
                text,
                style = Sillon.type.label,
                color = if (armed) colors.bg else red,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DeadRow(
    row: TrackRow,
    place: String,
    checked: Boolean,
    busy: Boolean,
    suggestions: DeadSuggestions?,
    pending: String?,
    actions: DeadActions,
    modifier: Modifier = Modifier,
) {
    val colors = Sillon.colors
    val wide = rememberDeadWide()
    val offered = wide && !suggestions?.candidates.isNullOrEmpty()
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .background(if (checked) colors.ac.copy(alpha = 0.08f) else androidx.compose.ui.graphics.Color.Transparent)
            .combinedClickable(
                enabled = !busy,
                role = Role.Checkbox,
                onClick = { actions.toggle(row.key) },
                onLongClick = { actions.more(row) },
                onLongClickLabel = "Plus d'actions pour ${row.title}",
            )
            .semantics {
                role = Role.Checkbox
                stateDescription = if (checked) "Sélectionné" else "Non sélectionné"
            }
            .padding(horizontal = NzSpacing.s, vertical = NzSpacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        DeadBox(
            state = if (checked) ToggleableState.On else ToggleableState.Off,
            label = "Sélectionner « ${row.title} »",
            enabled = !busy,
            onClick = { actions.toggle(row.key) },
        )
        CoverImage(url = row.cover, sizeDp = 44.dp, seed = row.id)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            NzRowTitle(row = row, playing = nzIsPlaying(row.key))
            // `.a`: « artiste · durée · dans {playlists} ».
            val sub = buildList {
                if (row.artists.isNotBlank()) add(row.artists)
                if (row.durationS > 0u) add(nzDuration(row.durationS.toInt()))
                if (place.isNotBlank()) add("dans $place")
            }.joinToString(" · ")
            Text(
                sub,
                style = Sillon.type.rowSub,
                color = colors.dim,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (wide) {
            LaunchedEffect(row.key) { actions.showSuggestions(row.key) }
            DeadSuggestionsStrip(row, suggestions, pending, actions)
        }
        ReplacePill(enabled = !busy, offered = offered, onClick = { actions.replace(row) })
    }
}

/**
 * `.sugs`: the row's safest stand-ins, inline (`UnavailableList.svelte`, the
 * desktop's « one click » swap). The phase is swapped in place (`NzSwap`: the
 * new one fades in, nothing moves): a still block while asked, the chips, or
 * the cause with « Réessayer ».
 */
@Composable
private fun DeadSuggestionsStrip(
    row: TrackRow,
    suggestions: DeadSuggestions?,
    pending: String?,
    actions: DeadActions,
) {
    val colors = Sillon.colors
    val candidates = suggestions?.candidates
    val phase = when {
        pending != null -> pending
        suggestions == null || (candidates == null && !suggestions.failed) -> "loading"
        suggestions.failed -> "failed"
        candidates.isNullOrEmpty() -> "none"
        else -> "ready"
    }
    NzSwap(targetState = phase, label = "dead-suggestions", modifier = Modifier.widthIn(max = 540.dp)) { shown ->
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs),
        ) {
            when (shown) {
                "loading" -> Box(
                    Modifier
                        .width(220.dp)
                        .height(44.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(colors.s2.copy(alpha = 0.6f)),
                )
                "ready" -> candidates.orEmpty().forEach { candidate ->
                    SuggestionChip(candidate = candidate, onClick = { actions.pick(row, candidate) })
                }
                "failed" -> {
                    Text("Suggestions indisponibles", style = Sillon.type.rowSub, color = colors.dim, maxLines = 1)
                    NzButton(
                        text = "Réessayer",
                        kind = NzButtonKind.Ghost,
                        onClick = { actions.retrySuggestions(row.key) },
                    )
                }
                "none" -> Text("Pas de correspondance sûre", style = Sillon.type.rowSub, color = colors.dim, maxLines = 1)
                else -> Text(shown.toString(), style = Sillon.type.rowSub, color = colors.dim, maxLines = 1)
            }
        }
    }
}

/**
 * `.sug`: one stand-in — its album (or title), « artiste · durée », and the
 * accent « Remplacer ». The web's audition button is not here: an audio path
 * is the player's (the sheet's own rule, `ReplaceSheet.kt`).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SuggestionChip(candidate: ReplaceCandidate, onClick: () -> Unit) {
    val colors = Sillon.colors
    Row(
        Modifier
            .widthIn(min = 200.dp, max = 260.dp)
            .heightIn(min = NzMinTouchTarget)
            .clip(RoundedCornerShape(12.dp))
            .background(colors.s2)
            .combinedClickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = "Remplacer par « ${candidate.title} »" }
            .padding(start = 12.dp, end = 10.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                when {
                    candidate.source != "deezer" && candidate.source != "local" ->
                        Icon(
                            glyph = if (candidate.source == "youtube") NzGlyph.Youtube else NzGlyph.Music,
                            size = 11.dp,
                            tint = colors.dim,
                            contentDescription = candidate.source,
                        )
                    candidate.local ->
                        Icon(NzGlyph.CloudOff, size = 11.dp, tint = colors.dim, contentDescription = "Fichier local")
                }
                Text(
                    candidate.album.ifBlank { candidate.title },
                    style = Sillon.type.label,
                    color = colors.tx,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            val sub = buildList {
                if (candidate.artists.isNotBlank()) add(candidate.artists)
                if (candidate.durationS > 0u) add(nzDuration(candidate.durationS.toInt()))
            }.joinToString(" · ")
            Text(sub, style = Sillon.type.rowSub, color = colors.dim, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Icon(NzGlyph.Check, size = 14.dp, tint = colors.acText)
        Text("Remplacer", style = Sillon.type.label, color = colors.acText, maxLines = 1, softWrap = false)
    }
}

/**
 * `.more`: the web's compact pill (8 × 14 px padding, 0.85 rem, on the card
 * surface) — a full button eats a third of a 360 dp row and cuts the title.
 * The pill is 36 dp tall, its target 48.
 */
@Composable
private fun ReplacePill(enabled: Boolean, offered: Boolean = false, onClick: () -> Unit) {
    val colors = Sillon.colors
    Box(
        Modifier
            .heightIn(min = NzMinTouchTarget)
            .combinedClickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier
                .height(36.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(colors.s2)
                .padding(horizontal = 12.dp)
                .graphicsLayer { alpha = if (enabled) 1f else 0.4f },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            // `.more`: « Autres choix » once the safest stand-ins are inline.
            if (offered) {
                Text("Autres choix", style = Sillon.type.label, color = colors.tx, maxLines = 1, softWrap = false)
            } else {
                Icon(NzGlyph.Refresh, size = 16.dp, tint = colors.tx)
                Text("Remplacer", style = Sillon.type.label, color = colors.tx, maxLines = 1, softWrap = false)
            }
        }
    }
}
