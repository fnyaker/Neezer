package fr.neezer.mobile.designsystem

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import uniffi.nz_ffi.MenuPerson
import uniffi.nz_ffi.TrackRow

/**
 * Where a credited name leads, installed ONCE by the shell (as
 * [LocalNzCoverLoader] is): a row of any list draws its artist line through
 * [NzArtistLine] without knowing the navigator, the artist menu or the track
 * menu — modules the design system cannot depend on.
 *
 * `null` (a test, a preview, a surface outside the shell) draws the line as
 * plain text: a name that leads nowhere is never dressed as a link.
 */
@Immutable
class NzTrackDoors(
    /** A tap on a name: the artist's page (`ArtistLine.svelte#go`). */
    val openArtist: (MenuPerson) -> Unit,
    /**
     * A long press on a name: the ARTIST's menu, not the row's
     * (`ArtistLine.svelte#menu` — the name is a target in its own right).
     */
    val artistMenu: ((MenuPerson) -> Unit)? = null,
    /**
     * The ONE track menu (`TrackActions.open`), for a row whose module cannot
     * depend on the menu's (Réglages' « Je n'aime pas » list).
     */
    val trackMenu: ((TrackRow) -> Unit)? = null,
)

/** The shell's [NzTrackDoors]; `null` outside it. */
val LocalNzTrackDoors = staticCompositionLocalOf<NzTrackDoors?> { null }

/** One credited name of an artist line, and where it sits in the line. */
@Immutable
data class NzArtistSpan(val start: Int, val end: Int, val person: MenuPerson)

/**
 * The names of [line] that open a page: each of [people] found in the line, in
 * order, on word boundaries (« Ali » is not the start of « Alicia »), each range
 * once. The line is the server's (`display_artist`: « A feat. B », « A & B »),
 * so it is searched, never rebuilt — the words the person reads are the words
 * the web shows. A credit the line does not spell is simply not a target.
 */
fun nzArtistSpans(line: String, people: List<MenuPerson>): List<NzArtistSpan> {
    if (line.isEmpty() || people.isEmpty()) return emptyList()
    val spans = ArrayList<NzArtistSpan>(people.size)
    var cursor = 0
    for (person in people) {
        val name = person.name.trim()
        if (name.isEmpty() || person.id.isEmpty()) continue
        // In order first (main credits lead the line), then anywhere free: a
        // line that names the guest before the main artist still links both.
        val at = findName(line, name, cursor, spans) ?: findName(line, name, 0, spans) ?: continue
        spans += NzArtistSpan(at, at + name.length, person)
        cursor = at + name.length
    }
    spans.sortBy { it.start }
    return spans
}

/** The first whole-word [name] in [line] from [from], clear of [taken]. */
private fun findName(line: String, name: String, from: Int, taken: List<NzArtistSpan>): Int? {
    var at = line.indexOf(name, from, ignoreCase = true)
    while (at >= 0) {
        val end = at + name.length
        val clear = taken.none { at < it.end && end > it.start }
        val before = at == 0 || !line[at - 1].isLetterOrDigit()
        val after = end == line.length || !line[end].isLetterOrDigit()
        if (clear && before && after) return at
        at = line.indexOf(name, at + 1, ignoreCase = true)
    }
    return null
}

/**
 * The line a list draws when it holds credits but no line (a payload without
 * `display_artist`): the names joined, as `format.js#artistLine` joins them.
 */
private fun lineOf(line: String, people: List<MenuPerson>): String =
    line.ifBlank { people.joinToString(", ") { it.name } }

/**
 * A track's artist line where each credited name opens its artist
 * (`ArtistLine.svelte`, ported): one target per name, the separators and the
 * « feat. » left to the row.
 *
 *  * **A tap on a name** opens the artist ([NzTrackDoors.openArtist], or
 *    [onOpen] when the surface has its own navigator — the full player).
 *  * **A long press on a name** opens the ARTIST's menu, with the platform's
 *    long-press haptic, as a right click on the web's name does.
 *  * **Anywhere else** — a separator, the room after the text — the gesture is
 *    not touched: it reaches the row (its tap plays, its long press is the
 *    track's menu, its swipe queues). The line only consumes a press that
 *    starts ON a name.
 *  * The pressed name takes the ink and an underline (the web's `.one:hover`),
 *    walking in `instant` (90 ms) under the motion guard; nothing moves.
 *  * TalkBack cannot aim at a word: each name is a custom action of the node
 *    (« Ouvrir l'artiste Alpha »), merged into the row's own actions.
 *
 * With no door and no [onOpen], or no credit the line spells, it is the plain
 * [Text] it replaced — same style, same ellipsis, same height.
 */
@Composable
fun NzArtistLine(
    line: String,
    people: List<MenuPerson>,
    style: TextStyle,
    color: Color,
    modifier: Modifier = Modifier,
    maxLines: Int = 1,
    textAlign: TextAlign? = null,
    onOpen: ((MenuPerson) -> Unit)? = null,
    onMenu: ((MenuPerson) -> Unit)? = null,
    onTextLayout: ((TextLayoutResult) -> Unit)? = null,
) {
    val doors = LocalNzTrackDoors.current
    val open = onOpen ?: doors?.openArtist
    val menu = onMenu ?: doors?.artistMenu
    val text = lineOf(line, people)
    val linked = open != null
    val spans = remember(text, people, linked) { if (!linked) emptyList() else nzArtistSpans(text, people) }
    if (spans.isEmpty()) {
        Text(
            text = text,
            style = style,
            color = color,
            maxLines = maxLines,
            softWrap = maxLines > 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = textAlign,
            onTextLayout = onTextLayout ?: {},
            modifier = modifier,
        )
        return
    }
    val colors = Sillon.colors
    val motion = Sillon.motion
    var pressed by remember { mutableStateOf<NzArtistSpan?>(null) }
    // The pressed name's ink walks from the line's colour to the text's, as the
    // web's hover does; a release walks it back.
    val pressInk by animateColorAsState(
        targetValue = if (pressed != null) colors.tx else color,
        animationSpec = motion.tween(NzDur.Instant, NzEase.Standard),
        label = "artist-line-press",
    )
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    val currentOpen by rememberUpdatedState(open)
    val currentMenu by rememberUpdatedState(menu)
    val haptics = LocalHapticFeedback.current
    val annotated = remember(text, spans, pressed, pressInk) {
        buildAnnotatedString {
            append(text)
            val down = pressed
            if (down != null) {
                addStyle(
                    SpanStyle(color = pressInk, textDecoration = TextDecoration.Underline),
                    down.start,
                    down.end,
                )
            }
        }
    }
    Text(
        text = annotated,
        style = style,
        color = color,
        maxLines = maxLines,
        softWrap = maxLines > 1,
        overflow = TextOverflow.Ellipsis,
        textAlign = textAlign,
        onTextLayout = { result ->
            layout = result
            onTextLayout?.invoke(result)
        },
        modifier = modifier
            .semantics {
                customActions = spans.map { span ->
                    CustomAccessibilityAction("Ouvrir l'artiste ${span.person.name}") {
                        currentOpen?.invoke(span.person)
                        true
                    }
                }
            }
            .pointerInput(spans) {
                awaitEachGesture {
                    // `requireUnconsumed`: a press a child already took is not ours.
                    val down = awaitFirstDown(requireUnconsumed = true)
                    val span = layout?.let { spanAt(it, down.position, spans) }
                        // Not on a name: leave the whole gesture to the row.
                        ?: return@awaitEachGesture
                    down.consume()
                    pressed = span
                    try {
                        var ended = false
                        val up = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                            waitForUpOrCancellation().also { ended = true }
                        }
                        when {
                            // A tap: the artist's page.
                            ended && up != null -> {
                                up.consume()
                                currentOpen?.invoke(span.person)
                            }
                            // A scroll or a swipe took the finger: nothing.
                            ended -> Unit
                            // Held: the artist's menu, with the platform's buzz.
                            else -> {
                                val longPress = currentMenu
                                if (longPress != null) {
                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                    longPress(span.person)
                                    // The rest of the gesture is spent: its release
                                    // must not also open the page.
                                    do {
                                        val event = awaitPointerEvent()
                                        event.changes.forEach { it.consume() }
                                    } while (event.changes.any { it.pressed })
                                } else {
                                    // No menu here: a slow tap is still a tap.
                                    val late = waitForUpOrCancellation()
                                    if (late != null) {
                                        late.consume()
                                        currentOpen?.invoke(span.person)
                                    }
                                }
                            }
                        }
                    } finally {
                        pressed = null
                    }
                }
            },
    )
}

/** [NzArtistLine] for a list row: its line and its credits. */
@Composable
fun NzArtistLine(
    row: TrackRow,
    style: TextStyle,
    color: Color,
    modifier: Modifier = Modifier,
    maxLines: Int = 1,
) {
    NzArtistLine(
        line = row.artists,
        people = row.artistRefs,
        style = style,
        color = color,
        modifier = modifier,
        maxLines = maxLines,
    )
}

/** The span under [position], if the finger is on the drawn text of a name. */
private fun spanAt(layout: TextLayoutResult, position: Offset, spans: List<NzArtistSpan>): NzArtistSpan? {
    if (position.y < 0f || position.y > layout.size.height) return null
    val line = layout.getLineForVerticalPosition(position.y)
    if (position.x < layout.getLineLeft(line) || position.x > layout.getLineRight(line)) return null
    val offset = layout.getOffsetForPosition(position)
    // `getOffsetForPosition` answers the NEAREST boundary: the character under
    // the finger is the one before it when the finger sits on its right half.
    val box = { at: Int -> layout.getBoundingBox(at.coerceIn(0, layout.layoutInput.text.length - 1)) }
    val under = if (offset > 0 && box(offset - 1).let { position.x >= it.left && position.x <= it.right }) {
        offset - 1
    } else {
        offset
    }
    return spans.firstOrNull { under >= it.start && under < it.end }
}
