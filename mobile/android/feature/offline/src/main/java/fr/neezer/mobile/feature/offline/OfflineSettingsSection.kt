package fr.neezer.mobile.feature.offline

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import fr.neezer.mobile.designsystem.CoverImage
import fr.neezer.mobile.designsystem.EmptyState
import fr.neezer.mobile.designsystem.Icon
import fr.neezer.mobile.designsystem.LoadFailed
import fr.neezer.mobile.designsystem.NzButton
import fr.neezer.mobile.designsystem.NzButtonKind
import fr.neezer.mobile.designsystem.NzCard
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzIconButton
import fr.neezer.mobile.designsystem.NzMinTouchTarget
import fr.neezer.mobile.designsystem.NzRadius
import fr.neezer.mobile.designsystem.NzSegmented
import fr.neezer.mobile.designsystem.NzSlider
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.NzSwap
import fr.neezer.mobile.designsystem.NzSwitch
import fr.neezer.mobile.designsystem.QualityBadge
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.designsystem.nzCount
import fr.neezer.mobile.designsystem.nzDangerInk
import fr.neezer.mobile.designsystem.nzSliderStop
import fr.neezer.mobile.designsystem.NzPrimeWindow
import fr.neezer.mobile.designsystem.rememberListWindow
import uniffi.nz_ffi.DownloadEntry
import uniffi.nz_ffi.SetProgress

/**
 * Réglages → Téléchargements (lot MB15), `Settings.svelte`'s `downloads` section
 * PORTED: the quality a new download takes, what the device holds, the
 * "only downloaded" switch, the play cache's gauge and caps, and the per-title
 * list on its own page (a 4 000-row list has no business between two cards).
 *
 * **MB16 hosts this**: its `downloads` section composes
 * `OfflineSettingsSection()`, and this file owns every pixel and every call
 * inside it. The section is also where rule 2 is kept for the queue: what is
 * running, how far, and the CAUSE of everything that failed, each with its own
 * « Réessayer ».
 *
 * Nothing here counts as a request: the state comes from the local store and the
 * worker's own publications, so opening the section on a warm device costs 0
 * requests (the SPA's own number for this section).
 */
@Composable
fun OfflineSettingsSection(
    modifier: Modifier = Modifier,
    /**
     * The offline page's SECOND tab, when the caller has one (LN14's « Sur vos
     * appareils »: the sets the connected devices expose). The tab strip and its
     * state live here — this module owns the page — and the CONTENT is the
     * caller's composable, so the peers' list is written once, in its own lot.
     * A caller that passes nothing (a JVM test, a build without LN14) draws the
     * downloads only, exactly as before.
     */
    peerSets: (@Composable () -> Unit)? = null,
) {
    val model = remember { OfflineHost.model() }
    val state by model.state.collectAsState()
    LaunchedEffect(model) { model.start() }

    var downloadsOpen by rememberSaveable { mutableStateOf(false) }
    // 0 = « Téléchargements », 1 = the caller's second tab.
    var tab by rememberSaveable { mutableStateOf(0) }

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(NzSpacing.l)) {
        if (peerSets != null && !downloadsOpen) {
            NzSegmented(
                options = listOf("Téléchargements", "Sur tes appareils"),
                selectedIndex = tab,
                onSelect = { tab = it },
            )
        }
        // The section's own phases replace in place (M7): a cause, the per-title
        // page, the peers' tab, the settings cards.
        NzSwap(
            targetState = offlinePhase(state.failure, state.version, downloadsOpen, tab, peerSets != null),
            label = "telechargements",
        ) { phase ->
            when (phase) {
                OFFLINE_FAILED -> LoadFailed(
                    cause = state.failure.orEmpty(),
                    onRetry = { model.start(); model.refresh() },
                    title = "Téléchargements indisponibles",
                )

                OFFLINE_DOWNLOADS -> DownloadsPage(
                    model = model,
                    onBack = { downloadsOpen = false },
                )

                OFFLINE_PEERS -> peerSets?.invoke()

                else -> Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.l)) {
                    QueueCard(model, state)
                    QualityCard(model, state)
                    LowerCopyCard(model, state)
                    StorageCard(model, state)
                    PlayCacheCard(model, state)
                    DownloadsRow(state) { downloadsOpen = true }
                }
            }
        }
    }
}

/** « Téléchargements »' own phases, as the [NzSwap] target. */
internal const val OFFLINE_FAILED = "echec"
internal const val OFFLINE_DOWNLOADS = "telecharges"
internal const val OFFLINE_PEERS = "pairs"
internal const val OFFLINE_SETTINGS = "reglages"

internal fun offlinePhase(
    failure: String?,
    version: ULong,
    downloadsOpen: Boolean,
    tab: Int,
    hasPeers: Boolean,
): String = when {
    failure != null && version == 0uL && tab == 0 -> OFFLINE_FAILED
    downloadsOpen -> OFFLINE_DOWNLOADS
    tab == 1 && hasPeers -> OFFLINE_PEERS
    else -> OFFLINE_SETTINGS
}

/** The queue itself: what runs, how far, and every cause (rule 2). */
@Composable
private fun QueueCard(model: DownloadsModel, state: DownloadsModel.State) {
    val active = state.sets.filter { it.running || it.failed > 0u }
    if (active.isEmpty()) return
    NzCard(modifier = Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.m)) {
            // The worker's sentence on its own line, the controls under it: at
            // 200 % a sentence beside a button broke mid-word (measured on the
            // device: « Téléchargemen / t en cours »).
            val idle = active.none { it.running }
            val failed = active.sumOf { it.failed.toInt() }
            Text(
                text = when {
                    // Nothing runs: « À jour » over a list of failures was a lie.
                    idle -> "${nzCount(failed, "titre")} en échec"
                    else -> state.worker.ifEmpty { "File de téléchargement" }
                },
                style = Sillon.type.titleSmall,
                color = Sillon.colors.tx,
            )
            // Nothing to pause when nothing runs; a pause already asked can be lifted.
            if (!idle || state.paused) {
                NzButton(
                    text = if (state.paused) "Reprendre" else "Pause",
                    onClick = { if (state.paused) model.resume() else model.pause() },
                    kind = NzButtonKind.Ghost,
                    glyph = if (state.paused) NzGlyph.Play else NzGlyph.Pause,
                )
            }
            active.forEach { set -> SetRowView(model, set) }
            state.note?.let { note ->
                Text(note, style = Sillon.type.bodySmall, color = Sillon.colors.dim)
            }
            if (failed > 0) {
                NzButton(
                    text = if (active.count { it.failed > 0u } > 1) "Tout réessayer" else "Réessayer",
                    onClick = model::retryAll,
                    kind = NzButtonKind.Secondary,
                    glyph = NzGlyph.Refresh,
                )
            }
        }
    }
}

/** One set: its title, `n / m`, a rail, and its failures as sentences. */
@Composable
private fun SetRowView(model: DownloadsModel, set: SetProgress) {
    val colors = Sillon.colors
    val done = set.done.toInt()
    val total = set.total.toInt()
    val progress = if (total > 0) done.toFloat() / total else 0f
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .semantics {
                contentDescription = if (set.failed > 0u) {
                    "${set.title}, $done sur $total, ${nzCount(set.failed, "échec")}"
                } else {
                    "${set.title}, $done ${titles(done)} sur $total"
                }
            },
        verticalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        // The title, then the counts on their own line: side by side they
        // touched at 200 % (« Nuit194 / 200 ») and an ellipsis ate the title.
        Text(
            text = set.title.ifEmpty { set.context },
            style = Sillon.type.bodySmall,
            color = colors.tx,
        )
        Text(
            text = if (set.failed > 0u) {
                "$done / $total · ${nzCount(set.failed, "échec")}"
            } else {
                "$done / $total"
            },
            style = Sillon.type.mono,
            color = colors.dim,
        )
        // The rail: a 6 dp well with the fill on it, and enough air above it
        // that it is read as a progress bar and never as an underline of the
        // title (measured on Papier, where the well is the page's own cream).
        Box(
            Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(RoundedCornerShape(3.dp))
                .background(colors.s2),
        ) {
            Box(
                Modifier
                    .fillMaxWidth(progress.coerceIn(0f, 1f))
                    .height(6.dp)
                    .background(if (set.failed > 0u) nzDangerInk() else colors.acMark),
            )
        }
        // The CAUSE of each failure, one French sentence per title, with its own
        // 「 Réessayer 」 — never a count (rule 2).
        set.failures.take(4).forEach { cause ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = cause,
                    style = Sillon.type.bodySmall,
                    color = colors.dim,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                NzIconButton(
                    glyph = NzGlyph.Refresh,
                    contentDescription = "Réessayer : $cause",
                    onClick = { model.retry(set.context) },
                )
            }
        }
        if (set.failures.size > 4) {
            Text(
                text = "… et ${nzCount(set.failures.size - 4, "autre échec", "autres échecs")}",
                style = Sillon.type.bodySmall,
                color = colors.dim,
            )
        }
    }
}

/** `offline.quality`: the rung a new download takes. */
@Composable
private fun QualityCard(model: DownloadsModel, state: DownloadsModel.State) {
    val current = state.settings?.quality ?: "OPUS_320"
    NzCard(modifier = Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
            Text("Qualité de téléchargement par défaut", style = Sillon.type.titleSmall, color = Sillon.colors.tx)
            DownloadsModel.QUALITIES.forEach { (rung, hint) ->
                ChoiceRow(
                    label = DownloadsModel.qualityLabel(rung),
                    hint = hint,
                    selected = current == rung,
                    onSelect = { model.setQuality(rung) },
                )
            }
        }
    }
}

/**
 * `offline.preferServerQuality`: what plays when the downloaded copy is BELOW
 * the rung the player wants (an album taken at Opus 128, a player at 320).
 * Offline, the copy always plays.
 */
@Composable
private fun LowerCopyCard(model: DownloadsModel, state: DownloadsModel.State) {
    val server = state.settings?.preferServerQuality ?: false
    NzCard(modifier = Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
            Text("Copie téléchargée de qualité inférieure", style = Sillon.type.titleSmall, color = Sillon.colors.tx)
            ChoiceRow(
                label = "Jouer la copie téléchargée",
                hint = "Aucune donnée utilisée",
                selected = !server,
                onSelect = { model.setPreferServerQuality(false) },
            )
            ChoiceRow(
                label = "Charger la qualité voulue",
                hint = "Depuis le serveur quand il est joignable",
                selected = server,
                onSelect = { model.setPreferServerQuality(true) },
            )
        }
    }
}

/** A radio-like row: the whole row is the target, the tick says which. */
@Composable
private fun ChoiceRow(label: String, hint: String, selected: Boolean, onSelect: () -> Unit) {
    val colors = Sillon.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(NzRadius.field))
            .selectable(selected = selected, role = Role.RadioButton, onClick = onSelect)
            // `heightIn`, never a fixed 48 dp: at 200 % a rung's hint needs the
            // second line, and a `height` clipped it under the next row
            // (measured on the 200 % capture).
            .heightIn(min = NzMinTouchTarget)
            .padding(horizontal = NzSpacing.s, vertical = NzSpacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(label, style = Sillon.type.label, color = colors.tx)
            Text(hint, style = Sillon.type.bodySmall, color = colors.dim)
        }
        if (selected) Icon(NzGlyph.Check, size = 18.dp, tint = colors.acMark)
    }
}

/** `Settings.svelte`'s « Stockage des téléchargements » card. */
@Composable
private fun StorageCard(model: DownloadsModel, state: DownloadsModel.State) {
    val colors = Sillon.colors
    val storage = state.storage
    val onlyDownloaded = state.settings?.offlineOnly ?: true
    NzCard(modifier = Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
            Text("Stockage des téléchargements", style = Sillon.type.titleSmall, color = colors.tx)
            // The size on its line, the count on the next: a row squeezed the
            // count to one character per line at 200 % (measured), and a figure
            // nobody can read is worse than a line.
            Text(
                text = buildAnnotatedString {
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                        append(DownloadsModel.bytesLabel((storage?.downloadsBytes ?: 0uL).toLong()))
                    }
                    append(" utilisés sur cet appareil")
                },
                style = Sillon.type.body,
                color = colors.tx,
            )
            val tracks = (storage?.tracks ?: 0u).toInt()
            Text(
                text = "$tracks ${titles(tracks)}",
                style = Sillon.type.mono,
                color = colors.dim,
            )
            if (state.freeBytes > 0) {
                Text(
                    "Espace libre : ${DownloadsModel.bytesLabel(state.freeBytes)}",
                    style = Sillon.type.bodySmall,
                    color = colors.dim,
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Hors-ligne : ne lire que les titres téléchargés",
                    style = Sillon.type.label,
                    color = colors.tx,
                    modifier = Modifier.weight(1f),
                )
                // No `label` on the switch: its own label would sit beside the
                // knob and take the whole row's width, squeezing the sentence
                // on the left to one letter per line (measured at 360 dp). The
                // sentence IS the label here, and TalkBack reads the pair.
                NzSwitch(
                    checked = onlyDownloaded,
                    onCheckedChange = { model.setOfflineOnly(it) },
                    modifier = Modifier.semantics {
                        contentDescription = "Ne lire que les titres téléchargés"
                    },
                )
            }
        }
    }
}

/** `lib/playcache.js`'s card: the prefetch cache, its cap and « Vider ». */
@Composable
private fun PlayCacheCard(model: DownloadsModel, state: DownloadsModel.State) {
    val colors = Sillon.colors
    val cap = state.settings?.playCacheCap ?: (1024L * 1024 * 1024)
    val used = state.playCacheBytes
    val share = if (cap > 0) (used.toFloat() / cap).coerceIn(0f, 1f) else 0f
    NzCard(modifier = Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Cache de lecture", style = Sillon.type.titleSmall, color = colors.tx)
                Spacer(Modifier.weight(1f))
                if (used > 0) {
                    NzButton(
                        text = "Vider",
                        onClick = model::clearPlayCache,
                        kind = NzButtonKind.Ghost,
                        glyph = NzGlyph.Trash,
                    )
                }
            }
            val prefetch = state.settings?.prefetch ?: true
            val ahead = (state.settings?.prefetchCount ?: 1u).toInt()
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Précharger les titres suivants",
                    style = Sillon.type.label,
                    color = colors.tx,
                    modifier = Modifier.weight(1f),
                )
                NzSwitch(
                    checked = prefetch,
                    onCheckedChange = { model.setPrefetch(it, ahead) },
                    modifier = Modifier.semantics {
                        contentDescription = "Précharger les titres suivants"
                    },
                )
            }
            if (prefetch) {
                AheadSlider(ahead = ahead, onCommit = { model.setPrefetch(true, it) })
            }
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(colors.s2),
            ) {
                Box(
                    Modifier
                        .fillMaxWidth(share)
                        .height(4.dp)
                        .background(if (share > 0.9f) nzDangerInk() else colors.acMark),
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(DownloadsModel.bytesLabel(used), style = Sillon.type.mono, color = colors.tx)
                Spacer(Modifier.weight(1f))
                Text(
                    "limite ${DownloadsModel.bytesLabel(cap)}",
                    style = Sillon.type.mono,
                    color = colors.dim,
                )
            }
            // `.limits` wraps (`flex-wrap`): a scrolled row cut « 4 Go » at the
            // card's edge at 360 dp (seen on the capture).
            @OptIn(ExperimentalLayoutApi::class)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs),
                verticalArrangement = Arrangement.spacedBy(NzSpacing.xs),
            ) {
                DownloadsModel.CACHE_CAPS.forEach { (bytes, label) ->
                    ChoiceChip(
                        label = label,
                        selected = cap == bytes,
                        onClick = { model.setPlayCacheCap(bytes) },
                    )
                }
            }
        }
    }
}

@Composable
private fun ChoiceChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val colors = Sillon.colors
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(NzRadius.chip))
            .background(if (selected) colors.ac else colors.s2)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .heightIn(min = NzMinTouchTarget)
            .padding(horizontal = NzSpacing.m),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = Sillon.type.label,
            color = if (selected) colors.onac else colors.tx,
        )
    }
}

/**
 * « Titres préchargés d'avance », 1…[DownloadsModel.PREFETCH_MAX], as ONE
 * horizontal slider with its count on the right (reported 2026-12-17: ten
 * numbered buttons, two rows on a phone, read as a keypad for a setting that is
 * a quantity). The count follows the finger locally while it moves; the setting
 * is written ONCE, when the gesture ends and only if it changed — a drag across
 * the rail used to be up to ten writes of `cache.prefetchCount`.
 */
@Composable
private fun AheadSlider(ahead: Int, onCommit: (Int) -> Unit) {
    val colors = Sillon.colors
    var dragging by remember { mutableStateOf<Int?>(null) }
    val shown = dragging ?: ahead
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                AHEAD_LABEL,
                style = Sillon.type.label,
                color = colors.dim,
                modifier = Modifier.weight(1f),
            )
            // Tabular figures: the count does not wobble as it follows the finger.
            Text(
                "$shown",
                style = Sillon.type.title.copy(fontFeatureSettings = "tnum"),
                color = colors.ac,
                modifier = Modifier.clearAndSetSemantics {},
            )
        }
        NzSlider(
            value = AheadScale.fraction(shown),
            onValueChange = { fraction -> dragging = AheadScale.count(fraction) },
            label = AHEAD_LABEL,
            positions = DownloadsModel.PREFETCH_MAX,
            onValueChangeFinished = {
                val picked = dragging
                dragging = null
                if (picked != null && picked != ahead) onCommit(picked)
            },
            stateText = "$shown",
        )
    }
}

internal const val AHEAD_LABEL = "Titres préchargés d'avance"

/** The prefetch count on [NzSlider]'s 0…1 rail: ten stops, 1 at the left, 10 at the right. */
internal object AheadScale {
    fun fraction(count: Int): Float =
        (count.coerceIn(1, DownloadsModel.PREFETCH_MAX) - 1).toFloat() / (DownloadsModel.PREFETCH_MAX - 1)

    fun count(fraction: Float): Int = 1 + nzSliderStop(fraction, DownloadsModel.PREFETCH_MAX)
}

/** The row that opens the per-title list, with what is in it (the SPA's `subnav`). */
@Composable
private fun DownloadsRow(state: DownloadsModel.State, onOpen: () -> Unit) {
    val colors = Sillon.colors
    val count = state.storage?.tracks ?: 0u
    NzCard(modifier = Modifier.fillMaxWidth(), onClick = onOpen) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Titres téléchargés", style = Sillon.type.label, color = colors.tx)
                Text(
                    text = if (count == 0u) {
                        "Aucun titre sur cet appareil"
                    } else {
                        "$count ${titles(count.toInt())} · ${DownloadsModel.bytesLabel((state.storage?.downloadsBytes ?: 0uL).toLong())}"
                    },
                    style = Sillon.type.bodySmall,
                    color = colors.dim,
                )
            }
            Icon(NzGlyph.ChevronRight, size = 20.dp, tint = colors.dim)
        }
    }
}

/**
 * « Titres téléchargés » — the SPA's own page, windowed (rule 4): a 4 000-download
 * device pages 64 rows at a time through the shared `ListWindow`, keys on every
 * item, and asks the store for the quality and the size of the rows it SHOWS.
 */
@Composable
internal fun DownloadsPage(model: DownloadsModel, onBack: () -> Unit) {
    val colors = Sillon.colors
    val state by model.state.collectAsState()
    LaunchedEffect(Unit) { model.openDownloads() }
    val handle = state.handle

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(NzSpacing.m)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            NzIconButton(
                glyph = NzGlyph.ChevronLeft,
                contentDescription = "Retour aux réglages",
                onClick = onBack,
            )
            Spacer(Modifier.width(NzSpacing.xs))
            Text(
                "Titres téléchargés",
                style = Sillon.type.titleSmall,
                color = colors.tx,
                modifier = Modifier.weight(1f),
            )
        }
        // `Settings.svelte` (`.dl-head`): what is here, and « Tout effacer ».
        // A second tap within 4 s confirms (« Tout supprimer ? »), as « Délier ? »
        // and the groups' bin do — the web's own dialog asks the same question.
        val tracks = (state.storage?.tracks ?: 0u).toInt()
        var confirming by remember { mutableStateOf(false) }
        LaunchedEffect(confirming) {
            if (confirming) {
                kotlinx.coroutines.delay(WIPE_CONFIRM_MS)
                confirming = false
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "$tracks ${titles(tracks)} · ${DownloadsModel.bytesLabel((state.storage?.downloadsBytes ?: 0uL).toLong())}",
                style = Sillon.type.mono,
                color = colors.dim,
                modifier = Modifier.weight(1f),
            )
            if (tracks > 0) {
                NzButton(
                    text = if (confirming) "Tout supprimer ?" else "Tout effacer",
                    onClick = {
                        if (confirming) {
                            confirming = false
                            model.removeAll()
                        } else {
                            confirming = true
                        }
                    },
                    kind = if (confirming) NzButtonKind.Danger else NzButtonKind.Ghost,
                    glyph = if (confirming) null else NzGlyph.Trash,
                )
            }
        }

        NzSwap(targetState = downloadsPagePhase(state.failure ?: state.listFailure, handle), label = "liste-telecharges") { phase ->
            when (phase) {
                OFFLINE_DOWNLOADS_LOADING -> fr.neezer.mobile.designsystem.Skeleton(
                    kind = fr.neezer.mobile.designsystem.NzSkeletonKind.List,
                    count = 6,
                )

                OFFLINE_DOWNLOADS_FAILED -> LoadFailed(
                    cause = (state.failure ?: state.listFailure).orEmpty(),
                    onRetry = model::openDownloads,
                    title = "Liste indisponible",
                )

                OFFLINE_DOWNLOADS_EMPTY -> EmptyState(
                    // No help sentence (rule 5): the title says it, the glyph is the
                    // button the person will look for on a page.
                    title = "Aucun titre téléchargé",
                    glyph = NzGlyph.Download,
                )

                else -> {
                    val loaded = handle ?: return@NzSwap
                    DownloadsList(model, state, loaded)
                }
            }
        }
    }
}

/** `AccessSettings.svelte#removeGroup`'s window, the app's one for a second tap. */
private const val WIPE_CONFIRM_MS = 4_000L

internal const val OFFLINE_DOWNLOADS_FAILED = "echec"
internal const val OFFLINE_DOWNLOADS_EMPTY = "vide"
internal const val OFFLINE_DOWNLOADS_LOADING = "chargement"
internal const val OFFLINE_DOWNLOADS_LIST = "liste"

internal fun downloadsPagePhase(failure: String?, handle: uniffi.nz_ffi.ListHandle?): String = when {
    failure != null && handle == null -> OFFLINE_DOWNLOADS_FAILED
    // No handle and no failure: the page is not opened YET (never « Aucun titre »).
    handle == null -> OFFLINE_DOWNLOADS_LOADING
    handle.len().toInt() == 0 -> OFFLINE_DOWNLOADS_EMPTY
    else -> OFFLINE_DOWNLOADS_LIST
}

@Composable
private fun DownloadsList(model: DownloadsModel, state: DownloadsModel.State, handle: uniffi.nz_ffi.ListHandle) {
    val window = rememberListWindow(handle)
    val listState = rememberLazyListState()
    NzPrimeWindow(window, listState, rows = VisibleRows)
    val facts = state.facts

    LaunchedEffect(window, model) {
        snapshotFlow { listState.firstVisibleItemIndex to listState.isScrollInProgress }
            .collect { (first, scrolling) ->
                window.onVisible(first, first + VisibleRows, scrolling)
                val keys = (first until (first + VisibleRows)).mapNotNull { index ->
                    window.rowAt(index)?.key
                }
                model.loadFacts(keys)
            }
    }

    val specs = Sillon.motion.itemSpecs()
    LazyColumn(state = listState, modifier = Modifier.fillMaxWidth()) {
        // The title's identity, never the index: a « Retirer » then closes its row
        // and the rows below MOVE up (`animateItem`), instead of every row under it
        // being redrawn with its neighbour's title.
        items(window.len, key = { index -> window.rowAt(index)?.key ?: "pending-$index" }) { index ->
            val row = window.rowAt(index)
            if (row == null) {
                SkeletonRow()
            } else {
                DownloadRowView(
                    row = row,
                    fact = facts[row.key],
                    onRemove = { model.removeDownload(row.key) },
                    modifier = Modifier.animateItem(specs.fadeIn, specs.placement, specs.fadeOut),
                )
            }
        }
    }
}

/** Rows a phone shows at once: the window's page hint, never the whole list. */
private const val VisibleRows = 12

@Composable
private fun SkeletonRow() {
    Box(
        Modifier
            .fillMaxWidth()
            .height(56.dp)
            .padding(vertical = NzSpacing.xs),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(48.dp)
                .clip(RoundedCornerShape(NzRadius.cover))
                .background(Sillon.colors.s1),
        )
    }
}

@Composable
private fun DownloadRowView(
    row: uniffi.nz_ffi.TrackRow,
    fact: DownloadEntry?,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = Sillon.colors
    // The quality and the size are asked for the rows on screen and land a beat
    // after the row: they fade in, never pop (rule 5).
    val factAlpha by animateFloatAsState(
        targetValue = if (fact != null) 1f else 0f,
        animationSpec = Sillon.motion.fast(),
        label = "download-facts",
    )
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(56.dp)
            .semantics {
                contentDescription = buildString {
                    append(row.title)
                    if (row.artists.isNotEmpty()) append(", ${row.artists}")
                    val quality = fact?.quality
                    if (!quality.isNullOrEmpty()) append(", ${DownloadsModel.qualityLabel(quality)}")
                    val bytes = (fact?.bytes ?: 0uL).toLong()
                    if (bytes > 0) append(", ${DownloadsModel.bytesLabel(bytes)}")
                }
            },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CoverImage(url = row.cover, sizeDp = 40.dp, seed = row.key)
        Spacer(Modifier.width(NzSpacing.m))
        Column(Modifier.weight(1f)) {
            Text(
                text = row.title,
                style = Sillon.type.label,
                color = colors.tx,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = row.artists,
                style = Sillon.type.bodySmall,
                color = colors.dim,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        fact?.quality?.takeIf { it.isNotEmpty() }?.let { quality ->
            Box(Modifier.alpha(factAlpha)) { QualityBadge(DownloadsModel.qualityLabel(quality)) }
            Spacer(Modifier.width(NzSpacing.s))
        }
        val factBytes = (fact?.bytes ?: 0uL).toLong()
        if (factBytes > 0) {
            Text(
                text = DownloadsModel.bytesLabel(factBytes),
                style = Sillon.type.mono,
                color = colors.dim,
                modifier = Modifier.alpha(factAlpha),
            )
            Spacer(Modifier.width(NzSpacing.s))
        }
        NzIconButton(
            glyph = NzGlyph.Trash,
            contentDescription = "Retirer « ${row.title} »",
            onClick = onRemove,
        )
    }
}

/** « titre » / « titres », the SPA's `titre{n > 1 ? "s" : ""}`. */
internal fun titles(count: Int): String = if (count > 1) "titres" else "titre"
