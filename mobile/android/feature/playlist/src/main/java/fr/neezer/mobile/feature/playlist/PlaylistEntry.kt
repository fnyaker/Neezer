package fr.neezer.mobile.feature.playlist

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleStartEffect
import fr.neezer.mobile.bridge.NzBridge
import fr.neezer.mobile.bridge.NzHearts
import fr.neezer.mobile.bridge.NzLibrary
import fr.neezer.mobile.designsystem.NzBackHandler
import fr.neezer.mobile.feature.genres.GenreBulkHost
import fr.neezer.mobile.bridge.NzNavigator
import fr.neezer.mobile.designsystem.EmptyState
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.NzToasts
import fr.neezer.mobile.feature.trackactions.ListContext
import fr.neezer.mobile.feature.trackactions.PlayAllMode
import fr.neezer.mobile.feature.trackactions.PlayingList
import fr.neezer.mobile.feature.trackactions.SharedLastChoices
import fr.neezer.mobile.feature.trackactions.TrackActions
import fr.neezer.mobile.feature.trackactions.TrackActionsContext
import fr.neezer.mobile.feature.trackactions.playAllMode
import uniffi.nz_ffi.AppLink
import uniffi.nz_ffi.Screens

/**
 * Une playlist — lot MB9 (docs/agents/mobile.md, feature inventory).
 *
 * The screen is [PlaylistScreen] and its sheets, pure functions of the model's
 * state; this entry only wires them to the app: the core's screens, the player,
 * MB10's context menu, MB15's download button (inside the screen), the shell's
 * routes, and the platform's share sheet.
 *
 * Every door a person can take is here, so nothing on the screen reaches for a
 * `NavController` of its own:
 *
 * - a row taps into the queue (`context = playlist:<id>`, so the player's own
 *   refill and the history name it);
 * - a row's ⋯ opens **MB10's** one menu, with the playlist as its surface;
 * - the suggestions' `+` and « Tout ajouter » append through the model (one
 *   request);
 * - « Voir les collaborateurs », « Exporter » and « Renommer » open the sheets;
 * - deleting, leaving or revoking asks first (a sheet, never a silent tap).
 */
@Composable
fun PlaylistEntry(id: String, nav: NzNavigator, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val screens: Screens? = remember(NzBridge.core) { NzBridge.core?.screens() }
    val service = remember(screens) { screens?.let(::NZPlaylistService) }
    val player: PlaylistPlayer = remember {
        PlaylistPlayerHolder.api()?.let(::NZPlaylistPlayer) ?: NoPlaylistPlayer
    }
    val sharer: PlaylistSharer = remember(context) { AndroidSharer(context) }
    val orders: PlaylistOrders = remember(context) { SharedPlaylistOrders(context) }
    val scope = rememberCoroutineScope()
    val model = remember(service, player, sharer, scope) {
        service?.let {
            PlaylistModel(it, player, sharer, scope, orders = orders, choices = SharedLastChoices(context))
        }
    }

    if (model == null) {
        Column(modifier.fillMaxSize().padding(NzSpacing.l)) {
            EmptyState(
                title = "Le noyau de l'application n'est pas disponible",
                body = NzBridge.failure ?: "Redémarre l'application.",
            )
        }
        return
    }

    LaunchedEffect(model, id) { model.start(id) }
    LaunchedEffect(model, id) {
        PlayingList.now.collect { model.playerHolds(playAllMode(it, ListContext("playlist", id)) != PlayAllMode.Start) }
    }
    LaunchedEffect(model) { NzHearts.drawn.collect { model.heartDrawn(it.id, it.on) } }
    // The live probe (`Playlist.svelte#probe`): while the page is visible only.
    // Back in front, a change another surface made to THIS playlist is read.
    LifecycleStartEffect(model) {
        model.checkElsewhere()
        model.startProbing()
        onStopOrDispose { model.stopProbing() }
    }
    // The track menu's « Ajouter à une playlist » under its sheet moves the
    // library (`NzLibrary.playlistChanged`): the page compares its own stamp.
    val libraryMoved by NzLibrary.total.collectAsState()
    LaunchedEffect(model, libraryMoved) { model.checkElsewhere() }
    // Leaving sends the order still in the drag (on the process's write scope,
    // so it outlives this page), and stops the export's polls.
    DisposableEffect(model) { onDispose { model.leaveScreen() } }

    val state by model.state.collectAsState()
    val identity = remember { runCatching { NzBridge.core?.settings()?.identity() }.getOrNull() }
    val admin = identity?.admin == true
    val me = identity?.name.orEmpty()
    var tagging by remember { mutableStateOf(false) }
    // The library's folders and this device's car pins (`Playlist.svelte#playlistMenu`).
    val folders = remember(screens, scope, context) {
        screens?.let {
            PlaylistFolderModel(NzPlaylistFolderService(it), AndroidCarPins(context), scope, NzToasts::show)
        }
    }
    LaunchedEffect(folders, id) { folders?.start(id) }
    val folderState = folders?.state?.collectAsState()?.value
    // « Télécharger le ZIP »: the picker, then the process's one exporter — it
    // keeps running when this screen goes away.
    val archive = rememberArchiveDownload(service) { model.state.value.export }

    // A playlist that is gone (deleted, access revoked) takes the person back to
    // the library, exactly as the SPA pushes `/library` (`#markGone`).
    LaunchedEffect(state.gone) {
        if (state.gone) nav.back()
    }

    // Back leaves the rename, the edit mode or the filter first, then the page.
    NzBackHandler(enabled = state.editingMeta || state.editing || state.query.isNotEmpty()) {
        when {
            state.editingMeta -> model.cancelMeta()
            state.editing -> model.toggleEdit()
            else -> model.onQuery("")
        }
    }

    val sheetActions = PlaylistSheetActions(
        close = model::closeSheet,
        openMembers = model::openMembers,
        openExport = model::openExport,
        openRename = model::openMeta,
        delete = { model.delete(false) },
        leave = { model.leave(false) },
        confirm = {
            when (state.confirm) {
                PlaylistModel.Confirm.Delete -> model.delete(true)
                PlaylistModel.Confirm.Leave -> model.leave(true)
                PlaylistModel.Confirm.RevokeLink -> model.revokeLink(true)
                null -> Unit
            }
        },
        cancelConfirm = model::cancelConfirm,
        inviteName = model::onInviteName,
        inviteRole = model::onInviteRole,
        invite = model::invite,
        setRole = model::setMemberRole,
        removeMember = model::removeMember,
        chooseTab = model::chooseTab,
        chooseFormat = model::chooseFormat,
        chooseListFormat = model::chooseListFormat,
        chooseService = model::chooseService,
        exportName = model::onExportName,
        togglePublic = model::toggleExportPublic,
        sendExport = model::sendExport,
        resetJob = model::resetExportJob,
        toggleMissing = model::toggleMissing,
        downloadList = model::downloadList,
        copyMissing = model::copyMissing,
        createLink = model::createLink,
        shareLink = model::shareLink,
        revokeLink = { model.revokeLink(false) },
        downloadArchive = archive.download,
        cancelArchive = archive.cancel,
        tagGenre = if (admin) ({ tagging = true }) else null,
        moveToFolder = if (folderState?.entry != null) ({ folders.openMove() }) else null,
        removeFromFolder = if (folderState?.current != null) ({ folders.removeFromFolder() }) else null,
        toggleCar = if (folders != null && state.page != null) {
            { folders.toggleCar(state.displayTitle, state.page?.meta?.nbTracks?.toInt() ?: 0) }
        } else {
            null
        },
        carPinned = folderState?.pinned == true,
        queueNext = { model.queueAll(next = true) },
        queueLast = { model.queueAll(next = false) },
        flow = model::startFlow,
        addTracks = model::openAddTracks,
        toggleEdit = model::toggleEdit,
        archiveAll = model::archiveAll,
        shuffleOrder = model::shuffleOrder,
    )

    PlaylistScreen(
        state = state,
        actions = PlaylistActions(
            back = nav::back,
            retry = model::retry,
            refresh = model::refresh,
            play = model::playAll,
            playFromTop = model::playFromTop,
            shuffle = model::shufflePlay,
            toggleEdit = model::toggleEdit,
            move = model::move,
            remove = model::removeAt,
            openRow = { row, index -> TrackActions.tap(row, nav) { model.playFrom(index) } },
            playRecommendation = model::playRecommendation,
            more = { row, index ->
                TrackActions.open(
                    row,
                    nav,
                    TrackActionsContext(
                        surface = "playlist",
                        index = index,
                        removeFromPlaylist = if (state.editable) ({ model.removeRow(row) }) else null,
                    ),
                )
            },
            // A title like any other: its whole menu, minus what a list alone has.
            moreRecommendation = { row -> TrackActions.open(row, nav, TrackActionsContext()) },
            queueNext = TrackActions::queueNext,
            add = { row -> TrackActions.openPicker(row, nav) },
            like = model::toggleLike,
            query = model::onQuery,
            sort = model::chooseSort,
            direction = model::toggleDirection,
            openMore = model::openMore,
            openMembers = model::openMembers,
            openMeta = model::openMeta,
            metaTitle = model::onTitle,
            metaDescription = model::onDescription,
            saveMeta = model::saveMeta,
            cancelMeta = model::cancelMeta,
            addTracks = model::openAddTracks,
            addRecommendation = model::addRecommendation,
            addAllRecommendations = model::addAllRecommendations,
            retryRecommendations = model::retryRecommendations,
            staleRefresh = model::refresh,
            toggleFavorite = model::toggleFavorite,
            refreshChanged = model::refreshChanged,
            folder = folderState?.currentName,
            openFolder = { nav.openLibrary("playlists") },
        ),
        modifier = modifier,
    )

    if (state.more) {
        PlaylistMoreSheet(state, sheetActions)
    }
    if (state.members != null) {
        PlaylistMembersSheet(state, sheetActions, me = me)
    }
    if (state.export != null) {
        PlaylistExportSheet(state, sheetActions, archive.job)
    }
    PlaylistConfirmSheet(state, sheetActions)
    if (folders != null && folderState?.moving == true) {
        PlaylistMoveSheet(folderState, state.displayTitle, folders)
    }
    val rows = state.rows
    if (tagging && rows != null) {
        // The list's titles (`data.tracks`): the server has no playlist key.
        val tracks = remember(rows.version()) { rows.source.window(0, rows.len()).map { it.id } }
        GenreBulkHost(
            scopeLabel = "la playlist",
            title = state.displayTitle,
            cover = state.page?.meta?.cover,
            tracks = tracks,
            artist = null,
            onDismiss = { tagging = false },
        )
    }

    AddTracksSheet(
        state = state,
        onTerm = model::onAddTerm,
        onSearch = model::submitAddTerm,
        onAdd = model::addFromSheet,
        onDismiss = model::closeAddTracks,
    )
}

/**
 * The platform's share sheet and clipboard: a public link or a list file is an
 * INTENT, never a copy in a log (and `FLAG_ACTIVITY_NEW_TASK` because the context
 * a Compose host sees is not always an Activity).
 */
class AndroidSharer(private val context: Context) : PlaylistSharer {
    override fun share(text: String, title: String) {
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
        val chooser = Intent.createChooser(send, title).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(chooser) }
    }

    override fun copy(text: String, label: String) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
            ?: return
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText(label, text))
        NzToasts.show(label)
    }
}

/** The route a playlist opens: the shell's `NavGraph` owns the screen itself. */
fun playlistLink(id: String): AppLink = AppLink.Playlist(id)
