package fr.neezer.mobile.feature.library

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import fr.neezer.mobile.designsystem.Icon
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.Sillon

/** The selector's segment for [world], for a test that must not match another « Podcasts ». */
fun libraryWorldTag(world: LibraryWorld): String = "library-world-${world.name.lowercase()}"

/** The library's two worlds (`LibraryNav.svelte`'s `CATEGORIES`). */
enum class LibraryWorld(val label: String, val glyph: NzGlyph) {
    Music("Musique", NzGlyph.Music),
    Podcasts("Podcasts", NzGlyph.Mic),
}

/**
 * Musique | Podcasts — `LibraryNav.svelte`'s `.cat-group`, 1:1: a 54 dp pill
 * group on `--s1` with a hairline, ONE accent pill sliding under the chosen
 * half (by its offset only — no width walk; instant at eco), 18 dp glyph and a
 * 15 sp/600 label, `--dim` turning `--onac` on the pill, and a check mark on
 * the chosen world. 480 dp at most, as the web caps it.
 */
@Composable
fun LibraryWorldSelector(
    world: LibraryWorld,
    onWorld: (LibraryWorld) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = Sillon.colors
    val motion = Sillon.motion
    val right by animateFloatAsState(
        targetValue = if (world == LibraryWorld.Podcasts) 1f else 0f,
        animationSpec = motion.base(),
        label = "library-world-pill",
    )
    BoxWithConstraints(
        modifier
            .padding(horizontal = NzSpacing.pageX)
            .widthIn(max = 480.dp)
            .fillMaxWidth()
            .height(54.dp)
            .clip(RoundedCornerShape(999.dp))
            .background(colors.s1)
            .border(1.dp, colors.ln, RoundedCornerShape(999.dp))
            .padding(4.dp),
    ) {
        val half = (maxWidth - 4.dp) / 2
        Box(
            Modifier
                .offset(x = (half + 4.dp) * right)
                .width(half)
                .fillMaxHeight()
                .clip(RoundedCornerShape(999.dp))
                .background(colors.ac),
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            LibraryWorld.entries.forEach { entry ->
                val on = entry == world
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .height(46.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .clickable(role = Role.Tab) { onWorld(entry) }
                        .semantics { selected = on }
                        .testTag(libraryWorldTag(entry)),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val tint = if (on) colors.onac else colors.dim
                    Icon(glyph = entry.glyph, size = 18.dp, tint = tint)
                    Text(
                        text = entry.label,
                        style = Sillon.type.label.copy(fontSize = 15.sp),
                        color = tint,
                        maxLines = 1,
                    )
                    if (on) Icon(glyph = NzGlyph.Check, size = 15.dp, tint = tint)
                }
            }
        }
    }
}

/**
 * The podcasts world's strip: ONE sub-tab, « Abonnements » (`PODCAST_TABS`),
 * drawn as the music leaves are — 46 dp, 14 sp/600, the 2 dp `--ac-text` line,
 * the hairline under the strip.
 */
@Composable
fun PodcastsSubbar(modifier: Modifier = Modifier) {
    val colors = Sillon.colors
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = NzSpacing.s)
            .drawBehind {
                val y = size.height - 0.5.dp.toPx()
                drawLine(colors.ln, androidx.compose.ui.geometry.Offset(0f, y), androidx.compose.ui.geometry.Offset(size.width, y), 1.dp.toPx())
            },
    ) {
        Box(
            modifier = Modifier
                .padding(start = NzSpacing.pageX - 12.dp)
                .height(46.dp)
                .semantics(mergeDescendants = true) { selected = true }
                .drawBehind {
                    val inset = 12.dp.toPx()
                    val y = size.height - 1.dp.toPx()
                    drawLine(
                        colors.acText,
                        androidx.compose.ui.geometry.Offset(inset, y),
                        androidx.compose.ui.geometry.Offset(size.width - inset, y),
                        2.dp.toPx(),
                        cap = androidx.compose.ui.graphics.StrokeCap.Round,
                    )
                }
                .padding(horizontal = 12.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "Abonnements",
                style = Sillon.type.label.copy(fontSize = 14.sp),
                color = colors.tx,
                maxLines = 1,
            )
        }
    }
}
