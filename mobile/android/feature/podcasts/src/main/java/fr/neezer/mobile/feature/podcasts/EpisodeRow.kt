package fr.neezer.mobile.feature.podcasts

import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import fr.neezer.mobile.designsystem.Icon
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzIconButton
import fr.neezer.mobile.designsystem.NzMinTouchTarget
import fr.neezer.mobile.designsystem.NzRadius
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.Sillon
import uniffi.nz_ffi.ChaptersData
import uniffi.nz_ffi.EpisodeData
import uniffi.nz_ffi.EpisodeMarkerData

/**
 * One episode of the show page (`Show.svelte`'s `<li>` rows), with everything
 * the SPA draws: the play button, the title and its date, the description, the
 * length or the resume line, the archive and provider flags, the chapters chip
 * and the transcript chip, the resume bar, and this person's markers.
 *
 * A row is a FUNCTION of the episode it is handed: the screen windows 12 of
 * them, and a row that is not loaded yet is a skeleton, never a blank line.
 */
@Composable
fun EpisodeRow(
    episode: EpisodeData,
    index: Int,
    isCurrent: Boolean,
    playing: Boolean,
    position: () -> Double,
    chapters: ChaptersData?,
    chaptersBusy: Boolean,
    chaptersFailure: String?,
    onPlay: () -> Unit,
    onOpen: () -> Unit,
    onToggleChapters: () -> Unit,
    onSeek: (Double) -> Unit,
    onRemoveMarker: (EpisodeMarkerData) -> Unit,
    modifier: Modifier = Modifier,
    /** `.emenu`: the app's one title menu, in its episode form. */
    onMore: (() -> Unit)? = null,
) {
    val colors = Sillon.colors
    var expanded by remember(episode.id) { mutableStateOf(false) }
    var chaptersOpen by remember(episode.id) { mutableStateOf(false) }

    // The « ⋯ » is drawn OVER the row's top-right corner, not inside the title
    // line: a 48 dp target inside a 24 dp line was clipped to the line, both for
    // TalkBack and for a finger (a tap 20 dp below the glyph opened nothing —
    // `EpisodeMenuTest`). The row's top padding (12 dp) is what lets the 48 dp
    // box centre its glyph on the title line and stay inside the row.
    // `Show.svelte`'s `<li on:contextmenu={episodeMenu}>`: a long press anywhere
    // on the episode is its menu, with the platform's buzz. Only the HOLD is
    // taken: a tap still reaches the play disc, the title and the description,
    // which answer first (their press is consumed before this one sees it).
    val currentMore = androidx.compose.runtime.rememberUpdatedState(onMore)
    val haptics = androidx.compose.ui.platform.LocalHapticFeedback.current
    Box(modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    if (isCurrent) colors.s1 else colors.bg,
                    RoundedCornerShape(NzRadius.card),
                )
                .then(
                    if (onMore == null) {
                        Modifier
                    } else {
                        Modifier.pointerInput(Unit) {
                            detectTapGestures(
                                onLongPress = {
                                    val more = currentMore.value ?: return@detectTapGestures
                                    haptics.performHapticFeedback(
                                        androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress,
                                    )
                                    more()
                                },
                            )
                        }
                    },
                )
                .padding(top = EMENU_TOP, bottom = NzSpacing.s),
            verticalArrangement = Arrangement.spacedBy(NzSpacing.xs),
        ) {
            Row(verticalAlignment = Alignment.Top) {
                Box(
                    modifier = Modifier
                        .size(NzMinTouchTarget)
                        .background(colors.s2, CircleShape)
                        .clickable(role = Role.Button, onClick = onPlay)
                        .semantics {
                            contentDescription = if (isCurrent && playing) {
                                "Mettre en pause ${episode.title}"
                            } else {
                                "Lire ${episode.title}"
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        glyph = if (isCurrent && playing) NzGlyph.Pause else NzGlyph.Play,
                        size = 18.dp,
                        tint = colors.tx,
                    )
                }
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(start = NzSpacing.m),
                    verticalArrangement = Arrangement.spacedBy(NzSpacing.xxs),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        // `.etitle`: the body size, 700; `.when`: 0.8 rem, dim.
                        Text(
                            text = episode.title,
                            style = Sillon.type.body.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.W700, lineHeight = 21.sp),
                            color = if (isCurrent) colors.acText else colors.tx,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = episode.publishedLabel,
                            style = Sillon.type.bodySmall.copy(fontSize = 12.8.sp, lineHeight = 16.sp),
                            color = colors.dim,
                            maxLines = 1,
                            modifier = Modifier.padding(start = NzSpacing.s),
                        )
                        // `.side-r`: the date, 8 px, then « ⋯ » (17 px) — the room the
                        // glyph takes at the end of the line; the target itself is
                        // drawn over the row's corner (below).
                        if (onMore != null) {
                            androidx.compose.foundation.layout.Spacer(Modifier.size(width = EMENU_ROOM, height = 1.dp))
                        }
                    }
                    if (episode.description.isNotBlank()) {
                        Text(
                            text = episode.description,
                            style = Sillon.type.bodySmall,
                            color = colors.dim,
                            maxLines = if (expanded) Int.MAX_VALUE else 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(role = Role.Button) { expanded = !expanded },
                        )
                    }
                    FlowRow(
                        verticalArrangement = Arrangement.spacedBy(NzSpacing.xxs),
                        horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs),
                    ) {
                        // `.foot`: 0.82 rem.
                        Text(
                            text = PodcastsCopy.episodeLine(episode),
                            style = Sillon.type.bodySmall.copy(fontSize = 13.sp, lineHeight = 17.sp),
                            color = if (episode.position?.finished == true) colors.btn else colors.dim,
                        )
                        if (episode.archived) {
                            Icon(glyph = NzGlyph.Downloaded, size = 13.dp, tint = colors.dim)
                        }
                        if (episode.unavailable) {
                            Icon(glyph = NzGlyph.Alert, size = 13.dp, tint = colors.acText)
                            Text(
                                text = PodcastsCopy.UNAVAILABLE,
                                style = Sillon.type.bodySmall,
                                color = colors.acText,
                            )
                        }
                        if (episode.chapterCount > 0u) {
                            ChaptersChip(
                                label = episode.chaptersLabel,
                                open = chaptersOpen,
                                onClick = {
                                    chaptersOpen = !chaptersOpen
                                    if (chaptersOpen) onToggleChapters()
                                },
                            )
                        }
                        episode.transcript?.let { info ->
                            val label = PodcastsCopy.transcriptChip(info)
                            if (label.isNotEmpty()) {
                                Box(
                                    modifier = Modifier
                                        .heightIn(min = NzMinTouchTarget)
                                        .clickable(role = Role.Button, onClick = onOpen)
                                        .semantics {
                                            contentDescription =
                                                if (info.ready) "Ouvrir la transcription de ${episode.title}"
                                                else "Transcription de ${episode.title} : $label"
                                        },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Icon(glyph = NzGlyph.Transcript, size = 14.dp, tint = colors.dim)
                                        Text(
                                            text = label,
                                            style = Sillon.type.bodySmall,
                                            color = colors.dim,
                                            maxLines = 1,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            val resume = episode.position
            if (resume != null && !resume.finished) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(3.dp)
                        .background(colors.s2, RoundedCornerShape(2.dp)),
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth(resume.fraction.toFloat().coerceIn(0f, 1f))
                            .height(3.dp)
                            .background(colors.btn, RoundedCornerShape(2.dp)),
                    )
                }
            }
            if (chaptersOpen) {
                InlineChapters(
                    chapters = chapters,
                    busy = chaptersBusy,
                    failure = chaptersFailure,
                    currentSeconds = position,
                    isCurrent = isCurrent,
                    onSeek = onSeek,
                    onOpenAll = onOpen,
                )
            }
            if (episode.markers.isNotEmpty()) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    episode.markers.forEach { marker ->
                        MarkerChip(
                            marker = marker,
                            onJump = { onSeek(marker.seconds.toDouble()) },
                            onRemove = { onRemoveMarker(marker) },
                        )
                    }
                }
            }
        }
        if (onMore != null) {
            NzIconButton(
                glyph = NzGlyph.MoreVertical,
                contentDescription = "Options de l'épisode",
                onClick = onMore,
                size = 17.dp,
                tint = colors.dim,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = EMENU_TOP + EMENU_LINE / 2 - NzMinTouchTarget / 2),
            )
        }
    }
}

/** The chapters chip: a glyph, the count, and a chevron that turns. */
@Composable
private fun ChaptersChip(label: String, open: Boolean, onClick: () -> Unit) {
    val colors = Sillon.colors
    Row(
        modifier = Modifier
            .heightIn(min = NzMinTouchTarget)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = if (open) "Masquer les chapitres" else "Afficher les chapitres" },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Icon(glyph = NzGlyph.Chapters, size = 14.dp, tint = colors.dim)
        Text(text = label, style = Sillon.type.bodySmall, color = colors.dim)
        Icon(
            glyph = if (open) NzGlyph.ChevronUp else NzGlyph.ChevronDown,
            size = 14.dp,
            tint = colors.dim,
        )
    }
}

/** A marker chip: its moment, its label, and its × (`Show.svelte`'s `.mark`). */
@Composable
private fun MarkerChip(
    marker: EpisodeMarkerData,
    onJump: () -> Unit,
    onRemove: () -> Unit,
) {
    val colors = Sillon.colors
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .background(colors.s2, RoundedCornerShape(NzRadius.chip))
            .padding(start = NzSpacing.s),
    ) {
        Row(
            modifier = Modifier
                .heightIn(min = NzMinTouchTarget)
                .clickable(role = Role.Button, onClick = onJump)
                .semantics { contentDescription = "Lire à ${marker.timeLabel}" },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Icon(glyph = NzGlyph.BookmarkFilled, size = 12.dp, tint = colors.btn)
            Text(text = marker.timeLabel, style = Sillon.type.labelMono, color = colors.tx)
            if (marker.label.isNotBlank()) {
                Text(
                    text = marker.label,
                    style = Sillon.type.bodySmall,
                    color = colors.dim,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        NzIconButton(
            glyph = NzGlyph.Close,
            contentDescription = "Supprimer le marqueur",
            onClick = onRemove,
            size = 12.dp,
        )
    }
}

/** The title line's height: the « ⋯ » glyph is centred on it. */
private val EMENU_LINE = 24.dp

/** The row's top padding: room for the 48 dp target above the title line. */
private val EMENU_TOP = NzMinTouchTarget / 2 - EMENU_LINE / 2

/** The end of the title line kept for the glyph: half the target + half the glyph + `.side-r`'s 8 px gap. */
private val EMENU_ROOM = NzMinTouchTarget / 2 + 17.dp / 2 + NzSpacing.s
