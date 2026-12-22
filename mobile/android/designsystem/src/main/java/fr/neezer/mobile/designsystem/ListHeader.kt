package fr.neezer.mobile.designsystem

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp

// What stands above a list of titles, one shape everywhere: the web's
// `CollectionActions.svelte` and `ListTools.svelte` on a phone.

/** The second verb of a list (« Mélanger », « Radio »). */
@Immutable
data class NzSecondAct(
    val label: String,
    val glyph: NzGlyph,
    val onClick: () -> Unit,
    val enabled: Boolean = true,
)

/** The gap between the actions (`.phone { gap: 6px }`). */
private val ACT_GAP = 6.dp

/** Between two discs. */
private val DISC_GAP = 2.dp

/**
 * ONE line of actions: [play], the [second] verb, the [icons] (download, heart)
 * and [more] at the far end. The second verb shows its word when it fits whole
 * and its glyph alone when it does not, never half a word; at a text size where
 * even « Tout lire » leaves no room, the discs take a second line. The playlist
 * had four rows of buttons at 360 dp and its first title under the mini player.
 */
@Composable
fun NzActionLine(
    play: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    second: NzSecondAct? = null,
    icons: (@Composable () -> Unit)? = null,
    more: (@Composable () -> Unit)? = null,
) {
    val measurer = rememberTextMeasurer()
    val style = Sillon.type.label
    SubcomposeLayout(modifier.fillMaxWidth()) { bounds ->
        val width = bounds.maxWidth
        val gap = ACT_GAP.roundToPx()
        // A disc is drawn 4 dp inside its 48 dp target: its air is already there.
        val tight = DISC_GAP.roundToPx()
        val loose = Constraints(maxWidth = width)
        val first = subcompose("play", play).map { it.measure(loose) }
        val side = icons?.let { slot -> subcompose("icons", slot).map { it.measure(loose) } }.orEmpty()
        val end = more?.let { slot -> subcompose("more", slot).map { it.measure(loose) } }.orEmpty()
        val discs = (side + end).sumOf { it.width + tight }
        val lead = first.sumOf { it.width }
        // `NzButton`: 16 dp a side, an 18 dp glyph, 8 dp to its word.
        val word = second?.let {
            measurer.measure(it.label, style, softWrap = false).size.width +
                (NzSpacing.l * 2 + 18.dp + NzSpacing.s).roundToPx() + 1
        } ?: 0
        val disc = if (second != null) NzMinTouchTarget.roundToPx() + tight else 0
        val oneLine = lead + disc + discs + gap <= width
        // On two lines the verb stands beside « Lire », where its word has room again.
        val whole = lead + gap + word + (if (oneLine) discs + gap - tight else 0) <= width
        val verb = second?.let { act ->
            subcompose(if (whole) "second" else "second-glyph") {
                if (whole) {
                    NzButton(
                        text = act.label,
                        onClick = act.onClick,
                        kind = NzButtonKind.Secondary,
                        glyph = act.glyph,
                        enabled = act.enabled,
                    )
                } else {
                    NzIconButton(
                        glyph = act.glyph,
                        contentDescription = act.label,
                        onClick = act.onClick,
                        size = 18.dp,
                        enabled = act.enabled,
                        outlined = true,
                    )
                }
            }.map { it.measure(loose) }
        }.orEmpty()
        val beside = lead + gap + verb.sumOf { it.width } <= width
        val top = first + (if (beside) verb else emptyList()) + if (oneLine) side + end else emptyList()
        val under = (if (beside) emptyList() else verb) + if (oneLine) emptyList() else side + end
        val topHeight = top.maxOfOrNull { it.height } ?: 0
        val underHeight = under.maxOfOrNull { it.height } ?: 0
        layout(width, topHeight + if (under.isEmpty()) 0 else tight + underHeight) {
            fun line(row: List<Placeable>, y: Int, tall: Int) {
                var x = 0
                row.forEachIndexed { i, item ->
                    // « … » keeps the far end of its line.
                    if (item in end) x = width - row.drop(i).sumOf { it.width + tight } + tight
                    item.placeRelative(x, y + (tall - item.height) / 2)
                    val next = row.getOrNull(i + 1)
                    val air = if (item in side || item in end || (item in verb && !whole)) {
                        if (next in verb) gap else tight
                    } else {
                        gap
                    }
                    x += item.width + air
                }
            }
            line(top, 0, topHeight)
            line(under, topHeight + tight, underHeight)
        }
    }
}

/**
 * The search and the order of a list on ONE line: the field, then a disc whose
 * sheet ([NzSortSheet]) holds the orders and their direction. [sortName] is what
 * the disc says (« Trier par : Titre »); [sorted] rings it while the order is
 * not the list's own.
 */
@Composable
fun NzListTools(
    query: String,
    onQuery: (String) -> Unit,
    placeholder: String,
    label: String,
    modifier: Modifier = Modifier,
    sortName: String = "",
    sorted: Boolean = false,
    onSort: (() -> Unit)? = null,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(ACT_GAP),
    ) {
        NzSearchField(query, onQuery, placeholder, label, Modifier.weight(1f))
        if (onSort != null) {
            NzIconButton(
                glyph = NzGlyph.Sort,
                contentDescription = sortName,
                onClick = onSort,
                size = 18.dp,
                selected = sorted,
                outlined = true,
            )
        }
    }
}

/**
 * A list's search field: a pill, the glyph, the placeholder, and the keyboard's
 * « chercher » action. `BasicTextField` and not a Material field: a default
 * Material outline is exactly what rule 5 forbids.
 */
@Composable
fun NzSearchField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    label: String,
    modifier: Modifier = Modifier,
    glyph: NzGlyph = NzGlyph.Search,
    /** The keyboard's key, for a search that is sent; else it only puts the keyboard away. */
    onSubmit: (() -> Unit)? = null,
    onClear: () -> Unit = { onValueChange("") },
) {
    val colors = Sillon.colors
    Row(
        modifier = modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(NzRadius.pill))
            .background(colors.s1)
            .border(1.dp, colors.ln, RoundedCornerShape(NzRadius.pill))
            .padding(horizontal = NzSpacing.m),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        Icon(glyph = glyph, size = 16.dp, tint = colors.dim)
        Box(Modifier.weight(1f)) {
            if (value.isEmpty()) {
                Text(
                    text = placeholder,
                    style = Sillon.type.bodySmall,
                    color = colors.dim,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                textStyle = Sillon.type.body.copy(color = colors.tx),
                cursorBrush = SolidColor(colors.acText),
                keyboardOptions = NzSearchKeyboard,
                keyboardActions = if (onSubmit != null) nzSearchActions(onSubmit) else nzKeyboardActions(),
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { contentDescription = label },
            )
        }
        if (value.isNotEmpty()) {
            NzIconButton(
                glyph = NzGlyph.Close,
                contentDescription = "Effacer la recherche",
                onClick = onClear,
            )
        }
    }
}

/**
 * The orders of a list, then the direction when it has one: a tap on an order
 * applies it and closes, the switch stays open so both are chosen in one visit.
 * [reversed] null leaves the direction out.
 */
@Composable
fun <T> NzSortChoices(
    options: List<Pair<T, String>>,
    selected: T,
    onPick: (T) -> Unit,
    reversed: Boolean? = null,
    onReverse: () -> Unit = {},
) {
    val colors = Sillon.colors
    options.forEach { (option, label) ->
        val chosen = option == selected
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = NzMinTouchTarget)
                .clip(RoundedCornerShape(NzRadius.field))
                .background(if (chosen) colors.s2 else Color.Transparent)
                .selectable(selected = chosen, role = Role.RadioButton) { onPick(option) }
                .padding(horizontal = NzSpacing.m),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                style = Sillon.type.label,
                color = if (chosen) colors.acText else colors.tx,
                modifier = Modifier.weight(1f),
            )
            if (chosen) Icon(glyph = NzGlyph.Check, size = 18.dp, tint = colors.acText)
        }
    }
    if (reversed == null) return
    Box(Modifier.fillMaxWidth().height(1.dp).background(colors.ln))
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = NzMinTouchTarget),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "Décroissant",
            style = Sillon.type.label,
            color = colors.tx,
            modifier = Modifier.weight(1f),
        )
        NzSwitch(
            checked = reversed,
            onCheckedChange = { onReverse() },
            // The switch is its own target: without a name TalkBack reads an
            // unnamed switch beside the label (and the ATF counts it).
            modifier = Modifier.semantics { contentDescription = "Décroissant" },
        )
    }
}

/** [NzSortChoices] in the app's sheet, from anywhere on a page. */
@Composable
fun <T> NzSortSheet(
    visible: Boolean,
    title: String,
    options: List<Pair<T, String>>,
    selected: T,
    onPick: (T) -> Unit,
    onDismiss: () -> Unit,
    reversed: Boolean? = null,
    onReverse: () -> Unit = {},
) {
    NzSheetWindow(visible = visible, onDismiss = onDismiss) {
        Text(title, style = Sillon.type.titleSmall, color = Sillon.colors.tx)
        NzSortChoices(
            options = options,
            selected = selected,
            onPick = {
                onPick(it)
                onDismiss()
            },
            reversed = reversed,
            onReverse = onReverse,
        )
    }
}

/** One line of a « … » sheet: its glyph and its verb; [danger] is red, never the accent. */
@Composable
fun NzMoreRow(
    label: String,
    glyph: NzGlyph,
    modifier: Modifier = Modifier,
    danger: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val colors = Sillon.colors
    val ink = when {
        !enabled -> colors.dim
        danger -> nzDangerInk()
        else -> colors.tx
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = NzMinTouchTarget)
            .clip(RoundedCornerShape(NzRadius.field))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = NzSpacing.s),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.m),
    ) {
        Icon(glyph = glyph, size = 18.dp, tint = ink, contentDescription = null)
        Text(label, style = Sillon.type.body, color = ink)
    }
}
