package fr.neezer.mobile.feature.genres

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import fr.neezer.mobile.designsystem.NzToasts
import uniffi.nz_ffi.TrackRow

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
    val model = remember(service) { GenresModel(service, scope, onSheetDone = { dismiss() }) }
    LaunchedEffect(model, track.id) { model.openSheet(track.id, track.title, track.cover) }
    val sheet = model.state.sheet as? GenresModel.Sheet.Tag ?: return
    GenreTagSheetPage(model = model, state = model.state, sheet = sheet)
}
