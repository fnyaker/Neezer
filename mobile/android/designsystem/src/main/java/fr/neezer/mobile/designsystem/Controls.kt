package fr.neezer.mobile.designsystem

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/**
 * A vertical fader — the ten of the equaliser, and any "0…1" control the app
 * draws by hand.
 *
 * It is measured the way the SPA's faders are: the TRACK is 6 dp, the thumb 20,
 * and the finger's box is 48 × [height] dp, so a control drawn slim still takes
 * a thumb. The fill sits inside the track and its top edge is the value — the
 * keyboard and the screen reader get the value through
 * [ProgressBarRangeInfo], not through the pixels.
 *
 * The level is not animated (M6): it follows the finger.
 */
@Composable
fun NzFader(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    height: Dp = 140.dp,
    label: String? = null,
    enabled: Boolean = true,
) {
    val colors = Sillon.colors
    val current = rememberUpdatedState(value)
    val emit = rememberUpdatedState(onValueChange)
    val trackWidth = 6.dp
    val thumb = 20.dp
    fun valueAt(y: Float, h: Float): Float = (1f - (y / h)).coerceIn(0f, 1f)
    Box(
        modifier = modifier
            .sizeIn(minWidth = NzMinTouchTarget, minHeight = NzMinTouchTarget)
            .size(width = NzMinTouchTarget, height = height)
            .semantics {
                if (label != null) contentDescription = label
                progressBarRangeInfo = ProgressBarRangeInfo(value, 0f..1f)
            }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                detectTapGestures { offset ->
                    emit.value(valueAt(offset.y, size.height.toFloat()))
                }
            }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                detectVerticalDragGestures(
                    onDragStart = { offset -> emit.value(valueAt(offset.y, size.height.toFloat())) },
                ) { change, _ ->
                    emit.value(valueAt(change.position.y, size.height.toFloat()))
                    change.consume()
                }
            },
    ) {
        Canvas(Modifier.size(NzMinTouchTarget, height)) {
            val cx = size.width / 2f
            val trackW = trackWidth.toPx()
            val top = thumb.toPx() / 2f
            val bottom = size.height - thumb.toPx() / 2f
            val span = (bottom - top).coerceAtLeast(1f)
            val v = current.value.coerceIn(0f, 1f)
            val knobY = bottom - span * v
            drawRoundRect(
                color = colors.s2,
                topLeft = Offset(cx - trackW / 2f, top),
                size = Size(trackW, span),
                cornerRadius = CornerRadius(trackW / 2f),
            )
            drawRoundRect(
                color = colors.acMark,
                topLeft = Offset(cx - trackW / 2f, knobY),
                size = Size(trackW, bottom - knobY),
                cornerRadius = CornerRadius(trackW / 2f),
            )
            drawCircle(color = colors.tx, radius = thumb.toPx() / 2f, center = Offset(cx, knobY))
        }
    }
}

/**
 * A horizontal slider — the app's one "0…1" rail drawn by hand: a 6 dp
 * hairline groove, a 20 dp thumb, the fill inside the groove, and a 48 dp tall
 * finger box (MB1's target) — the drawing `AudioEffects.svelte` gives its
 * `input[type=range]`, never a Material default. The effects card's sliders,
 * the equaliser's ten bands and Téléchargements' « Titres préchargés » all use it.
 *
 * * [positions] > 1 makes it discrete: the value snaps to `k / (positions − 1)`
 *   (ten positions for 1…10, 33 for −16…+16 dB). 0 is continuous.
 * * [onValueChangeFinished] fires once when a gesture ends (a tap, the end or
 *   the cancel of a drag, a screen reader's « set progress »): a caller that
 *   writes a setting writes there and previews in [onValueChange].
 * * [origin] fills from that point instead of from the start, and marks it with
 *   a tick — the equaliser's 0 dB at the centre.
 * * [level] is a measured level under the fill, inside the groove (the SPA's
 *   `.fader-level`).
 *
 * The thumb is not animated (M6): it follows the finger.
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
) {
    val colors = Sillon.colors
    val current = rememberUpdatedState(value)
    val currentLevel = rememberUpdatedState(level)
    val emit = rememberUpdatedState(onValueChange)
    val finish = rememberUpdatedState(onValueChangeFinished)
    val track = 6.dp
    val thumb = 20.dp
    fun at(x: Float, width: Float, thumbPx: Float): Float {
        val span = (width - thumbPx).coerceAtLeast(1f)
        return nzSliderSnap((x - thumbPx / 2f) / span, positions)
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
                    steps = if (positions > 2) positions - 2 else 0,
                )
                if (enabled) {
                    setProgress { target ->
                        emit.value(nzSliderSnap(target, positions))
                        finish.value?.invoke()
                        true
                    }
                } else {
                    disabled()
                }
            }
            .pointerInput(enabled, positions) {
                if (!enabled) return@pointerInput
                val thumbPx = thumb.toPx()
                detectTapGestures { offset ->
                    emit.value(at(offset.x, size.width.toFloat(), thumbPx))
                    finish.value?.invoke()
                }
            }
            .pointerInput(enabled, positions) {
                if (!enabled) return@pointerInput
                val thumbPx = thumb.toPx()
                detectHorizontalDragGestures(
                    onDragStart = { offset -> emit.value(at(offset.x, size.width.toFloat(), thumbPx)) },
                    onDragEnd = { finish.value?.invoke() },
                    onDragCancel = { finish.value?.invoke() },
                ) { change, _ ->
                    emit.value(at(change.position.x, size.width.toFloat(), thumbPx))
                    change.consume()
                }
            },
    ) {
        Canvas(Modifier.fillMaxWidth().height(NzMinTouchTarget)) {
            val cy = size.height / 2f
            val trackPx = track.toPx()
            val thumbPx = thumb.toPx()
            val left = thumbPx / 2f
            val span = (size.width - thumbPx).coerceAtLeast(1f)
            val v = current.value.coerceIn(0f, 1f)
            val x = left + span * v
            val alpha = if (enabled) 1f else 0.4f
            val radius = CornerRadius(trackPx / 2f)
            // The rail is the HAIRLINE, not a well: `s2` on a glass card is
            // invisible, and a slider at 0 then reads as a lone white knob
            // floating on the card (the emulator capture of the effects card).
            drawRoundRect(
                color = colors.dim.copy(alpha = 0.30f * alpha),
                topLeft = Offset(left, cy - trackPx / 2f),
                size = Size(span, trackPx),
                cornerRadius = radius,
            )
            val measured = currentLevel.value
            if (measured != null) {
                drawRoundRect(
                    color = colors.tx.copy(alpha = 0.22f * alpha),
                    topLeft = Offset(left, cy - trackPx / 2f),
                    size = Size(span * measured.coerceIn(0f, 1f), trackPx),
                    cornerRadius = radius,
                )
            }
            val from = left + span * (origin ?: 0f).coerceIn(0f, 1f)
            drawRoundRect(
                color = colors.acMark.copy(alpha = alpha),
                topLeft = Offset(minOf(from, x), cy - trackPx / 2f),
                size = Size(kotlin.math.abs(x - from), trackPx),
                cornerRadius = radius,
            )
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
