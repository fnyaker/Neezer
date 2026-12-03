package fr.neezer.mobile.feature.nowplaying

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import fr.neezer.mobile.bridge.NzNavigator
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzIconButton
import fr.neezer.mobile.designsystem.NzMinTouchTarget
import fr.neezer.mobile.designsystem.NzSheet
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.designsystem.QueueEditorActions
import fr.neezer.mobile.designsystem.QueueEditorList
import fr.neezer.mobile.feature.trackactions.TrackActions
import fr.neezer.mobile.feature.trackactions.TrackActionsContext

/** The queue sheet: the shared editor ([QueueEditorList]) under its title. */
@Composable
fun QueueSheet(
    model: NowPlayingModel,
    nav: NzNavigator,
    lyrics: LyricsModel?,
    onClose: () -> Unit,
) {
    val state by model.state.collectAsState()
    val colors = Sillon.colors
    NzSheet(visible = true, onDismiss = onClose) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = NzMinTouchTarget),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "File d'attente",
                style = Sillon.type.titleSmall,
                color = colors.tx,
                modifier = Modifier.weight(1f),
            )
            // `QueuePanel.svelte`: a ⌄ that lowers the panel, not a ×.
            NzIconButton(
                glyph = NzGlyph.ChevronDown,
                contentDescription = "Fermer la file d'attente",
                onClick = onClose,
            )
        }
        // The web's panel takes the screen's height: 4 000 titles want room,
        // not a 520 dp window.
        QueueEditor(state = state, model = model, nav = nav, modifier = Modifier.fillMaxHeight(0.86f))
    }
}

/** The list itself: shared by the phone's sheet and the wide layout's column. */
@Composable
internal fun QueueEditor(
    state: NowPlayingModel.State,
    model: NowPlayingModel,
    nav: NzNavigator,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    QueueEditorList(
        source = state.queue,
        version = state.queueVersion,
        index = state.index,
        len = state.len,
        actions = QueueEditorActions(
            pick = { index, key -> model.jump(index, key) },
            remove = model::remove,
            move = model::move,
            clear = model::clearUpcoming,
            // `QueueList.svelte`'s `.qadd`: the picker at once, one tap.
            add = { _, row -> TrackActions.openPicker(row, nav) },
            // `.qsave`: the whole queue, in order, as a new playlist.
            saveAll = {
                scope.launch {
                    val rows = model.queueRows()
                    val subject = rows.getOrNull(state.index) ?: rows.firstOrNull()
                    TrackActions.openQueueSave(subject, rows.map { it.key }, nav)
                }
            },
            more = { index, row ->
                TrackActions.open(
                    row = row,
                    nav = nav,
                    context = TrackActionsContext(
                        surface = "queue",
                        index = index,
                        currentIndex = state.index,
                    ),
                )
            },
        ),
        modifier = modifier,
    )
}
