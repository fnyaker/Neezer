package fr.neezer.mobile.feature.remote

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The code of a television, come from OUTSIDE the app: its QR code read by the
 * phone's camera opens the server's page, and « Ouvrir dans l'application » there
 * is `neezer://ecran/<code>`. It waits here for a signed-in person.
 */
object ScreenLink {
    private val _code = MutableStateFlow<String?>(null)
    val code: StateFlow<String?> = _code.asStateFlow()

    fun open(code: String) {
        _code.value = code
    }

    fun taken() {
        _code.value = null
    }
}

/** « Diffuser », opened on the screen a link named ([ready]: somebody is signed in). */
@Composable
fun ScreenLinkHost(ready: Boolean, onDriving: () -> Unit) {
    val code by ScreenLink.code.collectAsState()
    // Nothing of it exists before the first link.
    var used by remember { mutableStateOf(false) }
    if (ready && code != null) used = true
    if (!used) return

    val scope = rememberCoroutineScope()
    val owned = remember(scope) { RemoteModel(NzRemoteService, scope) }
    DisposableEffect(owned) { onDispose { owned.dispose() } }
    LaunchedEffect(owned) { owned.attachStatus() }
    val devices = remember(scope) { DevicesModel(NzRemoteService, scope) }
    DisposableEffect(devices) { onDispose { devices.close() } }
    var listing by remember { mutableStateOf(false) }
    LaunchedEffect(code, ready) {
        val asked = code
        if (asked == null || !ready) return@LaunchedEffect
        ScreenLink.taken()
        devices.castCode(asked)
        listing = true
    }
    DeviceSheets(owned, devices, listing, { listing = it }, onDriving)
}
