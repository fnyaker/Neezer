package fr.neezer.mobile.feature.remote

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import fr.neezer.mobile.bridge.NzLoan
import fr.neezer.mobile.bridge.pollBeat
import fr.neezer.mobile.designsystem.CoverImage
import fr.neezer.mobile.designsystem.NzGlassTier
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzIconButton
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.NzSwap
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.designsystem.nzGlass
import uniffi.nz_ffi.RemoteCommand

/** The account's own device this phone drives (« Appareils »), by its name. */
@Composable
fun rememberDriving(): State<String?> {
    val scope = rememberCoroutineScope()
    val model = remember(scope) { RemoteModel(NzRemoteService, scope) }
    DisposableEffect(model) { onDispose { model.dispose() } }
    LaunchedEffect(model) { model.attachStatus() }
    val state = model.state.collectAsState()
    val driving = remember(model) { derivedStateOf { state.value.status?.driving } }
    LaunchedEffect(driving.value != null) { NzLoan.drive(driving.value != null) }
    return driving
}

/**
 * The mini-player's place while this phone drives another device: what THAT one
 * plays, on whose player, and the door to its controls. This phone's own queue
 * waits, unchanged, behind it.
 */
@Composable
fun DrivingBar(name: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val scope = rememberCoroutineScope()
    val model = remember(scope) { RemoteModel(NzRemoteService, scope) }
    DisposableEffect(model) { onDispose { model.dispose() } }
    LaunchedEffect(model) {
        while (true) {
            model.refreshControl()
            pollBeat(RemoteModel.CONTROL_MS)
        }
    }
    val state by model.state.collectAsState()
    LaunchedEffect(state.control) {
        state.control?.let { now ->
            NzLoan.hear(
                NzLoan.Driven(
                    key = now.track?.key,
                    playing = now.playing,
                    contextKind = now.contextKind,
                    contextId = now.contextId,
                ),
            )
        }
    }
    DrivingBarContent(name = name, now = state.control, onClick = onClick, onSend = model::send, modifier = modifier)
}

@Composable
internal fun DrivingBarContent(
    name: String,
    now: RemoteNowFi?,
    onClick: () -> Unit,
    onSend: (RemoteCommand) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = Sillon.colors
    val shape = RoundedCornerShape(16.dp)
    val track = now?.track
    Box(modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 8.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(NzSpacing.miniPlayer)
                .nzGlass(shape, NzGlassTier.Float)
                .clip(shape)
                .clickable(role = Role.Button, onClick = onClick)
                .semantics { contentDescription = "Piloter $name, ${track?.title ?: "rien en lecture"}" }
                .padding(start = 10.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            CoverImage(url = track?.cover, sizeDp = 44.dp, seed = track?.id)
            NzSwap(targetState = track?.title ?: "Rien en lecture", label = "driven-title", modifier = Modifier.weight(1f)) { title ->
                Column {
                    Text(
                        "$title",
                        style = Sillon.type.label,
                        color = colors.tx,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        "Sur $name",
                        style = Sillon.type.bodySmall,
                        color = colors.acText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            val playing = now?.playing == true
            NzIconButton(
                glyph = if (playing) NzGlyph.Pause else NzGlyph.Play,
                contentDescription = if (playing) "Mettre $name en pause" else "Lire sur $name",
                onClick = { onSend(if (playing) RemoteCommand.Pause else RemoteCommand.Play) },
            )
            NzIconButton(
                glyph = NzGlyph.Next,
                contentDescription = "Titre suivant sur $name",
                onClick = { onSend(RemoteCommand.Next) },
            )
        }
    }
}
