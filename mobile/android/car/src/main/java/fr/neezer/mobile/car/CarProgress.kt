package fr.neezer.mobile.car

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View

/**
 * Where the title stands, as the FULL card prints it: two clocks and a thin line
 * between them. Pure, so the JVM tests hold the numbers without a view.
 */
object CarProgress {
    /** `m:ss`, `h:mm:ss` from one hour; an unknown or negative time reads `0:00`. */
    fun clock(seconds: Double): String {
        val whole = if (seconds.isFinite()) seconds.toLong().coerceAtLeast(0L) else 0L
        val hours = whole / 3600
        val minutes = (whole % 3600) / 60
        val rest = whole % 60
        return if (hours > 0) {
            "%d:%02d:%02d".format(hours, minutes, rest)
        } else {
            "%d:%02d".format(minutes, rest)
        }
    }

    /** How much of the line is filled: 0 while the length is unknown, never past 1. */
    fun fraction(position: Double, duration: Double): Float {
        if (!position.isFinite() || !duration.isFinite() || duration <= 0.0) return 0f
        return (position / duration).toFloat().coerceIn(0f, 1f)
    }
}

/**
 * The line itself: a rounded track and the part already played, in the accent.
 * Read-only on purpose: on the road a drag here would fight the card's own swipes.
 */
class CarProgressView(context: Context) : View(context) {
    private val track = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val box = RectF()
    private var fraction = 0f

    var trackColor: Int
        get() = track.color
        set(value) {
            track.color = value
            invalidate()
        }

    var fillColor: Int
        get() = fill.color
        set(value) {
            fill.color = value
            invalidate()
        }

    /** The share played, 0..1. */
    fun setFraction(value: Float) {
        val next = value.coerceIn(0f, 1f)
        if (next == fraction) return
        fraction = next
        invalidate()
    }

    fun fraction(): Float = fraction

    override fun onDraw(canvas: Canvas) {
        val radius = height / 2f
        box.set(0f, 0f, width.toFloat(), height.toFloat())
        canvas.drawRoundRect(box, radius, radius, track)
        if (fraction <= 0f) return
        // Never narrower than the line is tall, or a short played part is a sliver.
        val played = (width * fraction).coerceAtLeast(height.toFloat())
        box.set(0f, 0f, played.coerceAtMost(width.toFloat()), height.toFloat())
        canvas.drawRoundRect(box, radius, radius, fill)
    }
}
