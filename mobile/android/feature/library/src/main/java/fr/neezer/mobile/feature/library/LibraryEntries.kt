package fr.neezer.mobile.feature.library

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import fr.neezer.mobile.bridge.LoadWhenShown
import fr.neezer.mobile.bridge.NzBridge
import fr.neezer.mobile.bridge.NzNavigator
import fr.neezer.mobile.bridge.NzWrites
import fr.neezer.mobile.designsystem.EmptyState
import fr.neezer.mobile.designsystem.NzBackHandler
import fr.neezer.mobile.designsystem.NzPlayingRow
import fr.neezer.mobile.feature.playlist.AndroidSharer
import fr.neezer.mobile.feature.playlist.ExportActions
import fr.neezer.mobile.feature.playlist.ExportModel
import fr.neezer.mobile.feature.playlist.ExportTarget
import fr.neezer.mobile.feature.playlist.ExportUi
import fr.neezer.mobile.feature.playlist.NZPlaylistService
import fr.neezer.mobile.feature.playlist.rememberArchiveDownload
import fr.neezer.mobile.feature.trackactions.SharedLastChoices
import fr.neezer.mobile.feature.trackactions.TrackActions
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import uniffi.nz_ffi.AppLink
import uniffi.nz_ffi.Screens

/**
 * Bibliothèque — lot MB8 (docs/agents/mobile.md, feature inventory).
 *
 * The screen itself is [LibraryScreen], a pure function of the model's state;
 * this entry only wires it to the app: the core's screens, the player behind
 * [LibraryPlayer], the shell's routes, and the history leaf's own model (the SPA
 * mounts `History` inside the library, and the same body is the `Historique`
 * route's).
 *
 * Every door a person can take is here, so nothing below reaches for a
 * `NavController` of its own:
 *
 * - an artist or an album card opens its route through [NzNavigator]'s
 *   `AppLink`s (the one way a tap and a deep link land on the same screen);
 * - a playlist card opens MB9's playlist route;
 * - a row's ⋯ opens **MB10's** one context menu (`TrackActions.open`);
 * - the head's magnifier opens the search;
 * - the head's link icon opens « Importer une playlist partagée »
 *   (`Library.svelte:611`) and the « + » menu's « Nouvelle playlist » creates one
 *   on the server, then opens it (`Library.svelte:531`);
 * - « Je n'aime pas », « Indisponibles » and « Mes fichiers » are leaves of this
 *   same screen, as in the SPA.
 */
@Composable
fun LibraryEntry(
    tab: String?,
    nav: NzNavigator,
    visible: Boolean = true,
    modifier: Modifier = Modifier,
    /**
     * The podcasts world (`LibraryNav.svelte`: « Musique | Podcasts »), handed in
     * by the shell — this module does not know the podcasts screen. It receives
     * whether it is on screen, for its own `LoadWhenShown`.
     */
    podcasts: (@Composable (visible: Boolean) -> Unit)? = null,
) {
    val core = NzBridge.core
    val screens: Screens? = remember(core) { core?.screens() }
    val service = remember(screens) { screens?.let(::NzLibraryService) }
    val historyService = remember(screens) { screens?.let(::NzHistoryService) }
    val player: LibraryPlayer = remember { AppLibraryPlayer.api()?.let(::NzLibraryPlayer) ?: NoLibraryPlayer }
    val scope = rememberCoroutineScope()
    // L'ordre des favoris est retenu sur l'appareil (une trace d'interface, pas
    // un réglage serveur) : deux clés lues à l'ouverture de l'écran, écrites en
    // `apply()`.
    val context = LocalContext.current
    val prefs = remember(context) { SharedLibraryPrefs(context) }
    val model = remember(service, player, scope, prefs) {
        service?.let { LibraryModel(it, player, scope, prefs = prefs, writeScope = NzWrites.scope) }
    }
    val historyModel = remember(historyService, player, scope) {
        historyService?.let { HistoryModel(it, player, scope) }
    }
    // « Exporter » des favoris (lot D2b): the playlist's own export flow on the
    // `favorites:me` target — same calls, same sheet, no « Lien » tab.
    val sharer = remember(context) { AndroidSharer(context) }
    val exportModel = remember(screens, sharer, scope) {
        screens?.let { ExportModel(NZPlaylistService(it), sharer, scope, choices = SharedLastChoices(context)) }
    }
    // Leaving stops following a service job (the SPA's `onDestroy`).
    DisposableEffect(exportModel) { onDispose { exportModel?.flow?.stop() } }
    // Leaving sends the folder orders still armed (`flushPlaylistFolderOrders`).
    DisposableEffect(model) { onDispose { model?.leave() } }

    if (model == null || historyModel == null) {
        Column(modifier.fillMaxSize()) {
            EmptyState(
                title = "Le noyau de l'application n'est pas disponible",
                body = NzBridge.failure ?: "Redémarre l'application.",
            )
        }
        return
    }

    // The world is the person's last choice on this page; a `podcasts` link
    // (the old tab's route) lands on the podcasts world.
    var world by androidx.compose.runtime.saveable.rememberSaveable {
        mutableStateOf(if (tab == "podcasts" && podcasts != null) LibraryWorld.Podcasts else LibraryWorld.Music)
    }
    val leaf = remember(tab) { LibraryLeaf.of(tab) }
    LoadWhenShown(visible && world == LibraryWorld.Music, leaf) { model.load(leaf) }
    // Back on the library: the leaf on screen is re-read if another screen
    // changed its shelf meanwhile (a playlist renamed, an album hearted).
    val shelfStamp = fr.neezer.mobile.bridge.rememberShelfStamp(visible && world == LibraryWorld.Music)
    androidx.compose.runtime.LaunchedEffect(visible, world, shelfStamp) {
        if (visible && world == LibraryWorld.Music) model.refreshStale()
    }

    val state by model.state.collectAsState()
    // « Téléchargés » follows the downloads (`Library.svelte` re-reads on
    // `$downloads`): the leaf re-reads the device's store when the number of
    // titles on it changes — a download landing, one removed — and on each open.
    val onDevice by remember {
        fr.neezer.mobile.feature.offline.OfflineHost.model().state
            .map { it.storage?.tracks }
            .distinctUntilChanged()
    }.collectAsState(initial = null)
    LaunchedEffect(visible, state.leaf, onDevice) {
        if (visible && state.leaf == LibraryLeaf.Downloaded) {
            fr.neezer.mobile.feature.offline.OfflineHost.model().start()
            model.refreshDownloaded()
        }
    }
    // Back leaves what is open on the leaf first (« Organiser », a selection, a filter).
    NzBackHandler(enabled = world == LibraryWorld.Music && state.opened != null) { model.closeOpened() }
    val historyState by historyModel.state.collectAsState()
    val export by (exportModel?.state ?: NoExport).collectAsState()
    // « Télécharger le ZIP » des favoris: the picker, then the process's one
    // exporter (it outlives this screen and the sheet).
    val archiveService = remember(screens) { screens?.let(::NZPlaylistService) }
    val archive = rememberArchiveDownload(archiveService) { exportModel?.state?.value }
    val exportActions = remember(exportModel, archive.download, archive.cancel) {
        (exportModel?.flow?.actions() ?: ExportActions()).copy(
            downloadArchive = archive.download,
            cancelArchive = archive.cancel,
        )
    }

    // The history leaf reads what was heard since it was last on screen.
    LaunchedEffect(visible, world, state.leaf) {
        if (visible && world == LibraryWorld.Music && state.leaf == LibraryLeaf.History) historyModel.visit()
    }

    // Une playlist créée s'ouvre (le SPA : `push("/playlist/" + r.id)`).
    LaunchedEffect(state.openPlaylist) {
        val id = state.openPlaylist ?: return@LaunchedEffect
        model.consumeOpenPlaylist()
        nav.go(AppLink.Playlist(id))
    }

    // « Importer des fichiers audio » and « Synchroniser depuis Deezer »: the
    // process's one runner (it outlives this screen), the system picker for the
    // files (`<input type=file accept="audio/*" multiple>`), and a re-read of what
    // a run changed when it ends — here or on a later visit.
    val imports = remember { LibraryImportsHost.get() }
    val importState by imports.state.collectAsState()
    val importPort = remember(screens) { screens?.let(::NzImportPort) }
    val staging = remember(context) { ContentStaging(context) }
    val picker = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        val port = importPort ?: return@rememberLauncherForActivityResult
        imports.upload(port, staging, uris.map { it.toString() })
    }
    val pickFiles: () -> Unit = remember(picker) {
        {
            try {
                picker.launch(arrayOf("audio/*"))
            } catch (_: android.content.ActivityNotFoundException) {
                fr.neezer.mobile.designsystem.NzToasts.show("Aucune application ne peut choisir de fichier sur cet appareil.")
            }
        }
    }
    val admin = remember(core) { runCatching { core?.settings()?.identity()?.admin == true }.getOrDefault(false) }
    val deezer = remember(screens) { runCatching { screens?.sourceIsOn("deezer") }.getOrNull() ?: true }
    var seenChange by remember { mutableStateOf(importState.lastChange) }
    LaunchedEffect(importState.lastChange) {
        val change = importState.lastChange ?: return@LaunchedEffect
        if (change == seenChange) return@LaunchedEffect
        seenChange = change
        when (change.first) {
            LibraryImports.Change.Files -> model.afterUpload()
            LibraryImports.Change.Account -> model.afterSync()
        }
    }

    LibraryScreen(
        state = state,
        imports = importState,
        world = world,
        onWorld = { world = it },
        podcasts = podcasts?.let { slot -> { slot(visible && world == LibraryWorld.Podcasts) } },
        export = export,
        exportActions = exportActions,
        archive = archive.job,
        actions = LibraryActions(
            selectLeaf = model::selectLeaf,
            retry = model::retry,
            filterFavorites = model::filterFavorites,
            sortFavorites = model::sortFavorites,
            reverseFavorites = model::reverseFavorites,
            filterLeaf = model::filterLeaf,
            sortLeaf = model::sortLeaf,
            reverseLeaf = model::reverseLeaf,
            playLeaf = { next -> model.playAll(next) },
            shuffleFavorites = model::shuffleFavorites,
            flowFavorites = model::startFlow,
            shuffleLeaf = { leaf -> model.shuffleLeaf(leaf) },
            archiveFavorites = model::archiveFavorites,
            openExport = { exportModel?.open(ExportTarget.Favorites) },
            playFrom = { row -> TrackActions.tap(row, nav) { model.playFrom(row) } },
            queueNext = model::queueNext,
            more = { row -> TrackActions.open(row, nav) },
            add = { row -> TrackActions.openPicker(row, nav) },
            like = model::toggleLike,
            filterArtists = model::filterArtists,
            filterAlbums = model::filterAlbums,
            sortArtists = model::sortArtists,
            openArtist = { id -> nav.go(AppLink.Artist(id)) },
            openAlbum = { id -> nav.go(AppLink.Album(id)) },
            entityMenu = { target -> fr.neezer.mobile.feature.trackactions.EntityActions.open(target, nav) },
            filterPlaylists = model::filterPlaylists,
            toggleSection = model::toggleSection,
            openFolderSheet = { id, title -> model.openFolderSheet(id, title) },
            editFolderTitle = model::editFolderTitle,
            closeFolderSheet = model::closeFolderSheet,
            submitFolderSheet = model::submitFolderSheet,
            deleteFolder = model::deleteFolder,
            moveFolder = model::moveFolder,
            organize = model::openOrganizer,
            closeOrganizer = model::closeOrganizer,
            pickContainer = model::pickContainer,
            organizeMove = model::organizeMove,
            openMove = model::openMoveSheet,
            filterMoveTargets = model::filterMoveTargets,
            movePlaylist = model::movePlaylist,
            closeMoveSheet = model::closeMoveSheet,
            openPlaylist = { id -> nav.go(AppLink.Playlist(id)) },
            openSearch = { nav.go(AppLink.Search(q = null)) },
            openImport = { nav.go(AppLink.Import(url = "")) },
            newPlaylist = model::newPlaylist,
            newPlaylistIn = model::newPlaylistIn,
            importFiles = if (importPort != null) pickFiles else null,
            syncDeezer = if (admin && deezer && importPort != null) {
                { imports.syncDeezer(importPort) }
            } else {
                null
            },
            removeDislike = model::removeDislike,
            dead = DeadActions(
                toggle = model::toggleDead,
                toggleAll = model::toggleAllDead,
                delete = model::deleteDead,
                cancel = model::cancelDeadDelete,
                replace = { row -> TrackActions.openReplace(row, nav) },
                more = { row -> TrackActions.open(row, nav) },
                showSuggestions = model::showSuggestions,
                retrySuggestions = model::wantSuggestions,
                pick = model::pickSuggestion,
                settled = model::dropSettledDead,
            ),
            historyItems = {
                rememberHistoryItems(
                    state = historyState,
                    actions = HistoryActions(
                        setFilter = historyModel::setFilter,
                        loadMore = historyModel::loadMore,
                        retry = historyModel::retry,
                        // A dead title opens « Remplacer le titre », as in every other list.
                        play = { event -> TrackActions.tap(event.track, nav) { historyModel.play(event) } },
                        playTrack = { row -> TrackActions.tap(row, nav) { historyModel.playTrack(row) } },
                        more = { row -> TrackActions.open(row, nav) },
                        openArtist = { id -> nav.go(AppLink.Artist(id)) },
                        openRecap = { nav.go(AppLink.Recap(year = null)) },
                        openSearch = { nav.go(AppLink.Search(q = null)) },
                    ),
                    showHead = false,
                )
            },
        ),
        modifier = modifier,
    )
}

/**
 * Historique — lot MB8, as its own route (`Routes.History`).
 *
 * The same body the library's history leaf draws: one screen, one model, so a
 * play recorded in one place shows in the other without a second implementation.
 */
@Composable
fun HistoryEntry(nav: NzNavigator, modifier: Modifier = Modifier) {
    val core = NzBridge.core
    val screens: Screens? = remember(core) { core?.screens() }
    val service = remember(screens) { screens?.let(::NzHistoryService) }
    val player: LibraryPlayer = remember { AppLibraryPlayer.api()?.let(::NzLibraryPlayer) ?: NoLibraryPlayer }
    val scope = rememberCoroutineScope()
    val model = remember(service, player, scope) { service?.let { HistoryModel(it, player, scope) } }

    if (model == null) {
        Column(modifier.fillMaxSize()) {
            EmptyState(
                title = "Le noyau de l'application n'est pas disponible",
                body = NzBridge.failure ?: "Redémarre l'application.",
            )
        }
        return
    }

    LaunchedEffect(model) { model.visit() }
    val state by model.state.collectAsState()
    HistoryScreen(
        state = state,
        actions = HistoryActions(
            setFilter = model::setFilter,
            loadMore = model::loadMore,
            retry = model::retry,
            play = { event -> TrackActions.tap(event.track, nav) { model.play(event) } },
            playTrack = { row -> TrackActions.tap(row, nav) { model.playTrack(row) } },
            more = { row -> TrackActions.open(row, nav) },
            openArtist = { id -> nav.go(AppLink.Artist(id)) },
            openRecap = { nav.go(AppLink.Recap(year = null)) },
            openSearch = { nav.go(AppLink.Search(q = null)) },
        ),
        modifier = modifier,
    )
}

/** A closed export sheet, for a process whose core could not be built. */
private val NoExport = kotlinx.coroutines.flow.MutableStateFlow<ExportUi?>(null)

private fun HistoryModel.visit() = visit(NzPlayingRow.heard, playing = NzPlayingRow.key != null)
