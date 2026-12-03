package fr.neezer.mobile.designsystem

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.shadow.DropShadowPainter
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.unit.DpOffset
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
 *    it was meant to lift. The two [DropShadowPainter]s (Compose's own CSS-like
 *    shadow, rendered once per size and cached) are drawn with the shape
 *    CLIPPED OUT;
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
 * theme changes: no `RenderEffect`, no extra pass per frame, nothing that
 * re-samples the backdrop. The LENS (refraction) is deliberately not imitated,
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
    val eco = Sillon.motion.level == NzMotionLevel.Off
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
    // The contact line is ~3/4 of the ambient's ink on every theme (26 % vs
    // 34/46 % of black on Encre and Pochette, 6 % vs 9/14 % of ink on Papier).
    val contact = ambient.copy(alpha = ambient.alpha * 0.75f)
    val painters = remember(shape, ambient, heavy, shadow, eco) {
        if (!shadow || eco) {
            emptyList()
        } else {
            listOf(
                DropShadowPainter(
                    shape,
                    Shadow(
                        radius = if (heavy) 2.dp else 1.dp,
                        color = contact,
                        offset = DpOffset(0.dp, 1.dp),
                    ),
                ),
                DropShadowPainter(
                    shape,
                    Shadow(
                        radius = if (heavy) 44.dp else 26.dp,
                        color = ambient,
                        offset = DpOffset(0.dp, if (heavy) 18.dp else 10.dp),
                    ),
                ),
            )
        }
    }
    return this.drawWithCache {
        val outline = shape.createOutline(size, layoutDirection, this)
        val path = Path().apply { addOutline(outline) }
        val line = 1.dp.toPx()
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
        onDrawBehind {
            if (painters.isNotEmpty()) {
                clipPath(path, clipOp = ClipOp.Difference) {
                    painters.forEach { painter -> with(painter) { draw(size) } }
                }
            }
            drawPath(path, fill)
            clipPath(path) {
                drawRect(beam, topLeft = Offset.Zero, size = Size(size.width, line))
                drawRect(rim, topLeft = Offset(0f, size.height - line), size = Size(size.width, line))
            }
            drawOutline(outline, border, style = Stroke(width = line))
        }
    }
}
