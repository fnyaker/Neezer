package fr.neezer.mobile.designsystem

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.LinearGradientShader
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.graphics.Shader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp

/**
 * The steps of the glass ladder (`app.css`, "surfaces — the glass ladder").
 *
 * - [Card]: tier 1, `--glass-bg` (64 %), the static surfaces — a card, the
 *   phone's tab bar. A card never blurs what is behind it.
 * - [Float]: tier 2, `--glass-bg-2` (78 %), a floating surface — the mini
 *   card, a popover, a notice — with the heavier shadow.
 * - [Sheet]: tier 3's material over its own veil. Compose cannot sample what is
 *   behind a node, so the pane keeps the THICK fill (93 %) the SPA uses on a
 *   sheet over a photograph (`.sheet.on-photo`): with no frost, 78 % let the
 *   rows under the veil through.
 * - [Thick]: `--glass-bg-strong` (93 %), the one surface a row scrolls under
 *   (the sticky bar).
 */
enum class NzGlassTier { Card, Float, Sheet, Thick }

/**
 * The SPA's liquid finish, on any surface: the tinted fill of its [tier], the
 * light on top of it and the depth under it — `app.css`'s `.card` / `.glass-N`:
 *
 * 1. **the shadow, OUTSIDE the shape only** — a contact line plus an ambient
 *    blur (`--glass-shadow`: 0 1 1 + 0 10 26; `--glass-shadow-2`: 0 1 2 +
 *    0 18 44). CSS `box-shadow` is never painted under its box; Compose's
 *    elevation shadow is, and through a 64 % fill it darkened the very glass
 *    it was meant to lift. Each layer is drawn ANALYTICALLY ([nzGlassShadow]):
 *    a Gaussian-blurred rectangle is separable, the product of two `erf`
 *    profiles, so it is two linear gradients multiplied, painted only on the
 *    strips around the surface and the four slivers its rounded corners leave;
 * 2. **the fill** (`--glass-bg`, `-2` or `-strong`, already tinted by the
 *    accent and lit by 3 % of white in [NzColors]);
 * 3. **the beam** — a 1 dp specular line along the top, brightest at 12 % of
 *    the width (light from the upper left), gone by 62 %, catching once more at
 *    86 % (`--glass-beam-x`);
 * 4. **the rim** — a 1 dp darker line along the bottom, strongest in the middle
 *    and gone at the corners (`--glass-rim-x`);
 * 5. **the hairline** — 1 dp of `--glass-border`.
 *
 * All of it is ordinary drawing, cached by [drawWithCache] until the size or the
 * theme changes: no `RenderEffect`, no mask filter, no blur, no path clip,
 * no bitmap, nothing that re-samples the backdrop. Compose's `DropShadowPainter` was the first try and
 * is the reason for that sentence: it blurs with a `BlurMaskFilter` the GPU
 * re-runs on every draw, and at 26–44 dp the emulator's software GPU stopped
 * answering on the first screen of cards (three CI emulator jobs lost their
 * device, 2026-12-03). The LENS (refraction) is deliberately not imitated,
 * as on the web: it re-samples what is behind on every frame, which is the cost
 * the ladder exists to bound (`app.css`, "WHY THESE NUMBERS").
 *
 * **Eco** (`NzMotionLevel.Off`) is the web's `html[data-eco="1"]`: the ladder
 * collapses onto the theme's own opaque surface (`--s1`) and `--ln`, with no
 * beam, no rim and no shadow — the light of a lit pane means nothing on an
 * opaque one, and the shell paints no cover ground under it either.
 *
 * Apply it BEFORE any `clip` of the same node, or the clip removes the shadow.
 */
@Composable
fun Modifier.nzGlass(
    shape: Shape,
    tier: NzGlassTier = NzGlassTier.Card,
    shadow: Boolean = true,
): Modifier {
    val colors = Sillon.colors
    val eco = Sillon.motion.eco
    val fill = when {
        eco -> colors.s1
        tier == NzGlassTier.Card -> colors.glassBg
        tier == NzGlassTier.Float -> colors.glassBg2
        else -> colors.glassBgStrong
    }
    val border = if (eco) colors.ln else colors.glassBorder
    val hi = if (eco) Color.Transparent else colors.glassHi
    val lo = if (eco) Color.Transparent else colors.glassLo
    val heavy = tier != NzGlassTier.Card
    val ambient = if (heavy) colors.glassShadow2 else colors.glassShadow
    val casts = shadow && !eco
    return this.drawWithCache {
        val outline = shape.createOutline(size, layoutDirection, this)
        val path = Path().apply { addOutline(outline) }
        val line = 1.dp.toPx()
        // The beam and the rim stop where the corners start: the SPA's
        // `background-image` is clipped by the border radius, and a path clip
        // per surface is the cost this modifier refuses.
        val corner = (outline as? Outline.Rounded)?.roundRect?.topLeftCornerRadius?.x ?: 0f
        val beam = Brush.horizontalGradient(
            0f to Color.Transparent,
            0.12f to hi,
            0.38f to hi.copy(alpha = hi.alpha * 0.34f),
            0.62f to Color.Transparent,
            0.86f to hi.copy(alpha = hi.alpha * 0.62f),
            1f to Color.Transparent,
        )
        val rim = Brush.horizontalGradient(
            0f to Color.Transparent,
            0.38f to lo,
            0.62f to lo,
            1f to Color.Transparent,
        )
        val cast = if (casts && size.width >= 1f && size.height >= 1f) {
            nzGlassShadow(outline, size, this, ambient, heavy)
        } else {
            null
        }
        onDrawBehind {
            cast?.forEach { layer ->
                layer.strips.forEach { strip -> drawRect(layer.brush, strip.topLeft, strip.size) }
                drawPath(layer.corners, layer.brush)
            }
            drawPath(path, fill)
            val inner = (size.width - 2 * corner).coerceAtLeast(0f)
            if (inner > 0f) {
                drawRect(beam, topLeft = Offset(corner, 0f), size = Size(inner, line))
                drawRect(rim, topLeft = Offset(corner, size.height - line), size = Size(inner, line))
            }
            drawOutline(outline, border, style = Stroke(width = line))
        }
    }
}

/** One layer of a surface's shadow: the strips and corner slivers OUTSIDE the
 * surface, all painted with the same separable brush. */
internal class NzShadowLayer(val brush: Brush, val strips: List<Rect>, val corners: Path)

/**
 * `--glass-shadow` (contact 0 1 1 + ambient 0 10 26) or `--glass-shadow-2`
 * (0 1 2 + 0 18 44), drawn without a blur.
 *
 * A box blurred by a Gaussian of σ is `Px(x) · Py(y)`, each the difference of
 * two `erf` steps at the box's edges (CSS blur radius B is σ = B/2). The two
 * profiles are linear gradients sampled where they change (±3σ around each
 * edge) and multiplied by a `ComposeShader` — a per-pixel product any GPU does
 * for free, where a mask-filter blur re-runs a convolution on every draw. The
 * blurred shadow's own corners are those of a blurred RECTANGLE: with B
 * (26–44 dp) larger than the 16–20 dp radii, the two are indistinguishable
 * (E. Wallace, « Fast Rounded Rectangle Shadows »; Skia's analytic round-rect
 * blur makes the same separable approximation).
 *
 * Nothing is painted under the surface: the brush covers the four strips around
 * its bounds and the slivers between its bounds and its rounded corners.
 */
internal fun nzGlassShadow(
    outline: Outline,
    size: Size,
    density: Density,
    ink: Color,
    heavy: Boolean,
): List<NzShadowLayer> {
    val ambientBlur = with(density) { (if (heavy) 44.dp else 26.dp).toPx() }
    val ambientDy = with(density) { (if (heavy) 18.dp else 10.dp).toPx() }
    val contactBlur = with(density) { (if (heavy) 2.dp else 1.dp).toPx() }
    val contactDy = with(density) { 1.dp.toPx() }
    val box = Rect(0f, 0f, size.width, size.height)
    // The slivers between the bounds and the rounded outline: the same for
    // both layers, built once per size.
    val corners = Path().apply {
        op(Path().apply { addRect(box) }, Path().apply { addOutline(outline) }, PathOperation.Difference)
    }
    // The contact line is ~3/4 of the ambient's ink on every theme (26 % vs
    // 34/46 % of black on Encre and Pochette, 6 % vs 9/14 % of ink on Papier).
    return listOf(
        nzContactLayer(outline, ink.copy(alpha = ink.alpha * 0.75f), contactBlur / 2f, contactDy),
        nzShadowLayer(box, corners, ink, ambientBlur / 2f, ambientDy),
    )
}

/**
 * The contact line: a blur of 1–2 dp is far SMALLER than the corner radius, so
 * the separable rectangle of [nzShadowLayer] is wrong here — its four corner
 * slivers (bounds minus rounded outline) were painted as a square-cornered dark
 * dot at each corner of the card (the owner's « ombre carrée dans les coins »).
 * This layer follows the shape instead: the outline moved down by [dy] and grown
 * by the blur's σ, minus the outline itself — a thin crescent that hugs the
 * rounded corner, nothing under the surface, no strip, no shader.
 */
private fun nzContactLayer(outline: Outline, ink: Color, sigma: Float, dy: Float): NzShadowLayer {
    val grow = sigma.coerceAtLeast(0.5f)
    val cast = Path()
    when (outline) {
        is Outline.Rounded -> {
            val r = outline.roundRect
            cast.addRoundRect(
                RoundRect(
                    left = r.left - grow,
                    top = r.top + dy - grow,
                    right = r.right + grow,
                    bottom = r.bottom + dy + grow,
                    topLeftCornerRadius = r.topLeftCornerRadius.grow(grow),
                    topRightCornerRadius = r.topRightCornerRadius.grow(grow),
                    bottomRightCornerRadius = r.bottomRightCornerRadius.grow(grow),
                    bottomLeftCornerRadius = r.bottomLeftCornerRadius.grow(grow),
                ),
            )
        }
        is Outline.Rectangle -> cast.addRect(
            Rect(outline.rect.left - grow, outline.rect.top + dy - grow, outline.rect.right + grow, outline.rect.bottom + dy + grow),
        )
        is Outline.Generic -> cast.addPath(outline.path, Offset(0f, dy))
    }
    val shape = Path().apply { addOutline(outline) }
    val crescent = Path().apply { op(cast, shape, PathOperation.Difference) }
    return NzShadowLayer(SolidColor(ink), emptyList(), crescent)
}

private fun CornerRadius.grow(by: Float): CornerRadius =
    if (x <= 0f && y <= 0f) this else CornerRadius(x + by, y + by)

private fun nzShadowLayer(box: Rect, corners: Path, ink: Color, sigma: Float, dy: Float): NzShadowLayer {
    val sd = sigma.coerceAtLeast(0.5f)
    val reach = 3f * sd
    val left = box.left - reach
    val right = box.right + reach
    val top = box.top + dy - reach
    val bottom = box.bottom + dy + reach
    val xs = nzProfile(box.left, box.right, sd, left, right)
    val ys = nzProfile(box.top + dy, box.bottom + dy, sd, top, bottom)
    val opaque = ink.copy(alpha = 1f)
    val brush = object : ShaderBrush() {
        override fun createShader(size: Size): Shader {
            val horizontal = LinearGradientShader(
                from = Offset(left, 0f),
                to = Offset(right, 0f),
                colors = xs.second.map { Color.White.copy(alpha = it) },
                colorStops = xs.first,
            )
            val vertical = LinearGradientShader(
                from = Offset(0f, top),
                to = Offset(0f, bottom),
                colors = ys.second.map { opaque.copy(alpha = it * ink.alpha) },
                colorStops = ys.first,
            )
            return android.graphics.ComposeShader(horizontal, vertical, android.graphics.PorterDuff.Mode.MULTIPLY)
        }
    }
    val strips = buildList {
        if (top < box.top) add(Rect(left, top, right, box.top))
        if (bottom > box.bottom) add(Rect(left, box.bottom, right, bottom))
        add(Rect(left, box.top, box.left, box.bottom))
        add(Rect(box.right, box.top, right, box.bottom))
    }
    return NzShadowLayer(brush, strips, corners)
}

/**
 * The 1-D profile of an edge pair [a, b] blurred by σ, sampled over
 * [from, to]: ½·(erf((t − a)/σ√2) − erf((t − b)/σ√2)). Seven samples across
 * each ramp (±3σ), the plateau between them is flat.
 */
private fun nzProfile(a: Float, b: Float, sigma: Float, from: Float, to: Float): Pair<List<Float>, List<Float>> {
    val span = to - from
    val ts = buildList {
        for (i in 0..6) add(a - 3f * sigma + i * sigma)
        for (i in 0..6) add(b - 3f * sigma + i * sigma)
    }.map { it.coerceIn(from, to) }.distinct().sorted()
    val k = 1f / (sigma * 1.41421356f)
    val stops = ts.map { (it - from) / span }
    val values = ts.map { t -> (0.5f * (nzErf((t - a) * k) - nzErf((t - b) * k))).coerceIn(0f, 1f) }
    return stops to values
}

/** Abramowitz & Stegun 7.1.26 (|error| < 1.5e-7): plenty for an 8-bit alpha. */
private fun nzErf(x: Float): Float {
    val sign = if (x < 0f) -1f else 1f
    val ax = kotlin.math.abs(x)
    val t = 1f / (1f + 0.3275911f * ax)
    val y = 1f - (((((1.061405429f * t - 1.453152027f) * t) + 1.421413741f) * t - 0.284496736f) * t + 0.254829592f) *
        t * kotlin.math.exp(-ax * ax)
    return sign * y
}
