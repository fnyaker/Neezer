package fr.neezer.mobile.feature.offline

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import fr.neezer.mobile.bridge.DevicePrompts
import fr.neezer.mobile.designsystem.NzButton
import fr.neezer.mobile.designsystem.NzButtonKind
import fr.neezer.mobile.designsystem.NzChip
import fr.neezer.mobile.designsystem.NzSheetWindow
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzGlyphSwap
import fr.neezer.mobile.designsystem.NzMinTouchTarget
import fr.neezer.mobile.designsystem.NzToasts
import fr.neezer.mobile.designsystem.nzCount
import fr.neezer.mobile.designsystem.nzDangerInk
import uniffi.nz_ffi.RunningDownload
import uniffi.nz_ffi.SetProgress

/**
 * The download action every list and every entity page shows (lot MB15):
 * « Télécharger » for a whole playlist, album or show, and the queue's own state
 * afterwards.
 *
 * `lib/offline.js` + the SPA's `DownloadButton` PORTED, in five states — the
 * person always knows where their tap landed (rule 2):
 *
 * | state | the button says | a tap does |
 * |---|---|---|
 * | nothing queued | « Télécharger » | queues the set (optimistic) |
 * | queued or running | « 12 / 200 » | opens the sheet: « Annuler le téléchargement » |
 * | every title here | « Téléchargé » | opens the sheet: « Retélécharger en… », « Retirer » |
 * | some titles failed | « Réessayer » | opens the same sheet, « Réessayer » first |
 * | the core said no | « Télécharger » | tries again |
 *
 * A failure's CAUSE is never hidden in a disabled button: it is toasted when it
 * happens (`OfflineListener::on_failure`) and listed in Réglages →
 * Téléchargements, one French sentence per title.
 *
 * `context` is `kind:id` (`playlist:42`, `album:7`, `show:3`, `track:3135556`).
 */
@Composable
fun DownloadButton(
    context: String,
    modifier: Modifier = Modifier,
    label: String = "Télécharger",
    /** The row's own labels, for a single title (`track:`): the phone has no
     *  route that turns a track id back into a row. */
    title: String = "",
    artist: String = "",
    quality: String = "",
    /** The disc of a list's one action line ([NzActionLine]): a glyph, then a
     *  ring that fills around « 6/15 », then the tick. [label] is its name. */
    compact: Boolean = false,
) {
    val model = remember { OfflineHost.model() }
    val state by model.state.collectAsState()
    LaunchedEffect(model) { model.start() }

    // La demande de notifications, au premier tap qui télécharge (M13) : la
    // déclaration du manifeste ne servait à rien tant que personne ne la
    // demandait, et la progression restait muette hors de l'application.
    // `asked` est une mémoire de COMPOSITION : une rotation ne repose pas la
    // question, et le `SharedPreferences` de `DevicePrompts` retient la réponse
    // pour les visites suivantes.
    val ctx = LocalContext.current
    val asked = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    val notifLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        DevicePrompts.noteNotificationsAnswered(ctx)
        if (!granted) NzToasts.show(DevicePrompts.NOTIFICATIONS_LOST)
    }

    val set = state.set(context)
    val pending = state.isPending(context)
    val running = pending || (set != null && set.running)
    val failed = set?.failed?.toInt() ?: 0
    val done = set?.done?.toInt() ?: 0
    val total = set?.total?.toInt() ?: 0
    // One title has no « 0 / 1 » worth reading: while its own bytes arrive the
    // button counts THEM (audit 2026-12-04, defect 3), a set keeps its titles.
    val bytes = state.runningFor(context)?.takeIf { total <= 1 && it.bytes > 0uL }
    val progress = bytes?.let(::bytesText)

    // The set's own actions (2026-12-16: « il faut un bouton pour annuler /
    // retirer une playlist des téléchargements », and re-download in another
    // quality). A sheet, not a direct tap: both actions delete files.
    var sheet by remember { mutableStateOf(false) }
    if (set != null) {
        DownloadSetSheet(
            visible = sheet,
            set = set,
            running = running,
            onDismiss = { sheet = false },
            onRetry = {
                sheet = false
                model.retry(set.context)
            },
            onRemove = {
                sheet = false
                model.removeSet(set.context)
            },
            onRequalify = { rung ->
                sheet = false
                model.requalify(set.context, rung)
            },
        )
    }

    val queue = {
        // La première fois seulement, et jamais bloquant : le
        // téléchargement part quelle que soit la réponse.
        if (!asked.getAndSet(true) && DevicePrompts.shouldAskNotifications(ctx)) {
            notifLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
        model.add(context, quality, title, artist)
    }

    if (compact) {
        val phase = when {
            running -> DiscPhase.Busy
            set != null && failed > 0 -> DiscPhase.Failed
            set != null && total > 0 && done >= total -> DiscPhase.Done
            else -> DiscPhase.Idle
        }
        DownloadDisc(
            phase = phase,
            share = if (total > 0) done.toFloat() / total else 0f,
            count = progress ?: if (total > 0) shortCount(done, total) else "",
            name = when (phase) {
                DiscPhase.Busy -> when {
                    progress != null -> "Téléchargement en cours, $progress"
                    total > 0 -> "Téléchargement en cours, ${nzCount(done, "titre")} sur $total"
                    else -> "Téléchargement en file"
                }
                DiscPhase.Failed -> "Téléchargement incomplet : ${set?.let(::causeOf)}. Options du téléchargement"
                DiscPhase.Done -> "Téléchargé : ${set?.title.orEmpty().ifEmpty { context }} est sur cet appareil. Options du téléchargement"
                DiscPhase.Idle -> label
            },
            enabled = phase != DiscPhase.Busy || set != null,
            onClick = {
                when (phase) {
                    DiscPhase.Idle -> queue()
                    else -> sheet = true
                }
            },
            modifier = modifier,
        )
        return
    }

    when {
        running -> NzButton(
            text = progress ?: if (total > 0) "$done / $total" else "En file",
            onClick = { if (set != null) sheet = true },
            modifier = modifier.semantics {
                contentDescription = when {
                    progress != null -> "Téléchargement en cours, $progress"
                    total > 0 -> "Téléchargement en cours, ${nzCount(done, "titre")} sur $total"
                    else -> "Téléchargement en file"
                }
            },
            kind = NzButtonKind.Ghost,
            glyph = NzGlyph.Download,
            enabled = set != null,
        )

        set != null && failed > 0 -> NzButton(
            text = "Réessayer",
            onClick = { sheet = true },
            modifier = modifier.semantics {
                contentDescription = "Réessayer le téléchargement : ${causeOf(set)}. Options du téléchargement"
            },
            kind = NzButtonKind.Secondary,
            glyph = NzGlyph.Refresh,
        )

        set != null && total > 0 && done >= total -> NzButton(
            text = "Téléchargé",
            onClick = { sheet = true },
            modifier = modifier.semantics {
                contentDescription = "Téléchargé : ${set.title.ifEmpty { context }} est sur cet appareil. Options du téléchargement"
            },
            kind = NzButtonKind.Ghost,
            glyph = NzGlyph.Downloaded,
        )

        else -> NzButton(
            text = label,
            onClick = queue,
            modifier = modifier,
            kind = NzButtonKind.Secondary,
            glyph = NzGlyph.Download,
        )
    }
}

/** What the disc shows. */
internal enum class DiscPhase { Idle, Busy, Failed, Done }

/** « 6/15 », then « 42 % » past 99 titles (`lib/setdownload.js#shortCount`). */
internal fun shortCount(done: Int, total: Int): String =
    if (total < 100) "$done/$total" else "${100L * done / total} %"

/**
 * The 44 dp disc in its 48 dp target. One box for the four phases, so nothing
 * beside it moves: the glyph swaps, the ring turns with the count. The count
 * keeps the ring's size at every text size (the name says it in full).
 */
@Composable
internal fun DownloadDisc(
    phase: DiscPhase,
    share: Float,
    count: String,
    name: String,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = Sillon.colors
    val busy = phase == DiscPhase.Busy
    val turned = animateFloatAsState(
        targetValue = if (busy) share.coerceIn(0f, 1f) else 0f,
        animationSpec = Sillon.motion.displace(),
        label = "download-ring",
    )
    Box(
        modifier = modifier
            .size(NzMinTouchTarget)
            .clip(CircleShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = name },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(44.dp)
                .clip(CircleShape)
                .background(colors.s1)
                .border(1.dp, colors.ln, CircleShape)
                .drawBehind {
                    if (!busy) return@drawBehind
                    val pen = 2.5.dp.toPx()
                    drawArc(
                        color = colors.acMark,
                        startAngle = -90f,
                        sweepAngle = 360f * turned.value,
                        useCenter = false,
                        topLeft = Offset(pen / 2, pen / 2),
                        size = Size(size.width - pen, size.height - pen),
                        style = Stroke(width = pen, cap = StrokeCap.Round),
                    )
                },
            contentAlignment = Alignment.Center,
        ) {
            if (busy && count.isNotEmpty()) {
                val fixed = with(LocalDensity.current) { 10.dp.toSp() }
                Text(
                    text = count,
                    style = Sillon.type.mono.copy(fontSize = fixed, lineHeight = fixed, letterSpacing = 0.sp),
                    color = colors.tx,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier.clearAndSetSemantics {},
                )
            } else {
                NzGlyphSwap(
                    glyph = when (phase) {
                        DiscPhase.Failed -> NzGlyph.Refresh
                        DiscPhase.Done -> NzGlyph.Downloaded
                        else -> NzGlyph.Download
                    },
                    contentDescription = null,
                    size = 18.dp,
                    tint = when (phase) {
                        DiscPhase.Failed -> nzDangerInk()
                        DiscPhase.Done -> colors.acText
                        else -> colors.tx
                    },
                )
            }
        }
    }
}

/**
 * A set's download actions: while it runs, « Annuler le téléchargement »;
 * once it is here, « Retélécharger en » one of the rungs, and « Retirer des
 * téléchargements ». A title that failed (one of a long list of favourites
 * always is gone from its source) adds « Réessayer » and hides none of them. Removing takes the set's files back (`remove_set`); a
 * re-download keeps every title playable from its older copy until the new
 * file lands.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DownloadSetSheet(
    visible: Boolean,
    set: SetProgress,
    running: Boolean,
    onDismiss: () -> Unit,
    onRetry: () -> Unit,
    onRemove: () -> Unit,
    onRequalify: (String) -> Unit,
) {
    NzSheetWindow(visible = visible, onDismiss = onDismiss) {
        Text(
            text = set.title.ifEmpty { "Téléchargement" },
            style = Sillon.type.titleSmall,
            color = Sillon.colors.tx,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (!running && set.failed > 0u) {
            NzButton(
                text = "Réessayer · " + nzCount(set.failed.toInt(), "titre"),
                onClick = onRetry,
                modifier = Modifier.fillMaxWidth(),
                kind = NzButtonKind.Secondary,
                glyph = NzGlyph.Refresh,
            )
        }
        if (!running) {
            Text("Retélécharger en", style = Sillon.type.label, color = Sillon.colors.dim)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
                verticalArrangement = Arrangement.spacedBy(NzSpacing.xs),
            ) {
                DownloadsModel.QUALITIES.forEach { (rung, _) ->
                    NzChip(
                        text = DownloadsModel.qualityLabel(rung),
                        onClick = { onRequalify(rung) },
                        onSheet = true,
                    )
                }
            }
        }
        NzButton(
            text = if (running) "Annuler le téléchargement" else "Retirer des téléchargements",
            onClick = onRemove,
            modifier = Modifier.fillMaxWidth(),
            kind = NzButtonKind.Danger,
            glyph = if (running) NzGlyph.Close else NzGlyph.Trash,
        )
    }
}

/** « 42 % » when the server announced a length, else what already arrived. */
internal fun bytesText(running: RunningDownload): String = when {
    running.total > 0uL -> "${(running.bytes.toDouble() * 100 / running.total.toDouble()).toInt().coerceIn(0, 99)} %"
    else -> DownloadsModel.bytesLabel(running.bytes.toLong())
}

/** The first cause, for a TalkBack label: the button shows one line, the cause
 *  is what a person needs to hear. */
private fun causeOf(set: SetProgress): String =
    set.failures.firstOrNull()?.substringAfter(" — ") ?: "une erreur est survenue"
