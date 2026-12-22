package fr.neezer.mobile.feature.playlist

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import fr.neezer.mobile.bridge.NzBridge
import fr.neezer.mobile.feature.trackactions.SharedLastChoices

/**
 * « Exporter » for a page that keeps no export state of its own (`Album.svelte`,
 * `Show.svelte`): the playlist's flow on another target — the same calls, the
 * same sheet, the process's one ZIP exporter.
 *
 * [open] opens the sheet; [Sheet] draws it, and is composed AFTER the page so
 * it lies over it (a sheet composed first was drawn under the page).
 */
class StandaloneExport internal constructor(
    val open: (ExportTarget) -> Unit,
    private val sheet: @Composable () -> Unit,
) {
    @Composable
    fun Sheet() = sheet()
}

/**
 * The page's [StandaloneExport], or `null` when the core is missing so the page
 * draws no button that would do nothing. The ZIP picker is registered here, not
 * in the sheet: closing the sheet while the picker is open keeps its answer.
 */
@Composable
fun rememberStandaloneExport(): StandaloneExport? {
    val core = NzBridge.core
    val screens = remember(core) { core?.screens() }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sharer = remember(context) { AndroidSharer(context) }
    val service = remember(screens) { screens?.let(::NZPlaylistService) }
    val model = remember(service, sharer, scope) {
        service?.let { ExportModel(it, sharer, scope, choices = SharedLastChoices(context)) }
    }
    // Leaving the page stops following a service job (the SPA's `onDestroy`).
    DisposableEffect(model) { onDispose { model?.flow?.stop() } }
    if (model == null) return null

    val archive = rememberArchiveDownload(service) { model.state.value }
    val actions = remember(model, archive.download, archive.cancel) {
        model.flow.actions().copy(downloadArchive = archive.download, cancelArchive = archive.cancel)
    }
    val job = archive.job
    return StandaloneExport(
        open = { target -> model.open(target) },
        sheet = {
            val export by model.state.collectAsState()
            export?.let { ExportSheet(export = it, actions = actions, archive = job) }
        },
    )
}
