package fr.neezer.mobile.app

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import androidx.navigation.NavDestination
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import fr.neezer.mobile.bridge.NzBridge
import fr.neezer.mobile.bridge.NzNavigator
import fr.neezer.mobile.designsystem.Icon
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.NzSwap
import fr.neezer.mobile.designsystem.NzToastHost
import fr.neezer.mobile.designsystem.NzToasts
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.feature.discovery.RecapEntry
import fr.neezer.mobile.feature.discovery.ReleaseShelfEntry
import fr.neezer.mobile.feature.discovery.ReleasesEntry
import fr.neezer.mobile.feature.entity.AlbumEntry
import fr.neezer.mobile.feature.entity.ArtistEntry
import fr.neezer.mobile.feature.entity.CreditsEntry
import fr.neezer.mobile.feature.entity.TrackCreditsHost
import fr.neezer.mobile.feature.genres.GenreTagHost
import fr.neezer.mobile.feature.genres.GenresEntry
import fr.neezer.mobile.feature.lan.LanEntry
import fr.neezer.mobile.feature.lan.PeerSetsEntry
import fr.neezer.mobile.feature.library.HistoryEntry
import fr.neezer.mobile.feature.nowplaying.MiniPlayer
import fr.neezer.mobile.feature.nowplaying.NowPlayingHost
import fr.neezer.mobile.feature.nowplaying.NowPlayingState
import fr.neezer.mobile.feature.onboarding.InviteEntry
import fr.neezer.mobile.feature.onboarding.OnboardingEntry
import fr.neezer.mobile.feature.party.PartyEntry
import fr.neezer.mobile.feature.playlist.ImportEntry
import fr.neezer.mobile.feature.playlist.PlaylistEntry
import fr.neezer.mobile.feature.playlist.SharedPlaylistEntry
import fr.neezer.mobile.feature.podcasts.ShowEntry
import fr.neezer.mobile.feature.remote.DrivingBar
import fr.neezer.mobile.feature.remote.RemoteClaimEntry
import fr.neezer.mobile.feature.remote.RemoteHostNotice
import fr.neezer.mobile.feature.remote.rememberDriving
import fr.neezer.mobile.feature.settings.SettingsEntry
import fr.neezer.mobile.feature.setup.LoginEntry
import fr.neezer.mobile.feature.setup.SetupEntry
import fr.neezer.mobile.feature.trackactions.TrackActions
import fr.neezer.mobile.feature.trackactions.EntityActionsHost
import fr.neezer.mobile.feature.trackactions.TrackActionsHost
import fr.neezer.mobile.feature.viz.VizEntry
import kotlinx.serialization.Serializable
import uniffi.nz_ffi.TrackRow

/**
 * Every route of the inventory (docs/agents/mobile.md, MB0 "Contract"), written
 * ONCE here: a feature lot fills its entry composable and never edits this file.
 *
 * Type-safe routes (Navigation Compose): the arguments are `@Serializable`
 * properties, so a missing one is a compile error instead of a blank screen.
 */
object Routes {
    @Serializable
    data object Setup

    @Serializable
    data object Login

    @Serializable
    data class Invite(val code: String)

    @Serializable
    data object Onboarding

    @Serializable
    data object Home

    @Serializable
    data class Search(val q: String? = null)

    @Serializable
    data class Artist(val id: String)

    @Serializable
    data class Album(val id: String)

    @Serializable
    data class Credits(val name: String)

    @Serializable
    data class Playlist(val id: String)

    @Serializable
    data class SharedPlaylist(val id: String)

    @Serializable
    data class Import(val url: String? = null)

    @Serializable
    data class Library(val tab: String? = null)

    @Serializable
    data object History

    @Serializable
    data class Show(val id: String)

    @Serializable
    data object Releases

    @Serializable
    data class ReleaseShelf(val kind: String)

    @Serializable
    data class Recap(val year: Int? = null)

    @Serializable
    data object Genres

    @Serializable
    data object Viz

    @Serializable
    data class Settings(val section: String? = null)

    /** Appareils à proximité — the LAN exchange's own screen (LN14 fills it). */
    @Serializable
    data object Lan

    /** Sur vos appareils — the sets the connected peers expose (LN14 fills it). */
    @Serializable
    data object PeerSets

    @Serializable
    data class Party(val id: String)

    @Serializable
    data class RemoteClaim(val token: String)
}

/**
 * The app's shell: one `NavHost`, a phone shell (bottom bar, mini player above
 * it, the full-screen player as a sheet) and a wide shell (rail + reading
 * columns) — the breakpoint is the SPA's own 640 dp.
 */
@Composable
fun NzApp(graph: AppGraph) {
    val nav = rememberNavController()
    graph.attach(nav)

    // La destination de départ est figée à la première composition : elle est
    // décidée avant, à partir de l'appareil seul (aucune requête).
    val startRoute = remember(graph) { graph.startRoute() }

    // The track menu's two doors to sheets of modules it cannot depend on
    // (`:feature:entity` and `:feature:genres` both depend on it): installed
    // once, here, on the shell's first frame — before a person can tap a menu.
    // Without them « Voir les crédits » and « Étiqueter le genre… » were hidden
    // on every device (bughunt, 2026-12-03: no shell ever set them). A shell
    // that goes away takes ITS doors with it, never a newer shell's.
    DisposableEffect(graph) {
        val credits: @Composable (TrackRow, () -> Unit) -> Unit =
            { track, dismiss -> TrackCreditsHost(track = track, onDismiss = dismiss, nav = graph) }
        val genre: @Composable (TrackRow, () -> Unit) -> Unit =
            { track, dismiss -> GenreTagHost(track = track, onDismiss = dismiss) }
        TrackActions.creditsSheet = credits
        TrackActions.genreSheet = genre
        // The player's « À propos » on an episode: the podcasts module's panel.
        val episode: @Composable (String, String?, fr.neezer.mobile.bridge.NzNavigator, () -> Unit) -> Unit =
            { id, channel, navigator, close ->
                fr.neezer.mobile.feature.podcasts.PlayerEpisodePanel(
                    episodeId = id,
                    channelId = channel,
                    nav = navigator,
                    onDismiss = close,
                )
            }
        fr.neezer.mobile.feature.nowplaying.NowPlayingDoors.episodePanel = episode
        onDispose {
            if (TrackActions.creditsSheet === credits) TrackActions.creditsSheet = null
            if (TrackActions.genreSheet === genre) TrackActions.genreSheet = null
            if (fr.neezer.mobile.feature.nowplaying.NowPlayingDoors.episodePanel === episode) {
                fr.neezer.mobile.feature.nowplaying.NowPlayingDoors.episodePanel = null
            }
        }
    }

    val backStackEntry by nav.currentBackStackEntryAsState()
    val destination = backStackEntry?.destination

    // SB2 : une route d'onglet ouverte par la barre arrive SANS argument (la
    // porte ne connaît que la route) ; les arguments déjà lus sont donc retenus,
    // sinon le terme cherché et le sous-onglet de la bibliothèque seraient
    // effacés, `LoadWhenShown` verrait une nouvelle clé et rechargerait au
    // retour. Seule une entrée qui PORTE l'argument l'écrase (un lien profond).
    val tabsOwner = remember { TabsOwner(NzBridge.core?.me()?.id) }
    var searchQuery by remember(tabsOwner.visit) { mutableStateOf<String?>(null) }
    var libraryTab by remember(tabsOwner.visit) { mutableStateOf<String?>(null) }
    LaunchedEffect(backStackEntry) {
        val entry = backStackEntry ?: return@LaunchedEffect
        when {
            entry.destination.hasRoute<Routes.Search>() ->
                entry.toRoute<Routes.Search>().q?.let { searchQuery = it }
            entry.destination.hasRoute<Routes.Library>() ->
                entry.toRoute<Routes.Library>().tab?.let { libraryTab = it }
        }
    }

    // L1 : les quatre racines d'onglet vivent dans UN pager, hissé ici pour que
    // la barre et le routeur lisent le même état — une image, deux lecteurs.
    // `TabPagerSync` est la seule couture entre « la page où le doigt s'est
    // arrêté » et « la route où la personne est ».
    val pager = rememberPagerState(initialPage = 0) { Tab.entries.size }
    val scope = rememberCoroutineScope()
    TabPagerSync(destination, pager) { tab -> nav.openTab(tab) }

    // A link that STARTED the app (a shared `neezer://` view, a post's link) is
    // kept by the graph until the `NavHost` has a graph — `attach` cannot open it,
    // the graph does not exist yet and `getGraph()` throws (the app died on a cold
    // start). This effect runs AFTER that composition and on every route change,
    // so the intent that opened the app and one that arrives during the first
    // frames (`onNewIntent`) take the same door.
    LaunchedEffect(nav) {
        snapshotFlow { nav.currentBackStackEntry != null }
            .filter { it }
            .collect { graph.openPendingLink() }
    }

    // X2: one quiet version check once a tab is on screen, in the shell's scope:
    // leaving that tab must not cancel it.
    val onTab = selectedIndexOf(destination) in Tab.entries.indices
    LaunchedEffect(onTab) {
        if (onTab) scope.launch { UpdateNotice.check { NzBridge.core?.screens()?.updateNotice() } }
    }

    // La session, une fois pour tout le process : le noyau émet sur CHANGEMENT,
    // jamais sur un minuteur. Un 401 devient un toast et la connexion ; une
    // personne qui change (déconnexion) prend la même porte. Avant M2 ces deux
    // événements n'avaient aucun collecteur : un jeton mort laissait l'app
    // afficher des écrans qui échouaient en silence (audit, bloqueur 4).
    LaunchedEffect(graph) {
        NzBridge.sessions.collect { event ->
            when (event) {
                is NzBridge.Session.Ended -> {
                    NzToasts.show("Session expirée, reconnecte-toi")
                    graph.openLogin()
                }
                // M3 : une personne qui change (restauration au lancement, compte
                // invité, changement de personne) n'atterrit pas sur la coquille
                // vide quand le serveur dit que sa préparation reste à faire.
                // `val me =` : `event.me` est un `val` d'un autre module, un smart
                // cast y est refusé par Kotlin.
                is NzBridge.Session.MeChanged -> {
                    val me = event.me
                    val visit = tabsOwner.visit
                    tabsOwner.changed(me?.id)
                    if (tabsOwner.visit != visit) NzToasts.dropActions()
                    if (me == null) graph.openLogin() else graph.openOnboardingIfNeeded(me)
                }
            }
        }
    }

    // Every list's artist line and the lists outside `:feature:trackactions`
    // (Réglages' « Je n'aime pas ») reach their doors through the shell, ONCE:
    // a name opens its artist, a long press on it the artist's menu, a row's
    // long press the one track menu.
    val doors = remember(graph) {
        fr.neezer.mobile.designsystem.NzTrackDoors(
            openArtist = { person -> graph.go(uniffi.nz_ffi.AppLink.Artist(person.id)) },
            artistMenu = { person ->
                fr.neezer.mobile.feature.trackactions.EntityActions.open(
                    fr.neezer.mobile.feature.trackactions.EntityTarget(
                        kind = "artist",
                        id = person.id,
                        title = person.name,
                    ),
                    graph,
                )
            },
            trackMenu = { row -> TrackActions.open(row, graph) },
        )
    }
    androidx.compose.runtime.CompositionLocalProvider(
        fr.neezer.mobile.designsystem.LocalNzTrackDoors provides doors,
    ) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val wide = maxWidth >= 640.dp
            ShellFrame(
                wide = wide,
                chrome = hasChrome(destination, startRoute),
                bottomBar = {
                    Column {
                        // M6 : la barre « Contrôlé par X · Couper » se glisse
                        // au-dessus du mini-lecteur, donc visible sur tous les
                        // écrans de la coquille téléphone (audit, bloqueur 6).
                        RemoteHostNotice()
                        // The bar IS the door to the full-screen player on a
                        // phone (the SPA's `PlayerBar#cardTap`): `MiniPlayer`'s
                        // default `onClick` is a no-op, so mounting it bare left
                        // the player unreachable from the bar (measured by MQ2,
                        // 2026-11-24). `AppGraph.openPlayer()` is the shell's
                        // one navigator, shared with a deep link.
                        //
                        // SB3 : plein écran, la barre est couverte ET le mini-lecteur
                        // cesse de lire la position quatre fois par seconde pour
                        // personne.
                        // « Appareils » : pendant que ce téléphone en pilote un autre,
                        // la carte montre ce que joue CELUI-LÀ.
                        val driving by rememberDriving()
                        NzSwap(targetState = driving ?: "", label = "driven-card") { driven ->
                            if (driven != "") {
                                DrivingBar("$driven", onClick = { graph.go(uniffi.nz_ffi.AppLink.RemoteClaim("")) })
                            } else if (!NowPlayingState.open) {
                                MiniPlayer(onClick = { graph.openPlayer() })
                            }
                        }
                        // Wide, the rail holds the tabs: only the player stays below.
                        if (!wide) {
                            TabBarHost(
                                destination = destination,
                                pager = pager,
                                scope = scope,
                                onOpenTab = { tab -> nav.openTab(tab) },
                                onOpenSettings = { nav.openSettings() },
                            )
                        }
                    }
                },
                rail = {
                    RailItems(
                        selected = selectedIndexOf(destination),
                        onPick = { index ->
                            val tab = tabOfPage(index)
                            if (tab != null) nav.openTab(tab) else nav.openSettings()
                        },
                    )
                },
                backRow = {
                    // La rangée du retour n'existe que si l'écran n'est pas une
                    // racine d'onglet (ni Réglages) ET qu'il y a quelque part où
                    // revenir : sur l'accueil, la flèche n'aurait rien à faire.
                    if (selectedIndexOf(destination) < 0 && nav.previousBackStackEntry != null) {
                        DetailBackRow(centered = wide) { graph.back() }
                    }
                },
                content = {
                    // The phone's notice hangs at the foot of the page, which
                    // ends that much lower (NoticeRoom).
                    val room = remember { NoticeRoom() }
                    val page = if (wide) Modifier else Modifier.noticeRoom(room, destination?.id to pager.currentPage)
                    Box(Modifier.fillMaxSize().then(page)) {
                        TabLayer(
                            shown = selectedIndexOf(destination) in Tab.entries.indices,
                            nav = graph,
                            pager = pager,
                            searchQuery = searchQuery,
                            libraryTab = libraryTab,
                            visit = tabsOwner.visit,
                        )
                        NavGraph(graph, nav, startRoute)
                    }
                    // While the full-screen player is open, the menu and the toasts
                    // are drawn ABOVE it (the overlay below): composed here they sat
                    // UNDER the player, and its « ⋯ », its « + », « Radio lancée » and
                    // every failure toast were invisible (bughunt, 2026-12-01).
                    if (!NowPlayingState.open) TrackActionsHost()
                    if (!NowPlayingState.open) EntityActionsHost()
                    // M2 : la SEULE surface où un toast est dessiné. Il y avait
                    // quarante appels à `NzToasts.show` sur master (réglages, file,
                    // album, party…) et aucune coquille ne montait `NzToastHost` :
                    // chaque phrase partait dans une liste que personne ne
                    // dessinait. Un toast est la moitié d'une règle 3 (un échec dit
                    // pourquoi) : la session expirée est la première à en dépendre
                    // vraiment.
                    if (!NowPlayingState.open) {
                        // Above the notice, as the web's toasts.
                        val above = with(LocalDensity.current) { (if (wide) 0 else room.height).toDp() }
                        NzToastHost(modifier = Modifier.fillMaxSize(), bottomPadding = NzSpacing.m + above)
                    }
                    Box(
                        Modifier.fillMaxSize(),
                        contentAlignment = if (wide) Alignment.TopStart else Alignment.BottomCenter,
                    ) {
                        UpdateNoticeHost(
                            onOpen = { graph.go(uniffi.nz_ffi.AppLink.Settings("help")) },
                            room = if (wide) null else room,
                        )
                    }
                },
                overlay = {
                    NowPlayingHost(nav = graph)
                    // The code of a television scanned by another app, kept until
                    // somebody is signed in.
                    fr.neezer.mobile.feature.remote.ScreenLinkHost(
                        ready = hasChrome(destination, startRoute),
                        onDriving = { graph.go(uniffi.nz_ffi.AppLink.RemoteClaim("")) },
                    )
                    if (NowPlayingState.open) {
                        TrackActionsHost()
                        EntityActionsHost()
                        NzToastHost(
                            modifier = Modifier.fillMaxSize().navigationBarsPadding(),
                            bottomPadding = NzSpacing.m,
                        )
                    }
                },
            )
        }
    }
}

/**
 * Le cadre des deux coquilles, avec les surfaces plein écran AU-DESSUS des barres.
 *
 * [overlay] est composé en DERNIER, hors de la `Scaffold` : le lecteur plein
 * écran (et ses panneaux) couvre donc la barre d'onglets et le mini-lecteur.
 * Monté dans le contenu — ce qu'il faisait — il remplissait la zone entre l'inset
 * haut et la `bottomBar` et laissait celle-ci visible en dessous (bug du
 * propriétaire, 2026-11-26).
 */
/** The shell's ground, for every sheet opened over a page. */
private val shellSheetGround = fr.neezer.mobile.designsystem.NzSheetGroundSpec(onPhoto = false) {
    fr.neezer.mobile.feature.nowplaying.ShellGroundUnderlay()
}

@Composable
internal fun ShellFrame(
    wide: Boolean,
    bottomBar: @Composable () -> Unit,
    rail: @Composable () -> Unit,
    backRow: @Composable () -> Unit,
    content: @Composable () -> Unit,
    overlay: @Composable () -> Unit,
    /** The tabs and the player around the page (`hasChrome`): not on the way in. */
    chrome: Boolean = true,
) {
    // They come with the first page after the sign-in, as a fade: their place is
    // taken on the frame of the page's own change, so nothing moves twice.
    val shown = androidx.compose.animation.core.animateFloatAsState(
        targetValue = if (chrome) 1f else 0f,
        animationSpec = Sillon.motion.base(),
        label = "shell-chrome",
    )
    val fade = Modifier.graphicsLayer { alpha = shown.value }
    // The shell's ground: the theme's flat colour, then the playing sleeve
    // blurred over it (`GlobalBackdrop.svelte`) — every page below is
    // transparent, so its glass cards and bars show the cover through.
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        fr.neezer.mobile.feature.nowplaying.ShellBackdrop()
        // Pochette's accent is the PLAYING sleeve's (`lib/theme.js`'s watcher):
        // without this caller every title painted the orange fallback.
        val appearance by fr.neezer.mobile.feature.settings.NzAppearance.current
        fr.neezer.mobile.feature.nowplaying.CoverAccentWatcher(
            enabled = appearance.theme == fr.neezer.mobile.designsystem.NzThemeKind.Pochette,
            onAccent = fr.neezer.mobile.feature.settings.NzAppearance::applyCoverAccent,
        )
        androidx.compose.runtime.CompositionLocalProvider(
            fr.neezer.mobile.designsystem.LocalNzPageGround provides androidx.compose.ui.graphics.Color.Transparent,
            // A transparent `Scaffold` has no ink of its own: a text without a colour
            // (« Adresse du serveur ») was Compose's black, on ink.
            androidx.compose.material3.LocalContentColor provides Sillon.colors.tx,
            // A sheet's glass shows THIS ground, aligned to the window (the web's
            // tier 3: 78 % over the veil, `backdrop-filter` on the page).
            fr.neezer.mobile.designsystem.LocalNzSheetGround provides shellSheetGround,
        ) {
            // ONE place in the tree for the page, whatever the width: a turn of the
            // phone moves the bars around it and rebuilds nothing (audit N3: two
            // call sites gave `built=3 dropped=2` after two turns, and with them
            // went what was typed, the scroll and the open sheet).
            val bars = WindowInsets.systemBars.union(WindowInsets.displayCutout)
            Row(Modifier.fillMaxSize()) {
                if (wide && chrome) {
                    Column(
                        fade
                            .fillMaxHeight()
                            // The SPA's sidebar is glass over the shell's ground.
                            .background(Sillon.colors.glassBg)
                            .windowInsetsPadding(bars.only(WindowInsetsSides.Vertical + WindowInsetsSides.Start))
                            .width(RAIL_WIDTH),
                        verticalArrangement = Arrangement.spacedBy(NzSpacing.xs),
                    ) {
                        // The way back has its place whether it is there or not: the
                        // items never move, and a short window keeps its height.
                        Box(Modifier.fillMaxWidth().height(RAIL_BACK)) { backRow() }
                        rail()
                    }
                }
                Scaffold(
                    modifier = Modifier
                        .weight(1f)
                        .then(if (wide && chrome) Modifier.consumeWindowInsets(bars.only(WindowInsetsSides.Start)) else Modifier),
                    // L1 : plus de bandeau. The insets hand the status bar (and the
                    // cutout of a phone on its side) to the content, so no screen
                    // needs `statusBarsPadding()` of its own.
                    contentWindowInsets = if (wide && chrome) {
                        bars.only(WindowInsetsSides.Vertical + WindowInsetsSides.End)
                    } else {
                        bars
                    },
                    bottomBar = {
                        // The phone's tab bar pads for the gesture bar itself; the
                        // mini player alone has to be told.
                        if (chrome) Box(
                            if (wide) {
                                fade.windowInsetsPadding(
                                    bars.only(WindowInsetsSides.Bottom + WindowInsetsSides.End),
                                )
                            } else {
                                fade
                            },
                        ) { bottomBar() }
                    },
                    // Transparent: the ground is the shell's (above), not a flat page.
                    containerColor = androidx.compose.ui.graphics.Color.Transparent,
                ) { padding ->
                    // `padding` ET `consumeWindowInsets` : la KDoc de Scaffold demande
                    // les deux, et sans la seconde un écran qui appelle
                    // `statusBarsPadding()` (le lecteur) compte l'inset deux fois.
                    Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
                        if (!wide || !chrome) backRow()
                        Box(Modifier.weight(1f).fillMaxWidth()) { content() }
                    }
                }
            }
        }
        // The overlay's sheets (a track's menu over the player, a picker) sit on
        // the same ground; the full-screen player hands its own to its panes.
        androidx.compose.runtime.CompositionLocalProvider(
            fr.neezer.mobile.designsystem.LocalNzSheetGround provides shellSheetGround,
        ) { overlay() }
    }
}

/** The rail's width (Material's own) and the room its way back always holds. */
private val RAIL_WIDTH = 80.dp
private val RAIL_BACK = 56.dp

/**
 * The wide shell's rail: the SAME items and glyphs as the phone's bar (L1), so
 * the two shells never disagree about what the app has. It navigates routes
 * directly — on a wide window the reading column is not a pager. Past a 130 %
 * font the words go and the glyphs stay, as on the bar (`NzTabBar`): four items
 * and the way back hold in the 312 dp a phone on its side leaves.
 */
@Composable
internal fun RailItems(selected: Int, onPick: (Int) -> Unit) {
    val labels = LocalDensity.current.fontScale <= 1.3f
    val colors = Sillon.colors
    TAB_ITEMS.forEachIndexed { index, item ->
        NavigationRailItem(
            selected = selected == index,
            onClick = { onPick(index) },
            icon = {
                Icon(
                    item.glyph,
                    size = 22.dp,
                    tint = if (selected == index) colors.onac else colors.dim,
                    contentDescription = if (labels) null else item.label,
                )
            },
            label = if (labels) ({ Text(item.label) }) else null,
            // The bar's own pair (`NzTabBar`): the accent pill, the rest quiet.
            colors = NavigationRailItemDefaults.colors(
                selectedTextColor = colors.tx,
                indicatorColor = colors.ac,
                unselectedTextColor = colors.dim,
            ),
        )
    }
}

/**
 * The graph itself: every route opens its entry composable. The four TAB routes
 * draw nothing — the pages live once in [TabLayer], under this `NavHost` (SB2):
 * the routes only say where the person is, for the back stack, the bar's
 * selection and the deep links.
 */
@Composable
private fun NavGraph(
    graph: AppGraph,
    nav: NavHostController,
    startDestination: Any,
) {
    val navigator: NzNavigator = graph
    val motion = Sillon.motion
    // A transition lambda is not composable: read the density before it. `moveM`
    // is already 0 dp when the level has no displacement (reduced/eco).
    val risePx = with(LocalDensity.current) { motion.moveM.roundToPx() }
    NavHost(
        navController = nav,
        startDestination = startDestination,
        // L1's rule stays a GUARD, not a blanket: a sweep between the four pager
        // pages draws nothing (`isTabSwap`), every other route change is a push —
        // a fade plus the SPA's 8 dp rise, the old page gone in the same frame
        // (M3). A back fades both pages 140 ms, the one case Compose cannot cut
        // without a jump.
        enterTransition = { routeEnter(motion, risePx, tabSwap = isTabSwap()) },
        exitTransition = { routeExit() },
        popEnterTransition = { routePopEnter(motion) },
        popExitTransition = { routePopExit(motion) },
        // Never a size walk: one layout per frame, and it clips (M10).
        sizeTransform = { null },
    ) {
        composable<Routes.Setup> { SetupEntry(nav = navigator) }
        composable<Routes.Login> { LoginEntry(nav = navigator) }
        composable<Routes.Invite> { entry -> InviteEntry(entry.toRoute<Routes.Invite>().code, navigator) }
        composable<Routes.Onboarding> { OnboardingEntry(nav = navigator) }
        composable<Routes.Home> { TabRouteSlot() }
        composable<Routes.Search> { TabRouteSlot() }
        composable<Routes.Artist> { entry -> ArtistEntry(entry.toRoute<Routes.Artist>().id, navigator) }
        composable<Routes.Album> { entry -> AlbumEntry(entry.toRoute<Routes.Album>().id, navigator) }
        composable<Routes.Credits> { entry -> CreditsEntry(entry.toRoute<Routes.Credits>().name, navigator) }
        composable<Routes.Playlist> { entry -> PlaylistEntry(entry.toRoute<Routes.Playlist>().id, navigator) }
        composable<Routes.SharedPlaylist> {
            entry -> SharedPlaylistEntry(entry.toRoute<Routes.SharedPlaylist>().id, navigator)
        }
        composable<Routes.Import> { entry -> ImportEntry(entry.toRoute<Routes.Import>().url, navigator) }
        composable<Routes.Library> { TabRouteSlot() }
        composable<Routes.History> { HistoryEntry(nav = navigator) }
        composable<Routes.Show> { entry -> ShowEntry(entry.toRoute<Routes.Show>().id, navigator) }
        composable<Routes.Releases> { ReleasesEntry(nav = navigator) }
        composable<Routes.ReleaseShelf> {
            entry -> ReleaseShelfEntry(entry.toRoute<Routes.ReleaseShelf>().kind, navigator)
        }
        composable<Routes.Recap> { entry -> RecapEntry(entry.toRoute<Routes.Recap>().year, navigator) }
        composable<Routes.Genres> { GenresEntry(nav = navigator) }
        composable<Routes.Viz> { VizEntry(nav = navigator) }
        composable<Routes.Settings> { entry -> SettingsEntry(entry.toRoute<Routes.Settings>().section, navigator) }
        composable<Routes.Lan> { LanEntry(nav = navigator) }
        composable<Routes.PeerSets> { PeerSetsEntry(nav = navigator) }
        composable<Routes.Party> { entry -> PartyEntry(entry.toRoute<Routes.Party>().id, navigator) }
        composable<Routes.RemoteClaim> {
            entry -> RemoteClaimEntry(entry.toRoute<Routes.RemoteClaim>().token, navigator)
        }
    }
}

/**
 * Une route d'onglet ne dessine rien : la page est dans [TabLayer], sous le graphe.
 */
@Composable
private fun TabRouteSlot() = Unit

/**
 * Un changement d'onglet : la porte de la barre et celle du rail.
 *
 * **Aucun état de pile n'est sauvegardé ni restauré.** La version d'avant passait
 * `popUpTo(startDestination) { saveState = true }` + `restoreState = true` : le
 * KDoc de `NavController.popBackStack` dit que `saveState` sauvegarde « the back
 * stack and the state of all destinations » entre la destination courante et la
 * route — donc Réglages, poussé au-dessus de l'onglet, était sauvegardé AVEC lui
 * et `restoreState` le restaurait au sommet : l'écran des paramètres revenait et
 * le tap semblait sans effet (mesuré par `ShellTabsTest.aTabFromSettingsLeavesSettings`).
 *
 * Ce que la pile perd (la position de défilement d'un onglet) est tenu par la
 * composition depuis SB2 : les quatre pages du pager ne sont jamais disposées.
 * `launchSingleTop` reste : taper Bibliothèque deux fois n'empile pas deux
 * bibliothèques.
 */
internal fun NavHostController.openTab(tab: Tab) {
    val route = when (tab) {
        Tab.Accueil -> Routes.Home
        Tab.Rechercher -> Routes.Search()
        Tab.Bibliotheque -> Routes.Library()
    }
    navigate(route) {
        popUpTo<Routes.Home> { saveState = false }
        launchSingleTop = true
        restoreState = false
    }
}

/** The bar's fifth item and the rail's: Réglages, one entry, never two. */
private fun NavHostController.openSettings() {
    navigate(Routes.Settings()) { launchSingleTop = true }
}
