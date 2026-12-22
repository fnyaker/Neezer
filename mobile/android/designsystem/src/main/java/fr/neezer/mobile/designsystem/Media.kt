package fr.neezer.mobile.designsystem

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import fr.neezer.mobile.bridge.LocalNzCoverFade
import fr.neezer.mobile.bridge.NzCoverFade
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import uniffi.nz_ffi.TrackRow

// -- the Sillon groove --------------------------------------------------------
//
// `webapp/src/lib/sillon.js`: eight dark pairs, chosen by FNV-1a over the seed,
// painted as a repeating radial grain. Deterministic on purpose — a placeholder
// that changed colour on reload would read as a loading state — and the accent
// tints of the SPA's `grooveTint` for an artist without a photo.

/** FNV-1a, 32-bit — the SPA's `hashId`, four lines and no table. */
fun nzHashId(seed: String?): Long {
    var h = 0x811C9DC5L
    val s = seed ?: ""
    for (ch in s) {
        h = h xor ch.code.toLong()
        h = (h * 0x01000193L) and 0xFFFFFFFFL
    }
    return h
}

/** The colour pair of a missing cover or an artist's tile. Same seed, same pair, forever. */
fun nzGrooveFor(seed: String?): Pair<Color, Color> =
    NzGrooves.pairs[(nzHashId(seed) % NzGrooves.pairs.size).toInt()]

/** Up to two initials: "Dr. Peacock" → DP, "Gorillaz" → GO. */
fun nzInitialsOf(name: String?): String {
    val words = (name ?: "")
        .filter { it.isLetterOrDigit() || it == ' ' }
        .split(' ')
        .filter { it.isNotEmpty() }
    if (words.isEmpty()) return ""
    if (words.size == 1) return words[0].take(2).uppercase()
    return (words[0].take(1) + words[1].take(1)).uppercase()
}

/**
 * Where a cover's pixels come from.
 *
 * Rust fetches and caches the file and Android decodes it (docs/agents/mobile.md,
 * "Covers"): the design system cannot know about Coil, a Core, or a network
 * lane, so it declares this seam and `:bridge` (MB2) provides the Coil loader.
 * With no loader, a cover is its Sillon groove — never an empty square, and
 * never a request (rule 1: the design system asks for nothing).
 */
interface NzCoverLoader {
    /** Draw `url` at `sizePx`; the caller has already painted the groove under it. */
    @Composable
    fun Image(url: String, sizePx: Int)

    /**
     * Les PIXELS de la pochette, pour l'appelant qui doit les travailler (le
     * fond du lecteur). `null` = pas de chargeur, pas de fichier, ou hors ligne.
     * `sizePx` est la taille décodée : le fond en demande 96, jamais la taille
     * de l'écran.
     *
     * A default body, so every test double keeps compiling unchanged: a double
     * that only draws still gives the player its groove fallback.
     */
    suspend fun bitmap(url: String, sizePx: Int): ImageBitmap? = null
}

val LocalNzCoverLoader = staticCompositionLocalOf<NzCoverLoader?> { null }

/**
 * A sleeve. The deterministic groove paints from the FIRST frame and the image
 * sits on it (`webapp.md`: "a queued image sits ON it"), so a slow cover never
 * leaves a blank square — and the image fades in over it when it arrives, never
 * when it was already decoded ([LocalNzCoverFade]).
 */
@Composable
fun CoverImage(
    url: String?,
    sizeDp: Dp,
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(NzRadius.cover),
    seed: String? = null,
) {
    val loader = LocalNzCoverLoader.current
    // The requested pixels are the DRAWN pixels: a 3× guess decoded a sleeve
    // larger (or smaller) than the screen on every density. The loader's Coil
    // key includes this size, so the same sleeve in a 44 dp row and on the
    // player's 420 dp stage are two entries, each at its own size.
    val sizePx = with(LocalDensity.current) { sizeDp.roundToPx() }
    val (a, b) = nzGrooveFor(seed ?: url)
    // A sleeve that ARRIVES fades in over the groove (`Cover.svelte`, 200 ms on
    // the enter curve); one Coil already holds in memory paints at once. The
    // loader is in `:bridge`, which cannot read the motion tokens: they are handed
    // down here, so eco (0 ms) and reduced motion (capped) hold for every sleeve.
    val fade = rememberArrivalFade()
    Box(modifier = modifier.size(sizeDp).clip(shape)) {
        Canvas(Modifier.size(sizeDp)) { nzPaintGroove(a, b) }
        if (url != null && loader != null) {
            CompositionLocalProvider(LocalNzCoverFade provides fade) {
                loader.Image(url, sizePx)
            }
        }
    }
}

/** The fade of a picture that arrives over what stood in for it. */
@Composable
private fun rememberArrivalFade(): NzCoverFade {
    val motion = Sillon.motion
    return remember(motion) { NzCoverFade(motion.dur(NzDur.Base), NzEase.Enter) }
}

/**
 * The Sillon groove, painted — ONE truth for every surface that needs it.
 *
 * `CoverImage` draws it under a sleeve that is still loading; the player's
 * backdrop draws the same groove, at 96 px, when a track has no cover at all
 * (JF). Extracting the body is what keeps the two from drifting apart: a
 * backdrop that invented its own pattern would be a placeholder the judge
 * cannot name.
 *
 * `repeating-radial-gradient(circle at 68% 32%, a 0 5px, b 5px 6px)` from
 * `webapp/src/lib/sillon.js`, with a 6 dp step.
 */
internal fun DrawScope.nzPaintGroove(a: Color, b: Color) {
    drawRect(color = a)
    val cx = size.width * 0.68f
    val cy = size.height * 0.32f
    val step = 6.dp.toPx()
    var radius = 0f
    val maxRadius = size.maxDimension
    while (radius < maxRadius) {
        drawCircle(color = b, radius = radius + step * 0.9f, center = Offset(cx, cy), style = Stroke(step * 0.15f))
        radius += step
    }
}

/**
 * The groove painted behind any surface (`grooveBackground(seed)` as a CSS
 * background): a style tile's art, the same rings a cover-less sleeve shows.
 */
fun Modifier.nzGroove(seed: String?): Modifier {
    val (a, b) = nzGrooveFor(seed)
    return drawBehind { nzPaintGroove(a, b) }
}

/**
 * The groove as PIXELS at [sizePx], for the player's backdrop: the same drawing
 * as [CoverImage], off the composition, so it can be blurred in Kotlin.
 *
 * It needs neither Compose's composition nor Coil, so a JVM test can read its
 * pixels (`PlayerBackdropTest`). The density is 1, i.e. the step is
 * [sizePx]-relative: at 96 px the rings are 6 px apart, and the field is only
 * ever painted scaled up.
 */
fun nzGrooveBitmap(seed: String?, sizePx: Int): ImageBitmap {
    val (a, b) = nzGrooveFor(seed)
    val bitmap = ImageBitmap(sizePx, sizePx)
    CanvasDrawScope().draw(
        Density(1f),
        LayoutDirection.Ltr,
        Canvas(bitmap),
        Size(sizePx.toFloat(), sizePx.toFloat()),
    ) {
        nzPaintGroove(a, b)
    }
    return bitmap
}

/**
 * A separable box blur, three passes, on the INTEGER pixels of [source].
 *
 * **Why not `Modifier.blur`.** It is ignored below Android 12
 * (<https://developer.android.com/develop/ui/compose/graphics/images/customize#blur>),
 * so an API-31 branch shipped a sharp cover to every older phone, and a
 * full-screen `RenderEffect` cost the player's first frame **p95 775 ms** on the
 * emulator's SwiftShader (MQ2). Haze, the Compose reference implementation
 * (<https://github.com/chrisbanes/haze>), has the same answer: capture a small
 * source, blur the pixels, fall back where the effect is missing. Here there is
 * no fallback to write: the Kotlin path IS the only path, on every API level.
 *
 * Radius 5 at 96 px is ~10 % of the field; three passes of a box blur converge
 * on a Gaussian (central limit). The source is opaque, so every output pixel is
 * written with alpha 255.
 */
fun nzBlurBitmap(source: ImageBitmap, radius: Int = 5, passes: Int = 3): ImageBitmap {
    val width = source.width
    val height = source.height
    if (width <= 0 || height <= 0) return source
    val pixels = IntArray(width * height)
    source.asAndroidBitmap().getPixels(pixels, 0, width, 0, 0, width, height)
    val front = pixels.copyOf()
    val back = IntArray(pixels.size)
    repeat(passes) {
        boxBlurHorizontal(front, back, width, height, radius)
        boxBlurVertical(back, front, width, height, radius)
    }
    val out = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    out.setPixels(front, 0, width, 0, 0, width, height)
    return out.asImageBitmap()
}

private fun boxBlurHorizontal(src: IntArray, dst: IntArray, width: Int, height: Int, radius: Int) {
    val span = 2 * radius + 1
    for (y in 0 until height) {
        val row = y * width
        var r = 0
        var g = 0
        var b = 0
        for (i in -radius..radius) {
            val p = src[row + i.coerceIn(0, width - 1)]
            r += (p ushr 16) and 0xFF
            g += (p ushr 8) and 0xFF
            b += p and 0xFF
        }
        for (x in 0 until width) {
            dst[row + x] = (0xFF shl 24) or ((r / span) shl 16) or ((g / span) shl 8) or (b / span)
            val add = src[row + (x + radius + 1).coerceIn(0, width - 1)]
            val sub = src[row + (x - radius).coerceIn(0, width - 1)]
            r += ((add ushr 16) and 0xFF) - ((sub ushr 16) and 0xFF)
            g += ((add ushr 8) and 0xFF) - ((sub ushr 8) and 0xFF)
            b += (add and 0xFF) - (sub and 0xFF)
        }
    }
}

private fun boxBlurVertical(src: IntArray, dst: IntArray, width: Int, height: Int, radius: Int) {
    val span = 2 * radius + 1
    for (x in 0 until width) {
        var r = 0
        var g = 0
        var b = 0
        for (i in -radius..radius) {
            val p = src[i.coerceIn(0, height - 1) * width + x]
            r += (p ushr 16) and 0xFF
            g += (p ushr 8) and 0xFF
            b += p and 0xFF
        }
        for (y in 0 until height) {
            dst[y * width + x] = (0xFF shl 24) or ((r / span) shl 16) or ((g / span) shl 8) or (b / span)
            val add = src[(y + radius + 1).coerceIn(0, height - 1) * width + x]
            val sub = src[(y - radius).coerceIn(0, height - 1) * width + x]
            r += ((add ushr 16) and 0xFF) - ((sub ushr 16) and 0xFF)
            g += ((add ushr 8) and 0xFF) - ((sub ushr 8) and 0xFF)
            b += (add and 0xFF) - (sub and 0xFF)
        }
    }
}

/**
 * An artist's tile: the initials on the groove's tint, UNDER the photo, so a
 * portrait that is still loading is an initialled disc and not a hole.
 */
@Composable
fun Avatar(
    name: String,
    sizeDp: Dp,
    modifier: Modifier = Modifier,
    url: String? = null,
) {
    val (a, b) = nzGrooveFor(name)
    val loader = LocalNzCoverLoader.current
    val sizePx = with(LocalDensity.current) { sizeDp.roundToPx() }
    Box(
        modifier = modifier
            .size(sizeDp)
            .clip(CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(sizeDp)) {
            drawRect(
                brush = Brush.radialGradient(
                    colors = listOf(b, a),
                    center = Offset(size.width * 0.28f, size.height * 0.18f),
                    radius = size.maxDimension * 1.2f,
                ),
            )
        }
        // The disc keeps its size at every text size, so its letters do too: at
        // 130 % the 22 dp ones were cut on their second letter.
        val style = if (sizeDp >= 56.dp) Sillon.type.titleSmall else Sillon.type.label
        Text(
            text = nzInitialsOf(name),
            style = style.copy(fontSize = with(LocalDensity.current) { style.fontSize.value.dp.toSp() }),
            maxLines = 1,
            softWrap = false,
            color = NzGrooves.ink,
        )
        if (url != null && loader != null) {
            // Over the initials, as a sleeve over its groove.
            CompositionLocalProvider(LocalNzCoverFade provides rememberArrivalFade()) {
                loader.Image(url, sizePx)
            }
        }
    }
}

/**
 * The quality a title is streamed at: a mono badge on a hairline (the SPA's
 * `FLAC` / `OPUS 320` pill). `--dim` is the ink: a badge is metadata, not a
 * state, so it carries no accent.
 */
@Composable
fun QualityBadge(label: String, modifier: Modifier = Modifier) {
    val colors = Sillon.colors
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(NzRadius.chip))
            .border(1.dp, colors.ln, RoundedCornerShape(NzRadius.chip))
            .padding(horizontal = NzSpacing.s, vertical = NzSpacing.xxs),
    ) {
        Text(text = label.uppercase(), style = Sillon.type.mono, color = colors.dim)
    }
}

/**
 * One row of any track list (the SPA's shared list shape, on a phone): a 44 dp
 * sleeve, the title and its artists, the duration in mono figures, and one ⋯
 * control. The whole row is the target (56 dp tall).
 *
 * * the playing row is `--ac-text` — an accent FOREGROUND, which on Papier is
 *   the ink, never the lemon (1.16:1);
 * * **swipe right = play next** (`webapp.md`): the gesture is the ONE
 *   [SwipeRow] of the design system, so the row follows the finger, springs
 *   back from the release velocity, and never consumes a leftward drag (a parent
 *   pager keeps its swipe). The queue itself is the caller's;
 * * a row never animates on mount (M4): recycled rows must not replay an
 *   entrance, and a 4 000-row queue would replay it forever.
 */
@Composable
fun TrackRowView(
    row: TrackRow,
    onClick: () -> Unit,
    onMore: () -> Unit,
    onSwipeQueue: () -> Unit,
    modifier: Modifier = Modifier,
    playing: Boolean = nzIsPlaying(row.key),
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    val colors = Sillon.colors
    SwipeRow(onQueue = onSwipeQueue, modifier = modifier) { rowModifier ->
        Row(
            modifier = rowModifier
                // The floor, never a ceiling: a fixed 56 dp cut the artist in half at 200 %.
                .heightIn(min = 56.dp)
                // A long press is the menu on EVERY row (`TrackRow.svelte`: « right-click
                // or long-press anywhere on it opens its menu »), ⋯ or not; with its
                // own cell (the phone's « + » and heart) the long press is the only
                // door. `combinedClickable` buzzes on the long press, as the platform.
                .combinedClickable(
                    role = Role.Button,
                    onClick = onClick,
                    onLongClick = onMore,
                    onLongClickLabel = "Plus d'actions pour ${row.title}",
                )
                .padding(horizontal = NzSpacing.s, vertical = NzSpacing.xs),
            verticalAlignment = Alignment.CenterVertically,
            // The web's row (`TrackRow.svelte`): a 40 px sleeve, 12 px apart.
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            NzRowSleeve(row = row, playing = playing)
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                // `.t`: 15 px, 600, with the web's marks (dead, offline, « E »).
                NzRowTitle(row = row, playing = playing)
                // `.a`: 13 px, one target per credited name (`ArtistLine.svelte`).
                NzArtistLine(row = row, style = Sillon.type.rowSub, color = colors.dim)
            }
            if (trailing != null) {
                trailing()
            } else {
                Text(
                    text = nzDuration(row.durationS.toInt()),
                    style = Sillon.type.mono,
                    color = colors.dim,
                )
                NzIconButton(
                    glyph = NzGlyph.MoreVertical,
                    contentDescription = "Plus d'actions pour ${row.title}",
                    onClick = onMore,
                )
            }
        }
    }
}

/**
 * A title the server flagged dead (`TrackRow.svelte#unavailable`). A title kept
 * on the device plays from it, so it is never dead to its owner.
 */
val TrackRow.isDead: Boolean get() = unavailable && !downloaded

/**
 * A row's title line as the web draws it (`TrackRow.svelte`'s `.t`): the dead
 * mark (`.gonebadge`, the accent's alert) and the title in `--dim`, the
 * « hors-ligne » mark (`.dlbadge`) when the file is on the device, the title,
 * then the explicit « E » (`app.css .explicit`). The marks are 14 dp glyphs in
 * the line, not buttons: a dead row's TAP opens « Remplacer le titre » (the
 * web's 13 px badge is no target for a finger), see [isDead].
 */
@Composable
fun NzRowTitle(
    row: TrackRow,
    playing: Boolean,
    modifier: Modifier = Modifier,
    maxLines: Int = 1,
    color: androidx.compose.ui.graphics.Color? = null,
) {
    val colors = Sillon.colors
    val dead = row.isDead
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (dead) {
            Icon(glyph = NzGlyph.Alert, size = 14.dp, tint = colors.acText, contentDescription = "Indisponible")
        }
        if (row.downloaded) {
            Icon(glyph = NzGlyph.Downloaded, size = 14.dp, tint = colors.acText, contentDescription = "Disponible hors-ligne")
        }
        val share by playingShare(playing)
        Text(
            text = row.title,
            style = Sillon.type.rowTitle,
            color = when {
                dead -> colors.dim
                color != null -> color
                else -> lerp(colors.tx, colors.acText, share)
            },
            maxLines = maxLines,
            softWrap = maxLines > 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (row.explicit) NzExplicitBadge()
    }
}

/** `app.css .explicit`: a small « E » in the page's ground on a `--dim` tile. */
@Composable
fun NzExplicitBadge() {
    val colors = Sillon.colors
    Box(
        Modifier
            .clip(RoundedCornerShape(3.dp))
            .background(colors.dim)
            .padding(horizontal = 4.dp)
            .semantics { contentDescription = "Explicite" },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            "E",
            style = Sillon.type.labelMono.copy(
                fontSize = 10.sp,
                lineHeight = 14.sp,
                fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                letterSpacing = androidx.compose.ui.unit.TextUnit.Unspecified,
            ),
            color = colors.bg,
        )
    }
}

/**
 * `m:ss` — a duration as a row shows it, in the mono face; `h:mm:ss` past an
 * hour, as `format.js#duration` writes it (a long mix or a whole album reads
 * « 1:32:15 », never a bare « 92:15 »).
 */
fun nzDuration(seconds: Int): String {
    val s = seconds.coerceAtLeast(0)
    val h = s / 3600
    val m = (s % 3600) / 60
    val sec = (s % 60).toString().padStart(2, '0')
    return if (h > 0) "$h:${m.toString().padStart(2, '0')}:$sec" else "$m:$sec"
}

/** A numbered list's first column: the web's 44 px `--play-col` under a finger. */
val NzTrackNumberCol = 44.dp

/** Tag of a numbered list's headings, for goldens and their assertions. */
const val NZ_TRACK_HEADS_TAG = "track-list-heads"

/**
 * The headings of a numbered list (`TrackList.svelte`'s `.heads` on a phone):
 * « # » centred over the numbers, « TITRE » over the sleeve and the names, in
 * `labelMono` (11 sp, 0.08 em), dim, a hairline under them. Album, quality and
 * duration have no column at this width, so no heading either. Decorative for
 * TalkBack (the web's `aria-hidden`): each row already says what it is.
 *
 * It lines up with a row drawn on the web's phone grid: 8 dp of side padding,
 * the 44 dp number column, an 8 dp gap, then the sleeve.
 */
@Composable
fun NzTrackListHeads(modifier: Modifier = Modifier) {
    val colors = Sillon.colors
    val style = Sillon.type.labelMono
    Column(modifier.fillMaxWidth().testTag(NZ_TRACK_HEADS_TAG).clearAndSetSemantics { }) {
        Row(
            modifier = Modifier.padding(start = NzSpacing.s, end = NzSpacing.s, bottom = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.width(NzTrackNumberCol), contentAlignment = Alignment.Center) {
                Text("#", style = style, color = colors.dim)
            }
            Text("TITRE", style = style, color = colors.dim)
        }
        Box(
            Modifier
                .padding(horizontal = NzSpacing.s)
                .fillMaxWidth()
                .height(1.dp)
                .background(colors.ln),
        )
        Spacer(Modifier.height(4.dp))
    }
}

/**
 * A numbered row's first cell (`TrackRow.svelte`'s `.play`): the position in
 * mono 13 sp, dim — or, on the playing row, the accent triangle (a shape, not
 * only a colour; DESIGN §6). The sleeve then carries no overlay.
 */
@Composable
fun NzTrackNumber(number: Int, playing: Boolean, modifier: Modifier = Modifier) {
    val colors = Sillon.colors
    Box(modifier.width(NzTrackNumberCol), contentAlignment = Alignment.Center) {
        val share by playingShare(playing)
        if (playing || share > 0f) {
            Icon(
                glyph = NzGlyph.Play,
                size = 13.dp,
                tint = colors.acText,
                contentDescription = "En lecture",
                modifier = Modifier.graphicsLayer { alpha = share },
            )
        }
        if (!playing || share < 1f) {
            Text(
                text = number.toString(),
                style = Sillon.type.mono.copy(fontSize = 13.sp),
                color = colors.dim,
                maxLines = 1,
                modifier = Modifier.graphicsLayer { alpha = 1f - share },
            )
        }
    }
}
