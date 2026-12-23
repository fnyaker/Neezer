package fr.neezer.mobile.feature.audiofx

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import fr.neezer.mobile.designsystem.Icon
import fr.neezer.mobile.designsystem.NzButton
import fr.neezer.mobile.designsystem.NzButtonKind
import fr.neezer.mobile.designsystem.NzDur
import fr.neezer.mobile.designsystem.NzEase
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzIconButton
import fr.neezer.mobile.designsystem.NzNameField
import fr.neezer.mobile.designsystem.NzRadius
import fr.neezer.mobile.designsystem.NzSearchField
import fr.neezer.mobile.designsystem.NzSegmented
import fr.neezer.mobile.designsystem.NzSheetWindow
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.designsystem.nzItems
import java.text.Collator
import java.text.Normalizer
import java.util.Locale
import uniffi.nz_ffi.FxPreset
import uniffi.nz_ffi.FxState

/** Opens under its row, on the sheet's own clock. */
@Composable
private fun FxReveal(open: Boolean, content: @Composable () -> Unit) {
    val motion = Sillon.motion
    AnimatedVisibility(
        visible = open,
        enter = if (motion.moves) expandVertically(motion.tween(NzDur.Fast, NzEase.Enter)) + fadeIn(motion.fast()) else EnterTransition.None,
        exit = if (motion.moves) shrinkVertically(motion.tween(NzDur.Fast, NzEase.Exit)) + fadeOut(motion.fast()) else ExitTransition.None,
    ) { content() }
}

/** One group of the sheet: the favourites, mine, the built-ins. */
internal data class PresetGroup(val title: String, val items: List<FxPreset>)

private val MARKS = Regex("\\p{Mn}+")

private fun fold(text: String): String =
    MARKS.replace(Normalizer.normalize(text, Normalizer.Form.NFD), "").lowercase(Locale.ROOT)

/**
 * The sheet's groups (`eqpresets.js#presetGroups`): inside each, the last chosen
 * first ([used]: id → ms) or by name. A search looks at the words of the name,
 * accents aside; the built-ins never move.
 */
internal fun presetGroups(
    items: List<FxPreset>,
    query: String = "",
    byName: Boolean = false,
    used: Map<String, Long> = emptyMap(),
): List<PresetGroup> {
    val words = fold(query).split(' ').filter(String::isNotBlank)
    val kept = items.filter { preset -> fold(preset.name).let { name -> words.all(name::contains) } }
    val collator = Collator.getInstance(Locale.FRENCH).apply { strength = Collator.PRIMARY }
    val names = Comparator<FxPreset> { a, b -> collator.compare(a.name, b.name) }
    val order = if (byName) names else compareByDescending<FxPreset> { used[it.id] ?: 0L }.then(names)
    val mine = kept.filter { !it.builtin }.sortedWith(order)
    return listOf(
        PresetGroup(FxCopy.FAVOURITES, mine.filter { it.fav }),
        PresetGroup(FxCopy.MINE, mine.filter { !it.fav }),
        PresetGroup(FxCopy.BUILTINS, kept.filter { it.builtin }),
    ).filter { it.items.isNotEmpty() }
}

/** A preset's curve, 0 dB in the middle: one smooth stroke (`eqpresets.js#curvePath`). */
@Composable
internal fun PresetCurve(bands: List<Float>, color: Color, modifier: Modifier = Modifier) {
    val zero = Sillon.colors.ln
    Canvas(modifier.size(width = 56.dp, height = 28.dp)) {
        val edge = 2.dp.toPx()
        val mid = size.height / 2
        drawLine(zero, androidx.compose.ui.geometry.Offset(edge, mid), androidx.compose.ui.geometry.Offset(size.width - edge, mid), 1.dp.toPx())
        val gains = if (bands.size == BANDS) bands else List(BANDS) { 0f }
        val step = (size.width - 2 * edge) / (BANDS - 1)
        fun y(db: Float) = mid - db.coerceIn(-16f, 16f) / 16f * (mid - edge)
        val path = Path().apply {
            moveTo(edge, y(gains[0]))
            // Catmull-Rom: each point's slope is its neighbours'.
            fun slope(i: Int) = (y(gains[minOf(i + 1, BANDS - 1)]) - y(gains[maxOf(i - 1, 0)])) / 6
            for (i in 1 until BANDS) {
                val x = edge + step * i
                cubicTo(
                    x - step * 2 / 3, y(gains[i - 1]) + slope(i - 1),
                    x - step / 3, y(gains[i]) - slope(i),
                    x, y(gains[i]),
                )
            }
        }
        drawPath(path, color, style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round))
    }
}

private const val BANDS = 10

/**
 * Every preset, in its own sheet (`PresetSheet.svelte`): the equaliser's card is
 * as short with fifty of them as with none. A tap is heard at once and the sheet
 * stays, so presets are compared by ear; « Revenir » gives back what played.
 */
@Composable
internal fun PresetSheet(model: AudioFxModel, state: FxState) {
    NzSheetWindow(visible = model.choosing, onDismiss = model::closePresets) {
        PresetSheetBody(model, state)
    }
}

@Composable
internal fun androidx.compose.foundation.layout.ColumnScope.PresetSheetBody(model: AudioFxModel, state: FxState) {
    var query by remember { mutableStateOf("") }
    var open by remember { mutableStateOf<String?>(null) }
    // The order of the moment it opened: a tap must not make the rows jump.
    val used = remember { state.presets.associate { it.id to it.usedMs } }
    val mine = state.presets.count { !it.builtin }
    val groups = presetGroups(state.presets, query, model.sortByName, used)
    Text(FxCopy.PRESETS, style = Sillon.type.titleSmall, color = Sillon.colors.tx)
    if (mine > 7) {
        NzSearchField(query, { query = it }, FxCopy.SEARCH, FxCopy.SEARCH_LABEL, Modifier.fillMaxWidth())
    }
    if (mine > 2) {
        NzSegmented(
            options = listOf(FxCopy.SORT_RECENT, FxCopy.SORT_NAME),
            selectedIndex = if (model.sortByName) 1 else 0,
            onSelect = { model.sortByName = it == 1 },
            modifier = Modifier.fillMaxWidth(),
        )
    }
    val list = rememberLazyListState()
    LaunchedEffect(Unit) {
        // The one in force is in view when the sheet opens.
        var row = 0
        for (group in groups) {
            val at = group.items.indexOfFirst { it.id == model.selectedId() }
            if (at >= 0) {
                list.scrollToItem((row + at).coerceAtLeast(0))
                break
            }
            row += group.items.size + 1
        }
    }
    LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false), state = list) {
        for (group in groups) {
            item(key = "titre-${group.title}") {
                Text(
                    group.title,
                    style = Sillon.type.label,
                    color = Sillon.colors.dim,
                    modifier = Modifier.padding(top = NzSpacing.s, bottom = NzSpacing.xxs),
                )
            }
            nzItems(group.items, key = { "${group.title}:${it.id}" }) { preset ->
                PresetRow(
                    model = model,
                    state = state,
                    preset = preset,
                    open = open == preset.id,
                    onOpen = { open = if (open == preset.id) null else preset.id },
                )
            }
        }
        if (groups.isEmpty()) {
            item {
                Text(
                    FxCopy.NOT_FOUND,
                    style = Sillon.type.bodySmall,
                    color = Sillon.colors.dim,
                    modifier = Modifier.padding(vertical = NzSpacing.l),
                )
            }
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
        NzButton(
            FxCopy.REVERT,
            model::revertPreset,
            Modifier.weight(1f),
            kind = NzButtonKind.Ghost,
            enabled = model.tried,
        )
        NzButton(
            if (model.tried) FxCopy.KEEP else FxCopy.CLOSE,
            model::closePresets,
            Modifier.weight(1f),
        )
    }
}

@Composable
private fun PresetRow(
    model: AudioFxModel,
    state: FxState,
    preset: FxPreset,
    open: Boolean,
    onOpen: () -> Unit,
) {
    val colors = Sillon.colors
    val now = state.activePreset == preset.id
    var draft by remember(preset.id) { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val name = draft
            if (name != null) {
                NzNameField(
                    value = name,
                    onValueChange = { draft = it.take(40) },
                    label = FxCopy.PRESET_NAME,
                    modifier = Modifier.weight(1f),
                    onDone = {
                        model.renamePreset(preset, name)
                        draft = null
                    },
                )
            } else {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 52.dp)
                        .clip(RoundedCornerShape(NzRadius.field))
                        .clickable(role = Role.Button) { model.usePreset(preset) }
                        .semantics { selected = now },
                    horizontalArrangement = Arrangement.spacedBy(NzSpacing.m),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PresetCurve(preset.bands, if (now) colors.acText else colors.dim)
                    Text(
                        preset.name,
                        style = Sillon.type.body,
                        fontWeight = FontWeight.SemiBold,
                        color = if (now) colors.acText else colors.tx,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (now) Icon(NzGlyph.Check, size = 16.dp, tint = colors.acText)
                }
            }
            if (!preset.builtin) {
                NzIconButton(
                    if (preset.fav) NzGlyph.HeartFilled else NzGlyph.Heart,
                    FxCopy.favourite(preset.name),
                    { model.favouritePreset(preset) },
                    tint = if (preset.fav) colors.acText else colors.dim,
                    selected = preset.fav,
                )
            }
            NzIconButton(NzGlyph.More, FxCopy.actions(preset.name), onOpen, tint = colors.dim)
        }
        FxReveal(open) {
            androidx.compose.foundation.layout.FlowRow(
                modifier = Modifier.fillMaxWidth().padding(bottom = NzSpacing.s),
                horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs),
            ) {
                if (!preset.builtin) {
                    NzButton(FxCopy.RENAME, { onOpen(); draft = preset.name }, kind = NzButtonKind.Secondary, glyph = NzGlyph.Edit)
                }
                NzButton(FxCopy.COPY, { onOpen(); model.copyPreset(preset) }, kind = NzButtonKind.Secondary, glyph = NzGlyph.Copy)
                if (!preset.builtin) {
                    NzButton(FxCopy.DELETE, { onOpen(); model.deletePreset(preset) }, kind = NzButtonKind.Secondary, glyph = NzGlyph.Trash)
                }
            }
        }
    }
}
