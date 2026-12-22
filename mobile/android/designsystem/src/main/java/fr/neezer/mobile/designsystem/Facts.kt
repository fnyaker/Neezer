package fr.neezer.mobile.designsystem

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp

private const val DOT = " · "

/**
 * The facts over a page's title, « Playlist · Nina · 15 titres · 1 h 06 »
 * (`FactLine.svelte`): mono 12, dim.
 *
 * The dot belongs BETWEEN two facts of one line. As one sentence it stayed
 * behind at the wrap (« … 12 titres · » over « 37 min » at 360 dp): here a fact
 * that does not fit goes to the next line whole, and its dot goes with nobody.
 * Read aloud, it is still the one sentence.
 */
@Composable
fun NzFacts(text: String, modifier: Modifier = Modifier) {
    val facts = remember(text) { text.split(DOT) }
    val style = Sillon.type.mono.copy(fontSize = 12.sp, lineHeight = 18.sp, letterSpacing = 0.04.em)
    val dim = Sillon.colors.dim
    Layout(
        content = {
            facts.forEachIndexed { i, fact ->
                if (i > 0) Text(DOT, style = style, color = dim, maxLines = 1, softWrap = false)
                Text(fact, style = style, color = dim, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
            }
        },
        modifier = modifier.clearAndSetSemantics { this.text = AnnotatedString(text) },
    ) { measurables, constraints ->
        val loose = Constraints(maxWidth = constraints.maxWidth)
        val parts = measurables.map { it.measure(loose) }
        val placed = ArrayList<Triple<Placeable, Int, Int>>(parts.size)
        var x = 0
        var y = 0
        var line = 0
        var widest = 0
        val pitch = style.lineHeight.roundToPx()
        // Facts are the even ones, each odd one the dot before the next fact.
        for (i in parts.indices step 2) {
            val fact = parts[i]
            val dot = parts.getOrNull(i - 1)
            if (dot != null && x + dot.width + fact.width > constraints.maxWidth) {
                y += maxOf(line, pitch)
                x = 0
                line = 0
            } else if (dot != null) {
                placed += Triple(dot, x, y)
                x += dot.width
            }
            placed += Triple(fact, x, y)
            x += fact.width
            line = maxOf(line, fact.height)
            widest = maxOf(widest, x)
        }
        layout(constraints.constrainWidth(widest), constraints.constrainHeight(y + line)) {
            placed.forEach { (part, px, py) -> part.placeRelative(px, py) }
        }
    }
}
