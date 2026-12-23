package fr.neezer.mobile.designsystem

import android.graphics.Bitmap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import kotlin.math.abs
import kotlin.math.hypot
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
 * - [vivify] / [boostFor]: `lib/vibrance.js` — a dull sleeve's colours pushed in
 *   Oklch, a strong one untouched, a grey one left grey.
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

    // `lib/vibrance.js`, same names, same numbers.
    private const val STRONG = 0.12
    private const val PULL = 0.2
    private const val BOOST_MAX = 3.6
    private const val GREY = 0.008
    private const val COLOURED = 0.02
    private const val PALE = 0.014
    private const val LIT = 0.6

    /** `lib/sillon.js#SILVER`: the accent of a sleeve with no colour. */
    private const val SILVER = "#D8D8D8"

    /** `sampleOfImage`'s answer: the accent's source colour, the level factor, the missing saturation. */
    data class Sample(val color: IntArray, val factor: Float, val boost: Float = 1f) {
        override fun equals(other: Any?): Boolean =
            other is Sample && color.contentEquals(other.color) && factor == other.factor && boost == other.boost

        override fun hashCode(): Int = (color.contentHashCode() * 31 + factor.hashCode()) * 31 + boost.hashCode()
    }

    /** The answers of `coverpalette.analyse` the ground reads. */
    data class Palette(val dominant: IntArray, val average: IntArray, val boost: Float = 1f) {
        override fun equals(other: Any?): Boolean =
            other is Palette && dominant.contentEquals(other.dominant) && average.contentEquals(other.average) &&
                boost == other.boost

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
        val chromas = DoubleArray(argb.size)
        for (p in argb) {
            val a = p ushr 24 and 0xFF
            if (a < ALPHA_MIN) continue
            val cr = p shr 16 and 0xFF
            val cg = p shr 8 and 0xFF
            val cb = p and 0xFF
            r += cr
            g += cg
            b += cb
            chromas[n] = litChroma(cr, cg, cb)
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
        val own = bestScore > 0.15 || chroma(best) >= PALE
        return Sample(vivify(if (own) best else average), levelFactor(average), pictureBoost(chromas, n))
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
        val chromas = DoubleArray(argb.size)
        for (p in argb) {
            if ((p ushr 24 and 0xFF) < ALPHA_MIN) continue
            val r = p shr 16 and 0xFF
            val g = p shr 8 and 0xFF
            val b = p and 0xFF
            tr += r
            tg += g
            tb += b
            chromas[tn.toInt()] = litChroma(r, g, b)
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
        val first = bins.firstOrNull() ?: return Palette(average, average, 1f)
        val dominant = intArrayOf(
            clamp8(first[0].toDouble() / first[3]),
            clamp8(first[1].toDouble() / first[3]),
            clamp8(first[2].toDouble() / first[3]),
        )
        return Palette(dominant, average, pictureBoost(chromas, tn.toInt()))
    }

    // -- lib/vibrance.js -------------------------------------------------------

    private val LINEAR = DoubleArray(256) { v ->
        val c = v / 255.0
        if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
    }

    private fun oklab(r: Int, g: Int, b: Int): DoubleArray {
        val lr = LINEAR[r.coerceIn(0, 255)]
        val lg = LINEAR[g.coerceIn(0, 255)]
        val lb = LINEAR[b.coerceIn(0, 255)]
        val l = Math.cbrt(0.4122214708 * lr + 0.5363325363 * lg + 0.0514459929 * lb)
        val m = Math.cbrt(0.2119034982 * lr + 0.6806995451 * lg + 0.1073969566 * lb)
        val s = Math.cbrt(0.0883024619 * lr + 0.2817188376 * lg + 0.6299787005 * lb)
        return doubleArrayOf(
            0.2104542553 * l + 0.793617785 * m - 0.0040720468 * s,
            1.9779984951 * l - 2.428592205 * m + 0.4505937099 * s,
            0.0259040371 * l + 0.7827717662 * m - 0.808675766 * s,
        )
    }

    /** Oklab to LINEAR sRGB, unclamped: what the gamut test reads. */
    private fun linear(lightness: Double, a: Double, b: Double): DoubleArray {
        val l = (lightness + 0.3963377774 * a + 0.2158037573 * b).pow(3)
        val m = (lightness - 0.1055613458 * a - 0.0638541728 * b).pow(3)
        val s = (lightness - 0.0894841775 * a - 1.291485548 * b).pow(3)
        return doubleArrayOf(
            4.0767416621 * l - 3.3077115913 * m + 0.2309699292 * s,
            -1.2684380046 * l + 2.6097574011 * m - 0.3413193965 * s,
            -0.0041960863 * l - 0.7034186147 * m + 1.707614701 * s,
        )
    }

    private fun chroma(rgb: IntArray): Double = oklab(rgb[0], rgb[1], rgb[2]).let { hypot(it[1], it[2]) }

    private fun lit(lightness: Double, c: Double): Double =
        if (c > GREY && lightness < LIT) c * LIT / max(lightness, 0.05) else c

    /** `litChroma`: a colour's chroma as it will be once lifted to be seen. */
    internal fun litChroma(r: Int, g: Int, b: Int): Double = oklab(r, g, b).let { lit(it[0], hypot(it[1], it[2])) }

    /** `boostFor`: how much this chroma is multiplied by, exactly 1 from [STRONG] up. */
    internal fun boostFor(c: Double): Double {
        if (!(c > GREY) || c >= STRONG) return 1.0
        val t = min(1.0, (c - GREY) / (COLOURED - GREY))
        val push = min(BOOST_MAX, (STRONG / c).pow(1 - PULL))
        return 1 + (push - 1) * t * t * (3 - 2 * t)
    }

    /** `vivify`: the same colour, more itself (hue and lightness kept). */
    fun vivify(rgb: IntArray): IntArray {
        val (lightness, a, b) = oklab(rgb[0], rgb[1], rgb[2])
        val k = boostFor(lit(lightness, hypot(a, b)))
        if (k == 1.0) return rgb
        fun fits(n: Double) = linear(lightness, a * n, b * n).all { it >= -1e-4 && it <= 1.0001 }
        var n = k
        if (!fits(k)) {
            var lo = 1.0
            var hi = k
            repeat(12) {
                val mid = (lo + hi) / 2
                if (fits(mid)) lo = mid else hi = mid
            }
            n = lo
        }
        val out = linear(lightness, a * n, b * n)
        return IntArray(3) {
            val c = out[it].coerceIn(0.0, 1.0)
            clamp8(255 * if (c <= 0.0031308) 12.92 * c else 1.055 * c.pow(1 / 2.4) - 0.055)
        }
    }

    /** `pictureBoost`: the saturation a whole sleeve lacks, read on its most colourful quarter. */
    internal fun pictureBoost(chromas: DoubleArray, n: Int): Float {
        if (n == 0) return 1f
        chromas.sort(0, n)
        val top = max(1, n / 4)
        var sum = 0.0
        for (i in n - top until n) sum += chromas[i]
        return boostFor(sum / top).toFloat()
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
    fun accentFor(rgb: IntArray): String =
        if (max(rgb[0], max(rgb[1], rgb[2])) < 0xD8 && chroma(rgb) <= GREY) SILVER else hex(readableAccent(rgb))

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
