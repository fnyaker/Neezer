package fr.neezer.mobile.designsystem

import android.graphics.Bitmap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * The web's colour algorithms, PORTED from its source — not matched to a
 * screenshot (reported 2026-12-04: the native Pochette theme stayed « une sorte
 * d'orange » whatever played, and the glass read darker than the web's).
 *
 * Each function names the file and the lines it ports, and keeps the web's
 * constants, so a change on one side is a diff on the other:
 *
 * - [sample]: `webapp/src/lib/color.js#sampleOfImage` — a 24 × 24 draw, the most
 *   saturated mid-bright pixel (a grey sleeve gets its average), plus the
 *   average's [levelFactor]. What the Pochette accent and the player's backdrop
 *   read.
 * - [levelFactor]: `lib/color.js#levelFactor` — the band that lightens a dark
 *   sleeve and darkens a bright one (luma 64…120 untouched, ×1.5 at most,
 *   ×0.65 at least), applied as a `brightness()` on the blurred art.
 * - [palette]: `lib/coverpalette.js#analyse`, the part the shell's ground uses
 *   — a 4-bit histogram of a 64 × 64 draw, its most populous bin's mean as the
 *   dominant colour (the ground's 32 % tint), and the average.
 * - [readableAccent] / [accentFor]: `lib/sillon.js` — the accent scaled (hue
 *   kept) until it carries 4.5:1 on `#0C0C0B`, then mixed toward white.
 *
 * All pure on ARGB pixel arrays, so `CoverColorTest` checks them against values
 * computed by the web's own functions.
 */
object NzCoverColor {
    /** `lib/color.js#FALLBACK`: what an unreadable sleeve resolves to. */
    val FALLBACK: IntArray = intArrayOf(60, 40, 90)

    /** `lib/theme.js#ACCENT_FALLBACK`: a sleeve-less title's accent. */
    const val ACCENT_FALLBACK: String = "#FF6B4A"

    /** `lib/sillon.js#ON_ACCENT`: the ink an accent must read under. */
    private val ON_ACCENT = intArrayOf(0x0C, 0x0C, 0x0B)

    /** `sampleOfImage`'s canvas. */
    const val SAMPLE_PX: Int = 24

    /** `coverpalette.js#PALETTE_SIZE`. */
    const val PALETTE_PX: Int = 64

    private const val ALPHA_MIN = 200
    private const val LEVEL_LOW = 64.0
    private const val LEVEL_HIGH = 120.0
    private const val LEVEL_MIN = 0.65
    private const val LEVEL_MAX = 1.5

    /** `sampleOfImage`'s answer: the accent's source colour and the level factor. */
    data class Sample(val color: IntArray, val factor: Float) {
        override fun equals(other: Any?): Boolean =
            other is Sample && color.contentEquals(other.color) && factor == other.factor

        override fun hashCode(): Int = color.contentHashCode() * 31 + factor.hashCode()
    }

    /** The two answers of `coverpalette.analyse` the ground reads. */
    data class Palette(val dominant: IntArray, val average: IntArray) {
        override fun equals(other: Any?): Boolean =
            other is Palette && dominant.contentEquals(other.dominant) && average.contentEquals(other.average)

        override fun hashCode(): Int = dominant.contentHashCode() * 31 + average.contentHashCode()
    }

    private fun clamp8(v: Double): Int = max(0, min(255, v.roundToInt()))

    /** `lib/color.js#levelFactor`, on sRGB luma 0…255. */
    fun levelFactor(rgb: IntArray?): Float {
        if (rgb == null || rgb.size < 3) return 1f
        val l = 0.2126 * rgb[0] + 0.7152 * rgb[1] + 0.0722 * rgb[2]
        if (!(l > 0)) return LEVEL_MAX.toFloat()
        if (l < LEVEL_LOW) return min(LEVEL_MAX, max(1.0, LEVEL_LOW / l)).toFloat()
        if (l > LEVEL_HIGH) return min(1.0, max(LEVEL_MIN, LEVEL_HIGH / l)).toFloat()
        return 1f
    }

    /**
     * `lib/color.js#sampleOfImage` (lines 53-100), on `argb` pixels already
     * drawn at [SAMPLE_PX] × [SAMPLE_PX]. The score is the web's:
     * `sat × (1 − |max/255 − 0.55|)`, ties keep the FIRST pixel (strict `>`).
     */
    fun sample(argb: IntArray): Sample {
        var best = FALLBACK
        var bestScore = -1.0
        var r = 0L
        var g = 0L
        var b = 0L
        var n = 0
        for (p in argb) {
            val a = p ushr 24 and 0xFF
            if (a < ALPHA_MIN) continue
            val cr = p shr 16 and 0xFF
            val cg = p shr 8 and 0xFF
            val cb = p and 0xFF
            r += cr
            g += cg
            b += cb
            n++
            val mx = max(cr, max(cg, cb))
            val mn = min(cr, min(cg, cb))
            val sat = if (mx == 0) 0.0 else (mx - mn).toDouble() / mx
            val lum = mx / 255.0
            val score = sat * (1 - abs(lum - 0.55))
            if (score > bestScore) {
                bestScore = score
                best = intArrayOf(cr, cg, cb)
            }
        }
        if (n == 0) return Sample(FALLBACK, 1f)
        val average = intArrayOf(
            (r.toDouble() / n).roundToInt(),
            (g.toDouble() / n).roundToInt(),
            (b.toDouble() / n).roundToInt(),
        )
        return Sample(if (bestScore > 0.15) best else average, levelFactor(average))
    }

    /**
     * `lib/coverpalette.js#analyse` (dominant and average only), on `argb`
     * pixels drawn at [PALETTE_PX] × [PALETTE_PX]. Bins are the top four bits
     * of each channel; sorted by population (stable, as `Array.sort` is), the
     * first bin's MEAN is the dominant colour. `null` for a fully transparent
     * image, as the web returns.
     */
    fun palette(argb: IntArray): Palette? {
        // key -> [r, g, b, n, firstSeen]
        val hist = LinkedHashMap<Int, LongArray>()
        var tr = 0L
        var tg = 0L
        var tb = 0L
        var tn = 0L
        for (p in argb) {
            if ((p ushr 24 and 0xFF) < ALPHA_MIN) continue
            val r = p shr 16 and 0xFF
            val g = p shr 8 and 0xFF
            val b = p and 0xFF
            tr += r
            tg += g
            tb += b
            tn++
            val key = ((r shr 4) shl 8) or ((g shr 4) shl 4) or (b shr 4)
            val bin = hist.getOrPut(key) { LongArray(4) }
            bin[0] += r.toLong()
            bin[1] += g.toLong()
            bin[2] += b.toLong()
            bin[3]++
        }
        if (tn == 0L) return null
        val average = intArrayOf(clamp8(tr.toDouble() / tn), clamp8(tg.toDouble() / tn), clamp8(tb.toDouble() / tn))
        // The web keeps up to five DISTINCT colours; the first is always the
        // most populous bin's mean, which is all the ground reads.
        val bins = hist.values.sortedByDescending { it[3] }
        val first = bins.firstOrNull() ?: return Palette(average, average)
        val dominant = intArrayOf(
            clamp8(first[0].toDouble() / first[3]),
            clamp8(first[1].toDouble() / first[3]),
            clamp8(first[2].toDouble() / first[3]),
        )
        return Palette(dominant, average)
    }

    /** `lib/sillon.js#luminance`: WCAG 2.1 relative luminance. */
    fun luminance(rgb: IntArray): Double {
        fun lin(v: Int): Double {
            val c = max(0, min(255, v)) / 255.0
            return if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * lin(rgb[0]) + 0.7152 * lin(rgb[1]) + 0.0722 * lin(rgb[2])
    }

    /** `lib/sillon.js#contrast`: WCAG 2.1 ratio, 1…21. */
    fun contrast(a: IntArray, b: IntArray): Double {
        val la = luminance(a)
        val lb = luminance(b)
        return (max(la, lb) + 0.05) / (min(la, lb) + 0.05)
    }

    /**
     * `lib/sillon.js#readableAccent` (lines 117-132): unchanged when it already
     * carries [ratio]; else the channels are SCALED (×1.05 … ×8, hue kept), and
     * a colour with a dead channel finishes by mixing white in (5 % steps).
     * The loops step a Double the way the web's do, so they visit the same
     * factors.
     */
    fun readableAccent(rgb: IntArray, on: IntArray = ON_ACCENT, ratio: Double = 4.5): IntArray {
        val base = IntArray(3) { max(0, min(255, rgb.getOrElse(it) { 0 })) }
        if (contrast(base, on) >= ratio) return base
        var last = base
        var s = 1.05
        while (s <= 8.0001) {
            last = IntArray(3) { clamp8(base[it] * s) }
            if (contrast(last, on) >= ratio) return last
            s += 0.05
        }
        var k = 0.05
        while (k <= 1.0001) {
            val mixed = IntArray(3) { clamp8(last[it] + (255 - last[it]) * k) }
            if (contrast(mixed, on) >= ratio) return mixed
            k += 0.05
        }
        return intArrayOf(255, 255, 255)
    }

    /** `lib/sillon.js#accentFor`: the hex the Pochette theme paints. */
    fun accentFor(rgb: IntArray): String = hex(readableAccent(rgb))

    /** `lib/sillon.js#toHex`: `#RRGGBB`, upper case. */
    fun hex(rgb: IntArray): String =
        "#" + (0..2).joinToString("") { "%02X".format(max(0, min(255, rgb[it]))) }

    /**
     * The pixels of a decoded cover drawn at `size` × `size` — the canvas
     * `drawImage(img, 0, 0, size, size)` the web reads back. Filtered scaling,
     * as a canvas draw is. Off the main thread: the caller is on `Default`.
     */
    fun pixels(bitmap: ImageBitmap, size: Int): IntArray {
        val source = bitmap.asAndroidBitmap()
        val drawn = if (source.width == size && source.height == size) {
            source
        } else {
            Bitmap.createScaledBitmap(source, size, size, true)
        }
        val out = IntArray(size * size)
        drawn.getPixels(out, 0, size, 0, 0, size, size)
        if (drawn !== source) drawn.recycle()
        return out
    }

    /** A colour as an opaque ARGB `Int`, for a `Color(…)`. */
    fun argb(rgb: IntArray): Int =
        (0xFF shl 24) or (max(0, min(255, rgb[0])) shl 16) or (max(0, min(255, rgb[1])) shl 8) or max(0, min(255, rgb[2]))

}
