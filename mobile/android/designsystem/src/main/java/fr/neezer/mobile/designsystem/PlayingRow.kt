package fr.neezer.mobile.designsystem

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import uniffi.nz_ffi.TrackRow

/**
 * The title being heard, for every list of the process (the web's `$currentId`,
 * read by `TrackRow.svelte`): one source, so no screen has to be handed the key.
 * Fed by the player's ONE subscription (`PlayingList.publish`).
 */
object NzPlayingRow {
    /** The queue key of the current title, `null` when nothing is loaded. */
    var key: String? by mutableStateOf(null)
        private set

    /** Moves each time another title starts: what a history read has to catch up with. */
    var heard: Long by mutableLongStateOf(0L)
        private set

    /** The feed's word, once per push. It may run on a Rust thread. */
    fun publish(current: String?) {
        if (current == key) return
        key = current
        if (current != null) heard += 1
    }
}

/**
 * Whether [key] is the title being heard. A derived read: a title that starts
 * recomposes the row it leaves and the row it reaches, never the list
 * (`PlayingRowTest` counts them).
 */
@Composable
fun nzIsPlaying(key: String): Boolean {
    val playing by remember(key) { derivedStateOf { key.isNotEmpty() && NzPlayingRow.key == key } }
    return playing
}

/**
 * 0 → 1 as a row becomes the one being heard. It starts AT its value: a row
 * scrolled into view never plays an entrance (M4).
 */
@Composable
internal fun playingShare(playing: Boolean): State<Float> = animateFloatAsState(
    targetValue = if (playing) 1f else 0f,
    animationSpec = Sillon.motion.fast(),
    label = "nz-row-playing",
)

/** A row's 40 dp sleeve, with the accent triangle while its title is heard. */
@Composable
fun NzRowSleeve(row: TrackRow, playing: Boolean, modifier: Modifier = Modifier, seed: String = row.id, size: Dp = 40.dp) {
    Box(modifier, contentAlignment = Alignment.Center) {
        CoverImage(url = row.cover, sizeDp = size, seed = seed)
        val share by playingShare(playing)
        if (playing || share > 0f) {
            Box(
                Modifier
                    .graphicsLayer { alpha = share }
                    .size(24.dp)
                    .clip(CircleShape)
                    .background(Sillon.colors.bg.copy(alpha = 0.72f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(glyph = NzGlyph.Play, size = 12.dp, tint = Sillon.colors.acText, contentDescription = "En lecture")
            }
        }
    }
}
