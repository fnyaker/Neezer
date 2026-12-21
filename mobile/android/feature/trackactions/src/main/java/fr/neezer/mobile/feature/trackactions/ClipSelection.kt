package fr.neezer.mobile.feature.trackactions

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** The server's longest clip (`share.py`'s `CLIP_MAX_SECONDS`, the core's `CLIP_MAX_SECONDS`). */
const val CLIP_MAX = 600.0

/** A selection never collapses to nothing (`ShareSheet.svelte`'s `MIN_CLIP`). */
const val MIN_CLIP = 1.0

/** Seconds visible at the deepest zoom (`MIN_WINDOW`). */
const val MIN_WINDOW = 3.0

/**
 * « Extrait »'s selection and view, PORTED from `ShareSheet.svelte`'s geometry:
 * the clip `start..end` (seconds), the zoom, and the window's left edge. Every
 * operation returns a new value already clamped — a drag can never leave a
 * selection shorter than [MIN_CLIP], longer than [CLIP_MAX] (anchored on the
 * edge NOT being dragged, `capClip`), or outside the file.
 *
 * Positions on screen are FRACTIONS of the timeline's width (0..1), so the rules
 * are plain arithmetic a JVM test checks, whatever the pixels.
 */
data class ClipSelection(
    val duration: Double,
    val start: Double,
    val end: Double,
    val zoom: Double = 1.0,
    val viewStart: Double = 0.0,
) {
    /** What a grab on the timeline takes hold of. */
    enum class Grab { Start, End, Move, Create }

    val length: Double get() = end - start
    private val total: Double get() = max(duration, 1e-6)
    val visSpan: Double get() = total / zoom
    val maxZoom: Double get() = max(1.0, (if (duration > 0) duration else 60.0) / MIN_WINDOW)

    fun fraction(t: Double): Double = (t - viewStart) / visSpan
    fun timeAt(fraction: Double): Double = (viewStart + fraction * visSpan).coerceIn(0.0, duration)

    /** `setZoom`: the time under [anchorFraction] stays put while the scale changes. */
    fun zoomed(z: Double, anchorT: Double? = null, anchorFraction: Double? = null): ClipSelection {
        val next = z.coerceIn(1.0, maxZoom)
        val span = total / next
        val left = if (anchorT != null && anchorFraction != null) {
            anchorT - anchorFraction * span
        } else {
            viewStart + visSpan / 2 - span / 2
        }
        return copy(zoom = next, viewStart = left).clampedView()
    }

    fun zoomedIn(): ClipSelection = zoomed(zoom * 1.8)
    fun zoomedOut(): ClipSelection = zoomed(zoom / 1.8)
    val canZoomIn: Boolean get() = zoom < maxZoom - 0.001
    val canZoomOut: Boolean get() = zoom > 1.001

    /** « Ajuster à la sélection »: the clip fills ~70 % of the timeline. */
    fun fitted(): ClipSelection {
        val len = max(length, MIN_WINDOW)
        val z = min(maxZoom, total / (len * 1.4)).coerceAtLeast(1.0)
        val span = total / z
        return copy(zoom = z, viewStart = start - (span - length) / 2).clampedView()
    }

    /** The overview strip: the window centred on [fraction] of the whole file. */
    fun centred(fraction: Double): ClipSelection =
        copy(viewStart = fraction.coerceIn(0.0, 1.0) * total - visSpan / 2).clampedView()

    /** The window dragged by [delta] seconds from where it was grabbed (« Fichier complet », zoomed in). */
    fun panned(from: Double, delta: Double): ClipSelection = copy(viewStart = from - delta).clampedView()

    /** What a press at [t] holds: an edge within [slop] seconds, the inside, or nothing. */
    fun grab(t: Double, slop: Double): Grab {
        val toStart = abs(t - start)
        val toEnd = abs(t - end)
        return when {
            toStart <= slop && toStart <= toEnd -> Grab.Start
            toEnd <= slop -> Grab.End
            t > start && t < end -> Grab.Move
            else -> Grab.Create
        }
    }

    fun withStart(t: Double): ClipSelection {
        val s = min(t, end - MIN_CLIP).coerceAtLeast(0.0)
        return copy(start = s).capped(dragged = Grab.Start)
    }

    fun withEnd(t: Double): ClipSelection {
        val e = max(t, start + MIN_CLIP).coerceAtMost(duration)
        return copy(end = e).capped(dragged = Grab.End)
    }

    /** The whole clip slid by [delta] from where it was grabbed (`s0..e0`). */
    fun slid(s0: Double, e0: Double, delta: Double): ClipSelection {
        val len = e0 - s0
        val s = (s0 + delta).coerceIn(0.0, max(0.0, duration - len))
        return copy(start = s, end = s + len)
    }

    /** A new clip drawn from [anchor] to [t]. */
    fun drawn(anchor: Double, t: Double): ClipSelection {
        var s = min(anchor, t).coerceAtLeast(0.0)
        var e = max(anchor, t).coerceAtMost(duration)
        if (e - s < MIN_CLIP) {
            if (t >= anchor) e = min(duration, s + MIN_CLIP) else s = max(0.0, e - MIN_CLIP)
        }
        return copy(start = s, end = e).capped(dragged = if (t >= anchor) Grab.End else Grab.Start)
    }

    private fun capped(dragged: Grab): ClipSelection {
        if (end - start <= CLIP_MAX) return this
        return if (dragged == Grab.End) copy(end = start + CLIP_MAX) else copy(start = end - CLIP_MAX)
    }

    private fun clampedView(): ClipSelection =
        copy(viewStart = viewStart.coerceIn(0.0, max(0.0, total - visSpan)))

    companion object {
        /**
         * `defaultSelection`: 30 s around [at] (the playhead, when this title
         * plays), else the first 30 s — the most likely « share this bit ».
         */
        fun initial(duration: Double, at: Double?): ClipSelection {
            val len = min(30.0, if (duration > 0) duration else 30.0)
            val whole = if (duration > 0) duration else len
            val start = ((at ?: 0.0) - len / 2).coerceAtMost(whole - len).coerceAtLeast(0.0)
            val end = if (duration > 0) min(start + len, duration) else start + len
            return ClipSelection(duration = duration, start = start, end = end)
        }
    }
}

/** `niceStep`: the ruler's tick, the first step at least [minSeconds] wide. */
internal fun rulerStep(minSeconds: Double): Int =
    listOf(1, 2, 5, 10, 15, 30, 60, 120, 300, 600, 900, 1800, 3600).firstOrNull { it >= minSeconds } ?: 7200

/** `peakRange`: the envelope over `t0..t1`, so a zoomed-out bar keeps its true height. */
internal fun peakOver(peaks: List<Float>, duration: Double, t0: Double, t1: Double): Float {
    if (peaks.isEmpty() || duration <= 0) return 0f
    val n = peaks.size
    val i0 = ((t0 / duration) * n).toInt().coerceIn(0, n - 1)
    val i1 = kotlin.math.ceil((t1 / duration) * n).toInt().coerceIn(0, n - 1)
    if (i1 - i0 <= 1) {
        val f = (((t0 + t1) / 2) / duration) * (n - 1)
        val i = f.toInt()
        if (i < 0) return peaks[0]
        if (i >= n - 1) return peaks[n - 1]
        val frac = (f - i).toFloat()
        return peaks[i] * (1 - frac) + peaks[i + 1] * frac
    }
    var m = 0f
    for (i in i0..i1) if (peaks[i] > m) m = peaks[i]
    return m
}

/** `_ts_label`: `1m02s`, `1h02m03s` — the clip's tag in its file name. */
internal fun clipLabel(seconds: Double): String {
    val total = seconds.toInt().coerceAtLeast(0)
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) "${h}h${"%02d".format(m)}m${"%02d".format(s)}s" else "${m}m${"%02d".format(s)}s"
}
