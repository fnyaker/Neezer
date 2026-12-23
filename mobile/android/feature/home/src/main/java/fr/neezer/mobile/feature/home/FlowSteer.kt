package fr.neezer.mobile.feature.home

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import fr.neezer.mobile.bridge.NzBridge

/**
 * The Flow's steering IN THE PLAYER — `MobileNowPlaying.svelte`'s `flow-steer`
 * (`{#if CAN_KEEP && $flowLive}<FlowControls />`): « Genres & diversité »,
 * « Moins comme ça » (skips and proposes fewer like it), « Plus comme ça », and
 * the energy one notch calmer or livelier — under the transport, where the
 * person listening is. The native app only had them on the home card, so a
 * Flow could not be steered from the screen it plays on (reported 2026-12-01:
 * « pour le flow il manque une tonne de fonctions »).
 *
 * The same [FlowControls] and the same [HomeModel] rules as the home card; its
 * model reads only the device's Flow state ([HomeModel.loadFlow]: no home
 * request), and the genres are asked for when the picker opens.
 *
 * Whether the row shows, and whether the next title is still being chosen, are
 * the PLAYER's to say ([waiting], and the caller composes this only while the
 * queue's context is the Flow): the model's own `live`/`waiting` are read from
 * the queue saved on disk, once, when the row first composes — a Flow started
 * a moment before the player opened was not saved yet, and the row stayed
 * hidden for the whole session (reported 2026-12-03: « il manque des contrôles
 * au flow dans l'app native »).
 *
 * @param waiting the playing title is the queue's last: the next is being chosen.
 * @param service the seam a JVM test uses; the app passes nothing.
 */
@Composable
fun FlowSteer(
    modifier: Modifier = Modifier,
    waiting: Boolean = false,
    service: HomeService? = remember { NzBridge.core?.screens()?.let(::NzHomeService) },
    player: PlayerPort = remember { AppPlayer.api()?.let(::NzPlayerPort) ?: NoPlayer },
) {
    val scope = rememberCoroutineScope()
    val model = remember(service, player, scope) { service?.let { HomeModel(it, player, scope) } } ?: return
    LaunchedEffect(model) { model.loadFlow() }
    val state by model.state.collectAsState()
    // The home card moved the Flow: this row re-reads.
    val flowChange by HomeModel.flowChanges.collectAsState()
    LaunchedEffect(model, flowChange) { model.syncFlow(flowChange) }
    // Réglages › Découverte moved the level: the picker reads it again.
    val libraryChange by fr.neezer.mobile.bridge.NzLibrary.total.collectAsState()
    val discoverySeen = androidx.compose.runtime.remember(model) {
        java.util.concurrent.atomic.AtomicLong(fr.neezer.mobile.bridge.NzLibrary.version(fr.neezer.mobile.bridge.NzShelf.Discovery))
    }
    LaunchedEffect(model, libraryChange) {
        val now = fr.neezer.mobile.bridge.NzLibrary.version(fr.neezer.mobile.bridge.NzShelf.Discovery)
        if (discoverySeen.getAndSet(now) != now) model.syncFlow(HomeModel.FlowChange(Long.MAX_VALUE, null))
    }
    Box(modifier) {
        FlowControls(
            state = state.copy(flow = state.flow?.copy(live = true, waiting = waiting)),
            actions = HomeActions(
                pickStyle = model::pickStyle,
                clearStyles = model::clearStyles,
                launchFlow = { model.launchFlow(again = true) },
                flowPanel = model::flowPanel,
                moreLikeThis = { model.pressFlow(uniffi.nz_ffi.FlowPress.MORE) },
                lessLikeThis = { model.pressFlow(uniffi.nz_ffi.FlowPress.LESS) },
                nudge = model::nudge,
                resetFlow = model::resetFlow,
                discovery = model::chooseDiscovery,
            ),
        )
    }
}
