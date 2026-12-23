package fr.neezer.mobile.feature.nowplaying

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerDefaults
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import fr.neezer.mobile.bridge.NzSwipe
import fr.neezer.mobile.designsystem.CoverImage
import fr.neezer.mobile.designsystem.NzRadius
import fr.neezer.mobile.designsystem.Sillon
import kotlin.math.abs
import kotlinx.coroutines.launch
import uniffi.nz_ffi.TrackRow

/** The person's « Inverser le glissement des titres », live. */
@Composable
internal fun rememberSwipeInverted(): Boolean {
    val ctx = LocalContext.current
    val inverted by remember(ctx) {
        NzSwipe.inverted(ctx)
        NzSwipe.changes
    }.collectAsState()
    return inverted
}

/** Under this share of a page, a sleeve is centred (a float's leftovers). */
private const val CENTRED = 0.01f

/**
 * The sleeve, its neighbours peeking: a swipe changes track, as in the SPA.
 *
 * The square is the SMALLER of 80 % of the width and 48 % of the room the block
 * has (the SPA's `min(78vw, 42vh)`), so a 360 × 640 phone shrinks the cover
 * instead of pushing the transport off the screen, and a 600 dp window does not
 * grow a sleeve taller than the column it sits in.
 *
 * **The strip is the queue, one page per track** (P1). The pager used to be a
 * fixed 3 pages keyed by POSITION, and a settle rewrote it to page 1
 * (`scrollToPage`): the page the person had just swiped to was destroyed and
 * rebuilt as the centre, and `neighboursOf()` asked three new sleeves on every
 * track change. Now:
 *
 *  * the page count is the queue's length and the page IS the queue index; the
 *    strip composes only the pages it shows — the current one and the
 *    `pageSpacing` slivers of its neighbours (the SPA's peek), which is why a
 *    `beyondViewportPageCount` of 1 is NOT used here: it composes a fourth,
 *    never-seen sleeve on every change (measured: **+2 decodes per change**
 *    instead of +1, `PlayerCoverReuseTest`). The peek is the precompose;
 *  * each page is keyed by the track's own key, so an advance reuses the page it
 *    swiped to instead of recomposing it (Coil's model is a data class for the
 *    same reason: an equal request is not restarted, `Covers.kt`);
 *  * **one effect per direction**: the player's index moves the pager (animate
 *    for a one-step change, jump for a seek), and a page the FINGER settled on
 *    asks the player to jump. A swipe never rewrites the scroll position afterwards — a gesture
 *    keeps the frame it got from the finger (plan §6 rule 4);
 *  * `CoverImage(url, sizeDp = size)` draws at the slot's own size (M12): the
 *    old `420.dp` forced a 420 dp square inside a ≈288 dp slot and the `Box`
 *    cropped it at the top-start, so the sleeve's optical centre was off.
 */
@Composable
internal fun CoverStage(state: NowPlayingModel.State, model: NowPlayingModel, share: Float = 0.80f) {
    val colors = Sillon.colors
    val inverted = rememberSwipeInverted()
    val pages = maxOf(1, state.len)
    val pager = rememberPagerState(initialPage = state.index.coerceIn(0, pages - 1)) { pages }
    val rows = state.queue

    // One FFI read per page and queue version: the pager asks for the key of every page
    // of its range on each recomposition, and the answer cannot change until the queue does.
    val rowCache = remember(rows, state.queueVersion) { HashMap<Int, TrackRow?>() }

    fun rowAt(page: Int): TrackRow? {
        if (rowCache.containsKey(page)) return rowCache[page]
        val row = rows?.window(page, 1)?.firstOrNull()
        rowCache[page] = row
        return row
    }

    /** The queue key a page plays, when the queue can still answer for it. */
    fun trackKeyAt(page: Int): String? =
        if (page == state.index) state.current?.key else rowAt(page)?.key

    // A pager requires unique keys: the queue may hold the same track twice, so
    // the track key is qualified by its queue position (stable across an advance
    // — the advance moves the playhead, not the queue).
    fun pageKey(page: Int): String = "${trackKeyAt(page) ?: "page-$page"}@$page"

    // The player's index moves the pager. A one-step change (next/prev) animates;
    // anything else (a seek from the queue pane) lands at once. A page the last
    // animation left halfway (« Suivant » then « Précédent ») is not there yet.
    LaunchedEffect(state.index, state.len) {
        val target = state.index
        if (target !in 0 until pages) return@LaunchedEffect
        if (pager.currentPage == target && abs(pager.currentPageOffsetFraction) < CENTRED) return@LaunchedEffect
        if (abs(target - pager.currentPage) <= 1) {
            pager.animateScrollToPage(target)
        } else {
            pager.scrollToPage(target)
        }
    }

    // Only the FINGER chooses a title: a page reached by the animation above never
    // does (the web's `gestured`, `MobileNowPlaying#onSettled`). Two quick
    // « Suivant » cancel the first slide on the page in between, and that page,
    // read as a swipe, sent the music back to the title just skipped.
    val shown by rememberUpdatedState(state.index)
    val play by rememberUpdatedState { page: Int ->
        val key = if (page in 0 until state.len) trackKeyAt(page) else null
        if (key != null) model.jump(page, key)
        key != null
    }
    LaunchedEffect(pager) {
        // The title the finger found on the strip; null while no finger moved it.
        var from: Int? = null
        launch {
            pager.interactionSource.interactions.collect {
                if (it is DragInteraction.Start) from = shown
            }
        }
        snapshotFlow { !pager.isScrollInProgress && abs(pager.currentPageOffsetFraction) < CENTRED }
            .collect { settled ->
                if (!settled) return@collect
                val start = from
                from = null
                val page = pager.currentPage
                if (page == shown) return@collect
                // Back where it started, but the music went on meanwhile: the
                // finger chose nothing, and the strip follows the music.
                val chose = start != null && page != start && play(page)
                // Its own coroutine: a newer slide cancels this one, not the watch.
                if (!chose && shown in 0 until pager.pageCount) launch { pager.animateScrollToPage(shown) }
            }
    }

    BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        // The height is the block's to give (`PlayerBlock`): the transport is
        // measured first, the sleeve takes what is left.
        val size = minOf(maxWidth * share, maxHeight)
        if (size < 1.dp) return@BoxWithConstraints
        HorizontalPager(
            state = pager,
            // Only what the strip shows: the current sleeve and the two peeking
            // slivers. `beyondViewportPageCount = 1` composes one more never-seen
            // sleeve on each side (measured: +2 decodes per track change).
            beyondViewportPageCount = 0,
            // Inverted, the next title LIES on the left: the finger, the snap and
            // the drawing agree in both settings.
            reverseLayout = inverted,
            modifier = Modifier.fillMaxWidth().height(size).sleeveGrip(),
            pageSpacing = 14.dp,
            contentPadding = PaddingValues(horizontal = ((maxWidth - size) / 2).coerceAtLeast(0.dp)),
            key = { page -> pageKey(page) },
            flingBehavior = PagerDefaults.flingBehavior(
                state = pager,
                snapAnimationSpec = spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = Spring.StiffnessMediumLow,
                ),
                snapPositionalThreshold = 0.28f,
            ),
        ) { page ->
            val current = page == state.index
            val row = if (current) null else rowAt(page)
            val cover = if (current) state.current?.cover else row?.cover
            val seed = if (current) state.current?.id else row?.id
            Box(
                Modifier
                    .fillMaxHeight()
                    .aspectRatio(1f)
                    .testTag("player-cover-slot")
                    .clip(RoundedCornerShape(NzRadius.cover))
                    .background(colors.s1),
                contentAlignment = Alignment.Center,
            ) {
                CoverImage(
                    url = cover,
                    // The slot's own size: `size` is the pager's height, and the
                    // page is square (M12).
                    sizeDp = size,
                    seed = seed,
                    modifier = Modifier.testTag("player-cover"),
                )
            }
        }
    }
}
