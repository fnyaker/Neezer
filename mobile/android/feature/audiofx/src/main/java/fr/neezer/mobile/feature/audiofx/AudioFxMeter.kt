package fr.neezer.mobile.feature.audiofx

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.withInfiniteAnimationFrameMillis
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import fr.neezer.mobile.designsystem.NzDur
import fr.neezer.mobile.designsystem.NzMinTouchTarget
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.Sillon
import kotlin.math.max
import kotlin.math.min

/**
 * What the eye follows on the meter, frame by frame (`saturation.js#createBallistics`,
 * number for number): up at once, down 40 dB a second, and a mark that stays a
 * second on the highest value, then comes down 20 dB in 1.7 s (IEC 60268-18). All
 * of it in dB per SECOND: 60, 90 and 120 Hz draw the same movement.
 *
 * Read in the draw phase only ([version]): a frame of meter is one redraw of a
 * canvas, never a recomposition.
 */
internal class FxGauge(private val bands: Int = 10) {
    val level = FloatArray(bands)
    val mark = FloatArray(bands)
    private val until = LongArray(bands)
    private var last = -1L
    private var lampAt = Long.MIN_VALUE / 2

    /** Bumped at every step: what a canvas reads to be redrawn. */
    var version by mutableIntStateOf(0)
        private set

    /** The limiter took something off within the last quarter of a second. */
    var lit by mutableStateOf(false)
        private set

    /** One frame at [now] ms; null is silence. */
    fun step(reading: List<Float>?, reductionDb: Double, now: Long) {
        val dt = if (last < 0) 0f else ((now - last) / 1000f).coerceIn(0f, 1f)
        last = now
        for (i in 0 until bands) {
            val v = (reading?.getOrNull(i) ?: 0f).coerceIn(0f, 1f)
            level[i] = max(v, level[i] - FALL_DB_S / RANGE_DB * dt)
            if (level[i] >= mark[i]) {
                mark[i] = level[i]
                until[i] = now + HOLD_MS
            } else if (now > until[i]) {
                mark[i] = max(level[i], mark[i] - MARK_FALL_DB_S / RANGE_DB * min(dt, (now - until[i]) / 1000f))
            }
        }
        if (reductionDb >= LAMP_DB) lampAt = now
        lit = now - lampAt < LAMP_HOLD_MS
        version++
    }

    fun clear() {
        level.fill(0f)
        mark.fill(0f)
        last = -1L
        lampAt = Long.MIN_VALUE / 2
        lit = false
        version++
    }

    internal companion object {
        const val RANGE_DB = 60f
        const val FALL_DB_S = 40f
        const val HOLD_MS = 1000L
        const val MARK_FALL_DB_S = 20f / 1.7f

        /** Under a tenth of a decibel nothing is heard. */
        const val LAMP_DB = 0.1
        const val LAMP_HOLD_MS = 250L
    }
}

/**
 * The meter's frames: one reading asked for and one step drawn at every frame of
 * the display, while [running]. No timer and no rate: a screen that stops drawing
 * stops the meter.
 */
@Composable
internal fun MeterFrames(model: AudioFxModel, running: Boolean) {
    LaunchedEffect(model, running) {
        while (running) withInfiniteAnimationFrameMillis { model.meterFrame(it) }
    }
}

/** One band's level and its peak mark, on the rail of the slider drawn over it. */
@Composable
internal fun FxBandLevel(gauge: FxGauge, index: Int, modifier: Modifier = Modifier) {
    val colors = Sillon.colors
    Canvas(modifier.fillMaxWidth().height(NzMinTouchTarget)) {
        gauge.version
        val track = 6.dp.toPx()
        val left = 10.dp.toPx()
        val span = size.width - 2 * left
        val top = (size.height - track) / 2f
        val level = gauge.level[index]
        if (level > 0f) {
            drawRoundRect(
                color = colors.tx.copy(alpha = 0.26f),
                topLeft = Offset(left, top),
                size = Size(span * level, track),
                cornerRadius = CornerRadius(track / 2f),
            )
        }
        val mark = gauge.mark[index]
        if (mark > 0f) {
            drawRect(
                color = colors.tx.copy(alpha = 0.62f),
                topLeft = Offset(left + span * mark - 1.dp.toPx(), top),
                size = Size(2.dp.toPx(), track),
            )
        }
    }
}

/**
 * The limiter's lamp: a point of light, not an alarm. On at once, out slowly, and
 * its state is its name for a screen reader, never an announcement.
 */
@Composable
internal fun FxLamp(gauge: FxGauge, modifier: Modifier = Modifier) {
    val colors = Sillon.colors
    val lit = gauge.lit
    val still = Sillon.motion.level != NzMotionLevel.Full
    val glow by animateFloatAsState(
        targetValue = if (lit) 1f else 0f,
        animationSpec = if (still) snap() else tween(if (lit) NzDur.Instant else NzDur.Screen),
        label = "limiteur",
    )
    Canvas(
        modifier.size(12.dp).semantics {
            contentDescription = if (lit) FxCopy.LIMITER_ON else FxCopy.LIMITER_OFF
        },
    ) {
        drawCircle(colors.tx.copy(alpha = 0.16f), radius = 3.dp.toPx())
        if (glow > 0f) {
            if (!still) drawCircle(colors.acMark.copy(alpha = 0.28f * glow), radius = 6.dp.toPx())
            drawCircle(colors.acMark.copy(alpha = glow), radius = 3.dp.toPx())
        }
    }
}
