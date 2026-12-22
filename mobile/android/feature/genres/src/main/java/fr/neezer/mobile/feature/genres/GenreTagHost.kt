package fr.neezer.mobile.feature.genres

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import fr.neezer.mobile.bridge.NzWrites
import fr.neezer.mobile.designsystem.NzToasts
import uniffi.nz_ffi.TrackRow
import java.util.concurrent.atomic.AtomicBoolean

/**
 * « Étiqueter le genre… » from wherever the track is (`trackmenu.js` →
 * `GenreTagSheet.svelte`): the studio's tag sheet over the current screen, with
 * its own model. Two requests to open it (the vocabulary, this track's tag and
 * ranking), one write to label, and the sheet closes on that write.
 *
 * The shell installs it as `TrackActions.genreSheet`: `:feature:trackactions`
 * cannot depend on this module.
 */
@Composable
fun GenreTagHost(
    track: TrackRow,
    onDismiss: () -> Unit,
    service: GenresService? = remember { AppGenres.service() },
) {
    val dismiss by rememberUpdatedState(onDismiss)
    if (service == null) {
        LaunchedEffect(Unit) {
            NzToasts.show(GenresCopy.CORE_MISSING)
            dismiss()
        }
        return
    }
    val scope = rememberCoroutineScope()
    val here = remember { AtomicBoolean(true) }
    // The write outlives the sheet; its end must not close the next one.
    DisposableEffect(Unit) { onDispose { here.set(false) } }
    val model = remember(service) {
        GenresModel(service, scope, onSheetDone = { if (here.get()) dismiss() }, writes = NzWrites.scope)
    }
    LaunchedEffect(model, track.id) { model.openSheet(track.id, track.title, track.cover) }
    val sheet = model.state.sheet as? GenresModel.Sheet.Tag ?: return
    GenreTagSheetPage(model = model, state = model.state, sheet = sheet)
}

/**
 * « Donner un genre à l'album / la playlist / l'artiste » (`GenreBulkSheet.svelte`),
 * over the page it was asked from: the genre first, then the review, then one
 * write. [tracks] are the page's ids (an album, a playlist); an artist passes
 * [artist] instead — the two keys the server reads.
 */
@Composable
fun GenreBulkHost(
    scopeLabel: String,
    title: String,
    cover: String?,
    tracks: List<String>,
    artist: String?,
    onDismiss: () -> Unit,
    service: GenresService? = remember { AppGenres.service() },
) {
    val dismiss by rememberUpdatedState(onDismiss)
    if (service == null) {
        LaunchedEffect(Unit) {
            NzToasts.show(GenresCopy.CORE_MISSING)
            dismiss()
        }
        return
    }
    val scope = rememberCoroutineScope()
    val here = remember { AtomicBoolean(true) }
    // The write outlives the sheet; its end must not close the next one.
    DisposableEffect(Unit) { onDispose { here.set(false) } }
    val model = remember(service) {
        GenresModel(service, scope, onSheetDone = { if (here.get()) dismiss() }, writes = NzWrites.scope)
    }
    LaunchedEffect(model) { model.openBulkPick(scopeLabel, title, cover, tracks, artist) }
    val sheet = model.state.sheet as? GenresModel.Sheet.Bulk ?: return
    GenreBulkSheetPage(model = model, state = model.state, sheet = sheet)
}
