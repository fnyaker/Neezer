package fr.neezer.mobile.feature.nowplaying

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.graphics.drawscope.inset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.State
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import kotlin.math.ceil
import kotlin.math.roundToInt
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import fr.neezer.mobile.designsystem.NzArtistLine
import fr.neezer.mobile.designsystem.NzDur
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.ui.input.pointer.pointerInput
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.currentStateAsState
import fr.neezer.mobile.bridge.NzLikes
import fr.neezer.mobile.bridge.rememberLiked
import fr.neezer.mobile.bridge.NzNavigator
import fr.neezer.mobile.designsystem.Icon
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzGlyphSwap
import fr.neezer.mobile.designsystem.NzIconButton
import fr.neezer.mobile.designsystem.NzMinTouchTarget
import fr.neezer.mobile.designsystem.NzRadius
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.NzSwap
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.designsystem.nzDuration
import fr.neezer.mobile.feature.nowplaying.NowPlayingState.Pane
import kotlinx.coroutines.launch
import uniffi.nz_ffi.PlayState
import uniffi.nz_ffi.Repeat

/**
 * The full-screen player — `MobileNowPlaying.svelte` on a phone, the reading
 * columns of `DesktopNowPlaying.svelte` from 640 dp up.
 *
 * What it does NOT do, on purpose:
 *
 * - it does not hold the queue: the queue is a pane over it ([QueueSheet]) fed by
 *   the player's `ListHandle`, never a copied list;
 * - it does not run the transport: every control sends a `PlayerCommand`, and the
 *   glyph it draws comes from the snapshot Rust pushed (MB3b's machine is the one
 *   truth — a facade with its own `playing` flag is the bug MB3c measured);
 * - it does not count the position: [SeekRail] reads it as often as its playhead
 *   can move and stops when the surface leaves, so "0 FFI calls with the
 *   screen off" is a fact of the loop, not a hope.
 *
 * The look is Sillon's: the sleeve's own blur behind an ink ground, one accent
 * (the current lyric line, the played part of the rail, a chosen shuffle), 48 dp
 * under every glyph and a 68 dp play button — the SPA's measurements, which are
 * the ones a thumb misses when they shrink.
 */
@Composable
fun PlayerSurface(
    state: NowPlayingModel.State,
    model: NowPlayingModel,
    nav: NzNavigator,
    lyrics: LyricsModel?,
    about: AboutModel?,
    onClose: () -> Unit,
    /**
     * The two doors MB20 and MB19 own, at their SPA place in the thumb row. Empty
     * until those lots hand back compact icon buttons (see [Doors]).
     */
    party: (@Composable () -> Unit)? = null,
    remote: (@Composable () -> Unit)? = null,
    /**
     * Whether the rail reads the engine's position. A screenshot
     * bench hands `false`: an image has no player to read, and a loop that
     * never ends would keep the bench from ever being idle. The DEVICE always
     * takes the default.
     */
    liveReads: Boolean = true,
) {
    val colors = Sillon.colors
    val lyricsState = lyrics?.state?.collectAsState()?.value
    Box(Modifier.fillMaxSize().background(colors.bg)) {
        PlayerBackdrop(cover = state.current?.cover, seed = state.current?.id)
        BoxWithConstraints(Modifier.fillMaxSize()) {
            // The SPA's breakpoints: the phone column under 640 dp, the queue and
            // « À propos » as a side column from 900 dp, the words beside them from
            // 1100 dp (`DesktopNowPlaying.svelte`'s own media queries). A tablet in
            // portrait keeps the phone column rather than three squeezed strips.
            // A window too short for a column (a phone on its side, under 480 dp) is
            // the player alone: the queue and the words keep their doors.
            val showSide = maxWidth >= 900.dp && maxHeight >= SHORT_HEIGHT
            val showLyrics = maxWidth >= 1100.dp && maxHeight >= SHORT_HEIGHT
            val shape = playerShape(maxWidth, if (showSide) maxWidth - SIDE_WIDTH else maxWidth, maxHeight)
            val roomy = maxHeight >= ROOMY_HEIGHT
            val bars = WindowInsets.systemBars.union(WindowInsets.displayCutout)
            // ONE tree for every width: a turn of the phone re-measures the player,
            // it rebuilds nothing (audit N1).
            Row(Modifier.fillMaxSize().windowInsetsPadding(bars.only(WindowInsetsSides.Horizontal))) {
                // The column is there for every title once the window is wide
                // enough: it used to come and go with the words (`!none`), and
                // the player's own column changed width under the sleeve. A
                // title without words says so inside it (`LyricsView`).
                if (showLyrics && lyricsState != null) {
                    Column(
                        Modifier
                            .widthIn(min = 240.dp, max = 300.dp)
                            .fillMaxHeight()
                            .windowInsetsPadding(bars.only(WindowInsetsSides.Vertical))
                            .padding(top = NzSpacing.xxl, bottom = NzSpacing.l),
                    ) {
                        Text(
                            text = "PAROLES",
                            style = Sillon.type.labelMono,
                            color = colors.dim,
                            modifier = Modifier.padding(horizontal = NzSpacing.l),
                        )
                        LyricsView(
                            lyricsState,
                            Modifier.weight(1f).padding(horizontal = NzSpacing.l),
                            onSeek = model::seek,
                        )
                    }
                }
                Box(Modifier.weight(1f)) {
                    PlayerColumn(state, model, nav, lyricsState, onClose, shape, roomy, liveReads, party, remote)
                }
                if (showSide) {
                    SideColumn(
                        state,
                        model,
                        nav,
                        about,
                        Modifier.width(SIDE_WIDTH).windowInsetsPadding(bars.only(WindowInsetsSides.Vertical)),
                    )
                }
            }
        }
    }
}

/** Under this height a window is a phone on its side: no side column, tight type. */
private val SHORT_HEIGHT = 480.dp

/** From this height the sung line, the bars and the air before the doors all fit. */
private val ROOMY_HEIGHT = 700.dp
private val SIDE_WIDTH = 360.dp

/** How the player's one tree is laid out (never which tree is built). */
internal enum class PlayerShape {
    /** The phone's column. */
    Phone,

    /** The same column in a wide window, with the wide margins. */
    Wide,

    /** The sleeve on the left, the controls on the right: a window under 640 dp of height. */
    Split,

    /** [Split] on a phone lying on its side: the title one size down, « À propos » in the row. */
    Lying,
    ;

    val split: Boolean get() = this == Split || this == Lying

    /** The sleeve's share of its column's width. */
    val sleeve: Float
        get() = when (this) {
            Phone -> 0.80f
            Wide -> 0.62f
            Split, Lying -> 1f
        }
}

/** [width] is what the queue beside it leaves of the [window]'s. */
internal fun playerShape(window: Dp, width: Dp, height: Dp): PlayerShape = when {
    width >= 560.dp && height < SHORT_HEIGHT -> PlayerShape.Lying
    width >= 560.dp && height < 640.dp -> PlayerShape.Split
    window >= 640.dp -> PlayerShape.Wide
    else -> PlayerShape.Phone
}

/**
 * The one column a thumb reaches: header, sleeve, names, rail, transport, doors.
 *
 * **It sits inside the system bars** (M5). The surface is `enableEdgeToEdge`, so
 * without the two insets the header row was drawn under the status bar and the
 * « À propos » pill under the gesture bar; the insets come BEFORE this lot's own
 * paddings, never instead of them.
 *
 * **SB3 : the inset is counted ONCE, and the header sits 2 dp under it.** The
 * shell mounts the player OUTSIDE its `Scaffold` (`ShellFrame`'s `overlay`), so
 * no `PaddingValues` has already spent the status bar when this column adds
 * `statusBarsPadding()`. The 2 dp top is M3's value for a tall bar (glyph 14 dp
 * under the inset, centre 26), not the 4 dp this lot used while it was inside
 * the content.
 */
@Composable
private fun PlayerColumn(
    state: NowPlayingModel.State,
    model: NowPlayingModel,
    nav: NzNavigator,
    lyrics: LyricsModel.State?,
    onClose: () -> Unit,
    shape: PlayerShape,
    roomy: Boolean,
    liveReads: Boolean,
    party: (@Composable () -> Unit)?,
    remote: (@Composable () -> Unit)?,
) {
    val wide = shape != PlayerShape.Phone
    val lying = shape == PlayerShape.Lying
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val visible = lifecycleState.isAtLeast(Lifecycle.State.STARTED)

    Column(
        Modifier
            .fillMaxSize()
            // P2: the sheet's own gesture has an alternative for a screen reader —
            // the chevron (a 48 dp button, above) stays the control a finger or
            // TalkBack taps, and this sentence says the same thing by swiping.
            .semantics {
                contentDescription = "Lecteur plein écran, glisser vers le bas pour réduire"
            }
            // Le lecteur est monté HORS de la Scaffold (ShellFrame, overlay) : son
            // `statusBarsPadding()` est désormais le seul compte de l'inset, et
            // l'en-tête se colle sous la barre d'état — 2 dp, la valeur de M3 pour
            // une barre haute (glyphe à 14 dp de l'inset, centre à 26).
            // The cutout with it: on a phone upright it is inside the status bar.
            .windowInsetsPadding(
                WindowInsets.systemBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Vertical),
            )
            .padding(horizontal = if (wide) NzSpacing.xl else NzSpacing.pageX)
            .padding(
                top = if (shape == PlayerShape.Wide) NzSpacing.xl else NzSpacing.xxs,
                bottom = if (lying) 0.dp else NzSpacing.xs,
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        PlayerHeader(state, model, nav, onClose, wide)
        PlayerBlock(
            shape = shape,
            modifier = Modifier.weight(1f).padding(top = if (lying) 0.dp else NzSpacing.xs),
            lyric = { if (!shape.split) CurrentLyric(lyrics?.activeText) },
            cover = { CoverStage(state, model, share = shape.sleeve) },
            controls = {
                TrackLine(state, model, nav, compact = lying)
                Spacer(Modifier.height(if (lying) 0.dp else NzSpacing.xs))
                SeekRail(state, model, lyrics, live = visible && liveReads)
                Transport(state, model, compact = lying)
            },
            // `flow-steer`: while the Flow plays, its steering sits under the
            // transport, as on the web (genres, less/more like this, energy).
            steer = if (state.snapshot?.contextKind == "flow" && liveReads) {
                {
                    fr.neezer.mobile.feature.home.FlowSteer(
                        Modifier.fillMaxWidth(),
                        waiting = state.index >= 0 && state.index >= state.len - 1,
                    )
                }
            } else {
                null
            },
            doors = {
                // The thumb row belongs to the same centred block: the SPA's `.mid`
                // holds everything above the page's bottom edge, and a 360 dp phone
                // keeps the transport within the thumb's arc.
                if (visible && liveReads && !wide && roomy) {
                    StripViz(playing = state.playing)
                } else {
                    Spacer(Modifier.height(if (lying) 0.dp else if (roomy) NzSpacing.xl else NzSpacing.s))
                }
                Doors(state, nav, party, remote, about = lying)
            },
            about = { if (!lying) AboutPeek() },
        )
    }
}

/**
 * The player's block under its header, measured in the order that matters: the
 * controls take what they need, **the sleeve gets what is left** (audit N1, N14).
 *
 * It was a `Column`, which measures top to bottom: the sung line's three lines and
 * the sleeve were served first, and the transport of a phone on its side got 0 dp.
 * Here nothing a thumb presses is ever squeezed. When the window is short, in this
 * order: the sleeve shrinks to [COVER_FLOOR], the sung line's box goes from three
 * lines to one, then to none, the sleeve goes on shrinking, and « À propos » (the
 * swipe up and the title's long press still open it) leaves last. Every choice
 * depends on the window and the font alone, never on whether a line is being sung:
 * nothing moves when one lands.
 *
 * One layout for the column and the two halves ([PlayerShape.split]): the children
 * are the same nodes, so a turn moves them and restarts nothing.
 */
@Composable
private fun PlayerBlock(
    shape: PlayerShape,
    modifier: Modifier,
    lyric: @Composable () -> Unit,
    cover: @Composable () -> Unit,
    controls: @Composable () -> Unit,
    steer: (@Composable () -> Unit)?,
    doors: @Composable () -> Unit,
    about: @Composable () -> Unit,
) {
    val lineHeight = Sillon.type.titleSmall.lineHeight
    Layout(
        modifier = modifier.fillMaxWidth(),
        content = {
            Box { lyric() }
            Box { cover() }
            Column { controls() }
            Box { steer?.invoke() }
            Column { doors() }
            Box { about() }
        },
    ) { slots, constraints ->
        val w = constraints.maxWidth
        val h = constraints.maxHeight
        val gap = NzSpacing.s.roundToPx()
        val between = NzSpacing.xl.roundToPx()
        val steers = steer != null
        val row = if (shape.split) {
            // The controls' half first: five 48 dp doors and their gaps.
            minOf(w, maxOf(CONTROLS_MIN.roundToPx(), minOf((w - between) * 3 / 5, CONTROLS_MAX.roundToPx())))
        } else {
            w
        }
        val left = if (shape.split) {
            (w - between - row).coerceAtLeast(0).coerceAtMost(maxOf(h, STEER_MIN.roundToPx()))
        } else {
            w
        }
        fun natural(index: Int, width: Int) =
            slots[index].measure(Constraints(minWidth = width, maxWidth = width))
        val controlsBox = natural(2, row)
        val steerBox = natural(3, if (shape.split) left else row)
        val doorsBox = natural(4, row)
        val aboutBox = slots[5].measure(Constraints(maxWidth = row))
        val steerRoom = if (steers) steerBox.height + NzSpacing.xs.roundToPx() else 0

        if (shape.split) {
            val size = minOf(left, h - steerRoom).coerceAtLeast(0)
            val coverBox = slots[1].measure(Constraints.fixed(left, size))
            val stack = controlsBox.height + doorsBox.height + aboutBox.height
            val total = left + between + row
            layout(w, h) {
                val x = (w - total) / 2
                val coverTop = (h - size - steerRoom) / 2
                coverBox.place(x, coverTop)
                if (steers) steerBox.place(x, coverTop + size + NzSpacing.xs.roundToPx())
                val right = x + left + between
                // The doors keep a little air under the play button when there is some.
                val air = ((h - stack) / 3).coerceIn(0, NzSpacing.m.roundToPx())
                var y = ((h - stack - air) / 2).coerceAtLeast(0)
                controlsBox.place(right, y)
                y += controlsBox.height + air
                doorsBox.place(right, y)
                y += doorsBox.height
                aboutBox.place(right + (row - aboutBox.width) / 2, y)
            }
        } else {
            val pad = NzSpacing.xxs.roundToPx() * 2
            fun lines(count: Int) = if (count == 0) 0 else (lineHeight * count).toPx().roundToInt() + pad
            var room = h - gap - controlsBox.height - steerRoom - doorsBox.height - aboutBox.height
            val showAbout = room >= 0
            if (!showAbout) room += aboutBox.height
            // The square: 80 % of a phone's width (62 % of a wide window's) and
            // 48 % of the room under the sung line — the SPA's `min(78vw, 42vh)`.
            fun wish(sung: Int) =
                minOf(w * shape.sleeve, (h - sung) * 0.48f)
            val sung = listOf(CUR_LYRIC_LINES, 1, 0).map(::lines)
                .first { it == 0 || room - it >= minOf(wish(it), COVER_FLOOR.toPx()) }
            val most = minOf(wish(sung), (room - sung).toFloat())
            val lyricBox = slots[0].measure(Constraints.fixed(w, sung))
            // The sleeve keeps its own fraction of a pixel when the width decides; a
            // sliver is no sleeve.
            val tallest = when {
                most < COVER_LEAST.toPx() -> 0
                w * shape.sleeve <= most -> ceil(most).toInt()
                else -> most.roundToInt()
            }
            val coverBox = slots[1].measure(Constraints(minWidth = w, maxWidth = w, maxHeight = tallest))
            val size = coverBox.height
            val stack = h - room + sung + size
            layout(w, h) {
                var y = ((h - stack) / 2f).roundToInt().coerceAtLeast(0)
                if (sung > 0) lyricBox.place(0, y)
                y += sung
                coverBox.place(0, y)
                y += size + gap
                controlsBox.place(0, y)
                y += controlsBox.height
                if (steers) {
                    steerBox.place(0, y + NzSpacing.xs.roundToPx())
                    y += steerRoom
                }
                doorsBox.place(0, y)
                y += doorsBox.height
                if (showAbout) aboutBox.place((w - aboutBox.width) / 2, y)
            }
        }
    }
}

/** Under this the sung line's box yields before the sleeve does. */
private val COVER_FLOOR = 140.dp

/** Under this there is no sleeve at all. */
private val COVER_LEAST = 48.dp

/** The controls' half on a wide, short window: six 48 dp doors at the least. */
private val CONTROLS_MIN = 328.dp
private val CONTROLS_MAX = 520.dp

/** What the Flow's steering needs under the sleeve. */
private val STEER_MIN = 232.dp

/**
 * The line being sung, over the sleeve — the web's `.cur-lyric` (P10, M16).
 *
 * **Its box is three lines tall whether a line is there or not.** It used to be
 * an `if`: the first line that landed inserted up to two lines of text above the
 * sleeve, and since the sleeve takes 48 % of the room LEFT under it, the cover
 * shrank and the whole centred block (names, rail, transport) jumped — at every
 * track that has words, a few seconds in. The web's box is `height: calc(3 *
 * 1.3 * 1.02rem)` for the same reason; here it is three of the style's own line
 * heights (font scale included), and the line is swapped INSIDE it (`NzSwap`,
 * 140 ms + 4 dp, the old line gone in the same frame — M7).
 */
@Composable
private fun CurrentLyric(line: String?) {
    val style = Sillon.type.titleSmall
    Box(
        Modifier
            // [PlayerBlock] hands it its height: three lines, one or none.
            .fillMaxSize()
            .padding(horizontal = NzSpacing.s, vertical = NzSpacing.xxs)
            .testTag(CUR_LYRIC_TAG),
        contentAlignment = Alignment.Center,
    ) {
        NzSwap(targetState = line.orEmpty(), label = "player-lyric") { shown ->
            val text = shown as String
            if (text.isNotBlank()) {
                Text(
                    text = text,
                    style = style,
                    color = Sillon.colors.acText,
                    maxLines = CUR_LYRIC_LINES,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

/** `.cur-lyric`'s three lines. */
private const val CUR_LYRIC_LINES = 3

/** The lyric line's reserved box, for the test that holds its height. */
internal const val CUR_LYRIC_TAG = "player-current-lyric"

/**
 * The bars under the transport — `MobileNowPlaying.svelte`'s `stripViz`: a 40 dp
 * band, drawn only when the visualiser's mode is `bars` (eco resolves it to `off`,
 * so eco draws nothing), in ONE flat colour from the theme (`bars.js#flat`).
 *
 * The mode is read once per opening, off the main thread: it is one local read in
 * `nz-viz`, and a change in Réglages is seen the next time the sheet opens. With
 * no native core (a JVM test) or any other mode, the space stays the spacer it
 * was, so the column is unchanged.
 */
@Composable
private fun StripViz(playing: Boolean) {
    val service = remember { fr.neezer.mobile.feature.viz.VizCore.service() }
    // The last answer paints the first frame (`NowPlayingHost` reads it once at
    // start, [StripVizMemo]): a band that appeared a moment after the player opened
    // pushed the doors and « À propos » down by 32 dp. The read still runs on
    // every opening, so a change in Réglages is seen the next time.
    LaunchedEffect(service) { StripVizMemo.refresh(service) }
    val read = StripVizMemo.settings
    if (service == null || read == null || read.mode != "bars") {
        Spacer(Modifier.height(NzSpacing.xl))
        return
    }
    Spacer(Modifier.height(NzSpacing.s))
    fr.neezer.mobile.feature.viz.VizSurface(
        mode = "bars",
        modifier = Modifier
            .fillMaxWidth()
            .height(40.dp)
            .padding(horizontal = NzSpacing.s),
        service = service,
        intensity = read.intensity.toFloat(),
        fps = read.fps.toInt(),
        playing = playing,
        layout = "strip",
        view = "strip",
    )
    Spacer(Modifier.height(NzSpacing.s))
}

/**
 * The visualiser settings the strip needs, read off the main thread and KEPT for
 * the process: the player opens on the answer it had, instead of drawing a 24 dp
 * spacer and then growing a 56 dp band under the finger.
 */
internal object StripVizMemo {
    var settings: uniffi.nz_ffi.VizSettingsData? by mutableStateOf(null)
        private set

    suspend fun refresh(service: fr.neezer.mobile.feature.viz.VizService?) {
        if (service == null) return
        val read = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { service.settings() }.getOrNull()
        }
        if (read != null) settings = read
    }
}

/** The header: collapse, what is playing, the room's chips, the ⋯ menu. */
@Composable
internal fun PlayerHeader(
    state: NowPlayingModel.State,
    model: NowPlayingModel,
    nav: NzNavigator,
    onClose: () -> Unit,
    wide: Boolean,
    onStatusLayout: ((androidx.compose.ui.text.TextLayoutResult) -> Unit)? = null,
) {
    val colors = Sillon.colors
    // An episode's chapter line. On a phone it is a row of its own under the
    // header: beside the rate, the moon and the badge a 360 dp header leaves
    // ~60 dp, and the line read « Chapitre 2 · Le … » (the capture). On a wide
    // window it stays the centre's `.ctx-s`, as on the web.
    val episodeTap = state.current?.isEpisode == true && playbackStatus(state) == null
    // The row is the episode's, not the status's: it used to vanish while the
    // episode buffered (« Chargement… ») and the whole column jumped 48 dp.
    val lineBelow = state.current?.isEpisode == true && !wide
    Column(Modifier.fillMaxWidth()) {
    HeaderRow {
        NzIconButton(
            glyph = NzGlyph.ChevronDown,
            contentDescription = "Réduire le lecteur",
            onClick = onClose,
            size = 24.dp,
        )
        // An episode's centre is one button onto « À propos » (the web's `.ctx-b`):
        // the whole block, so the target is 48 dp and not the 14 dp line.
        Column(
            Modifier
                .fillMaxWidth()
                .then(
                    if (episodeTap && !lineBelow) {
                        Modifier
                            .heightIn(min = NzMinTouchTarget)
                            .clickable(role = Role.Button, onClickLabel = "Ouvrir À propos de l'épisode") {
                                NowPlayingState.showPane(Pane.About)
                            }
                    } else {
                        Modifier
                    },
                ),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            val key = state.current?.key
            val episode = state.current?.isEpisode == true
            LaunchedEffect(key, state.playing) {
                if (key != null && !episode) model.loadStyle(key, state.playing)
            }
            LaunchedEffect(key) {
                if (key != null && episode) model.loadChapters(key)
            }
            val status = playbackStatus(state)
            // `.ctx-s`: the genre when nothing more urgent is said; an episode's
            // is its chapter, a button onto « À propos ».
            val ctx = when {
                status != null -> null
                episode -> null
                state.styleKey == key -> state.style
                else -> null
            }
            val chapters = status == null && episode && !lineBelow
            // The line under « EN LECTURE » holds its place (one line, M16): the
            // genre lands a moment after the title, and it used to push the label
            // up half a line. What it says is swapped in place (140 ms).
            val slot = when {
                status != null -> "status:$status"
                chapters -> "chapters"
                ctx != null -> "ctx:$ctx"
                else -> ""
            }
            val ctxStyle = Sillon.type.labelMono.copy(
                letterSpacing = androidx.compose.ui.unit.TextUnit(0.04f, androidx.compose.ui.unit.TextUnitType.Em),
                lineHeight = 14.sp,
            )
            // One line of the genre's own type, as the text measures it (font
            // padding included): a 14 sp guess left 2 dp of jump.
            val measurer = rememberTextMeasurer()
            val oneLine = with(LocalDensity.current) {
                remember(ctxStyle, this) { measurer.measure("Ag", ctxStyle).size.height.toDp() }
            }
            // With nothing under it the label sits in the middle of the row, as the
            // web's `.ctx` centres a lone `.ctx-k`; the line keeps its height, so
            // when the genre lands the label GLIDES up half a line (a layer
            // translation, no layout per frame — M10) instead of jumping.
            val dropPx = with(LocalDensity.current) { oneLine.toPx() / 2f }
            val labelDrop by animateFloatAsState(
                targetValue = if (slot.isEmpty()) dropPx else 0f,
                animationSpec = Sillon.motion.displace(NzDur.Fast),
                label = "player-label-drop",
            )
            // « En lecture » on a wide window; on a phone the sheet IS the player,
            // and at 200 % the label is the first thing to squeeze the chips — so
            // the line that stays is the one with information in it: what the
            // player is doing (« Chargement… », the cause of a fault).
            // « En lecture » over the status, on a phone too: the web's header
            // (`MobileNowPlaying.svelte`'s `.ctx`) — the row felt empty without it.
            // Whole or not at all: at 360 dp and 130 % the chips leave room for
            // « EN » only, and half a word reads as a bug (the first capture).
            var labelFits by remember { mutableStateOf(true) }
            Text(
                // `.ctx-k`: « Flow » while the Flow plays, else « En lecture ».
                text = if (state.snapshot?.contextKind == "flow") "FLOW" else "EN LECTURE",
                style = Sillon.type.labelMono,
                color = colors.dim,
                maxLines = 1,
                softWrap = false,
                onTextLayout = { labelFits = !it.hasVisualOverflow },
                modifier = Modifier
                    .alpha(if (labelFits) 1f else 0f)
                    .graphicsLayer { translationY = labelDrop },
            )
            Box(Modifier.heightIn(min = oneLine), contentAlignment = Alignment.Center) {
                NzSwap(targetState = slot, label = "player-context") { shown ->
                    val said = shown as String
                    when {
                        said.startsWith("status:") -> Text(
                            text = said.removePrefix("status:"),
                            style = Sillon.type.mono,
                            color = colors.acText,
                            maxLines = 2,
                            textAlign = TextAlign.Center,
                            overflow = TextOverflow.Ellipsis,
                            onTextLayout = onStatusLayout ?: {},
                        )
                        said == "chapters" -> EpisodeContext(
                            chapters = if (state.chaptersKey == key) state.chapters else emptyList(),
                            model = model,
                        )
                        said.startsWith("ctx:") -> Text(
                            text = said.removePrefix("ctx:"),
                            style = ctxStyle,
                            color = colors.tx,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(NzSpacing.xxs),
        ) {
        // The room's chips, in the SPA's order (§9): the episode's speed, the
        // sleep timer, then the quality badge — each a 44 dp target whatever the
        // glyph's own size.
        state.speedRate?.let { rate -> SpeedChip(rate = rate, model = model) }
        SleepButton(sleep = state.sleep, model = model)
        QualityButton(quality = state.quality, model = model)
        NzIconButton(
            glyph = NzGlyph.MoreVertical,
            contentDescription = "Plus d'options",
            onClick = {
                val now = state.current ?: return@NzIconButton
                fr.neezer.mobile.feature.trackactions.TrackActions.open(
                    row = nowPlayingRow(now),
                    nav = nav,
                    // An episode playing here: the web's « Marquer cette position »
                    // and « Ouvrir le podcast » (`trackmenu.js#episodeMenu`).
                    context = fr.neezer.mobile.feature.trackactions.TrackActionsContext(
                        surface = "player",
                        index = state.index,
                        currentIndex = state.index,
                        episode = now.isEpisode,
                        episodePlaying = now.isEpisode,
                        channelId = now.channelId.takeIf { now.isEpisode },
                        markPosition = if (now.isEpisode) model::markPosition else null,
                    ),
                )
            },
        )
        }
    }
    if (lineBelow) {
        val key = state.current?.key
        Box(
            Modifier
                .fillMaxWidth()
                .heightIn(min = NzMinTouchTarget)
                .clip(RoundedCornerShape(NzRadius.field))
                .clickable(role = Role.Button, onClickLabel = "Ouvrir À propos de l'épisode") {
                    NowPlayingState.showPane(Pane.About)
                }
                .padding(horizontal = NzSpacing.m),
            contentAlignment = Alignment.Center,
        ) {
            EpisodeContext(
                chapters = if (state.chaptersKey == key) state.chapters else emptyList(),
                model = model,
                lines = 1,
            )
        }
    }
    }
}

/**
 * The header's three parts: the chevron, what is playing, the chips. The middle one
 * is centred on the WINDOW when the chips leave it [CONTEXT_MIN]; on a phone they do
 * not, and it takes the room between them. The choice is the chips' and never the
 * text's: a genre that lands moves nothing sideways.
 */
@Composable
private fun HeaderRow(content: @Composable () -> Unit) {
    Layout(content = content, modifier = Modifier.fillMaxWidth()) { slots, constraints ->
        val gap = NzSpacing.xxs.roundToPx()
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val start = slots[0].measure(loose)
        val end = slots[2].measure(loose.copy(maxWidth = (constraints.maxWidth - start.width).coerceAtLeast(0)))
        val even = constraints.maxWidth - 2 * (maxOf(start.width, end.width) + gap)
        val centred = even >= CONTEXT_MIN.roundToPx()
        val room = if (centred) even else constraints.maxWidth - start.width - end.width - 2 * gap
        val middle = slots[1].measure(loose.copy(maxWidth = room.coerceAtLeast(0)))
        val height = maxOf(start.height, end.height, middle.height)
        layout(constraints.maxWidth, height) {
            start.place(0, (height - start.height) / 2)
            val x = if (centred) (constraints.maxWidth - middle.width) / 2 else start.width + gap
            middle.place(x, (height - middle.height) / 2)
            end.place(constraints.maxWidth - end.width, (height - end.height) / 2)
        }
    }
}

/** « EN LECTURE » and a genre: under this the middle would be a word cut short. */
private val CONTEXT_MIN = 160.dp

/** What a reader hears on the player's title: a long press opens its « À propos ». */
internal const val TITLE_INFO_LABEL = "À propos du titre"

/** The title, the names, and the heart (MB10's own optimistic `like`/`unlike`). */
@Composable
private fun TrackLine(state: NowPlayingModel.State, model: NowPlayingModel, nav: NzNavigator, compact: Boolean) {
    val colors = Sillon.colors
    val now = state.current
    val scope = rememberCoroutineScope()
    val screens = remember { NowPlayingCore.screens() }
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        // P7: the names swap on the track's KEY — the old ones go in the same
        // frame, the new ones fade in with 4 dp of rise (the mini bar's `NzSwap`).
        // A re-emit of the same title plays nothing (M6).
        NzSwap(targetState = now?.key ?: "", modifier = Modifier.weight(1f), label = "player-track") {
            val albumId = now?.albumId
            // A tap opens the album; a long press, what the title IS — its
            // « À propos » (credits, the artist, what sounds alike).
            val titleDoor = when {
                now == null -> Modifier
                albumId != null -> Modifier.combinedClickable(
                    role = Role.Button,
                    onLongClickLabel = TITLE_INFO_LABEL,
                    onLongClick = { NowPlayingState.showPane(Pane.About) },
                    onClick = { nav.go(uniffi.nz_ffi.AppLink.Album(albumId)) },
                )
                else -> Modifier.pointerInput(now.key) {
                    detectTapGestures(onLongPress = { NowPlayingState.showPane(Pane.About) })
                }.semantics {
                    onLongClick(label = TITLE_INFO_LABEL) {
                        NowPlayingState.showPane(Pane.About)
                        true
                    }
                }
            }
            Text(
                text = now?.title ?: "Rien en lecture",
                // The web's `.t`: 30 px, 800, -0.03em, 1.12 — the page title's 32/700
                // read heavier and squeezed the heart and the radio.
                style = Sillon.type.displaySmall.copy(
                    // One size down on a phone lying on its side: the height is
                    // the controls'.
                    fontSize = if (compact) 22.sp else 30.sp,
                    fontWeight = androidx.compose.ui.text.font.FontWeight.W800,
                    lineHeight = if (compact) 25.sp else 33.6.sp,
                ),
                color = colors.tx,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                // One height for every title, like the web's `.t` box (line-height
                // 1.12, whatever the glyphs): Android sized the line on its tallest
                // glyph, 48 dp for « Étoile demain », 42 for « Soleil » (release
                // APK, run 47306626875), so the artist line moved 6 dp between two
                // titles and a short one fell under the 48 dp floor of a door. The
                // glyphs sit at the BOTTOM of the box: the room goes above, the title
                // stays as close to its artist as the web's.
                modifier = titleDoor.heightIn(min = NzMinTouchTarget).wrapContentHeight(Alignment.Bottom),
            )
            // The web's `ArtistLine`: each credited name opens ITS artist's page
            // (« A feat. B »: B opens B), a long press its menu; the shell's
            // navigator closes the player on the way (`ArtistLine`'s `navigate`).
            NzArtistLine(
                line = now?.artists ?: "",
                people = nowPeople(now),
                style = Sillon.type.body.copy(fontSize = 15.sp),
                color = colors.dim,
                onOpen = { person -> nav.go(uniffi.nz_ffi.AppLink.Artist(person.id)) },
            )
        }
        // « Radio », one tap from the title (reported: too hard to find in the
        // menu). The title being heard goes on; the station follows it.
        if (now != null && !now.isEpisode) {
            NzIconButton(
                glyph = NzGlyph.Radio,
                contentDescription = "Lancer la radio de ce titre",
                onClick = {
                    if (model.startRadio()) {
                        fr.neezer.mobile.designsystem.NzToasts.show(text = "Radio lancée")
                    }
                },
            )
        }
        // The hearts' one truth: a title liked from a list is lit here, and a
        // tap here lights every list behind (the snapshot's own flag is the
        // fallback; it used to be the only source and stayed empty).
        val liked = rememberLiked(now?.key.orEmpty(), now?.liked == true)
        GlyphIconButton(
            glyph = if (liked) NzGlyph.HeartFilled else NzGlyph.Heart,
            contentDescription = if (liked) "Retirer des favoris" else "Ajouter aux favoris",
            onClick = {
                val key = now?.key?.takeIf { it.isNotEmpty() } ?: return@GlyphIconButton
                val target = screens ?: return@GlyphIconButton
                val next = !NzLikes.liked(key, now.liked)
                // Optimistic: the glyph flips in this frame; a failure says why,
                // puts it back and offers the SAME write again (rule 3).
                NzLikes.touch(key, next)
                fun write() {
                    scope.launch {
                        runCatching { if (next) target.like(key) else target.unlike(key) }
                            .onFailure {
                                if (NzLikes.liked(key, now.liked) != next) return@onFailure
                                NzLikes.touch(key, !next)
                                fr.neezer.mobile.designsystem.NzToasts.show(
                                    text = NowPlayingCore.cause(it),
                                    actionLabel = "Réessayer",
                                    onAction = {
                                        NzLikes.touch(key, next)
                                        write()
                                    },
                                )
                            }
                    }
                }
                write()
            },
            size = 24.dp,
            tint = if (liked) colors.hrt else colors.dim,
        )
    }
}

/**
 * An episode's `.ctx-b`: the chapter under the playhead (the header's centre
 * is the button onto « À propos »). The line follows the playhead through a derived state, so
 * the header re-composes when the CHAPTER changes, not on every frame.
 */
@Composable
private fun EpisodeContext(chapters: List<uniffi.nz_ffi.ChapterData>, model: NowPlayingModel, lines: Int = 2) {
    val position by model.position.collectAsState()
    val line by remember(chapters) { derivedStateOf { chapterLine(chapters, position.positionS) } }
    // « À propos » until the chapters land, then the chapter under the playhead:
    // each new line is swapped in place (140 ms), never cut in.
    NzSwap(targetState = line, label = "player-chapter") { shown ->
        Text(
            text = shown as String,
            style = Sillon.type.labelMono.copy(
                letterSpacing = androidx.compose.ui.unit.TextUnit(0.04f, androidx.compose.ui.unit.TextUnitType.Em),
                lineHeight = 14.sp,
            ),
            color = Sillon.colors.tx,
            maxLines = lines,
            textAlign = TextAlign.Center,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * The episode's chapter marks on the rail (`ChapterTicks.svelte`): a 2 dp × 6 dp
 * notch per chapter start inside the episode, ringed in the page's ground so it
 * reads over the played part too. Drawn only when there are at least 7 dp per
 * mark — closer, they are a comb.
 */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.chapterTicks(
    chapters: List<uniffi.nz_ffi.ChapterData>,
    duration: Double,
    ink: androidx.compose.ui.graphics.Color,
    ground: androidx.compose.ui.graphics.Color,
) {
    if (duration <= 0.0) return
    val marks = chapters.filter { it.start.toDouble() > 0.0 && it.start.toDouble() < duration }
    if (marks.isEmpty() || size.width / marks.size < 7.dp.toPx()) return
    val w = 2.dp.toPx()
    val h = 6.dp.toPx()
    val ring = 1.dp.toPx()
    val top = (size.height - h) / 2f
    for (mark in marks) {
        val x = (size.width * (mark.start.toDouble() / duration)).toFloat()
        drawRect(ground, androidx.compose.ui.geometry.Offset(x - w / 2f - ring, top - ring),
            androidx.compose.ui.geometry.Size(w + 2 * ring, h + 2 * ring))
        drawRect(ink.copy(alpha = ink.alpha * 0.7f), androidx.compose.ui.geometry.Offset(x - w / 2f, top),
            androidx.compose.ui.geometry.Size(w, h))
    }
}

/** Half the thumb: what the rail keeps at each end, so a title at 0:00 has its thumb clear of the time. */
private val THUMB_RADIUS = 7.5.dp

/**
 * The rail: played on the accent, buffered in a lighter ink, the rest a hairline.
 *
 * **The position is read in the DRAW phase only** (audit N24): a move of the
 * playhead re-draws one node, it re-composes and re-lays out nothing; the two times
 * re-compose when their second changes. And it is read as often as the drawing can
 * change ([railReadMs]), not once per frame: a 3 min 35 title moves its playhead by
 * about 4 px a second, for 60 to 120 reads. A finger does not wait for a read:
 * [scrubbing] is drawn on the frame of its move.
 */
@Composable
private fun SeekRail(
    state: NowPlayingModel.State,
    model: NowPlayingModel,
    lyrics: LyricsModel.State?,
    live: Boolean,
) {
    val colors = Sillon.colors
    val scrubbing = remember { mutableStateOf<Float?>(null) }
    var railPx by remember { mutableIntStateOf(0) }
    val duration = state.durationS
    val words by rememberUpdatedState(lyrics)

    // No read at all once the surface is gone (the acceptance's count).
    LaunchedEffect(live, state.current?.key, state.playing, duration, railPx) {
        if (!live) return@LaunchedEffect
        if (state.playing) {
            model.followPosition(railReadMs(duration, railPx)) { words?.msToNextLine(it) }
        } else {
            // Paused: the position cannot move (a seek writes it itself): one read.
            model.framePosition(drawn = true)
        }
    }

    // Read by the draw and by the two times, never by this composition.
    val playhead = remember(model, duration) {
        { (scrubbing.value?.toDouble() ?: model.positionNow()).coerceIn(0.0, duration.coerceAtLeast(0.0)) }
    }
    val position = model.position.collectAsState()
    val second = remember(playhead) {
        derivedStateOf {
            position.value
            playhead().toInt()
        }
    }

    Row(
        Modifier.fillMaxWidth().height(NzMinTouchTarget),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        Elapsed(second, duration)
        val chapters = if (state.current?.isEpisode == true && state.chaptersKey == state.current?.key) {
            state.chapters
        } else {
            emptyList()
        }
        Box(
            Modifier
                .weight(1f)
                .height(NzMinTouchTarget)
                .onSizeChanged { railPx = it.width }
                .railSemantics(second, duration, model)
                .pointerInput(duration) {
                    if (duration <= 0.0) return@pointerInput
                    detectTapGestures { offset -> model.seek(railShare(offset.x) * duration) }
                }
                .pointerInput(duration) {
                    if (duration <= 0.0) return@pointerInput
                    detectHorizontalDragGestures(
                        onDragStart = { offset -> scrubbing.value = (railShare(offset.x) * duration).toFloat() },
                        onDragEnd = {
                            scrubbing.value?.let { model.seek(it.toDouble()) }
                            scrubbing.value = null
                        },
                        onDragCancel = { scrubbing.value = null },
                    ) { change, _ ->
                        scrubbing.value = (railShare(change.position.x) * duration).toFloat()
                    }
                }
                .drawBehind {
                    val now = position.value
                    val played = if (duration > 0.0) (playhead() / duration).toFloat() else 0f
                    val buffered = if (duration > 0.0) {
                        (now.bufferedS / duration).toFloat().coerceIn(played, 1f)
                    } else {
                        played
                    }
                    val thumb = THUMB_RADIUS.toPx()
                    val run = size.width - 2 * thumb
                    val groove = 6.dp.toPx()
                    fun bar(end: Float, ink: Color) = drawRoundRect(
                        color = ink,
                        topLeft = Offset(0f, (size.height - groove) / 2f),
                        size = Size(end, groove),
                        cornerRadius = CornerRadius(groove / 2f),
                    )
                    bar(size.width, colors.ln)
                    bar(if (buffered >= 1f) size.width else thumb + run * buffered, colors.tx.copy(alpha = 0.42f))
                    bar(thumb + run * played, colors.acMark)
                    if (chapters.isNotEmpty()) {
                        inset(thumb, (size.height - 8.dp.toPx()) / 2f) {
                            chapterTicks(chapters, duration, colors.dim, colors.bg)
                        }
                    }
                    // The thumb's centre follows the position (the SPA's 15 px thumb).
                    drawCircle(colors.tx, thumb, Offset(thumb + run * played, size.height / 2f))
                },
        )
        TimeEnd(second, duration)
    }
}

/** The share of the title under [x], on the thumb's own run. */
private fun PointerInputScope.railShare(x: Float): Float {
    val thumb = THUMB_RADIUS.toPx()
    return ((x - thumb) / (size.width - 2 * thumb).coerceAtLeast(1f)).coerceIn(0f, 1f)
}

/**
 * How long the playhead may go unread: the time it takes to move by HALF a pixel
 * of the rail, four times a second at the least (the times, the buffer, `busy`).
 */
internal fun railReadMs(durationS: Double, railPx: Int): Long =
    if (durationS <= 0.0 || railPx <= 0) RAIL_READ_MAX_MS
    else (durationS * 1000.0 / (railPx * 2)).toLong().coerceIn(READ_FLOOR_MS, RAIL_READ_MAX_MS)

private const val RAIL_READ_MAX_MS = 250L

/** The left time, in the room of the title's own length: the rail never moves past 9:59. */
@Composable
private fun Elapsed(second: State<Int>, duration: Double) {
    Box(contentAlignment = Alignment.CenterEnd) {
        Text(
            nzDuration(duration.toInt()),
            style = Sillon.type.mono,
            maxLines = 1,
            modifier = Modifier.alpha(0f).clearAndSetSemantics {},
        )
        Text(nzDuration(second.value), style = Sillon.type.mono, color = Sillon.colors.dim, maxLines = 1)
    }
}

/** What TalkBack reads and turns: a slider in seconds, its place said in words. */
private fun Modifier.railSemantics(second: State<Int>, duration: Double, model: NowPlayingModel): Modifier =
    semantics {
        contentDescription = "Position dans le titre"
        val total = duration.toInt()
        if (total > 0) {
            val at = second.value.coerceIn(0, total)
            stateDescription = "${spokenTime(at)} sur ${spokenTime(total)}"
            // Twenty steps: one swipe up or down is a twentieth of the title.
            progressBarRangeInfo = ProgressBarRangeInfo(at.toFloat(), 0f..total.toFloat())
            setProgress { target ->
                model.seek(target.coerceIn(0f, total.toFloat()).toDouble())
                true
            }
        }
    }

/** « 1 minute 12 secondes »: a time read aloud, never « une heure douze ». */
internal fun spokenTime(seconds: Int): String {
    val s = seconds.coerceAtLeast(0)
    fun part(n: Int, unit: String) = if (n > 0) "$n $unit${if (n > 1) "s" else ""}" else null
    return listOfNotNull(part(s / 3600, "heure"), part(s % 3600 / 60, "minute"), part(s % 60, "seconde"))
        .joinToString(" ").ifEmpty { "0 seconde" }
}

/** Shuffle, previous, play/pause (68 dp), next, repeat. */
@Composable
private fun Transport(state: NowPlayingModel.State, model: NowPlayingModel, compact: Boolean) {
    val colors = Sillon.colors
    Row(
        Modifier.fillMaxWidth().padding(top = if (compact) 0.dp else NzSpacing.xs),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        NzIconButton(
            glyph = NzGlyph.Shuffle,
            contentDescription = if (state.shuffle) "Aléatoire activé" else "Aléatoire",
            onClick = { model.setShuffle(!state.shuffle) },
            selected = state.shuffle,
            size = 22.dp,
        )
        NzIconButton(
            glyph = NzGlyph.Prev,
            contentDescription = "Précédent",
            onClick = { model.prev() },
            size = 30.dp,
        )
        Box(
            Modifier
                .size(if (compact) 60.dp else 68.dp)
                .clip(CircleShape)
                .background(colors.btn)
                .clickable(role = Role.Button) { model.toggle() },
            contentAlignment = Alignment.Center,
        ) {
            NzGlyphSwap(
                glyph = if (state.wantsPlay) NzGlyph.Pause else NzGlyph.Play,
                contentDescription = if (state.wantsPlay) "Pause" else "Lecture",
                size = 28.dp,
                tint = colors.onbtn,
            )
        }
        NzIconButton(
            glyph = NzGlyph.Next,
            contentDescription = "Suivant",
            onClick = { model.next() },
            size = 30.dp,
        )
        NzIconButton(
            glyph = if (state.repeat == Repeat.ONE) NzGlyph.Repeat1 else NzGlyph.Repeat,
            contentDescription = repeatLabel(state.repeat),
            onClick = { model.cycleRepeat() },
            selected = state.repeat != Repeat.OFF,
            size = 22.dp,
        )
    }
}

/**
 * The thumb row (§9): add to a playlist, the words, what is left of the queue,
 * and the two doors the other lots own.
 *
 * `party` and `remote` are SLOTS: MB20's `PartyButton()` and MB19's
 * `RemoteButton()`, both an [NzIconButton] and therefore a 48 dp target by
 * themselves — the row wraps them in a 48 dp box and adds NO padding, because an
 * 8 dp pad on each side leaves the button 32 dp to live in and a thumb that aims
 * at it misses (measured on the M5 capture).
 *
 * **Five doors, and the words yield before a target does.** On a 360 dp phone the
 * row has 320 dp; three icon doors and the two word doors need 296 dp at a 100 %
 * font scale, and 390 dp at 200 %. Two 48 dp targets and a label cannot share
 * that line, so the words become glyphs when they no longer fit (the doors keep
 * their contentDescription, so TalkBack still reads « Paroles » and « File
 * d'attente »). The third answer — letting Compose shrink the last control — is
 * the bug the M5 measurement found: the chevron fell to ~20 dp.
 */
@Composable
private fun Doors(
    state: NowPlayingModel.State,
    nav: NzNavigator,
    party: (@Composable () -> Unit)?,
    remote: (@Composable () -> Unit)?,
    /** « À propos » as a door of the row: a phone on its side has no line under it. */
    about: Boolean = false,
) {
    val colors = Sillon.colors
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    // An episode has no lyrics: no « Paroles » door (`{#if !podcast}`).
    val episode = state.current?.isEpisode == true
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // The words in the type scale IN FORCE: at 200 % the measurer answers
        // double, which is exactly the case the screenshot bench renders.
        val words = with(density) {
            ((if (episode) 0 else measurer.measure("Paroles", Sillon.type.label).size.width) +
                measurer.measure("File · ${state.upcoming}", Sillon.type.label).size.width).toDp()
        }
        val icons = 1 + (if (party != null) 1 else 0) + (if (remote != null) 1 else 0) + (if (about) 1 else 0)
        val needed = NzMinTouchTarget * icons + words + NzSpacing.s * 4 + NzSpacing.xs * (icons + 1)
        val labelled = maxWidth >= needed
        Row(
            Modifier.fillMaxWidth().padding(vertical = if (about) 0.dp else NzSpacing.xxs),
            horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // A pane of glass like the two word doors (the web's `.fb`): a bare
            // glyph beside them read as a floating icon over the sleeve.
            Door(
                contentDescription = "Ajouter à une playlist",
                onClick = {
                    val now = state.current ?: return@Door
                    // `MobileNowPlaying.svelte`: the picker at once, not the menu.
                    fr.neezer.mobile.feature.trackactions.TrackActions.openPicker(
                        row = nowPlayingRow(now),
                        nav = nav,
                        context = fr.neezer.mobile.feature.trackactions.TrackActionsContext(
                            surface = "player",
                            index = state.index,
                            currentIndex = state.index,
                        ),
                    )
                },
            ) {
                Icon(NzGlyph.Plus, size = 22.dp, tint = colors.tx)
            }
            if (party != null) Box(Modifier.width(NzMinTouchTarget)) { party() }
            if (remote != null) Box(Modifier.width(NzMinTouchTarget)) { remote() }
            if (!episode) Door(contentDescription = "Paroles", onClick = { NowPlayingState.showPane(Pane.Lyrics) }) {
                if (labelled) {
                    Text(
                        "Paroles",
                        style = Sillon.type.label,
                        color = colors.tx,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Clip,
                    )
                } else {
                    Icon(NzGlyph.Music, size = 20.dp, tint = colors.dim)
                }
            }
            Door(
                contentDescription = "File d'attente",
                onClick = { NowPlayingState.showPane(Pane.Queue) },
            ) {
                if (labelled) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(NzSpacing.xxs),
                    ) {
                        Text("File ·", style = Sillon.type.label, color = colors.tx, maxLines = 1, softWrap = false)
                        Text("${state.upcoming}", style = Sillon.type.mono, color = colors.dim, maxLines = 1)
                    }
                } else {
                    Icon(NzGlyph.Queue, size = 20.dp, tint = colors.dim)
                }
            }
            if (about) {
                Door(contentDescription = "À propos du titre", onClick = { NowPlayingState.showPane(Pane.About) }) {
                    Icon(NzGlyph.ChevronUp, size = 20.dp, tint = colors.dim)
                }
            }
        }
    }
}

/**
 * « À propos » — the line UNDER the thumb row, the SPA's `.peek`
 * (`MobileNowPlaying.svelte`).
 *
 * It is not a door of the row for a measured reason: six 48 dp targets on a
 * 360 dp phone ask 348 dp of the 320 usable, and a `Row` that overflows shrinks
 * its last child instead of clipping — the chevron fell to ~20 dp (M5's own
 * capture, `mb11-encre-360dp-lecteur.png`). Under the row, the five remaining
 * doors fit in 296 dp and this control keeps its 48 dp.
 *
 * The look is the SPA's `.peek`: a glass pill 26 % of the first tier, the
 * specular hairline on its top edge, the mono label in small capitals and the
 * chevron that says "there is more below".
 */
@Composable
private fun AboutPeek() {
    val colors = Sillon.colors
    val shape = RoundedCornerShape(NzRadius.pill)
    Row(
        modifier = Modifier
            .padding(top = NzSpacing.xs)
            .heightIn(min = NzMinTouchTarget)
            .clip(shape)
            .background(colors.s1.copy(alpha = 0.26f))
            // A 1 dp border costs no size in Compose (it is painted inside the
            // bounds): the ring the SPA draws as an inset shadow.
            .border(1.dp, colors.tx.copy(alpha = 0.07f), shape)
            .clickable(role = Role.Button) { NowPlayingState.showPane(Pane.About) }
            .semantics { contentDescription = "À propos du titre" }
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(NzGlyph.ChevronUp, size = 16.dp, tint = colors.dim)
        Text(
            "À propos".uppercase(),
            style = Sillon.type.labelMono,
            color = colors.dim,
            maxLines = 1,
            softWrap = false,
        )
    }
}

/**
 * One door of the thumb row: a 48 dp target of glass, the SPA's `.fb`.
 *
 * The fill is the first glass tier at 34 % with a hairline on its top edge — a
 * control over a photograph, not a floating glyph, and never a Material button on
 * a Sillon surface.
 */
@Composable
private fun Door(
    contentDescription: String,
    onClick: () -> Unit,
    content: @Composable () -> Unit,
) {
    val colors = Sillon.colors
    Box(
        modifier = Modifier
            .widthIn(min = NzMinTouchTarget)
            .heightIn(min = NzMinTouchTarget)
            .clip(RoundedCornerShape(NzRadius.field))
            .background(colors.s1.copy(alpha = 0.34f))
            // The web's inset ring (`--tx` at 8 %): what makes the 44 dp door read
            // as a control over a photograph. A border paints inside the bounds.
            .border(1.dp, colors.tx.copy(alpha = 0.08f), RoundedCornerShape(NzRadius.field))
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { this.contentDescription = contentDescription }
            .padding(horizontal = NzSpacing.s),
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}

/** The line under the header: what the player is DOING, or nothing when idle. */
internal fun playbackStatus(state: NowPlayingModel.State): String? = when (state.snapshot?.state) {
    PlayState.BUFFERING -> "Chargement…"
    PlayState.ENDED -> "Fin de la file"
    else -> state.snapshot?.error?.takeIf { it.isNotBlank() }
}

/** The repeat glyph's own sentence, so TalkBack never reads a bare icon. */
internal fun repeatLabel(repeat: Repeat): String = when (repeat) {
    Repeat.OFF -> "Répéter : désactivé"
    Repeat.ALL -> "Répéter : toute la file"
    Repeat.ONE -> "Répéter : ce titre"
}
