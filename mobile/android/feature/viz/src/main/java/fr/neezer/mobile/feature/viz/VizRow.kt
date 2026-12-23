package fr.neezer.mobile.feature.viz

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.graphics.Color
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uniffi.nz_ffi.VizFrame

/**
 * What the row of bars and the player's strip share: how tall « Intensité » makes
 * the row, and which colour a bead of the strip has. `webapp/src/lib/viz/row.js`,
 * ported; `webapp/test/data/viz-row.json` holds the two to the same numbers.
 */
internal object VizRow {
    /** `row.js#LIT_MIN` / `#INK_MAX`: 3:1 or better against the player's ground. */
    const val LIT_MIN = 0.2f
    const val INK_MAX = 0.16f

    /** `row.js#ACCENT_TAU`: how fast a sleeve's colours take over the accent. */
    private const val ACCENT_TAU = 0.18f

    /** `row.js#rowGain`: 0.7, the shipped value, is exactly 1. */
    fun gain(intensity: Float): Float = 0.3f + intensity.coerceIn(0f, 1f)

    /** `row.js#legible`: the hue kept, the luminance moved only as far as it takes. */
    fun legible(c: Color, light: Boolean): Color {
        val r = linear(c.red)
        val g = linear(c.green)
        val b = linear(c.blue)
        val y = 0.2126f * r + 0.7152f * g + 0.0722f * b
        if (light) {
            if (y <= INK_MAX) return c
            val k = INK_MAX / y
            return Color(srgb(r * k), srgb(g * k), srgb(b * k))
        }
        if (y >= LIT_MIN) return c
        val k = (LIT_MIN - y) / (1f - y)
        return Color(srgb(r + (1f - r) * k), srgb(g + (1f - g) * k), srgb(b + (1f - b) * k))
    }

    /** `row.js#beadColour`, with the accent's [share] mixed in. */
    fun bead(frame: VizFrame, t: Float, light: Boolean, solid: Color?, share: Float): Color {
        val zone = VizDraw.colourAt(frame, t)
        val c = legible(VizDraw.hsl(zone.hue, zone.sat, zone.light), light)
        if (solid == null || share <= 0f) return c
        fun mix(a: Float, b: Float) = a + (b - a) * share.coerceAtMost(1f)
        return Color(mix(c.red, solid.red), mix(c.green, solid.green), mix(c.blue, solid.blue))
    }

    /** 1 only while « Pochette » is chosen and no sleeve has answered. */
    fun accentTarget(frame: VizFrame, hasAccent: Boolean): Float =
        if (hasAccent && frame.palette == "cover" && !frame.hasZones) 1f else 0f

    /** `row.js#accentShare`: eased, so a sleeve's colours arrive instead of popping. */
    fun accentShare(share: Float?, frame: VizFrame, hasAccent: Boolean, dt: Float): Float {
        val want = accentTarget(frame, hasAccent)
        if (share == null) return want
        val next = share + (want - share) * (1f - exp(-dt / ACCENT_TAU))
        return if (abs(next - want) < 0.004f) want else next
    }

    private fun linear(v: Float): Float = if (v <= 0.04045f) v / 12.92f else ((v + 0.055f) / 1.055f).pow(2.4f)

    private fun srgb(v: Float): Float =
        (if (v <= 0.0031308f) v * 12.92f else 1.055f * v.pow(1f / 2.4f) - 0.055f).coerceIn(0f, 1f)
}

/**
 * Hands the title's sleeve to the core for as long as this surface shows it: the
 * row's « Pochette » colours are the sleeve's. Only the visualiser SCREEN did it
 * (`VizModel.loadArtwork`), so the player's own row never had one to take.
 */
@Composable
fun VizSleeve(cover: String?, service: VizService?, covers: VizCovers? = VizCore.covers()) {
    LaunchedEffect(service, cover) {
        if (service == null) return@LaunchedEffect
        val pixels = if (covers == null || cover.isNullOrBlank()) {
            null
        } else {
            withContext(Dispatchers.IO) { VizArtwork.decode(runCatching { covers.path(cover) }.getOrNull()) }
        }
        if (pixels == null) service.clearArtwork() else service.setArtwork(pixels.rgba, pixels.width, pixels.height)
    }
}
