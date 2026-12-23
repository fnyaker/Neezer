package fr.neezer.mobile.designsystem

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.inset
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * The app's one slider, a "0…1" rail drawn by hand: a 6 dp hairline groove, a
 * 20 dp thumb, the fill inside the groove and a 48 dp tall finger box. Never a
 * Material default, never a second one in a feature module.
 *
 * **The value is never late, the drawing is damped** (`webapp/src/lib/slider.js`,
 * the same two constants): [onValueChange] gets the real value the instant the
 * finger asks for it (a volume, an equaliser band), and the thumb gets there on a
 * critically damped spring: it leans after the finger and glides on a tap, on a
 * release between two stops and on a value that changed elsewhere. It never
 * teleports, except when motion is reduced or off.
 *
 * * [positions] > 1 makes it discrete: `k / (positions − 1)` (ten for 1…10, 33 for
 *   −16…+16 dB). [presets] are stops that are not evenly spaced, 0…1. With either,
 *   the thumb follows the finger between the stops and glides to the nearest one on
 *   release; [dots] marks them on the rail.
 * * [onValueChangeFinished] fires once when a gesture ends (a tap, the end or the
 *   cancel of a drag, a screen reader's « set progress »): a caller that writes a
 *   setting writes there and previews in [onValueChange].
 * * [origin] fills from that point instead of from the start, and marks it with a
 *   tick: the equaliser's 0 dB at the centre.
 * * [level] is a measured level under the fill, inside the groove.
 * * [live] is for a playback position: its own small steps are drawn as they come,
 *   a jump still glides.
 */
@Composable
fun NzSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    label: String? = null,
    enabled: Boolean = true,
    positions: Int = 0,
    onValueChangeFinished: (() -> Unit)? = null,
    origin: Float? = null,
    level: Float? = null,
    stateText: String? = null,
    presets: List<Float>? = null,
    dots: Boolean = false,
    live: Boolean = false,
) {
    val colors = Sillon.colors
    val still = Sillon.motion.level != NzMotionLevel.Full
    val now = rememberUpdatedState(value.coerceIn(0f, 1f))
    val currentLevel = rememberUpdatedState(level)
    val emit = rememberUpdatedState(onValueChange)
    val finish = rememberUpdatedState(onValueChangeFinished)
    val stops = rememberUpdatedState(presets ?: nzSliderStops(positions))
    val uneven = presets != null
    val thumbAt = remember { NzSliderThumb(now.value) }
    thumbAt.adopt(now.value)

    fun set(next: Float) {
        if (next == (thumbAt.sent ?: now.value)) return
        thumbAt.sent = next
        emit.value(next)
    }

    val stillNow by rememberUpdatedState(still)
    val liveNow by rememberUpdatedState(live)
    LaunchedEffect(thumbAt) {
        thumbAt.follow({ now.value }, { stillNow }, { liveNow })
    }
    // An owner that refuses the value is believed a second after the hand let go.
    if (thumbAt.sent != null && thumbAt.hand == null) {
        LaunchedEffect(thumbAt.sent) {
            delay(1_000)
            thumbAt.sent = null
        }
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(NzMinTouchTarget)
            .semantics {
                if (label != null) contentDescription = label
                if (stateText != null) stateDescription = stateText
                progressBarRangeInfo = ProgressBarRangeInfo(
                    current = value.coerceIn(0f, 1f),
                    range = 0f..1f,
                    steps = if (presets == null && positions > 2) positions - 2 else 0,
                )
                if (enabled) {
                    setProgress { target ->
                        val asked = if (uneven) nzSliderAsked(target, now.value, stops.value) else nzSliderNearest(target, stops.value)
                        set(asked)
                        finish.value?.invoke()
                        true
                    }
                } else {
                    disabled()
                }
            }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                detectTapGestures { offset ->
                    set(nzSliderNearest(railFraction(offset.x, size.width, THUMB.toPx()), stops.value))
                    finish.value?.invoke()
                }
            }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                fun at(x: Float) {
                    val raw = railFraction(x, size.width, THUMB.toPx())
                    thumbAt.hand = raw
                    set(nzSliderNearest(raw, stops.value))
                }
                fun letGo() {
                    thumbAt.hand = null
                    thumbAt.moved = false
                    finish.value?.invoke()
                }
                detectHorizontalDragGestures(
                    onDragStart = { at(it.x) },
                    onDragEnd = ::letGo,
                    onDragCancel = ::letGo,
                ) { change, _ ->
                    thumbAt.moved = true
                    at(change.position.x)
                    change.consume()
                }
            },
    ) {
        Canvas(Modifier.fillMaxWidth().height(NzMinTouchTarget)) {
            val cy = size.height / 2f
            val thumbPx = THUMB.toPx()
            val left = thumbPx / 2f
            val span = (size.width - thumbPx).coerceAtLeast(1f)
            // Read here and nowhere else: a frame of travel is one redraw.
            val x = left + span * thumbAt.x
            // Filled from its start, the rail reaches the edges its neighbours are
            // aligned on; its first half-thumb is under the thumb or behind it.
            val railStart = if (origin == null) 0f else left
            val alpha = if (enabled) 1f else 0.4f
            // The rail is the HAIRLINE, not a well: `s2` on a glass card is
            // invisible, and a slider at 0 then reads as a lone white knob
            // floating on the card (the emulator capture of the effects card).
            groove(colors.dim.copy(alpha = REST * alpha), railStart, size.width - railStart)
            val measured = currentLevel.value
            if (measured != null) {
                groove(colors.tx.copy(alpha = 0.22f * alpha), left, left + span * measured.coerceIn(0f, 1f))
            }
            val from = if (origin == null) railStart else left + span * origin.coerceIn(0f, 1f)
            groove(colors.acMark.copy(alpha = alpha), minOf(from, x), maxOf(from, x))
            if (dots) {
                stops.value?.forEach { stop ->
                    // A notch taller than the rail: seen on the filled part too.
                    drawRoundRect(
                        color = lerp(colors.s1, colors.tx, 0.42f).copy(alpha = alpha),
                        topLeft = Offset(left + span * stop - 1.dp.toPx(), cy - 7.dp.toPx()),
                        size = Size(2.dp.toPx(), 14.dp.toPx()),
                        cornerRadius = CornerRadius(1.dp.toPx()),
                    )
                }
            }
            if (origin != null) {
                val tick = 2.dp.toPx()
                val tall = 14.dp.toPx()
                drawRoundRect(
                    color = colors.dim.copy(alpha = 0.8f * alpha),
                    topLeft = Offset(from - tick / 2f, cy - tall / 2f),
                    size = Size(tick, tall),
                    cornerRadius = CornerRadius(tick / 2f),
                )
            }
            drawCircle(color = colors.tx.copy(alpha = alpha), radius = thumbPx / 2f, center = Offset(x, cy))
        }
    }
}

/**
 * [NzSlider] for a playback position: the same rail, thumb, spring and finger box.
 *
 * * [value] and [buffered] are read by the DRAWING, never by the composition: a
 *   playhead that moves redraws this node and recomposes nothing. Both read
 *   snapshot state, 0…1.
 * * [onScrub] is where the finger is while it holds, null when it is gone: the
 *   times show it. [onSeek] fires ONCE, on a tap or when the drag ends; a drag the
 *   system takes back seeks nothing.
 * * [marks] draws over the rail, on the thumb's own run (an episode's chapters).
 *
 * What it is called and what a screen reader hears are the caller's, in [modifier].
 */
@Composable
fun NzSeekSlider(
    value: () -> Float,
    onScrub: (Float?) -> Unit,
    onSeek: (Float) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    buffered: () -> Float = { 0f },
    marks: DrawScope.() -> Unit = {},
) {
    val colors = Sillon.colors
    val still by rememberUpdatedState(Sillon.motion.level != NzMotionLevel.Full)
    val now = rememberUpdatedState(value)
    val scrub = rememberUpdatedState(onScrub)
    val seek = rememberUpdatedState(onSeek)
    // Read here without subscribing: the composition must not follow the playhead.
    val thumbAt = remember { NzSliderThumb(Snapshot.withoutReadObservation { value() }) }
    LaunchedEffect(thumbAt) { thumbAt.follow({ now.value() }, { still }, { true }) }

    Canvas(
        modifier
            .fillMaxWidth()
            .height(NzMinTouchTarget)
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                detectTapGestures { seek.value(railFraction(it.x, size.width, THUMB.toPx())) }
            }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                fun at(x: Float) {
                    val share = railFraction(x, size.width, THUMB.toPx())
                    thumbAt.hand = share
                    scrub.value(share)
                }
                fun letGo(keep: Boolean) {
                    val share = thumbAt.hand
                    // The seek moves the position at once: the thumb never sees the old one.
                    if (keep && share != null) seek.value(share)
                    thumbAt.hand = null
                    thumbAt.moved = false
                    scrub.value(null)
                }
                detectHorizontalDragGestures(
                    onDragStart = { at(it.x) },
                    onDragEnd = { letGo(true) },
                    onDragCancel = { letGo(false) },
                ) { change, _ ->
                    thumbAt.moved = true
                    at(change.position.x)
                    change.consume()
                }
            },
    ) {
        val radius = THUMB.toPx() / 2f
        val span = (size.width - 2 * radius).coerceAtLeast(1f)
        val x = radius + span * thumbAt.x
        val ahead = buffered().coerceIn(0f, 1f)
        groove(colors.dim.copy(alpha = REST), 0f, size.width)
        groove(colors.tx.copy(alpha = 0.42f), 0f, if (ahead >= 1f) size.width else maxOf(x, radius + span * ahead))
        groove(colors.acMark, 0f, x)
        inset(horizontal = radius, vertical = 0f) { marks() }
        drawCircle(colors.tx, radius, Offset(x, size.height / 2f))
    }
}

/** A length of the rail, from one x to another. */
private fun DrawScope.groove(color: Color, from: Float, to: Float) {
    val thick = TRACK.toPx()
    drawRoundRect(
        color = color,
        topLeft = Offset(from, (size.height - thick) / 2f),
        size = Size((to - from).coerceAtLeast(0f), thick),
        cornerRadius = CornerRadius(thick / 2f),
    )
}

private val TRACK = 6.dp
private val THUMB = 20.dp

/** What is left of the rail: a hairline's ink. */
private const val REST = 0.30f

private fun railFraction(x: Float, width: Int, thumbPx: Float): Float =
    ((x - thumbPx / 2f) / (width - thumbPx).coerceAtLeast(1f)).coerceIn(0f, 1f)

/** Under a moving finger: a lean of 97 ms to 2 %, not a lag (`slider.js#FOLLOW`). */
internal const val NZ_SLIDER_FOLLOW = 3600f

/** A tap, a release, a preset, another device: 240 ms (`slider.js#GLIDE`). */
internal const val NZ_SLIDER_GLIDE = 600f

/** Where the thumb is drawn, and what it is after. */
internal class NzSliderThumb(start: Float) {
    var x by mutableFloatStateOf(start)
    private var v = 0f

    /** The finger, 0…1, while it holds. */
    var hand by mutableStateOf<Float?>(null)

    /** The finger moved since it landed: the first jump to it is a glide. */
    var moved = false

    /**
     * The value just sent. Until the owner hands one back its own is the old one,
     * and the thumb must not set out for it.
     */
    var sent by mutableStateOf<Float?>(null)
    private var owner = start

    fun adopt(value: Float) {
        if (value == owner) return
        owner = value
        sent = null
    }

    fun target(value: Float): Float = hand ?: sent ?: value

    /**
     * Goes after [value] for as long as it is drawn. The flow carries the target
     * itself: « is it away? » would stay true, and say nothing, when the clock moves
     * in the very frame a travel ends.
     */
    suspend fun follow(value: () -> Float, still: () -> Boolean, live: () -> Boolean) {
        snapshotFlow { target(value()) }.collect {
            if (x != target(value())) travel(value, still, live())
        }
    }

    /** Runs until the thumb is where it should be. The target is read at each frame. */
    suspend fun travel(value: () -> Float, still: () -> Boolean, live: Boolean) {
        if (still() || (live && hand == null && abs(target(value()) - x) < LIVE_STEP)) {
            x = target(value())
            v = 0f
            return
        }
        var last = withFrameNanos { it }
        while (true) {
            val frame = withFrameNanos { it }
            // A long task: one frame of 30 Hz at most, never a jump.
            step(target(value()), ((frame - last) / 1e9f).coerceIn(0.001f, 1f / 30f))
            last = frame
            if (still() || (abs(x - target(value())) < 0.0005f && abs(v) < 0.005f)) {
                x = target(value())
                v = 0f
                return
            }
        }
    }

    /** One step of the spring, exact for any [dt] (`slider.js#springStep`). */
    fun step(target: Float, dt: Float) {
        val w = sqrt(if (hand != null && moved) NZ_SLIDER_FOLLOW else NZ_SLIDER_GLIDE)
        val d = x - target
        val c = v + w * d
        val e = exp(-w * dt)
        x = target + (d + c * dt) * e
        v = (v - w * c * dt) * e
    }

    private companion object {
        const val LIVE_STEP = 0.02f
    }
}

internal fun nzSliderStops(positions: Int): List<Float>? =
    if (positions < 2) null else List(positions) { it.toFloat() / (positions - 1) }

/** The nearest stop, or the position itself when there is none. */
internal fun nzSliderNearest(raw: Float, stops: List<Float>?): Float {
    val v = if (raw.isNaN()) 0f else raw.coerceIn(0f, 1f)
    return stops?.minByOrNull { abs(it - v) } ?: v
}

/**
 * What a screen reader's « set progress » means: it moves by a twentieth of the
 * range, which between two presets further apart would change nothing. There it is
 * the next stop in its direction. ([ProgressBarRangeInfo.steps] says evenly spaced ones.)
 */
internal fun nzSliderAsked(raw: Float, value: Float, stops: List<Float>?): Float {
    val near = nzSliderNearest(raw, stops)
    if (stops == null || near != nzSliderNearest(value, stops) || raw == value) return near
    val sorted = stops.sorted()
    return (if (raw > value) sorted.firstOrNull { it > value } else sorted.lastOrNull { it < value }) ?: near
}

/**
 * [NzSlider]'s value for a raw 0…1 position: clamped, and snapped to the nearest
 * of [positions] equal stops when there are at least two.
 */
fun nzSliderSnap(raw: Float, positions: Int): Float {
    val v = if (raw.isNaN()) 0f else raw.coerceIn(0f, 1f)
    if (positions < 2) return v
    val last = positions - 1
    return (v * last).roundToInt().toFloat() / last
}

/** The stop a discrete [NzSlider] value stands on, 0 … `positions − 1`. */
fun nzSliderStop(value: Float, positions: Int): Int =
    if (positions < 2) 0 else (nzSliderSnap(value, positions) * (positions - 1)).roundToInt()
