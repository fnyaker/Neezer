package fr.neezer.mobile.feature.trackactions

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import fr.neezer.mobile.designsystem.NzChip
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzIconButton
import fr.neezer.mobile.designsystem.NzMinTouchTarget
import fr.neezer.mobile.designsystem.NzRadius
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.designsystem.nzDuration
import kotlin.math.abs
import kotlin.math.roundToInt

/** The timeline's height on a phone (`ShareSheet.svelte`'s `.wave` under 560 px). */
private val WAVE_HEIGHT = 120.dp
private val RULER_HEIGHT = 18.dp
private val OVERVIEW_HEIGHT = 30.dp

/** How far from an edge a finger still takes it (the web's 12 px is a mouse's). */
private val GRAB_SLOP = 24.dp

/**
 * « Extrait » (`ShareSheet.svelte`'s clip pane): the waveform with its two
 * handles, the overview strip (the visible window, draggable), the tools (« Pré-
 * écoute », the playhead's time, zoom, « Ajuster à la sélection »), the bounds
 * (« Début » / « Durée » / « Fin », an edge snaps to the playhead when touched),
 * and the formats.
 *
 * On the timeline: drag an edge to move it, drag inside to slide the clip, drag
 * elsewhere to draw a new one, tap to place the playhead, pinch to zoom.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ClipPane(
    model: ShareSheetModel,
    clip: ShareSheetModel.Clip,
    actions: ShareSheetActions,
    wide: Boolean,
) {
    val selection = clip.selection
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
        WaveCard(clip = clip, actions = actions, wide = wide, inClip = true)

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
        ) {
            Bound("Début", selection.start, enabled = clip.cursor != null) { actions.edgeToCursor(true) }
            Bound("Durée", selection.length, accent = true, onClick = null)
            Bound("Fin", selection.end, enabled = clip.cursor != null) { actions.edgeToCursor(false) }
        }

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs),
            verticalArrangement = Arrangement.spacedBy(NzSpacing.xs),
            modifier = Modifier.semantics { contentDescription = "Format" },
        ) {
            model.clipFormats.forEach { format ->
                NzChip(
                    text = format.label,
                    onClick = { actions.setClipFormat(format) },
                    selected = format == clip.format,
                )
            }
        }
    }
}

/**
 * The timeline card both previewing tabs draw (`ShareSheet.svelte`'s
 * `.wave-wrap` and `.wave-tools`, shown for « Extrait » AND « Fichier
 * complet »): the waveform, the overview strip, « Pré-écoute », the playhead's
 * time and zoom. The clip itself (the shade, its handles, « Ajuster à la
 * sélection ») is drawn and dragged [inClip] only: the whole file has none.
 */
@Composable
internal fun WaveCard(clip: ShareSheetModel.Clip, actions: ShareSheetActions, wide: Boolean, inClip: Boolean) {
    val colors = Sillon.colors
    val selection = clip.selection
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.s1, RoundedCornerShape(14.dp))
            .border(1.dp, colors.s2, RoundedCornerShape(14.dp))
            .padding(NzSpacing.m),
        verticalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        Box {
            Timeline(clip = clip, inClip = inClip, onSelection = actions.setSelection, onCursor = actions.setCursor)
            when {
                clip.waveLoading -> WaveNote("Analyse de l'audio…")
                clip.waveError -> WaveNote("Forme d'onde indisponible.")
            }
        }
        Overview(clip = clip, inClip = inClip, onSelection = actions.setSelection)
        Row(verticalAlignment = Alignment.CenterVertically) {
            NzIconButton(
                glyph = if (clip.previewing) NzGlyph.Pause else NzGlyph.Play,
                contentDescription = if (clip.previewing) "Arrêter la pré-écoute" else "Pré-écoute",
                onClick = actions.togglePreview,
                enabled = selection.duration > 0 && !clip.previewLoading,
                size = 18.dp,
            )
            Text(
                nzDuration((clip.cursor ?: if (inClip) selection.start else 0.0).roundToInt()),
                style = Sillon.type.labelSmall.copy(fontFeatureSettings = "tnum"),
                color = colors.dim,
            )
            Spacer(Modifier.weight(1f))
            NzIconButton(
                glyph = NzGlyph.ZoomOut,
                contentDescription = "Zoom arrière",
                onClick = { actions.setSelection(selection.zoomedOut()) },
                enabled = selection.canZoomOut,
                size = 18.dp,
            )
            NzIconButton(
                glyph = NzGlyph.ZoomIn,
                contentDescription = "Zoom avant",
                onClick = { actions.setSelection(selection.zoomedIn()) },
                enabled = selection.canZoomIn,
                size = 18.dp,
            )
            if (inClip) Box(
                modifier = Modifier
                    .sizeIn(minHeight = NzMinTouchTarget)
                    .clickable(role = Role.Button) { actions.setSelection(selection.fitted()) }
                    .semantics { contentDescription = "Ajuster à la sélection" },
                contentAlignment = Alignment.Center,
            ) {
                // The web's words where they fit; a phone's row holds « Ajuster ».
                Text(
                    if (wide) "Ajuster à la sélection" else "Ajuster",
                    style = Sillon.type.labelSmall,
                    color = colors.dim,
                    maxLines = 1,
                    modifier = Modifier
                        .border(1.dp, colors.s2, RoundedCornerShape(NzRadius.pill))
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                )
            }
        }
    }
}

@Composable
private fun WaveNote(text: String) {
    Box(
        modifier = Modifier.fillMaxWidth().height(WAVE_HEIGHT - RULER_HEIGHT),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = Sillon.type.bodySmall, color = Sillon.colors.dim)
    }
}

/** One of « Début » / « Durée » / « Fin » (`.bound`): a label over a time; an edge is a button. */
@Composable
private fun androidx.compose.foundation.layout.RowScope.Bound(
    label: String,
    seconds: Double,
    accent: Boolean = false,
    enabled: Boolean = true,
    onClick: (() -> Unit)?,
) {
    val colors = Sillon.colors
    val shape = RoundedCornerShape(NzRadius.field)
    Column(
        modifier = Modifier
            .weight(1f)
            .heightIn(min = NzMinTouchTarget)
            .background(colors.s1, shape)
            .border(1.dp, colors.s2, shape)
            .then(
                if (onClick != null) {
                    Modifier.clickable(enabled = enabled, role = Role.Button, onClick = onClick)
                } else {
                    Modifier
                },
            )
            .padding(vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(label.uppercase(), style = Sillon.type.labelSmall, color = colors.dim, maxLines = 1)
        Text(
            nzDuration(seconds.roundToInt()),
            // `.bv`: the body face, bold, with figures that do not jiggle as they change.
            style = Sillon.type.label.copy(fontWeight = FontWeight.Bold, fontFeatureSettings = "tnum"),
            color = if (accent) colors.acText else colors.tx,
            maxLines = 1,
        )
    }
}

/** The waveform, the selection, the playhead and the ruler, with the gestures. */
@Composable
private fun Timeline(
    clip: ShareSheetModel.Clip,
    inClip: Boolean,
    onSelection: (ClipSelection) -> Unit,
    onCursor: (Double) -> Unit,
) {
    val colors = Sillon.colors
    val density = LocalDensity.current
    val slopPx = with(density) { GRAB_SLOP.toPx() }
    val rulerPx = with(density) { RULER_HEIGHT.toPx() }
    val measurer = rememberTextMeasurer()
    val current by rememberUpdatedState(clip.selection)
    val select by rememberUpdatedState(onSelection)
    val cursor by rememberUpdatedState(onCursor)
    val selection = clip.selection
    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(WAVE_HEIGHT)
            .alpha(if (clip.waveLoading) 0.25f else 1f)
            .semantics {
                contentDescription = if (inClip) "Extrait" else "Forme d'onde"
                if (inClip) stateDescription = "de ${nzDuration(selection.start.roundToInt())} à ${nzDuration(selection.end.roundToInt())}"
            }
            .pointerInput(inClip) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val width = size.width.toFloat().coerceAtLeast(1f)
                    val start = current
                    if (start.duration <= 0) return@awaitEachGesture
                    val t0 = start.timeAt((down.position.x / width).toDouble())
                    val slop = slopPx / width * start.visSpan
                    val grab = start.grab(t0, slop)
                    var moved = false
                    var pinchFrom: Float? = null
                    var zoomFrom = start.zoom
                    while (true) {
                        val event = awaitPointerEvent()
                        val pressed = event.changes.filter { it.pressed }
                        if (pressed.isEmpty()) break
                        if (pressed.size >= 2) {
                            // A pinch takes over: the scale follows the fingers' spread.
                            val a = pressed[0].position
                            val b = pressed[1].position
                            val spread = abs(a.x - b.x).coerceAtLeast(1f)
                            val mid = (a.x + b.x) / 2 / width
                            val base = pinchFrom
                            if (base == null) {
                                pinchFrom = spread
                                zoomFrom = current.zoom
                            } else {
                                val view = current
                                select(view.zoomed(zoomFrom * spread / base, view.timeAt(mid.toDouble()), mid.toDouble()))
                            }
                            moved = true
                            event.changes.forEach { it.consume() }
                            continue
                        }
                        if (pinchFrom != null) continue
                        val change = pressed.first()
                        val t = start.timeAt((change.position.x / width).toDouble())
                        if (!moved && abs(change.position.x - down.position.x) < viewConfiguration.touchSlop) continue
                        moved = true
                        change.consume()
                        val view = current
                        if (!inClip) {
                            // The whole file: a drag moves the window, once zoomed in.
                            val dragged = (change.position.x - down.position.x) / width * start.visSpan
                            select(view.panned(start.viewStart, dragged))
                            continue
                        }
                        select(
                            when (grab) {
                                ClipSelection.Grab.Start -> view.withStart(t)
                                ClipSelection.Grab.End -> view.withEnd(t)
                                ClipSelection.Grab.Move -> view.slid(start.start, start.end, t - t0)
                                ClipSelection.Grab.Create -> view.drawn(t0, t)
                            },
                        )
                    }
                    // A tap (no drag) places the playhead.
                    if (!moved) cursor(t0)
                }
            },
    ) {
        val w = size.width
        val waveH = size.height - rulerPx
        val mid = waveH / 2
        val bar = 2.dp.toPx()
        val gap = 1.dp.toPx()
        val peaks = clip.peaks
        val played = clip.cursor
        var x = 0f
        while (x < w) {
            val t0 = selection.timeAt((x / w).toDouble())
            val t1 = selection.timeAt(((x + bar + gap) / w).toDouble())
            val p = if (peaks != null) {
                peakOver(peaks, selection.duration, t0, t1)
            } else {
                0.18f + 0.1f * abs(kotlin.math.sin(x * 0.3f / density.density))
            }
            val h = (p * waveH * 0.86f).coerceAtLeast(2.dp.toPx())
            val tc = (t0 + t1) / 2
            val inside = !inClip || (tc >= selection.start && tc <= selection.end)
            val color = when {
                !inside -> colors.tx.copy(alpha = 0.16f)
                played != null && tc <= played -> colors.acMark
                else -> colors.acMark.copy(alpha = 0.72f)
            }
            drawRoundRect(color, Offset(x, mid - h / 2), Size(bar, h), CornerRadius(1.dp.toPx()))
            x += bar + gap
        }

        // An episode's markers: small bookmark ticks along the top, the web's
        // shape (8 × 9 px, notched), in the ink so they read over the bars.
        if (clip.markers.isNotEmpty()) {
            val half = 4.dp.toPx()
            val tall = 9.dp.toPx()
            val notch = 6.dp.toPx()
            clip.markers.forEach { at ->
                val mx = (selection.fraction(at) * w).toFloat()
                if (mx < 0f || mx > w) return@forEach
                val tick = Path().apply {
                    moveTo(mx - half, 0f)
                    lineTo(mx + half, 0f)
                    lineTo(mx + half, tall)
                    lineTo(mx, notch)
                    lineTo(mx - half, tall)
                    close()
                }
                drawPath(tick, colors.tx)
            }
        }

        val xs = (selection.fraction(selection.start) * w).toFloat()
        val xe = (selection.fraction(selection.end) * w).toFloat()
        val left = xs.coerceAtLeast(0f)
        val right = xe.coerceAtMost(w)
        if (inClip && right > left) drawRect(colors.tx.copy(alpha = 0.06f), Offset(left, 0f), Size(right - left, waveH))
        val grip = 10.dp.toPx()
        val gripH = 28.dp.toPx()
        if (inClip) listOf(xs to true, xe to false).forEach { (hx, isStart) ->
            if (hx < -grip || hx > w + grip) return@forEach
            drawRect(colors.tx, Offset(hx - 1.dp.toPx(), 0f), Size(2.dp.toPx(), waveH))
            val gx = if (isStart) hx - grip + 1.dp.toPx() else hx - 1.dp.toPx()
            drawRoundRect(colors.tx, Offset(gx, mid - gripH / 2), Size(grip, gripH), CornerRadius(5.dp.toPx()))
            listOf(3.5f, 6.5f).forEach { dx ->
                val lx = gx + dx.dp.toPx()
                drawLine(
                    colors.bg.copy(alpha = 0.55f),
                    Offset(lx, mid - 7.dp.toPx()),
                    Offset(lx, mid + 7.dp.toPx()),
                    strokeWidth = 1.dp.toPx(),
                )
            }
        }

        if (played != null) {
            val px = (selection.fraction(played) * w).toFloat()
            if (px in 0f..w) drawRect(colors.tx, Offset(px - 0.75.dp.toPx(), 0f), Size(1.5.dp.toPx(), waveH))
        }

        drawRuler(measurer, selection, w, waveH, colors.dim)
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawRuler(
    measurer: TextMeasurer,
    selection: ClipSelection,
    w: Float,
    waveH: Float,
    ink: androidx.compose.ui.graphics.Color,
) {
    if (selection.duration <= 0) return
    val step = rulerStep(70.dp.toPx() / w * selection.visSpan).toDouble()
    var t = kotlin.math.ceil(selection.viewStart / step) * step
    val style = androidx.compose.ui.text.TextStyle(fontSize = 10.sp, color = ink, fontFeatureSettings = "tnum")
    while (t <= selection.viewStart + selection.visSpan && t <= selection.duration + 0.01) {
        val x = (selection.fraction(t) * w).toFloat()
        drawRect(ink, Offset(x, waveH + 2.dp.toPx()), Size(1.dp.toPx(), 4.dp.toPx()))
        val label = measurer.measure(nzDuration(t.roundToInt()), style)
        if (x + 3.dp.toPx() + label.size.width <= w) {
            drawText(label, topLeft = Offset(x + 3.dp.toPx(), waveH + 4.dp.toPx()))
        }
        t += step
    }
}

/** The whole file, the clip on it, and the visible window: drag to move the window. */
@Composable
private fun Overview(clip: ShareSheetModel.Clip, inClip: Boolean, onSelection: (ClipSelection) -> Unit) {
    val colors = Sillon.colors
    val current by rememberUpdatedState(clip.selection)
    val select by rememberUpdatedState(onSelection)
    val selection = clip.selection
    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(OVERVIEW_HEIGHT)
            .background(colors.tx.copy(alpha = 0.03f), RoundedCornerShape(6.dp))
            .semantics { contentDescription = "Vue d'ensemble" }
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    val width = size.width.toFloat().coerceAtLeast(1f)
                    if (current.duration <= 0) return@awaitEachGesture
                    select(current.centred((down.position.x / width).toDouble()))
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.pressed } ?: break
                        if (change.positionChange() != Offset.Zero) {
                            change.consume()
                            select(current.centred((change.position.x / width).toDouble()))
                        }
                    }
                }
            },
    ) {
        val w = size.width
        val h = size.height
        val mid = h / 2
        val peaks = clip.peaks
        val n = peaks?.size ?: 0
        var x = 0f
        val stepPx = 2.dp.toPx()
        while (x < w) {
            var p = 0.2f
            if (peaks != null && n > 0) {
                val i0 = ((x / w) * n).toInt().coerceIn(0, n - 1)
                val i1 = (((x + stepPx) / w) * n).toInt().coerceIn(0, n - 1)
                for (i in i0..i1) if (peaks[i] > p) p = peaks[i]
                p = p.coerceAtLeast(0.06f)
            }
            val bh = (p * h * 0.8f).coerceAtLeast(1.5.dp.toPx())
            drawRect(colors.tx.copy(alpha = 0.3f), Offset(x, mid - bh / 2), Size(1.4.dp.toPx(), bh))
            x += stepPx
        }
        if (selection.duration > 0) {
            val xs = (selection.start / selection.duration * w).toFloat()
            val xe = (selection.end / selection.duration * w).toFloat()
            if (inClip) drawRect(colors.acMark.copy(alpha = 0.45f), Offset(xs, 0f), Size(xe - xs, h))
            val vs = (selection.viewStart / selection.duration * w).toFloat()
            val ve = ((selection.viewStart + selection.visSpan) / selection.duration * w).toFloat()
            val stroke = 1.5.dp.toPx()
            drawRect(
                colors.tx.copy(alpha = 0.85f),
                Offset(vs + stroke / 2, stroke / 2),
                Size((ve - vs).coerceAtLeast(4.dp.toPx()) - stroke, h - stroke),
                style = Stroke(stroke),
            )
        }
    }
}
