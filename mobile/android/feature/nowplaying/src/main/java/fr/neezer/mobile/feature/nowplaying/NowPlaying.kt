package fr.neezer.mobile.feature.nowplaying

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.draw.drawBehind
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.positionChangeIgnoreConsumed
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntOffset
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.currentStateAsState
import fr.neezer.mobile.bridge.NzNavigator
import fr.neezer.mobile.bridge.NzSwipe
import fr.neezer.mobile.designsystem.CoverImage
import fr.neezer.mobile.designsystem.NzBackHandler
import fr.neezer.mobile.designsystem.NzBlurredBackdrop
import fr.neezer.mobile.designsystem.NzDur
import fr.neezer.mobile.designsystem.NzEase
import fr.neezer.mobile.designsystem.NzGlyphSwap
import fr.neezer.mobile.designsystem.NzSwap
import fr.neezer.mobile.designsystem.NzSheetHost
import fr.neezer.mobile.designsystem.asRowSource
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzMinTouchTarget
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.NzGlassTier
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.designsystem.nzGlass
import fr.neezer.mobile.designsystem.nzDuration
import fr.neezer.mobile.feature.nowplaying.NowPlayingState.Pane
import fr.neezer.mobile.feature.party.PartyButton
import fr.neezer.mobile.feature.remote.RemoteButton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.abs
import kotlin.math.roundToInt
import uniffi.nz_ffi.PlayState
import uniffi.nz_ffi.PlayerCommand
import uniffi.nz_ffi.PlayerListener
import uniffi.nz_ffi.PlayerSnapshot

/**
 * The player's two surfaces, as the shell mounts them (lot MB11).
 *
 * `NavGraph.kt` already places them — the mini bar above the phone's tab bar and
 * `NowPlayingHost` once for the whole app — so this file fills MB0's two stubs and
 * edits nothing shared. [NowPlayingState] says which of them is up and which pane
 * is open; `AppGraph.openPlayer()`/`openQueue()` (the shell's own two lines) show
 * it, and so does a tap on the bar.
 *
 * # The position rule, in one place
 *
 * **`position()` is read only while a bar is DRAWING.** The mini bar reads it at
 * the SPA's own 4 Hz (`timeupdate`) while its lifecycle is at least STARTED; the
 * full-screen bar reads it each time its playhead can move by half a pixel. With the screen off Android stops the frames, the lifecycle leaves
 * STARTED, and [PositionTicker] answers `null` without touching a binding — the
 * acceptance's "0 FFI calls with the screen off" is a count
 * (`output_stats`-free, no timer), and `NowPlayingDeviceTest` holds it.
 */

/** The SPA's `timeupdate` rate, for a bar that is 2 dp tall. */
private const val MINI_READ_MS = 250L

/**
 * The mini player above the phone's bottom bar — `PlayerBar.svelte`'s card.
 *
 * **Nothing playing, nothing drawn** (`PlayerBar.svelte`'s `.player.empty`): an
 * empty card took 76 dp of every screen until the first title. It arrives with
 * that title: its room at once, below the page, whose rows start from the top and
 * do not move, then the card in 200 ms (a fade, 8 dp of rise).
 *
 * The content swaps on the track's KEY (`NzSwap`, 140 ms + 4 dp) and the
 * play↔pause glyph is a `NzGlyphSwap`; the cover and the 2 dp progress line stay
 * OUTSIDE the swap, because a sleeve is kept until its replacement is ready (P1)
 * and a live position is never animated (M6).
 *
 * A tap ANYWHERE on the card opens the full-screen player (the SPA's `cardTap`):
 * the sleeve, the title AND the artists' names are one target — the names are
 * plain words here, never links (the owner's rule: a thumb landing on a name
 * kept opening the artist; the artist is one tap away in the full-screen
 * player). The play/pause and « Suivant » buttons answer for themselves.
 *
 * The card's swipes ([miniCardGestures]): up opens the player, left is
 * « Suivant », right is « Précédent » (the other way round with the person's
 * option, [NzSwipe]) — the same model commands as the
 * buttons, so the priority and preload rules are the buttons' own. The sleeve
 * and the names follow a sideways finger (1:1, then a rubber band) and spring
 * back while the new title swaps in.
 *
 * The card carries its OWN margins and its own [shape] (L1): the shell mounts it
 * bare between the « Contrôlé par … » notice and the tab bar.
 */
@Composable
fun MiniPlayer(
    modifier: Modifier = Modifier,
    onClick: () -> Unit = {},
    shape: Shape = RoundedCornerShape(MINI_RADIUS_DP.dp),
) {
    val model = rememberNowPlaying()
    val state by model.state.collectAsState()
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val started = lifecycleState.isAtLeast(Lifecycle.State.STARTED)
    // The last title stays drawn while the card leaves.
    val last = remember { arrayOfNulls<uniffi.nz_ffi.NowPlaying>(1) }
    state.current?.let { last[0] = it }
    val now = last[0]

    // The 2 dp line: four reads a second, on the SPA's own cadence, and NONE once
    // the screen is gone (the loop is keyed on `started` and the player's state).
    LaunchedEffect(started, state.playing, now?.key) {
        if (!started || now == null) return@LaunchedEffect
        while (true) {
            model.framePosition(drawn = true)
            delay(MINI_READ_MS)
            if (!state.playing) break
        }
    }

    val colors = Sillon.colors
    // The sleeve and the names' sideways follow, read in the layer phase only.
    val swipe = remember { MiniSwipe() }
    val inverted = rememberSwipeInverted()
    val motion = Sillon.motion
    val rise = with(LocalDensity.current) { if (motion.moves) 8.dp.roundToPx() else 0 }
    AnimatedVisibility(
        visible = state.current != null,
        modifier = modifier,
        enter = fadeIn(motion.tween(NzDur.Base, NzEase.Enter)) + slideInVertically(motion.tween(NzDur.Base, NzEase.Enter)) { rise },
        exit = fadeOut(motion.tween(NzDur.Fast, NzEase.Exit)) + slideOutVertically(motion.tween(NzDur.Fast, NzEase.Exit)) { rise },
    ) {
        if (now == null) return@AnimatedVisibility
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .testTag(MINI_BAR_TAG)
                // The SPA's phone card: 12 px from each edge, 8 px of air over the bar.
                .padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 8.dp),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(NzSpacing.miniPlayer)
                    // Tier 2, the SPA's floating card: beam, rim, hairline and the
                    // heavier shadow, drawn before the clip that would cut it.
                    .nzGlass(shape, NzGlassTier.Float)
                    .clip(shape),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(NzSpacing.miniPlayer)
                        .clickable(role = Role.Button) { onClick() }
                        // AFTER the clickable: the move this node consumes past the
                        // slop is what cancels the tap. Up opens the player (a short
                        // pull or a quick flick); left/right skip — only with a title.
                        .miniCardGestures(
                            swipe = swipe,
                            canSkip = true,
                            onOpen = onClick,
                            onNext = { if (inverted) model.previousTitle() else model.next() },
                            onPrevious = { if (inverted) model.next() else model.previousTitle() },
                        )
                        .semantics {
                            contentDescription = "Ouvrir le lecteur plein écran"
                            // Read BEFORE the name of the button: what plays, then what
                            // a tap does (« Blizzard, Fauve, Ouvrir le lecteur… »).
                            stateDescription = "${now.title}, ${now.artists}"
                            // The swipes' twins for TalkBack: « Précédent » has no
                            // button on the card, so the rotor carries it.
                            customActions = listOf(
                                CustomAccessibilityAction("Précédent") { model.previousTitle(); true },
                                CustomAccessibilityAction("Suivant") { model.next(); true },
                            )
                        }
                        // `.player` on a phone: padding 0 8 px 0 10 px, 10 px between the sleeve and the names.
                        .padding(start = 10.dp, end = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    // The sleeve and the names: ONE block that follows a sideways
                    // finger, clipped to its own place so it never slides under the
                    // transport. The translation and the fade are read in the layer
                    // phase: a drag recomposes nothing.
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .clipToBounds()
                            .testTag(MINI_CONTENT_TAG)
                            .graphicsLayer {
                                translationX = swipe.x
                                alpha = 1f - MINI_FOLLOW_FADE *
                                    (abs(swipe.x) / MINI_FOLLOW_DP.dp.toPx()).coerceIn(0f, 1f)
                            },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        // Outside the swap: a sleeve keeps its node (and Coil's painter)
                        // across a track change, so the player never flashes a groove.
                        CoverImage(
                            url = now.cover,
                            sizeDp = 44.dp,
                            modifier = Modifier.testTag(MINI_COVER_TAG),
                            seed = now.id,
                        )
                        Column(Modifier.weight(1f)) {
                            // The two text lines only: the key is the track, so a re-emit
                            // of the same title plays nothing (M6).
                            NzSwap(targetState = now.key, label = "mini-player") {
                                Column {
                                    Text(
                                        text = now.title,
                                        // `.t`: 14 px, 600 on a phone.
                                        style = Sillon.type.body.copy(
                                            fontSize = 14.sp,
                                            lineHeight = 17.sp,
                                            fontWeight = FontWeight.SemiBold,
                                        ),
                                        color = colors.tx,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    // « Chargement… » ↔ the artists: the line is swapped in
                                    // place (140 ms), never cut (same key = nothing plays).
                                    NzSwap(targetState = playbackLine(state), label = "mini-player-line") { line ->
                                        // The artists' line, as PLAIN words: on the collapsed
                                        // card a tap on a name opens the player like the rest
                                        // of the card (the artist doors live in the
                                        // full-screen player only).
                                        val buffering = state.snapshot?.state == PlayState.BUFFERING
                                        Text(
                                            text = line as String,
                                            style = Sillon.type.bodySmall.copy(fontSize = 12.sp, lineHeight = 15.sp),
                                            color = if (buffering) colors.acText else colors.dim,
                                            maxLines = 1,
                                            softWrap = false,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                    MiniPlayButton(wantsPlay = state.wantsPlay, onClick = { model.toggle() })
                    GlyphIconButton(
                        glyph = NzGlyph.Next,
                        contentDescription = "Suivant",
                        onClick = { model.next() },
                        size = 22.dp,
                    )
                }
                // The card's own 2 dp line along its bottom edge: played on the
                // accent, the rest on the hairline — the SPA's `.mini-progress`. It
                // is INSIDE the clipped card, so the line follows the corner.
                MiniProgress(
                    model = model,
                    durationS = state.durationS,
                    modifier = Modifier.align(Alignment.BottomStart),
                )
            }
        }
    }
}

/**
 * The mini card's play/pause: the SPA's `.pp`, a 44 dp disc on the button ink
 * (`--btn` / `--onbtn`), its glyph swapping on the state the press flipped.
 * The disc fills the 48 dp target's centre, so the finger room stays.
 */
@Composable
private fun MiniPlayButton(wantsPlay: Boolean, onClick: () -> Unit) {
    val colors = Sillon.colors
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.92f else 1f,
        animationSpec = Sillon.motion.displace(),
        label = "nz-mini-play-press",
    )
    Box(
        modifier = Modifier
            .sizeIn(minWidth = NzMinTouchTarget, minHeight = NzMinTouchTarget)
            .clickable(
                interactionSource = interaction,
                indication = null,
                role = Role.Button,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .scale(scale)
                .size(44.dp)
                .clip(CircleShape)
                .background(colors.btn),
            contentAlignment = Alignment.Center,
        ) {
            NzGlyphSwap(
                glyph = if (wantsPlay) NzGlyph.Pause else NzGlyph.Play,
                contentDescription = if (wantsPlay) "Pause" else "Lecture",
                size = 18.dp,
                tint = colors.onbtn,
            )
        }
    }
}

/** The card's corner: `border-radius: 16px` on the SPA's phone card. */
internal const val MINI_RADIUS_DP = 16

/** How much the sleeve and the names fade at the far end of their follow. */
private const val MINI_FOLLOW_FADE = 0.4f

/** The block that follows a sideways swipe (the sleeve and the names). */
internal const val MINI_CONTENT_TAG = "mini-player-content"

/** How far a pull up on the mini bar opens the player, counted after the touch slop (~8 dp). */
internal const val MINI_OPEN_DP = 16

/** How fast a flick up opens it, whatever the distance. */
internal const val MINI_FLICK_DP_PER_S = 400

/** The mini bar's root, for the height comparison a test holds (X2). */
internal const val MINI_BAR_TAG = "mini-player-bar"

/** The sleeve's node, kept across a track change (P1's rule, held by a test). */
internal const val MINI_COVER_TAG = "mini-player-cover"

/**
 * An icon-only control whose glyph is a [NzGlyphSwap] — play↔pause, heart↔filled.
 *
 * `NzIconButton` draws its own `Icon` and `Buttons.kt` belongs to X0 (the motion
 * vocabulary lot), so this lot mirrors that button's well here instead of
 * widening the design system's API: the same 48 dp target, the same disabled ink
 * (a disabled control is a WELL, not a faded surface — `Buttons.kt`'s rule), the
 * same 0.92 press scale through the motion token.
 */
@Composable
internal fun GlyphIconButton(
    glyph: NzGlyph,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = 20.dp,
    tint: Color? = null,
    enabled: Boolean = true,
) {
    val motion = Sillon.motion
    val colors = Sillon.colors
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled) 0.92f else 1f,
        animationSpec = motion.displace(),
        label = "nz-glyph-icon-button-press",
    )
    val ink = if (enabled) tint ?: colors.tx else colors.dim
    Box(
        modifier = modifier
            .scale(scale)
            .sizeIn(minWidth = NzMinTouchTarget, minHeight = NzMinTouchTarget)
            .clip(CircleShape)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        NzGlyphSwap(
            glyph = glyph,
            contentDescription = contentDescription,
            size = size,
            tint = ink,
        )
    }
}

/**
 * The mini bar's 2 dp line, on the playhead's OWN flow: the bar around it does
 * not re-compose when the position moves (it did, at 60 Hz, whenever the full
 * player above it was open).
 */
@Composable
private fun MiniProgress(model: NowPlayingModel, durationS: Double, modifier: Modifier = Modifier) {
    val position = model.position.collectAsState()
    val colors = Sillon.colors
    // `.mini-progress`: 10 dp in from each side, the rest of the track on the
    // hairline, rounded on its top corners only. The position, never animated, and
    // read in the draw phase: a read re-composes and re-lays out nothing.
    Box(
        modifier = modifier
            .padding(horizontal = 10.dp)
            .fillMaxWidth()
            .height(2.dp)
            .clip(RoundedCornerShape(topStart = 2.dp, topEnd = 2.dp))
            .background(colors.ln)
            .drawBehind {
                if (durationS <= 0.0) return@drawBehind
                val played = (position.value.positionS / durationS).coerceIn(0.0, 1.0).toFloat()
                drawRect(colors.acMark, size = Size(size.width * played, size.height))
            },
    )
}

/**
 * The full-screen player's host, mounted ONCE by the shell.
 *
 * It owns three things and no rule:
 *
 * 1. **the one subscription** to the player (`PlayerFeed.install`) — Rust pushes
 *    on change, this hands each push to the model and returns at once;
 * 2. the model's lyrics trigger: the words are asked for when the AUDIO is under
 *    way (`lib/lyrics.js`'s `playable`), never on the track change;
 * 3. the surfaces: the player, and ONE pane over it at a time (queue, words,
 *    « À propos », the lyric card), through [NzSheetHost] so a pane slides in on
 *    its first frame and slides out before it leaves the tree.
 */
@Composable
fun NowPlayingHost(nav: NzNavigator, modifier: Modifier = Modifier) {
    val model = rememberNowPlaying()
    val state by model.state.collectAsState()
    val scope = rememberCoroutineScope()
    val service = remember { NowPlayingCore.service() }
    val lyrics = remember(service, scope) {
        service?.let { LyricsModel(it, scope) }
    }
    val about = remember(service, scope) {
        service?.let { AboutModel(it, scope) }
    }
    val card = remember(lyrics) { CardSheetState() }
    val playerPort = remember { NowPlayingCore.player()?.let(::NzPlayerPort) ?: NoPlayerPort }

    // Nothing is installed here any more: [NowPlayingSession] owns the ONE model
    // and its single subscription to [PlayerFeed]. A host that installed its own
    // feed and its own model was why the mini bar never moved: it built a SECOND
    // model, read `player.snapshot()` once at composition and never collected
    // the feed (measured 2026-11-23: session PLAYING at 2 000 ms, bar absent).

    val now = state.current
    val opened = NowPlayingState.open
    // The words are asked for when the AUDIO is under way AND somebody is looking
    // at the player (`lib/lyrics.js`'s `playable`, plus rule 1: a request nobody
    // asked for is not sent — the mini bar draws no words).
    val playable = state.snapshot?.state == PlayState.PLAYING && opened
    LaunchedEffect(now?.key, playable, lyrics) {
        lyrics?.onTrack(now?.key, now?.artists ?: "", now?.title ?: "", playable)
    }
    // The active line follows the position the player hands us — the same value
    // the bar draws, so the words and the rail never disagree.
    // Collected, not read in composition: following the words costs no
    // re-composition of the host.
    LaunchedEffect(model, lyrics) {
        if (lyrics == null) return@LaunchedEffect
        model.position.collect { lyrics.onPosition(it.positionS) }
    }

    // The strip's settings, read once at start: the player then opens on the
    // answer instead of growing its band a moment later (`StripVizMemo`).
    LaunchedEffect(Unit) { StripVizMemo.refresh(fr.neezer.mobile.feature.viz.VizCore.service()) }

    val pane = NowPlayingState.pane
    PlayerSheetFrame(
        opened = opened,
        onDismiss = { NowPlayingState.hide() },
        onReopen = { NowPlayingState.show() },
        modifier = modifier.fillMaxSize(),
        // The swipe up opens what the « À propos » peek opens, while a title is
        // there and no pane is over the player.
        onSwipeUp = if (now != null && pane == Pane.None) {
            { NowPlayingState.showPane(Pane.About) }
        } else {
            null
        },
    ) {
        PlayerSurface(
            state = state,
            model = model,
            nav = nav,
            lyrics = lyrics,
            about = about,
            onClose = { NowPlayingState.hide() },
            // Les deux portes du SPA (`MobileNowPlaying.svelte` §9), à leur place
            // dans la rangée du pouce. `PlayerSurface` a les slots depuis MB11 et
            // la coquille n'y passait rien : ni la soirée ni la télécommande
            // n'avaient de porte (audit 5 et 6).
            party = { PartyButton() },
            // Control taken, this player gives way to the other one's (`go` closes it).
            remote = { RemoteButton(onDriving = { nav.go(uniffi.nz_ffi.AppLink.RemoteClaim("")) }) },
        )
    }

    // ONE pane at a time, kept mounted while it leaves: the host plays the 200 ms
    // exit before the pane goes (P4), and the entrance plays on the pane's first
    // frame. Switching panes is the SPA's two `{#if}` blocks: one leaves, the
    // other enters on top.
    // The panes frost the PLAYER's sleeve (`.sheet.on-photo`: 93 %, no veil),
    // not the page's ground.
    androidx.compose.runtime.CompositionLocalProvider(
        fr.neezer.mobile.designsystem.LocalNzSheetGround provides PlayerPaneGround,
    ) {
    NzSheetHost(target = pane.takeIf { it != Pane.None }) { shown ->
        when (shown) {
            Pane.Queue -> QueueSheet(
                model = model,
                nav = nav,
                lyrics = lyrics,
                onClose = { NowPlayingState.closePane() },
            )
            Pane.Lyrics -> LyricsSheet(
                lyrics = lyrics,
                state = state,
                onSeek = model::seek,
                onClose = { NowPlayingState.closePane() },
                onCard = {
                    // A fresh card on every opening — reset HERE, not on the close,
                    // so the card that slides away keeps its picture (P4's exit).
                    card.reset()
                    NowPlayingState.showPane(Pane.Card)
                    lyrics?.openCard()
                },
            )
            Pane.About -> AboutPane(
                now = now,
                about = about,
                player = playerPort,
                nav = nav,
                onClose = { NowPlayingState.closePane() },
            )
            Pane.Card -> {
                val lyricsState = lyrics?.state?.collectAsState()?.value
                LyricCardSheet(
                    state = lyricsState,
                    model = lyrics,
                    card = card,
                    track = now,
                    onClose = {
                        lyrics?.closeCard()
                        NowPlayingState.showPane(Pane.Lyrics)
                    },
                )
            }
            Pane.None -> Unit
        }
    }
    }
}

/** The player's own ground, for its panes. */
private val PlayerPaneGround = fr.neezer.mobile.designsystem.NzSheetGroundSpec(onPhoto = true) {
    PlayerGroundUnderlay()
}

/**
 * The sheet's frame: the player follows the finger down and settles on **distance
 * or velocity** (P2, `plan-mobile-ui-finish.md` §3 and §4).
 *
 * It replaces an `AnimatedVisibility(slideOutVertically)`, which had two defects
 * the person could see: the exit **started at 0** on every path — the chevron, the
 * back key and a drag all jumped back to the top before leaving (`transitions.md`
 * P1's own trap) — and a finger could not move it at all.
 *
 * The numbers: **20 % of the sheet height** ([DISMISS_FRACTION]; P2 said 28 %) or
 * **125 dp/s** decides, the dismissal springs at `spring(0.8f, 400f)` (Apple's
 * Music, WWDC 2018, S4) and the snap back at `spring(1f, 400f)` — 100 % damping,
 * so it never overshoots the top edge. The settle is seeded with the release's
 * own velocity, so the motion continues from the finger instead of restarting.
 *
 * **Why a `Float` and not `AnchoredDraggableState`:** the plan's §4 sketched the
 * anchored draggable, and it cannot hold §3's table — its `flingBehavior` takes ONE
 * animation spec for both targets (so a snap back would carry the dismissal's 80 %
 * damping), it cannot land at once under eco, and a cancelled drag leaves the
 * sheet mid-way instead of returning it. A restricted pointer-input coroutine also
 * may not call `snapTo`/`animateTo`, so the frame would allocate a coroutine per
 * move event. This is `SwipeRow`'s proven shape: one state write per move, ONE
 * settle coroutine cancelled by the next `down` (`docs/agents/transitions.md`
 * S1/S2/S4, M14).
 *
 * **One truth for the three doors.** `NowPlayingState` stays the only state: the
 * chevron and the back key call `onDismiss()`, and a dismissive settle calls it
 * too, so none of them can disagree with the sheet's position. Dismissing from
 * rest animates from the CURRENT offset (never from 0), and a second open starts
 * from wherever the sheet is — the entrance snaps under the screen in the layout
 * phase, so the first painted frame is never a flash of the player mid-air.
 *
 * **A cancel is never a decision** (S8): a gesture cut by the system returns to
 * the anchor it started from.
 *
 * **Reduced motion / eco** (`Sillon.motion.moves == false`): every settle lands at
 * once, exactly as M14 asks — no displacement, no duration. The drag itself still
 * follows the finger: that is the person's own movement, not an animation.
 */
@Composable
internal fun PlayerSheetFrame(
    opened: Boolean,
    onDismiss: () -> Unit,
    /** The finger caught the sheet as it was closing and brought it back up. */
    onReopen: () -> Unit,
    modifier: Modifier = Modifier,
    /**
     * A swipe UP on the player (`MobileNowPlaying.svelte`'s `revealMove`/
     * `revealEnd`): « À propos » opens past [REVEAL_FRACTION] of the height or
     * on a flick of [REVEAL_VELOCITY], the web's own numbers. `null` keeps the
     * old rule: an upward drag is nobody's.
     */
    onSwipeUp: (() -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val swipeUp by rememberUpdatedState(onSwipeUp)
    val ground = Sillon.colors.bg
    var height by remember { mutableFloatStateOf(0f) }
    /** The sheet's top, in px: 0 is open, [height] is closed. */
    var offsetY by remember { mutableFloatStateOf(0f) }
    var visible by remember { mutableStateOf(false) }
    var pendingOpen by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val moves = Sillon.motion.moves
    val path = remember { FingerPath() }
    val grip = remember { SleeveGrip() }
    val settleJob = remember { mutableStateOf<Job?>(null) }
    /** Where the running settle goes. */
    val settleGoal = remember { floatArrayOf(Float.NaN) }

    // One settle at a time, from the offset the sheet has NOW and with the speed
    // the finger left it: the next `down` cancels it, and so does the next door.
    fun settleTo(target: Float, velocityPx: Float, damping: Float, onDone: () -> Unit = {}) {
        settleJob.value?.cancel()
        settleGoal[0] = target
        if (!moves) {
            offsetY = target
            onDone()
            return
        }
        settleJob.value = scope.launch {
            animate(
                initialValue = offsetY,
                targetValue = target,
                initialVelocity = velocityPx,
                animationSpec = spring(
                    dampingRatio = damping,
                    stiffness = Spring.StiffnessMediumLow,
                    // The settle is DONE when it is within half a pixel: the tail
                    // below that is not motion, and waiting for Compose's 0.01 px
                    // threshold made a dismissal read 752 ms of animation for a
                    // move the eye finishes in ~400 (SwipeRow's own constant).
                    visibilityThreshold = 0.5f,
                ),
            ) { value, _ -> offsetY = value }
            onDone()
        }
    }

    // The latest `opened` for a settle that finishes later than the state it was
    // started by: a re-open in the exit's last frame must not hide the sheet.
    val openedNow by rememberUpdatedState(opened)
    val reopen by rememberUpdatedState(onReopen)

    // The finger's two answers. A sheet caught while the chevron was closing it is
    // already closed for [NowPlayingState]: left open on the screen, its chevron and
    // Back would do nothing, so bringing it up says so.
    fun stay(velocityPx: Float) {
        settleTo(0f, velocityPx, RETURN_DAMPING)
        if (!openedNow) reopen()
    }
    fun leave(sheetHeight: Float, velocityPx: Float) =
        settleTo(sheetHeight, velocityPx, DISMISS_DAMPING) { if (openedNow) onDismiss() else visible = false }
    // A cancel is never a decision: the sheet goes where its state says it is, not
    // where the drag found it (part-way, when it caught a settle).
    fun rest(sheetHeight: Float) = if (openedNow) stay(0f) else leave(sheetHeight, 0f)

    // The entrance — and a re-open that interrupts an exit: both end at 0. The
    // first entrance has no height yet, so the size callback owns its snap.
    LaunchedEffect(opened) {
        if (opened) {
            visible = true
            if (height > 0f) {
                pendingOpen = false
                // The finger that reopened it already sends it up, at its own speed.
                if (settleJob.value?.isActive != true || settleGoal[0] != 0f) settleTo(0f, 0f, RETURN_DAMPING)
            } else {
                pendingOpen = true
            }
        } else if (visible) {
            // The chevron and the back key: from the CURRENT offset (never 0).
            settleTo(height, 0f, DISMISS_DAMPING) { if (!openedNow) visible = false }
        }
    }
    NzBackHandler(enabled = opened) { onDismiss() }

    if (!visible) return
    Box(
        modifier = modifier
            .fillMaxSize()
            // A lift (an upward swipe) uncovers the strip under the sheet: it is
            // the page's ground, never the screen behind the player. Read in the
            // draw phase, so a lift recomposes nothing.
            .drawBehind {
                if (offsetY < 0f) {
                    drawRect(
                        color = ground,
                        topLeft = Offset(0f, size.height + offsetY - 1f),
                        size = Size(size.width, -offsetY + 1f),
                    )
                }
            }
            .onSizeChanged { size ->
                val measured = size.height.toFloat()
                if (measured <= 0f || measured == height) return@onSizeChanged
                height = measured
                if (pendingOpen) {
                    pendingOpen = false
                    offsetY = measured
                    settleTo(0f, 0f, RETURN_DAMPING)
                } else if (!opened) {
                    // A rotation mid-close: aim at the NEW bottom.
                    settleTo(measured, 0f, DISMISS_DAMPING) { if (!openedNow) visible = false }
                } else {
                    offsetY = offsetY.coerceIn(0f, measured)
                }
            },
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .offset { IntOffset(0, offsetY.roundToInt()) }
                .pointerInput(height) {
                    if (height <= 0f) return@pointerInput
                    // The shape [SwipeRow] proved (its five gesture tests run on this
                    // same Robolectric host): one state write per move, and a claimed
                    // gesture consumes only after the platform's slop. The finger's
                    // travel BEYOND the slop is the sheet's motion, so the follow is 1:1
                    // from the first claimed pixel.
                    awaitEachGesture {
                        // Read at GESTURE time: the node's size, not a state that may
                        // still be 0 when the pointer-input block was built.
                        val sheetHeight = size.height.toFloat()
                        if (sheetHeight <= 0f) return@awaitEachGesture
                        val slop = viewConfiguration.touchSlop
                        val flingPx = DISMISS_VELOCITY.toPx()
                        val revealPx = REVEAL_VELOCITY.toPx()
                        val maxLift = MAX_LIFT.toPx()
                        var claimed = false
                        /** An upward swipe toward « À propos »: the sheet lifts, damped. */
                        var lifting = false
                        var liftTravel = 0f
                        var cancelled = false
                        var travelY = 0f
                        var travelX = 0f
                        // The finger's path in a FIXED frame ([FingerPath]): the node
                        // follows the finger, so its local positions cannot carry a speed.
                        val down = awaitFirstDown(requireUnconsumed = false)
                        path.down(down.uptimeMillis)
                        val onSleeve = grip.held
                        try {
                            while (true) {
                                // On the cover strip the sheet reads first ([SleeveGrip]), to
                                // the end: the strip gets only what the sheet left it.
                                val first = onSleeve
                                val event = awaitPointerEvent(
                                    if (first) PointerEventPass.Initial else PointerEventPass.Main,
                                )
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (change.changedToUpIgnoreConsumed()) {
                                    // A REAL up is never consumed; Compose delivers a
                                    // cancelled gesture as a consumed up (`drag()` returns
                                    // false on `isConsumed` for the same reason). That is the
                                    // only way to tell them apart, and S8 needs to: a cancel
                                    // must not decide.
                                    if (change.isConsumed) cancelled = true
                                    path.move(change.uptimeMillis, change.positionChangeIgnoreConsumed())
                                    break
                                }
                                if (!change.pressed) {
                                    cancelled = true
                                    break
                                }
                                // Before the claim, a child that took the gesture (the
                                // cover carousel, the seek rail) consumed it: not ours.
                                if (!claimed && change.isConsumed) break
                                val delta = change.positionChange()
                                // Fed from the first move, before the axis is decided: the
                                // tracker needs the travel before the slop, or a flick under
                                // the distance reports no velocity at all (SwipeRow measured
                                // the same with two samples).
                                path.move(change.uptimeMillis, delta)
                                if (!claimed) {
                                    travelY += delta.y
                                    travelX += delta.x
                                    if (!onSleeve && abs(travelY) <= slop) continue
                                    // A mostly horizontal drag belongs to the cover carousel
                                    // or the seek rail; an upward one has nowhere to go (the
                                    // sheet is already at 0). Neither is ours: consume
                                    // nothing, so the child keeps its gesture.
                                    val axis = sheetAxis(travelX, travelY, slop) ?: continue
                                    if (axis == SheetAxis.Sideways) break
                                    val up = offsetY <= 0f && travelY < 0f
                                    if (up && swipeUp == null) break
                                    // From where the sheet is NOW: a settle may still have been
                                    // moving it when the finger landed.
                                    settleJob.value?.cancel()
                                    val start = offsetY
                                    lifting = up
                                    claimed = true
                                    change.consume()
                                    if (lifting) {
                                        liftTravel = travelY + slop
                                        offsetY = liftOf(liftTravel, maxLift)
                                    } else {
                                        offsetY = (start + travelY - slop).coerceIn(0f, sheetHeight)
                                    }
                                    continue
                                }
                                change.consume()
                                if (lifting) {
                                    liftTravel += delta.y
                                    offsetY = liftOf(liftTravel, maxLift)
                                } else {
                                    offsetY = (offsetY + delta.y).coerceIn(0f, sheetHeight)
                                }
                            }
                        } catch (interrupted: CancellationException) {
                            // `onCancelPointerInput` cancels this coroutine outright (a
                            // system gesture, a call, another window taking the pointer):
                            // the sheet must not be left half-open, so the cancel still
                            // returns it, then the cancellation continues.
                            if (claimed) rest(sheetHeight)
                            throw interrupted
                        }
                        if (!claimed) return@awaitEachGesture
                        if (cancelled) {
                            rest(sheetHeight)
                            return@awaitEachGesture
                        }
                        val velocity = path.velocityY()
                        if (lifting) {
                            // The web's `revealEnd`: far enough, or a flick upward. The
                            // sheet settles back either way; « À propos » slides over it.
                            val open = -liftTravel > sheetHeight * REVEAL_FRACTION || -velocity > revealPx
                            stay(velocity)
                            if (open) swipeUp?.invoke()
                            return@awaitEachGesture
                        }
                        // Distance OR a downward flick; a clear flick back UP keeps the
                        // sheet open even past the distance (the finger changed its mind).
                        val dismiss = velocity > flingPx ||
                            (offsetY > sheetHeight * DISMISS_FRACTION && velocity > -flingPx)
                        if (dismiss) {
                            leave(sheetHeight, velocity)
                        } else {
                            stay(velocity)
                        }
                    }
                },
        ) {
            CompositionLocalProvider(LocalSleeveGrip provides grip, content = content)
        }
    }
}

/**
 * The lift of an upward swipe: the finger's travel, damped (a third of it) and
 * capped at [MAX_LIFT] — a pull that answers, not a page that leaves.
 */
internal fun liftOf(travel: Float, maxLift: Float): Float {
    val up = (-travel).coerceAtLeast(0f)
    return -(up / 3f).coerceAtMost(maxLift)
}

/** `revealEnd`'s flick: 0.45 px/ms upward (`MobileNowPlaying.svelte`). */
private val REVEAL_VELOCITY = 450.dp

/** `revealEnd`'s distance: 22 % of the screen, the same as its dismissal. */
internal const val REVEAL_FRACTION = 0.22f

/** How far the player lifts under a swipe up before « À propos » takes over. */
private val MAX_LIFT = 48.dp

/**
 * The finger's path in a FIXED frame, and the speed read on it.
 *
 * `PlayerSheetFrame` used to feed its `VelocityTracker` with `change.position`,
 * which is LOCAL to the node — and that node follows the finger 1:1. On a device
 * a frame runs between two moves, the sheet moves under the finger, the local
 * position stays where it was, and the tracker read ≈ 0 dp/s: only the distance
 * could close the player (the field report: "il faut un énorme swipe"). The
 * deltas (`positionChange`) are screen deltas, so their running sum is the path
 * the speed is read on, wherever the sheet has gone.
 */
internal class FingerPath {
    private val tracker = VelocityTracker()
    private var x = 0f
    private var y = 0f

    fun down(uptimeMillis: Long) {
        tracker.resetTracking()
        x = 0f
        y = 0f
        tracker.addPosition(uptimeMillis, Offset.Zero)
    }

    fun move(uptimeMillis: Long, delta: Offset) {
        x += delta.x
        y += delta.y
        tracker.addPosition(uptimeMillis, Offset(x, y))
    }

    /** Downward speed in px/s; 0 when the samples cannot say. */
    fun velocityY(): Float = tracker.calculateVelocity().y.let { if (it.isNaN()) 0f else it }

    /** Rightward speed in px/s; 0 when the samples cannot say (the mini card's swipe). */
    fun velocityX(): Float = tracker.calculateVelocity().x.let { if (it.isNaN()) 0f else it }
}

/** The plan's sheet-dismiss speed, `AnchoredDraggableMinFlingVelocity` (S2/S4). */
private val DISMISS_VELOCITY = 125.dp

/**
 * The distance that closes the player on a slow release. 28 % (P2) asked for a
 * long drag on a tall phone (≈ 220 dp on 800 dp); Material's `ModalBottomSheet`
 * hides past half of its OWN height, but a full-screen sheet is judged against
 * the thumb's reach, and Apple Music closes a slow drag at about a fifth.
 */
internal const val DISMISS_FRACTION = 0.2f

/**
 * The plan's two springs (S4, Apple's Music on WWDC 2018): 80 % damping on the way
 * out — a little momentum, no rebound — and 100 % on the way back, so the sheet
 * never overshoots the top edge it is returning to. `Spring.StiffnessMediumLow`
 * (400f) is the stiffness both use.
 */
private const val DISMISS_DAMPING = 0.8f
private const val RETURN_DAMPING = 1f

/** The line under the title: what the player is DOING, else who sings. */
internal fun playbackLine(state: NowPlayingModel.State): String = when (state.snapshot?.state) {
    PlayState.BUFFERING -> "Chargement…"
    null, PlayState.STOPPED -> state.current?.artists ?: "Rien en lecture"
    else -> state.errorOrArtists()
}

private fun NowPlayingModel.State.errorOrArtists(): String {
    val cause = snapshot?.error
    if (!cause.isNullOrBlank()) return cause
    return current?.artists ?: "Rien en lecture"
}

/**
 * Who the playing title credits, each with the page a tap on the name opens
 * (`ArtistLine.svelte`): the queue's own credits, else the one artist id the
 * player knows, under the whole line (a queue saved by an older build). An
 * episode's names are a show's, never an artist page.
 */
internal fun nowPeople(now: uniffi.nz_ffi.NowPlaying?): List<uniffi.nz_ffi.MenuPerson> {
    if (now == null || now.isEpisode) return emptyList()
    if (now.artistRefs.isNotEmpty()) return now.artistRefs
    val id = now.artistId?.takeIf { it.isNotBlank() } ?: return emptyList()
    val name = now.artists.takeIf { it.isNotBlank() } ?: return emptyList()
    return listOf(uniffi.nz_ffi.MenuPerson(id = id, name = name))
}

/**
 * The playing title as a `TrackRow`, for MB10's ONE context menu: the player's ⋯
 * and a queue row open the same sheet, with the same entries.
 */
internal fun nowPlayingRow(now: uniffi.nz_ffi.NowPlaying): uniffi.nz_ffi.TrackRow =
    uniffi.nz_ffi.TrackRow(
        key = now.key,
        id = now.id,
        title = now.title,
        artists = now.artists,
        album = now.album,
        albumId = now.albumId,
        durationS = now.durationS.toUInt(),
        cover = now.cover,
        explicit = false,
        liked = fr.neezer.mobile.bridge.NzLikes.liked(now.key, now.liked),
        disliked = false,
        unavailable = false,
        downloaded = false,
        source = now.source,
        position = 0u,
        // « Aller à l'artiste » from the player's ⋯, one entry per credit.
        artistRefs = nowPeople(now),
    )

/** The one player of the process, as the views' seam. */
class NzPlayerPort(private val api: uniffi.nz_ffi.PlayerApi) : PlayerPort {
    override fun snapshot(): PlayerSnapshot = api.snapshot()

    override fun position(): uniffi.nz_ffi.PositionInfo = api.position()

    override fun command(cmd: PlayerCommand, tapNs: Long) = api.command(cmd, tapNs.toULong())

    override fun queueSource(): fr.neezer.mobile.designsystem.NzRowSource? =
        runCatching { api.queue().asRowSource() }.getOrNull()

    override fun audio(): uniffi.nz_ffi.AudioSettings = api.audio()

    override fun setAudio(settings: uniffi.nz_ffi.AudioSettings) = api.setAudio(settings)

    override fun setSleep(timer: uniffi.nz_ffi.SleepTimer?) = api.setSleep(timer)
}

/** `NzCore::player().subscribe(listener)` — the process's ONE player. */
internal fun subscribePlayer(listener: PlayerListener) {
    runCatching { NowPlayingCore.player()?.subscribe(listener) }
}

/**
 * The ONE player model of the process — the mini bar and the full-screen player
 * read the same `StateFlow`, fed by the same [PlayerFeed] subscription.
 *
 * Why a singleton and not one per composition: the bar is composed in the shell
 * at every launch and the sheet only when somebody opens it, so two models meant
 * two states — and the bar's copy, built before anything played, never heard a
 * change (measured 2026-11-23: the session said PLAYING at 2 000 ms while the
 * bar stayed absent, which also made the full-screen player unreachable from a
 * phone). One holder, one feed, one state: a second surface can only disagree if
 * it invents its own.
 *
 * The subscription is installed HERE and not in a composable's `LaunchedEffect`:
 * an effect is cancelled with its composition (the sheet closes, the bar
 * recomposes), and a player that stops being observed when a screen goes away is
 * the old app's frozen-page bug with extra steps.
 */
internal object NowPlayingSession {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** The one model, built on first use (no core → a silent player). */
    val model: NowPlayingModel get() = held.value

    /** [PlayerFeed.usePortForTest]'s other half: the model built, its picture gone. */
    fun forgetPlayerForTest() {
        if (held.isInitialized()) held.value.forgetPlayerForTest()
    }

    private val held = lazy {
        // The feed's port IS the process's player: install it first (a no-op when
        // a test already owns the feed) and build the model on what the feed
        // holds. Building it on `NowPlayingCore.player()` instead made the bar a
        // second reader of a different object, and `refresh()` then overwrote the
        // feed's first snapshot with an empty one (measured: a PLAYING snapshot
        // installed before composition vanished).
        NowPlayingCore.player()?.let(::NzPlayerPort)?.let { port ->
            PlayerFeed.install(port, subscribe = { listener -> subscribePlayer(listener) })
        }
        val model = NowPlayingModel(PlayerFeed.port, NowPlayingCore.service() ?: NoService, scope)
        // The first picture, BEFORE the collector: a snapshot that arrived while
        // the model was being built must be the last word, not the first.
        model.refresh()
        scope.launch {
            PlayerFeed.snapshot.filterNotNull().collect { snapshot ->
                model.onSnapshot(snapshot)
                // A podcast's rate: the show's own, applied to the engine — on
                // this thread, never inside the Rust callback that pushed it.
                PodcastSpeed.reconcile(PlayerFeed.port, snapshot)
            }
        }
        scope.launch {
            PlayerFeed.queueVersion.collect { model.onQueueChanged(it) }
        }
        model
    }
}

/** Both surfaces take this: the process's one model. */
@Composable
private fun rememberNowPlaying(): NowPlayingModel = NowPlayingSession.model

/** A service that answers nothing, for a process without a core. */
private object NoService : NowPlayingService {
    override suspend fun cachedLyrics(key: String) = null
    override suspend fun lyrics(key: String) = uniffi.nz_ffi.LyricsData(
        synced = emptyList(),
        plain = "",
        source = "",
        empty = true,
        bytes = 0uL,
    )
    override suspend fun similarTracks(key: String) = null
    override fun cardLines(lyrics: uniffi.nz_ffi.LyricsData) = emptyList<uniffi.nz_ffi.CardLineData>()
    override fun cardDefaultLine(lyrics: uniffi.nz_ffi.LyricsData, activeSource: Long) = -1
    override fun cardToggle(selected: List<Int>, index: Int) = CardSelection(selected, null)
    override fun cardTexts(lyrics: uniffi.nz_ffi.LyricsData, selected: List<Int>) = emptyList<String>()
    override fun cardFilename(artist: String, title: String) = "neezer-titre.png"
    override fun speedChoices() = listOf(0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f)
    override fun speed(show: String) = 1f
    override fun setSpeed(show: String, rate: Float) = Unit
    override suspend fun coverPath(url: String, sizePx: Int): String? = null
    override suspend fun cachedCredits(key: String) = null
    override suspend fun credits(key: String) = uniffi.nz_ffi.TrackCreditsData(
        credits = emptyList(),
        info = uniffi.nz_ffi.CreditsInfoData(null, null, null, null, null),
        empty = true,
    )
}

/**
 * « À propos »: an episode's is its panel (`PodcastEpisodePanel` — chapters,
 * transcript, description), through the shell's door; a title's is the credits,
 * the artist and what sounds alike ([AboutSheet]).
 */
@Composable
internal fun AboutPane(
    now: uniffi.nz_ffi.NowPlaying?,
    about: AboutModel?,
    player: PlayerPort,
    nav: NzNavigator,
    onClose: () -> Unit,
) {
    val episodePanel = NowPlayingDoors.episodePanel
    if (now != null && now.isEpisode && episodePanel != null) {
        episodePanel(now.key, now.channelId ?: now.albumId?.takeIf { it.isNotBlank() }, nav, onClose)
    } else {
        AboutSheet(about = about, player = player, nav = nav, track = now, onClose = onClose)
    }
}
