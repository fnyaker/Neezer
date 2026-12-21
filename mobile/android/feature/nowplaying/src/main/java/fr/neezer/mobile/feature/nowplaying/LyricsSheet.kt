package fr.neezer.mobile.feature.nowplaying

import android.os.SystemClock
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import fr.neezer.mobile.bridge.ScreenState
import fr.neezer.mobile.designsystem.LoadFailed
import fr.neezer.mobile.designsystem.NzButton
import fr.neezer.mobile.designsystem.NzButtonKind
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzIconButton
import fr.neezer.mobile.designsystem.NzMinTouchTarget
import fr.neezer.mobile.designsystem.NzRadius
import fr.neezer.mobile.designsystem.NzSheet
import fr.neezer.mobile.designsystem.NzAppear
import fr.neezer.mobile.designsystem.NzDur
import fr.neezer.mobile.designsystem.NzEase
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.NzSwap
import fr.neezer.mobile.designsystem.Sillon

/**
 * The words, as a VIEW of their own — `Lyrics.svelte`, the phone's lyrics sheet.
 *
 * **A view, not a gesture.** The SPA's comment is the rule: the phone's lyrics are
 * not hidden behind a swipe nobody discovers — its own header names the track and
 * the artist, its close is a 44 dp button, and the only scroller is the list of
 * lines. The card's door is a NAMED action at the bottom (« Créer une carte »),
 * with the reason it cannot be taken printed beside it rather than a disabled
 * button that explains nothing.
 *
 * The active line follows the position being HEARD, and the list follows the line
 * (centred a little above the middle, so the next lines are visible). The first
 * jump on open is instant; the later ones are smooth — `scrollBehavior()`'s rule
 * in the SPA, and the eco/reduced guard is the design system's motion.
 */
@Composable
fun LyricsSheet(
    lyrics: LyricsModel?,
    state: NowPlayingModel.State,
    onSeek: ((Double) -> Unit)? = null,
    onClose: () -> Unit,
    onCard: () -> Unit,
) {
    val colors = Sillon.colors
    NzSheet(visible = true, onDismiss = onClose) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = NzMinTouchTarget),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("PAROLES", style = Sillon.type.labelMono, color = colors.dim)
                Text(
                    text = state.current?.title ?: "",
                    style = Sillon.type.titleSmall,
                    color = colors.tx,
                    maxLines = 1,
                )
                // `MobileNowPlaying.svelte`'s `.lyrics-a`: the names link too.
                fr.neezer.mobile.designsystem.NzArtistLine(
                    line = state.current?.artists ?: "",
                    people = nowPeople(state.current),
                    style = Sillon.type.bodySmall,
                    color = colors.dim,
                )
            }
            NzIconButton(
                glyph = NzGlyph.Close,
                contentDescription = "Fermer les paroles",
                onClick = onClose,
            )
        }
        val model = lyrics
        if (model == null) {
            Unavailable()
            return@NzSheet
        }
        val lyricsState by model.state.collectAsState()
        Column(Modifier.fillMaxWidth().heightIn(max = 460.dp)) {
            LyricsView(lyricsState, Modifier.weight(1f), onSeek)
            Row(
                Modifier.fillMaxWidth().padding(top = NzSpacing.s),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
            ) {
                NzButton(
                    text = "Créer une carte",
                    onClick = onCard,
                    kind = NzButtonKind.Secondary,
                    enabled = lyricsState.canCreate,
                )
                val reason = when {
                    lyricsState.canCreate -> ""
                    lyricsState.none -> ""
                    lyricsState.screen is ScreenState.Failed -> ""
                    lyricsState.lyrics == null -> "Chargement des paroles…"
                    else -> "Paroles indisponibles pour ce titre."
                }
                // The reason beside the button changes with the phase: swapped in
                // place, never cut in (the button holds the row's 48 dp).
                NzSwap(targetState = reason, label = "lyrics-card-reason") { shown ->
                    val said = shown as String
                    if (said.isNotBlank()) {
                        Text(said, style = Sillon.type.bodySmall, color = colors.dim)
                    }
                }
            }
            NzAppear(visible = lyricsState.notice.isNotBlank()) {
                Text(lyricsState.notice, style = Sillon.type.bodySmall, color = colors.acText)
            }
        }
    }
}

/**
 * The lines themselves, with the active one on the accent. With [onSeek], a tap
 * on a synced line plays from it (`Lyrics.svelte#jump`: Spotify's, Apple
 * Music's and Musixmatch's gesture on the same words).
 *
 * Three states, and no fourth: loading (« Chargement des paroles… »), the words,
 * and the reason there are none (`LoadFailed` with « Réessayer » — a failure, and
 * « Paroles indisponibles pour ce titre » — an answer). The view fills [modifier]
 * whatever the phase, so the sheet never changes height when the words land.
 */
@Composable
internal fun LyricsView(
    state: LyricsModel.State,
    modifier: Modifier = Modifier,
    onSeek: ((Double) -> Unit)? = null,
) {
    // The phase is replaced in place (M7): « Chargement… » goes in the same frame
    // and the words fade in with 4 dp of rise (140 ms) — they used to cut in.
    NzSwap(targetState = lyricsPhase(state), modifier = modifier, label = "lyrics-phase") { phase ->
        LyricsPhaseBody(phase as LyricsPhase, state, Modifier.fillMaxSize(), onSeek)
    }
}

/**
 * Whether the words follow the voice. Reading ahead by hand is not fought: they
 * stay where the finger left them for [HAND_MS] (`Lyrics.svelte`'s own rule,
 * react-lrc's default), then the next line brings them back. A tap on a line
 * hands them back at once.
 */
internal class LyricFollow {
    private var heldUntilMs = 0L

    fun moved(nowMs: Long) {
        heldUntilMs = nowMs + HAND_MS
    }

    fun release() {
        heldUntilMs = 0L
    }

    fun follows(nowMs: Long): Boolean = nowMs >= heldUntilMs

    companion object {
        const val HAND_MS = 5_000L
    }
}

/** Where a tap on [line] plays from, in seconds. */
internal fun lineStartS(line: uniffi.nz_ffi.LyricLine): Double = line.timeMs.toDouble() / 1000.0

internal const val LYRIC_LINE_SEEK_LABEL = "Lire à partir de cette ligne"

/** What the words' view is showing. A new line being sung is NOT a new phase. */
internal enum class LyricsPhase { Failed, None, Loading, Ready }

internal fun lyricsPhase(state: LyricsModel.State): LyricsPhase = when {
    state.screen is ScreenState.Failed -> LyricsPhase.Failed
    state.none -> LyricsPhase.None
    state.lyrics == null -> LyricsPhase.Loading
    else -> LyricsPhase.Ready
}

@Composable
private fun LyricsPhaseBody(
    phase: LyricsPhase,
    state: LyricsModel.State,
    modifier: Modifier,
    onSeek: ((Double) -> Unit)?,
) {
    val colors = Sillon.colors
    when (phase) {
        LyricsPhase.Failed -> {
            val failed = state.screen as? ScreenState.Failed ?: return
            LoadFailed(cause = failed.cause, onRetry = failed.retry, modifier = modifier)
        }
        LyricsPhase.None -> {
            Box(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text(
                    text = "Paroles indisponibles pour ce titre.",
                    style = Sillon.type.body,
                    color = colors.dim,
                    modifier = Modifier.padding(NzSpacing.l),
                )
            }
        }
        LyricsPhase.Loading -> {
            Box(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text(
                    text = "Chargement des paroles…",
                    style = Sillon.type.body,
                    color = colors.dim,
                    modifier = Modifier.padding(NzSpacing.l),
                )
            }
        }
        LyricsPhase.Ready -> {
            val lyrics = state.lyrics ?: return
            val listState = rememberLazyListState()
            // Follow the line being heard: centred a little above the middle, an
            // instant jump on the first follow and a smooth one after (the SPA's
            // `followScroll` + `scrollBehavior()`).
            var firstFollow by remember { mutableStateOf(true) }
            val hand = remember(state.key) { LyricFollow() }
            LaunchedEffect(listState, hand) {
                listState.interactionSource.interactions.collect {
                    if (it is DragInteraction) hand.moved(SystemClock.uptimeMillis())
                }
            }
            LaunchedEffect(state.activeLine) {
                if (state.activeLine >= 0 && hand.follows(SystemClock.uptimeMillis())) {
                    val target = (state.activeLine - 2).coerceAtLeast(0)
                    if (firstFollow) {
                        firstFollow = false
                        listState.scrollToItem(target)
                    } else {
                        listState.animateScrollToItem(target)
                    }
                }
            }
            if (lyrics.synced.isNotEmpty()) {
                LazyColumn(state = listState, modifier = modifier.fillMaxWidth()) {
                    itemsIndexed(lyrics.synced) { index, line ->
                        val active = index == state.activeLine
                        // The active line's ink walks in 140 ms (the web's `.on`
                        // colour transition); its size is the type scale's.
                        val ink by animateColorAsState(
                            targetValue = if (active) colors.acText else colors.tx,
                            animationSpec = Sillon.motion.tween(NzDur.Fast, NzEase.Standard),
                            label = "lyrics-line-ink",
                        )
                        Text(
                            text = line.text.ifBlank { "• • •" },
                            style = if (active) Sillon.type.titleSmall else Sillon.type.body,
                            color = ink,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(NzRadius.field))
                                .then(
                                    if (onSeek == null) {
                                        Modifier
                                    } else {
                                        Modifier.clickable(
                                            role = Role.Button,
                                            onClickLabel = LYRIC_LINE_SEEK_LABEL,
                                        ) {
                                            hand.release()
                                            onSeek(lineStartS(line))
                                        }
                                    },
                                )
                                .padding(vertical = NzSpacing.xs, horizontal = NzSpacing.xs),
                        )
                    }
                }
            } else {
                Column(modifier.verticalScroll(rememberScrollState())) {
                    Text(
                        text = lyrics.plain.ifBlank { "Paroles indisponibles pour ce titre." },
                        style = Sillon.type.body,
                        color = colors.tx,
                        modifier = Modifier.padding(horizontal = NzSpacing.xs),
                    )
                }
            }
        }
    }
}

/** A process with no core: the words cannot even be asked for. */
@Composable
private fun Unavailable() {
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Text(
            text = "Les paroles ne sont pas disponibles : le noyau de l'application n'a pas démarré.",
            style = Sillon.type.body,
            color = Sillon.colors.dim,
            modifier = Modifier.padding(NzSpacing.l),
        )
    }
}
