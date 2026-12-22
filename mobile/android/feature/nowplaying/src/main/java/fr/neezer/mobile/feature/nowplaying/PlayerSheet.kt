package fr.neezer.mobile.feature.nowplaying

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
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
 * - it does not count the position: [PlayerColumn]'s frame loop reads it once per
 *   visible frame and stops when the surface leaves, so "0 FFI calls with the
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
     * Whether the rail reads the engine's position on every frame. A screenshot
     * bench hands `false`: an image has no player to read, and a frame loop that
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
            val wide = maxWidth >= 640.dp
            val showSide = maxWidth >= 900.dp
            val showLyrics = maxWidth >= 1100.dp
            if (wide) {
                Row(Modifier.fillMaxSize()) {
                    // The column is there for every title once the window is wide
                    // enough: it used to come and go with the words (`!none`), and
                    // the player's own column changed width under the sleeve. A
                    // title without words says so inside it (`LyricsView`).
                    if (showLyrics && lyricsState != null) {
                        Column(
                            Modifier
                                .widthIn(min = 240.dp, max = 300.dp)
                                .fillMaxHeight()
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
                        PlayerColumn(state, model, nav, lyricsState, onClose, wide = true, liveReads, party, remote)
                    }
                    if (showSide) {
                        SideColumn(state, model, nav, about, Modifier.width(360.dp))
                    }
                }
            } else {
                PlayerColumn(state, model, nav, lyricsState, onClose, wide = false, liveReads, party, remote)
            }
        }
    }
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
    wide: Boolean,
    liveReads: Boolean,
    party: (@Composable () -> Unit)?,
    remote: (@Composable () -> Unit)?,
) {
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val visible = lifecycleState.isAtLeast(Lifecycle.State.STARTED)

    // The rail reads the position once per visible FRAME, and touches no binding
    // at all once the surface is gone (the acceptance's count).
    LaunchedEffect(visible, state.current?.key, liveReads, state.playing) {
        if (!visible || !liveReads) return@LaunchedEffect
        if (!state.playing) {
            // Paused: the position cannot move (a seek writes it itself): one read, no frame loop.
            model.framePosition(drawn = true)
            return@LaunchedEffect
        }
        while (true) {
            androidx.compose.runtime.withFrameNanos { }
            model.framePosition(drawn = true)
        }
    }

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
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = if (wide) NzSpacing.xl else NzSpacing.pageX)
            .padding(top = if (wide) NzSpacing.xl else NzSpacing.xxs, bottom = NzSpacing.xs),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        PlayerHeader(state, model, nav, onClose, wide)
        Spacer(Modifier.height(NzSpacing.xs))
        Column(
            Modifier.weight(1f),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            CurrentLyric(lyrics?.activeText)
            CoverStage(state, model, wide)
            Spacer(Modifier.height(NzSpacing.s))
            TrackLine(state, model, nav)
            Spacer(Modifier.height(NzSpacing.xs))
            SeekRail(state, model)
            Transport(state, model)
            // `flow-steer`: while the Flow plays, its steering sits under the
            // transport, as on the web (genres, less/more like this, energy).
            if (state.snapshot?.contextKind == "flow" && liveReads) {
                Spacer(Modifier.height(NzSpacing.xs))
                fr.neezer.mobile.feature.home.FlowSteer(
                    Modifier.fillMaxWidth(),
                    waiting = state.index >= 0 && state.index >= state.len - 1,
                )
            }
            // The thumb row belongs to the same centred block: the SPA's `.mid`
            // holds everything above the page's bottom edge, and a 360 dp phone
            // keeps the transport within the thumb's arc.
            if (visible && liveReads && !wide) {
                StripViz(playing = state.playing)
            } else {
                Spacer(Modifier.height(NzSpacing.xl))
            }
            Doors(state, nav, party, remote)
            AboutPeek()
        }
    }
}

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
    val box = with(LocalDensity.current) { (style.lineHeight * CUR_LYRIC_LINES).toDp() } + NzSpacing.xxs * 2
    Box(
        Modifier
            .fillMaxWidth()
            .height(box)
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
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.xxs),
    ) {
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
                .weight(1f)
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

/** The title, the names, and the heart (MB10's own optimistic `like`/`unlike`). */
/** What a reader hears on the player's title: a long press opens its « À propos ». */
internal const val TITLE_INFO_LABEL = "À propos du titre"

@Composable
private fun TrackLine(state: NowPlayingModel.State, model: NowPlayingModel, nav: NzNavigator) {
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
                    fontSize = 30.sp,
                    fontWeight = androidx.compose.ui.text.font.FontWeight.W800,
                    lineHeight = 33.6.sp,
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

/** The rail: played on the accent, buffered in a lighter ink, the rest a hairline. */
@Composable
private fun SeekRail(state: NowPlayingModel.State, model: NowPlayingModel) {
    val colors = Sillon.colors
    var scrubbing by remember { mutableStateOf<Float?>(null) }
    // The playhead's own flow: only THIS rail re-composes per frame.
    val position by model.position.collectAsState()
    val duration = state.durationS
    val played = if (duration > 0.0) {
        ((scrubbing?.toDouble() ?: position.positionS).coerceIn(0.0, duration)) / duration
    } else {
        0.0
    }
    val buffered = if (duration > 0.0) {
        (position.bufferedS / duration).coerceIn(played, 1.0)
    } else {
        played
    }

    Row(
        Modifier.fillMaxWidth().height(NzMinTouchTarget),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        Text(nzDuration((played * duration).toInt()), style = Sillon.type.mono, color = colors.dim)
        BoxWithConstraints(
            Modifier
                .weight(1f)
                .height(NzMinTouchTarget)
                .semantics { contentDescription = "Position dans le titre" }
                .pointerInput(duration) {
                    if (duration <= 0.0) return@pointerInput
                    detectTapGestures { offset ->
                        model.seek((offset.x / size.width).coerceIn(0f, 1f) * duration)
                    }
                }
                .pointerInput(duration) {
                    if (duration <= 0.0) return@pointerInput
                    detectHorizontalDragGestures(
                        onDragStart = { offset ->
                            scrubbing = ((offset.x / size.width).coerceIn(0f, 1f) * duration).toFloat()
                        },
                        onDragEnd = {
                            scrubbing?.let { model.seek(it.toDouble()) }
                            scrubbing = null
                        },
                        onDragCancel = { scrubbing = null },
                    ) { change, _ ->
                        scrubbing = ((change.position.x / size.width).coerceIn(0f, 1f) * duration)
                            .toFloat()
                    }
                },
            contentAlignment = Alignment.CenterStart,
        ) {
            val track = maxWidth
            Box(Modifier.fillMaxWidth().height(6.dp).clip(CircleShape).background(colors.ln))
            Box(
                Modifier
                    .width(track * buffered.toFloat())
                    .height(6.dp)
                    .clip(CircleShape)
                    .background(colors.tx.copy(alpha = 0.42f)),
            )
            Box(
                Modifier
                    .width(track * played.toFloat())
                    .height(6.dp)
                    .clip(CircleShape)
                    .background(colors.acMark),
            )
            if (state.current?.isEpisode == true && state.chaptersKey == state.current?.key) {
                val chapters = state.chapters
                val ink = colors.dim
                val ground = colors.bg
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(8.dp)
                        .drawBehind { chapterTicks(chapters, duration, ink, ground) },
                )
            }
            // The thumb's centre follows the position: a 0 % title has it at the
            // very start, a 100 % one at the very end (the SPA's 15 px thumb).
            Box(
                Modifier
                    .offset(x = (track * played.toFloat()) - 7.5.dp)
                    .size(15.dp)
                    .clip(CircleShape)
                    .background(colors.tx),
            )
        }
        TimeEnd(playedS = played * duration, durationS = duration)
    }
}

/** Shuffle, previous, play/pause (68 dp), next, repeat. */
@Composable
private fun Transport(state: NowPlayingModel.State, model: NowPlayingModel) {
    val colors = Sillon.colors
    Row(
        Modifier.fillMaxWidth().padding(top = NzSpacing.xs),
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
                .size(68.dp)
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
        val icons = 1 + (if (party != null) 1 else 0) + (if (remote != null) 1 else 0)
        val needed = NzMinTouchTarget * icons + words + NzSpacing.s * 4 + NzSpacing.xs * (icons + 1)
        val labelled = maxWidth >= needed
        Row(
            Modifier.fillMaxWidth().padding(vertical = NzSpacing.xxs),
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
