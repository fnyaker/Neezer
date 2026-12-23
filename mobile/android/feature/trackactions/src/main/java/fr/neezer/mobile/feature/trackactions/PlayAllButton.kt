package fr.neezer.mobile.feature.trackactions

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import fr.neezer.mobile.bridge.NzLoan
import fr.neezer.mobile.designsystem.NzButton
import fr.neezer.mobile.designsystem.NzButtonKind
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzGlyphSwap
import fr.neezer.mobile.designsystem.NzPlayingRow
import fr.neezer.mobile.designsystem.Sillon
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import uniffi.nz_ffi.PlayState
import uniffi.nz_ffi.PlayerCommand
import uniffi.nz_ffi.PlayerSnapshot

/**
 * The list a header's « Lire » stands for: the context its screen hands
 * `PlayQueue` (`kind` and `id`, exactly as the model passes them).
 */
@Immutable
data class ListContext(val kind: String, val id: String)

/**
 * What the player is doing, as a list header needs it: the queue's context, and
 * whether the person wants sound (playing OR buffering towards it — the web's
 * `$player.playing`, the mini bar's `wantsPlay`).
 */
@Immutable
data class ListPlayback(
    val kind: String?,
    val id: String?,
    /** A row is current (`index >= 0` on the web): an emptied queue is no list. */
    val hasCurrent: Boolean,
    val playing: Boolean,
    /** The queue key of the row being heard: what a list highlights (a shared page's row). */
    val currentKey: String? = null,
    /** The cause the player stopped on, when it stopped on one (`snapshot.error`). */
    val error: String? = null,
)

/** What a tap on a list's « Lire » does. */
enum class PlayAllMode {
    /** Another list (or nothing) plays: start this one from its top. */
    Start,

    /** This list plays: the button reads « Pause » and pauses it. */
    Pause,

    /** This list is paused: the button keeps its label and resumes it. */
    Resume,
}

/**
 * `PlayAllButton.svelte`'s decision: [list] is what plays when its kind and id
 * are the player's context's. A missing id compares as `""` on both sides (the
 * web's `String(a.id ?? "")`), so « Nouveautés » (`releases`, no id) matches.
 */
fun playAllMode(now: ListPlayback?, list: ListContext?): PlayAllMode {
    if (now == null || list == null || !now.hasCurrent) return PlayAllMode.Start
    if (now.kind != list.kind || (now.id ?: "") != list.id) return PlayAllMode.Start
    return if (now.playing) PlayAllMode.Pause else PlayAllMode.Resume
}

/** The tap: a toggle of what plays, never a restart; elsewhere the screen's own play-all. */
fun playAllTap(mode: PlayAllMode, toggle: () -> Unit, play: () -> Unit) {
    if (mode == PlayAllMode.Start) play() else toggle()
}

/** The snapshot as a list header reads it. */
fun listPlaybackOf(snapshot: PlayerSnapshot): ListPlayback = ListPlayback(
    kind = snapshot.contextKind,
    id = snapshot.contextId,
    hasCurrent = snapshot.index != null,
    playing = snapshot.state == PlayState.PLAYING || snapshot.state == PlayState.BUFFERING,
    currentKey = snapshot.current?.key,
    error = snapshot.error,
)

/** The player driven from here, as a list header reads it. */
internal fun listPlaybackOf(driven: NzLoan.Driven): ListPlayback = ListPlayback(
    kind = driven.contextKind,
    id = driven.contextId,
    hasCurrent = driven.key != null,
    playing = driven.playing,
    currentKey = driven.key,
)

/**
 * The player's context and intent for every list header of the process.
 *
 * Fed by `PlayerFeed` (`:feature:nowplaying`), the ONE subscription to the
 * player's pushes: this module cannot read that feed (nowplaying depends on it,
 * not the reverse), and a second Rust listener per screen is what the feed
 * exists to avoid. With no feed (a JVM test, a process without a core) it stays
 * `null` and every button starts its list, as before.
 */
object PlayingList {
    private val _now = MutableStateFlow<ListPlayback?>(null)
    val now: StateFlow<ListPlayback?> = _now.asStateFlow()

    /** This phone's own player, kept while another one is driven. */
    @Volatile
    private var own: ListPlayback? = null

    init {
        NzLoan.onDriven { say() }
    }

    /** The feed's latest snapshot. Cheap and lock-free: it may run on a Rust thread. */
    fun publish(snapshot: PlayerSnapshot?) {
        own = snapshot?.let { listPlaybackOf(it) }
        say()
    }

    /** The player a tap reaches: the one driven, as the web's `$player` is. */
    private fun say() {
        val now = NzLoan.driven?.let { listPlaybackOf(it) } ?: own
        _now.value = now
        // The row every list highlights (`TrackRow.svelte`'s `isCurrent`).
        NzPlayingRow.publish(now?.takeIf { it.hasCurrent }?.currentKey)
    }

    /**
     * Pause or resume what plays, through the player's own transport: `Pause` when
     * the person wants sound, else `Play` (the mini bar's `NowPlayingModel.toggle`,
     * not `Toggle`, so a buffering start is paused rather than started twice).
     * The label flips in the same frame; the core's next push is the truth.
     */
    fun toggle() {
        val wanted = _now.value?.playing ?: return
        _now.update { it?.copy(playing = !wanted) }
        runCatching {
            TrackActionsPlayerHolder.api()?.command(
                if (wanted) PlayerCommand.Pause else PlayerCommand.Play,
                System.nanoTime().toULong(),
            )
        }
    }
}

/**
 * A list header's primary « Lire » / « Tout lire » — `PlayAllButton.svelte`.
 *
 * While [context] is what plays, it reads « Pause » with the pause glyph and a
 * tap pauses; paused, it reads [label] and a tap resumes; anywhere else it is the
 * plain primary button and a tap runs [onPlay] (the list from its top). Before,
 * a tap on the list already playing restarted its first title and only the clock
 * moved (the web's bug hunt, « Nouveautés › Tes artistes », 2026-12-21).
 *
 * Both labels are laid in ONE box, the idle one transparent, so the pill keeps
 * the width of the longer and « Lire » ↔ « Pause » never moves its row. The
 * glyph swaps with the design system's discreet glyph transition. Without a
 * player feed (no core, a JVM golden) it is the plain button, as it was.
 *
 * @param context the context the screen's play-all hands the player; `null`
 *   makes this the plain button (a screen that cannot name its list).
 * @param suffix text after either label (« · 42 »), kept while it plays.
 */
@Composable
fun NzPlayAllButton(
    context: ListContext?,
    onPlay: () -> Unit,
    modifier: Modifier = Modifier,
    label: String = "Lire",
    suffix: String = "",
    enabled: Boolean = true,
    feed: StateFlow<ListPlayback?> = PlayingList.now,
    toggle: () -> Unit = PlayingList::toggle,
) {
    val now by feed.collectAsState()
    if (context == null || now == null) {
        // No list or no player to read: nothing can be paused here, so this is
        // the plain primary button, drawn exactly as before (the JVM goldens'
        // headers have no player).
        NzButton(text = "$label$suffix", onClick = onPlay, modifier = modifier, glyph = NzGlyph.Play, enabled = enabled)
        return
    }
    val mode = playAllMode(now, context)
    val pausing = mode == PlayAllMode.Pause
    NzButton(
        onClick = { playAllTap(playAllMode(feed.value, context), toggle, onPlay) },
        modifier = modifier,
        kind = NzButtonKind.Primary,
        enabled = enabled,
    ) {
        NzGlyphSwap(
            glyph = if (pausing) NzGlyph.Pause else NzGlyph.Play,
            contentDescription = null,
            size = 18.dp,
            tint = LocalContentColor.current,
        )
        Box(contentAlignment = Alignment.Center) {
            PlayAllLabel("$label$suffix", shown = !pausing)
            PlayAllLabel("Pause$suffix", shown = pausing)
        }
    }
}

/** One of the two stacked labels: the hidden one still measures, and says nothing. */
@Composable
private fun PlayAllLabel(text: String, shown: Boolean) {
    val opacity by animateFloatAsState(
        targetValue = if (shown) 1f else 0f,
        animationSpec = Sillon.motion.fast(),
        label = "nz-play-all-label",
    )
    Text(
        text,
        style = Sillon.type.label,
        maxLines = 1,
        softWrap = false,
        overflow = TextOverflow.Ellipsis,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .graphicsLayer { alpha = opacity }
            .then(if (shown) Modifier else Modifier.clearAndSetSemantics { }),
    )
}
