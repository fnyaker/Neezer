package fr.neezer.mobile.feature.podcasts

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.shape.RoundedCornerShape
import fr.neezer.mobile.designsystem.NzButton
import fr.neezer.mobile.designsystem.NzButtonKind
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzMinTouchTarget
import fr.neezer.mobile.designsystem.NzSelect
import fr.neezer.mobile.designsystem.NzSheetWindow
import fr.neezer.mobile.designsystem.NzSkeletonKind
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.NzSwitch
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.designsystem.Skeleton
import fr.neezer.mobile.designsystem.nzCount
import uniffi.nz_ffi.EpisodeData

/**
 * What the page says of the show's settings: one line, and only while something
 * is on (`Show.svelte`'s `status`). The settings themselves live behind « … »:
 * standing in the page they put the first episode two screens down.
 */
internal fun showStatus(state: ShowModel.State): String {
    val show = state.show ?: return ""
    val done = minOf(show.archivedCount, show.episodeCount)
    val archive = when {
        show.local || !show.autoArchive -> null
        state.archiving -> "Archivage $done/${show.episodeCount}"
        else -> "Archivage auto"
    }
    val active = state.activeTranscript
    val transcript = when {
        !state.transcribeSupported -> null
        active != null -> "Transcription ${active.transcript?.percent ?: 0} %"
        state.queuedCount > 0 -> "${state.queuedCount} en attente de transcription"
        show.autoTranscribe -> "Transcription auto"
        else -> null
    }
    return listOfNotNull(archive, transcript).joinToString(" · ")
}

/** `ShowSettings.svelte`: what the show does by itself, and what the admin runs by hand. */
@Composable
internal fun ShowSettingsSheet(
    visible: Boolean,
    state: ShowModel.State,
    actions: ShowActions,
    onDismiss: () -> Unit,
) {
    val show = state.show ?: return
    val colors = Sillon.colors
    NzSheetWindow(visible = visible, onDismiss = onDismiss, scrolls = true) {
        Column {
            Text("Réglages de l'émission", style = Sillon.type.title, color = colors.tx)
            Text(
                show.title,
                style = Sillon.type.bodySmall,
                color = colors.dim,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (!show.local) {
            val done = minOf(show.archivedCount, show.episodeCount).toInt()
            val total = show.episodeCount.toInt()
            SettingSwitch(
                title = "Archiver les nouveaux épisodes",
                detail = (if (state.archiving) "En cours · " else "") + "$done sur ${nzCount(total, "épisode")}",
                checked = show.autoArchive,
                enabled = !state.archiveBusy,
                onToggle = actions.toggleAuto,
                share = if (show.autoArchive && total > 0) done.toFloat() / total else null,
            )
            SettingLine()
        }
        if (state.transcribeSupported) TranscriptionSettings(state, actions)
        // Outside the engine's states: the texts already written can be exported
        // whatever it says today.
        actions.exportTranscripts?.let { open ->
            SettingLine()
            NzButton(
                text = "Exporter les transcriptions",
                onClick = {
                    onDismiss()
                    open()
                },
                kind = NzButtonKind.Secondary,
                glyph = NzGlyph.Download,
            )
        }
    }
}

@Composable
private fun TranscriptionSettings(state: ShowModel.State, actions: ShowActions) {
    val colors = Sillon.colors
    val settings = state.transcribeSettings
    when {
        settings == null && state.transcribeFailure != null -> {
            Text("Impossible de vérifier la transcription.", style = Sillon.type.bodySmall, color = colors.dim)
            NzButton(
                text = "Réessayer",
                onClick = actions.retryTranscribe,
                kind = NzButtonKind.Secondary,
                glyph = NzGlyph.Refresh,
            )
        }
        settings == null -> Skeleton(kind = NzSkeletonKind.List, count = 1)
        !settings.available -> Text(
            PodcastsCopy.reason(settings.reason),
            style = Sillon.type.bodySmall,
            color = colors.dim,
        )
        else -> {
            SettingSwitch(
                title = "Transcrire les nouveaux épisodes",
                detail = "${state.readyCount} sur " +
                    nzCount(state.archivedCount, "épisode archivé", "épisodes archivés"),
                checked = state.show?.autoTranscribe == true,
                enabled = !state.transcribeBusy,
                onToggle = actions.toggleTranscribe,
            )
            SettingChoice("À l'activation") {
                NzSelect(
                    options = listOf(
                        "all" to "Tout l'historique archivé",
                        "recent" to "Les 10 plus récents",
                        "none" to "Aucun rattrapage",
                    ),
                    selected = state.backlog,
                    onSelect = actions.setBacklog,
                    label = "Rattrapage à l'activation",
                )
            }
            SettingChoice("Langue") {
                NzSelect(
                    options = TRANSCRIBE_LANGUAGES.map { it to PodcastsCopy.language(it) },
                    selected = state.show?.transcribeLanguage ?: "auto",
                    onSelect = actions.setLanguage,
                    label = "Langue de l'émission",
                )
            }
            if (state.eligible.isNotEmpty()) {
                SettingChoice("Les plus récents") {
                    NzSelect(
                        options = state.batchChoices.map { it to nzCount(it, "épisode") },
                        selected = state.batchCount.takeIf { it in state.batchChoices } ?: state.batchChoices.last(),
                        onSelect = actions.setBatchCount,
                        label = "Nombre d'épisodes à transcrire",
                    )
                }
                NzButton(
                    text = if (state.transcribeBusy) "Envoi…" else "Transcrire",
                    onClick = actions.startBatch,
                    enabled = !state.transcribeBusy,
                    glyph = NzGlyph.Transcript,
                )
                Text(
                    PodcastsCopy.estimate(state.eligible.size, state.audioSeconds),
                    style = Sillon.type.mono,
                    color = colors.dim,
                )
            }
        }
    }
    state.activeTranscript?.let { active ->
        TranscriptProgress(active, onStop = { actions.stopOne(active.id) })
    }
    if (state.queuedCount > 0) {
        Text(
            "${nzCount(state.queuedCount, "épisode")} en attente",
            style = Sillon.type.bodySmall,
            color = colors.dim,
        )
    }
}

/** A name, its state, its switch: ONE target and one thing to hear. */
@Composable
private fun SettingSwitch(
    title: String,
    detail: String,
    checked: Boolean,
    enabled: Boolean,
    onToggle: () -> Unit,
    share: Float? = null,
) {
    val colors = Sillon.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = NzMinTouchTarget)
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = { onToggle() }),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.m),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(NzSpacing.xxs)) {
            Text(title, style = Sillon.type.label, color = colors.tx)
            Text(detail, style = Sillon.type.bodySmall, color = colors.dim)
            if (share != null) SettingBar(share)
        }
        NzSwitch(
            checked = checked,
            onCheckedChange = { onToggle() },
            enabled = enabled,
            modifier = Modifier.clearAndSetSemantics {},
        )
    }
}

/** A 3 dp rail; the share is read where it is drawn. */
@Composable
internal fun SettingBar(share: Float, modifier: Modifier = Modifier) {
    val colors = Sillon.colors
    Box(
        modifier
            .fillMaxWidth()
            .height(3.dp)
            .clip(RoundedCornerShape(2.dp))
            .background(colors.s2)
            .drawBehind {
                drawRect(colors.acMark, size = size.copy(width = size.width * share.coerceIn(0f, 1f)))
            },
    )
}

@Composable
private fun SettingChoice(title: String, choice: @Composable () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = NzMinTouchTarget),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.m),
    ) {
        Text(title, style = Sillon.type.body, color = Sillon.colors.tx, modifier = Modifier.weight(0.45f))
        Box(Modifier.weight(0.55f)) { choice() }
    }
}

@Composable
private fun SettingLine() {
    Box(Modifier.fillMaxWidth().height(1.dp).background(Sillon.colors.ln))
}

/** The episode being transcribed: its title, how far, and the way to stop it. */
@Composable
private fun TranscriptProgress(episode: EpisodeData, onStop: () -> Unit) {
    val colors = Sillon.colors
    val percent = episode.transcript?.percent?.toInt() ?: 0
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.m),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(NzSpacing.xs)) {
            Text(
                episode.title,
                style = Sillon.type.bodySmall,
                color = colors.tx,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            SettingBar(percent / 100f)
            Text("$percent %", style = Sillon.type.mono, color = colors.dim)
        }
        NzButton(text = "Arrêter", onClick = onStop, kind = NzButtonKind.Secondary)
    }
}
