package fr.neezer.mobile.feature.home

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import fr.neezer.mobile.bridge.NzBridge
import fr.neezer.mobile.bridge.NzNavigator
import fr.neezer.mobile.designsystem.EmptyState
import fr.neezer.mobile.designsystem.NzBackHandler
import fr.neezer.mobile.feature.trackactions.EntityActions
import fr.neezer.mobile.feature.trackactions.EntityTarget
import fr.neezer.mobile.feature.trackactions.TrackActions
import uniffi.nz_ffi.AppLink
import uniffi.nz_ffi.Screens

/**
 * Accueil — lot MB5 (docs/agents/mobile.md, feature inventory).
 *
 * The screen itself is [HomeScreen], a pure function of the model's state; this
 * entry only wires it to the app: the core's screens, the player behind
 * [PlayerPort], and the shell's routes. Every door a person can take is here, so
 * nothing on the screen reaches for a `NavController` of its own:
 *
 * - the Récap card and a new release open their routes through [NzNavigator]'s
 *   `AppLink`s (the one way a tap and a deep link land on the same screen);
 * - a row's ⋯ opens **MB10's** one context menu;
 * - « Reprendre » opens the player, « Explorer » opens the search.
 */
@Composable
fun HomeEntry(
    nav: NzNavigator,
    visible: Boolean = true,
    modifier: Modifier = Modifier,
    /**
     * Changes when the player starts another title (the shell passes the
     * playing key and state): « Écoutés récemment » is re-read from the device
     * then, so the row follows what plays without asking the server.
     */
    heard: Any? = null,
) {
    val core = NzBridge.core
    val screens: Screens? = remember(core) { core?.screens() }
    val service = remember(screens) { screens?.let(::NzHomeService) }
    val port: PlayerPort = remember { AppPlayer.api()?.let(::NzPlayerPort) ?: NoPlayer }
    val scope = rememberCoroutineScope()
    val model = remember(service, port, scope) { service?.let { HomeModel(it, port, scope) } }

    if (model == null) {
        Column(modifier.fillMaxSize()) {
            EmptyState(
                title = "Le noyau de l'application n'est pas disponible",
                body = NzBridge.failure ?: "Redémarre l'application.",
            )
        }
        return
    }

    // SB2 : la page reste composée quand la personne change d'onglet, donc le
    // chargement est piloté par la visibilité (`LoadWhenShown`), pas par la
    // composition.
    //
    // Each time it is shown again, the web's `onMount → loadAll`: the four
    // sections are read again (`revisit`), the session's memos cost nothing.
    val shownOnce = remember(model) { java.util.concurrent.atomic.AtomicBoolean(false) }
    LaunchedEffect(model, visible) {
        if (!visible) return@LaunchedEffect
        if (shownOnce.getAndSet(true)) model.revisit() else model.load()
    }

    val state by model.state.collectAsState()
    // The player's steering moved the Flow (energy, genres, discovery): the
    // home card re-reads the device's state.
    val flowChange by HomeModel.flowChanges.collectAsState()
    LaunchedEffect(model, flowChange) { model.syncFlow(flowChange) }

    // « Écoutés récemment »: re-read on each return to the page and on each
    // title started while it is shown — a disk read, never a request.
    LaunchedEffect(model, visible, heard) {
        if (visible) model.refreshRecent()
    }
    // Back on the home after Réglages moved the discovery level.
    val shelfStamp = fr.neezer.mobile.bridge.rememberShelfStamp(visible)
    val discoverySeen = androidx.compose.runtime.remember(model) {
        java.util.concurrent.atomic.AtomicLong(fr.neezer.mobile.bridge.NzLibrary.version(fr.neezer.mobile.bridge.NzShelf.Discovery))
    }
    LaunchedEffect(model, visible, shelfStamp) {
        val now = fr.neezer.mobile.bridge.NzLibrary.version(fr.neezer.mobile.bridge.NzShelf.Discovery)
        if (visible && discoverySeen.getAndSet(now) != now) model.refreshDiscovery()
    }

    // TTFD (docs/agents/mobile.md, *Measures*): `reportFullyDrawn()` marks the
    // launch only once the FIRST screen has what it draws — the home's data, not
    // a skeleton. It is the Home's fact, not the Activity's: the shell composes
    // in `onCreate`, and reporting there would time the skeleton's first frame
    // (the defect MQ2 measured as "TTFD: not measured"). One report per Activity:
    // a retry that re-enters Ready must not move the mark.
    val activity = LocalContext.current.findActivity()
    val reported = remember(activity) { java.util.concurrent.atomic.AtomicBoolean(false) }
    val painted = state.data != null
    LaunchedEffect(activity, painted) {
        if (activity == null || !painted) return@LaunchedEffect
        if (!reported.compareAndSet(false, true)) return@LaunchedEffect
        // The next frame is the one that DRAWS the data's composition.
        withFrameNanos { }
        activity.reportFullyDrawn()
    }

    // The system's back folds « Découverte » before it leaves the page (the
    // Flow's picker is a sheet: its own back).
    NzBackHandler(enabled = state.tuneOpen) { model.tune(false) }

    val scroll = rememberScrollState()
    // « Accueil » tapped again: back to the greeting (`lib/retap.js` on the web).
    fr.neezer.mobile.designsystem.NzScrollTopOnReselect(fr.neezer.mobile.designsystem.NzTabReselect.HOME, scroll)
    Column(modifier.fillMaxSize().verticalScroll(scroll)) {
        HomeScreen(
            state = state,
            place = ResumePlace(live = visible, turn = heard, read = port::position),
            actions = HomeActions(
                launchFlow = model::launchFlow,
                tune = model::tune,
                notch = model::chooseNotch,
                discovery = model::chooseDiscovery,
                pickStyle = model::pickStyle,
                clearStyles = model::clearStyles,
                playRelease = model::playRelease,
                playAllNew = model::playAllNew,
                releaseMenu = { release ->
                    EntityActions.open(
                        EntityTarget(
                            kind = "album",
                            id = release.key,
                            title = release.title,
                            cover = release.cover,
                            deezerId = release.key,
                            artist = release.artist.ifEmpty { null },
                        ),
                        nav,
                    )
                },
                openReleases = { nav.go(AppLink.Releases) },
                openArtist = { id -> nav.go(AppLink.Artist(id)) },
                openArtists = { nav.openLibrary("artists") },
                playReco = model::playReco,
                queueReco = model::queueNext,
                more = { row -> TrackActions.open(row, nav) },
                addTo = { row -> TrackActions.openPicker(row, nav) },
                moreSuggestions = model::refreshReco,
                playMood = model::playMood,
                openAlbum = { id -> nav.go(AppLink.Album(id)) },
                albumMenu = { album ->
                    EntityActions.open(
                        EntityTarget(kind = "album", id = album.id, title = album.title, cover = album.cover, artist = album.artist),
                        nav,
                    )
                },
                openRecap = { year -> nav.go(AppLink.Recap(year.toUInt())) },
                openPlayer = { nav.openPlayer() },
                openSearch = { nav.go(AppLink.Search(q = null)) },
                retry = model::retry,
                flowPanel = model::flowPanel,
                moreLikeThis = { model.pressFlow(uniffi.nz_ffi.FlowPress.MORE) },
                lessLikeThis = { model.pressFlow(uniffi.nz_ffi.FlowPress.LESS) },
                nudge = model::nudge,
                resetFlow = model::resetFlow,
            ),
        )
    }
}

/**
 * The hosting Activity, through any `ContextWrapper` a preview or a test host
 * puts in front of it (`LocalContext` is not guaranteed to be one in a Compose
 * host). `null` in a host with no Activity: reporting is a diagnostic, never a
 * condition of drawing.
 */
private fun Context.findActivity(): Activity? {
    var context: Context? = this
    while (context is ContextWrapper) {
        if (context is Activity) return context
        context = context.baseContext
    }
    return context as? Activity
}
