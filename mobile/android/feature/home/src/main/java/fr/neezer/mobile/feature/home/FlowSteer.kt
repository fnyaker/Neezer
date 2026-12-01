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
 * @param service the seam a JVM test uses; the app passes nothing.
 */
@Composable
fun FlowSteer(
    modifier: Modifier = Modifier,
    service: HomeService? = remember { NzBridge.core?.screens()?.let(::NzHomeService) },
    player: PlayerPort = remember { AppPlayer.api()?.let(::NzPlayerPort) ?: NoPlayer },
) {
    val scope = rememberCoroutineScope()
    val model = remember(service, player, scope) { service?.let { HomeModel(it, player, scope) } } ?: return
    LaunchedEffect(model) { model.loadFlow() }
    val state by model.state.collectAsState()
    Box(modifier) {
        FlowControls(
            state = state,
            actions = HomeActions(
                pickStyle = model::pickStyle,
                clearStyles = model::clearStyles,
                launchFlow = model::launchFlow,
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
