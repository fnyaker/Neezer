package fr.neezer.mobile.feature.nowplaying

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.positionChangeIgnoreConsumed
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import fr.neezer.mobile.designsystem.Sillon
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.abs
import kotlin.math.sign

/*
 * The collapsed card's gestures (the owner's request, repeated): the card is ONE
 * door to the full-screen player, and a sideways swipe changes the title.
 *
 *   tap anywhere (sleeve, title, the artists' names) → the full-screen player
 *   swipe up (a short pull or a quick flick)          → the full-screen player
 *   swipe left                                        → « Suivant »
 *   swipe right                                       → « Précédent »
 *
 * The convention is the established apps' own: Spotify's Now Playing bar
 * (swipe left skips, right goes back), YouTube Music's miniplayer (left/right
 * for next/previous, up opens the player; it removed swipe-down to keep the
 * gestures apart) and Apple Music's MiniPlayer since iOS 26.1 (left = next,
 * right = previous, a light haptic on the change).
 *
 * The axis is decided ONCE, by the dominant one after the platform's touch slop
 * (the same rule `PlayerSheetFrame` and `SwipeRow` use): a horizontal swipe never
 * opens the player and a vertical one never skips. Nothing waits for a second
 * tap, so the single tap is never delayed.
 */

/** Which way a claimed gesture goes, decided once after the slop. */
internal enum class MiniAxis { Horizontal, Vertical }

/** What a released gesture asks of the card. */
internal enum class MiniAction { None, Open, Next, Previous }

/** The card's thresholds, in px for the density they were made for. */
internal data class MiniLimits(
    /** A pull up past the slop that opens the player. */
    val openPx: Float,
    /** An upward flick that opens it whatever the distance (px/s). */
    val openVelocityPx: Float,
    /** A sideways travel past the slop that changes the title. */
    val skipPx: Float,
    /** A sideways flick that changes it whatever the distance (px/s). */
    val skipVelocityPx: Float,
    /** How far the content may follow the finger, rubber band included. */
    val maxFollowPx: Float,
) {
    companion object {
        fun of(density: Density): MiniLimits = with(density) {
            MiniLimits(
                openPx = MINI_OPEN_DP.dp.toPx(),
                openVelocityPx = MINI_FLICK_DP_PER_S.dp.toPx(),
                skipPx = MINI_SKIP_DP.dp.toPx(),
                skipVelocityPx = MINI_SKIP_DP_PER_S.dp.toPx(),
                maxFollowPx = MINI_FOLLOW_DP.dp.toPx(),
            )
        }
    }
}

/** The axis once the finger has left the slop, `null` while it is still inside it. */
internal fun miniAxis(travelX: Float, travelY: Float, slop: Float): MiniAxis? {
    if (abs(travelX) <= slop && abs(travelY) <= slop) return null
    return if (abs(travelX) > abs(travelY)) MiniAxis.Horizontal else MiniAxis.Vertical
}

/**
 * The release's decision. [pastX]/[pastY] are the travel BEYOND the slop (the
 * part the content followed), [vx]/[vy] the finger's speed in px/s, positive
 * right and down.
 *
 * Distance OR a flick, and a clear flick BACK cancels even past the distance —
 * the finger changed its mind (the sheet's own rule, S4).
 */
internal fun miniRelease(
    axis: MiniAxis,
    pastX: Float,
    pastY: Float,
    vx: Float,
    vy: Float,
    limits: MiniLimits,
): MiniAction = when (axis) {
    MiniAxis.Horizontal -> {
        val dir = if (pastX != 0f) sign(pastX) else sign(vx)
        val along = vx * dir
        when {
            dir == 0f -> MiniAction.None
            along <= -limits.skipVelocityPx -> MiniAction.None
            abs(pastX) >= limits.skipPx || along >= limits.skipVelocityPx ->
                if (dir < 0f) MiniAction.Next else MiniAction.Previous
            else -> MiniAction.None
        }
    }
    MiniAxis.Vertical -> {
        val up = -pastY
        val upSpeed = -vy
        when {
            upSpeed <= -limits.openVelocityPx -> MiniAction.None
            up >= limits.openPx || upSpeed >= limits.openVelocityPx -> MiniAction.Open
            else -> MiniAction.None
        }
    }
}

/**
 * How far the content follows a sideways travel of [past] px: 1:1 up to the
 * commit distance, then a third of the rest (the rubber band), capped.
 */
internal fun miniFollow(past: Float, limits: MiniLimits): Float {
    val a = abs(past)
    val band = if (a <= limits.skipPx) a else limits.skipPx + (a - limits.skipPx) * MINI_BAND
    return band.coerceAtMost(limits.maxFollowPx) * sign(past)
}

/** The content's follow, written by the gesture and read in a layer block only. */
@Stable
internal class MiniSwipe {
    /** Px, negative to the left. */
    var x by mutableFloatStateOf(0f)
        internal set
}

/**
 * The card's swipes, as ONE pointer-input coroutine (the `SwipeRow` shape: one
 * state write per move, one settle cancelled by the next `down`).
 *
 * Place it AFTER the card's `clickable` in the chain: the main pass reaches this
 * node first, and the move it consumes once the slop is crossed is what cancels
 * the tap, so a swipe never opens the player by accident. A gesture that starts
 * on a button is claimed the same way (its tap is cancelled, it skips or opens);
 * a gesture that stays in the slop is left untouched, so every tap — the card's,
 * play/pause's, « Suivant »'s — answers as before, at once.
 */
@Composable
internal fun Modifier.miniCardGestures(
    swipe: MiniSwipe,
    /** `false` with nothing playing: a sideways swipe neither moves nor skips (nor buzzes). */
    canSkip: Boolean,
    onOpen: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
): Modifier {
    val density = LocalDensity.current
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val limits = remember(density) { MiniLimits.of(density) }
    val path = remember { FingerPath() }
    val settleJob = remember { mutableStateOf<Job?>(null) }
    // The coroutine below outlives recompositions: read each through a State.
    val moves by rememberUpdatedState(Sillon.motion.moves)
    val skips by rememberUpdatedState(canSkip)
    val open by rememberUpdatedState(onOpen)
    val next by rememberUpdatedState(onNext)
    val previous by rememberUpdatedState(onPrevious)

    // The content's return to rest, from where the finger left it and with its
    // speed (SwipeRow's spring); eco / reduced lands at once (M14).
    fun settle(velocity: Float, damping: Float) {
        settleJob.value?.cancel()
        if (!moves || swipe.x == 0f) {
            swipe.x = 0f
            return
        }
        settleJob.value = scope.launch {
            animate(
                initialValue = swipe.x,
                targetValue = 0f,
                initialVelocity = velocity,
                animationSpec = spring(
                    dampingRatio = damping,
                    stiffness = Spring.StiffnessMediumLow,
                    visibilityThreshold = 0.5f,
                ),
            ) { value, _ -> swipe.x = value }
            swipe.x = 0f
        }
    }

    return this.pointerInput(limits) {
        awaitEachGesture {
            val slop = viewConfiguration.touchSlop
            // Not `requireUnconsumed`: the play/pause and « Suivant » buttons take
            // the down for their own press, and a swipe that starts on them is
            // still the card's.
            val down = awaitFirstDown(requireUnconsumed = false)
            path.down(down.uptimeMillis)
            var axis: MiniAxis? = null
            var dir = 0f
            // Where a settle this finger interrupted had left the content.
            var base = 0f
            var travelX = 0f
            var travelY = 0f
            var cancelled = false
            try {
                while (true) {
                    val event = awaitPointerEvent()
                    val change = event.changes.firstOrNull { it.id == down.id }
                    if (change == null) {
                        cancelled = true
                        break
                    }
                    if (change.changedToUpIgnoreConsumed()) {
                        // A cancelled gesture arrives as a CONSUMED up (S8): it
                        // must not decide anything.
                        if (axis != null && change.isConsumed) cancelled = true
                        path.move(change.uptimeMillis, change.positionChangeIgnoreConsumed())
                        break
                    }
                    if (!change.pressed) {
                        cancelled = true
                        break
                    }
                    val delta = change.positionChange()
                    // Fed from the first move: a flick shorter than the slop still
                    // needs its samples (FingerPath's own note).
                    path.move(change.uptimeMillis, delta)
                    travelX += delta.x
                    travelY += delta.y
                    if (axis == null) {
                        // A pull DOWN is claimed too, and decides nothing: a
                        // deliberate drag must never end as the card's tap.
                        val decided = miniAxis(travelX, travelY, slop) ?: continue
                        axis = decided
                        dir = sign(travelX)
                        // A finger that lands mid-settle takes the content from
                        // where the spring had it, never from a jump to 0.
                        settleJob.value?.cancel()
                        base = swipe.x
                    }
                    change.consume()
                    if (axis == MiniAxis.Horizontal && skips) swipe.x = miniFollow(base + travelX - dir * slop, limits)
                }
            } catch (interrupted: CancellationException) {
                // Torn down mid-drag (a system gesture, the card leaving): the
                // content goes back to rest, then the cancellation continues.
                if (axis == MiniAxis.Horizontal) settle(0f, 1f)
                throw interrupted
            }
            val claimed = axis ?: return@awaitEachGesture
            if (cancelled) {
                settle(0f, 1f)
                return@awaitEachGesture
            }
            val vx = path.velocityX()
            val action = if (claimed == MiniAxis.Horizontal && !skips) MiniAction.None else miniRelease(
                axis = claimed,
                pastX = travelX - dir * slop,
                pastY = travelY - sign(travelY) * slop,
                vx = vx,
                vy = path.velocityY(),
                limits = limits,
            )
            when (action) {
                MiniAction.Open -> open()
                MiniAction.Next -> {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    next()
                }
                MiniAction.Previous -> {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    previous()
                }
                MiniAction.None -> Unit
            }
            if (claimed == MiniAxis.Horizontal) settle(vx, MINI_SETTLE_DAMPING)
        }
    }
}

/** A sideways swipe's commit distance: `SwipeRow`'s 60 dp (the SPA's 64 px). */
internal const val MINI_SKIP_DP = 60

/** …or its flick: `SwipeRow`'s 600 dp/s (the SPA's 0.6 px/ms). */
internal const val MINI_SKIP_DP_PER_S = 600

/** How far the sleeve and the names may follow the finger. */
internal const val MINI_FOLLOW_DP = 88

/** The share of the travel past the commit distance the content still follows. */
private const val MINI_BAND = 0.35f

/** `SwipeRow`'s release: 85 % damping keeps a little of the throw (S4). */
private const val MINI_SETTLE_DAMPING = 0.85f
