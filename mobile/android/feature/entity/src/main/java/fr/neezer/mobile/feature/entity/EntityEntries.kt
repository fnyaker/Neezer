package fr.neezer.mobile.feature.entity

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import fr.neezer.mobile.bridge.NzBridge
import fr.neezer.mobile.bridge.NzHearts
import fr.neezer.mobile.bridge.NzNavigator
import fr.neezer.mobile.bridge.rememberEntryModel
import fr.neezer.mobile.designsystem.EmptyState
import fr.neezer.mobile.feature.genres.GenreBulkHost
import fr.neezer.mobile.feature.playlist.ExportTarget
import fr.neezer.mobile.feature.playlist.rememberStandaloneExport
import fr.neezer.mobile.feature.trackactions.TrackActions
import uniffi.nz_ffi.AppLink
import uniffi.nz_ffi.Screens
import uniffi.nz_ffi.TrackRow

/**
 * Artiste — lot MB7 (docs/agents/mobile.md, feature inventory).
 *
 * The screen itself is [ArtistScreen], a pure function of the model's state; this
 * entry only wires it to the app: the core's screens, the player behind
 * [EntityPlayer], and the shell's routes. Every door a person can take is here,
 * so nothing on the screen reaches for a `NavController` of its own:
 *
 * - a release, a similar artist and a name in the credits open their routes
 *   through [NzNavigator]'s `AppLink`s (the one way a tap and a deep link land on
 *   the same screen);
 * - a row's ⋯ opens **MB10's** one context menu;
 * - the player is the app's ONE player (`NzCore::player()`), behind the port.
 */
@Composable
fun ArtistEntry(id: String, nav: NzNavigator, modifier: Modifier = Modifier) {
    val core = NzBridge.core
    val screens: Screens? = remember(core) { core?.screens() }
    val artistService = remember(screens) { screens?.let(::NzArtistService) }
    val creditsService = remember(screens) { screens?.let(::NzCreditsService) }
    val player: EntityPlayer = remember { EntityPlayerHolder.api()?.let(::NzEntityPlayer) ?: NoEntityPlayer }
    var tab by rememberSaveable(id) { mutableStateOf(ArtistTab.Overview) }
    val model = rememberEntryModel(core) { scope ->
        if (artistService == null || creditsService == null) {
            null
        } else {
            // Opened as it is built: the first frame already knows the tab, so the
            // place saved for it is the one restored.
            ArtistModel(artistService, creditsService, player, scope).also { it.open(id, tab) }
        }
    }

    if (model == null) {
        Column(modifier.fillMaxSize()) {
            EmptyState(
                title = "Le noyau de l'application n'est pas disponible",
                body = NzBridge.failure ?: "Redémarre l'application.",
            )
        }
        return
    }

    LaunchedEffect(model, id) { model.open(id, tab) }
    LaunchedEffect(model) { NzHearts.artists.collect { model.followDrawn(it.ids, it.on) } }
    val state by model.state.collectAsState()
    val admin = remember { isAdmin() }
    var tagging by remember(id) { mutableStateOf(false) }

    ArtistScreen(
        state = state,
        actions = ArtistActions(
            retry = model::retry,
            tab = { next ->
                tab = next
                model.selectTab(next)
            },
            playTop = model::playTop,
            playTopAll = model::playTopAll,
            radio = model::startRadio,
            favorite = model::toggleFavorite,
            menu = {
                state.data?.let { artist ->
                    fr.neezer.mobile.feature.trackactions.EntityActions.open(
                        fr.neezer.mobile.feature.trackactions.EntityTarget(
                            kind = "artist",
                            id = artist.id,
                            title = artist.name,
                            cover = artist.picture,
                            onPage = true,
                        ),
                        nav,
                    )
                }
            },
            playAllTracks = model::playAllTracks,
            shuffleTracks = model::shuffleAllTracks,
            playTrack = { row -> TrackActions.tap(row, nav) { model.playFromTracks(row) } },
            queueNext = model::queueNext,
            more = { row -> TrackActions.open(row, nav) },
            add = { row -> TrackActions.openPicker(row, nav) },
            retryTracks = model::retryTracks,
            retryCredits = model::retryCredits,
            creditsRole = { role ->
                if (role.isEmpty()) model.clearCreditsRole() else model.loadCredits(role)
            },
            playCredits = model::playCredits,
            shuffleCredits = model::shuffleCredits,
            playFromCredits = { row -> TrackActions.tap(row, nav) { model.playFromCredits(row) } },
            openAlbum = { albumId -> nav.go(AppLink.Album(albumId)) },
            artistMenu = { card ->
                fr.neezer.mobile.feature.trackactions.EntityActions.open(
                    fr.neezer.mobile.feature.trackactions.EntityTarget(
                        kind = "artist",
                        id = card.id,
                        title = card.name,
                        cover = card.picture,
                    ),
                    nav,
                )
            },
            albumMenu = { card ->
                fr.neezer.mobile.feature.trackactions.EntityActions.open(
                    fr.neezer.mobile.feature.trackactions.EntityTarget(
                        kind = "album",
                        id = card.id,
                        title = card.title,
                        cover = card.cover,
                        deezerId = card.deezerId.ifEmpty { null },
                    ),
                    nav,
                )
            },
            openArtist = { artistId -> nav.go(AppLink.Artist(artistId)) },
            openPerson = { name -> nav.go(AppLink.Credits(name)) },
            tagGenre = if (admin) ({ tagging = true }) else null,
        ),
        modifier = modifier,
    )
    val artist = state.data
    if (tagging && artist != null) {
        // Every library title of this artist: the server's `artist` key.
        GenreBulkHost(
            scopeLabel = "l'artiste",
            title = artist.name,
            cover = artist.picture,
            tracks = emptyList(),
            artist = id,
            onDismiss = { tagging = false },
        )
    }
}

/**
 * Album — lot MB7. The same wiring as [ArtistEntry]: the page, the player behind
 * its port, and the routes ([NzNavigator]'s `AppLink`s for the artist).
 */
@Composable
fun AlbumEntry(id: String, nav: NzNavigator, modifier: Modifier = Modifier) {
    val core = NzBridge.core
    val screens: Screens? = remember(core) { core?.screens() }
    val albumService = remember(screens) { screens?.let(::NzAlbumService) }
    val player: EntityPlayer = remember { EntityPlayerHolder.api()?.let(::NzEntityPlayer) ?: NoEntityPlayer }
    val model = rememberEntryModel(core) { scope ->
        albumService?.let { AlbumModel(it, player, scope) }
    }

    if (model == null) {
        Column(modifier.fillMaxSize()) {
            EmptyState(
                title = "Le noyau de l'application n'est pas disponible",
                body = NzBridge.failure ?: "Redémarre l'application.",
            )
        }
        return
    }

    LaunchedEffect(model, id) { model.open(id) }
    val state by model.state.collectAsState()
    val admin = remember { isAdmin() }
    var tagging by remember(id) { mutableStateOf(false) }
    val export = rememberStandaloneExport()

    AlbumScreen(
        state = state,
        actions = AlbumActions(
            retry = model::retry,
            playAll = model::playAll,
            shuffle = model::playShuffled,
            favorite = model::toggleFavorite,
            playFrom = { row -> TrackActions.tap(row, nav) { model.playFrom(row) } },
            playMissing = model::playMissing,
            queueNext = model::queueNext,
            more = { row -> TrackActions.open(row, nav) },
            add = { row -> TrackActions.openPicker(row, nav) },
            openArtist = { artistId -> nav.go(AppLink.Artist(artistId)) },
            tagGenre = if (admin) ({ tagging = true }) else null,
            menu = {
                state.data?.let { album ->
                    fr.neezer.mobile.feature.trackactions.EntityActions.open(
                        fr.neezer.mobile.feature.trackactions.EntityTarget(
                            kind = "album",
                            id = album.id,
                            title = album.title,
                            cover = album.cover,
                            deezerId = album.deezerId.ifEmpty { null },
                            onPage = true,
                        ),
                        nav,
                    )
                }
            },
            export = export?.let { host ->
                { state.data?.let { album -> host.open(ExportTarget.album(album.id, album.title)) } }
            },
        ),
        modifier = modifier,
    )
    val album = state.data
    if (tagging && album != null) {
        // The page's own titles (`data.tracks`): the server has no album key.
        val tracks = remember(album) { album.tracks.window(0, album.tracks.len()).map { it.id } }
        GenreBulkHost(
            scopeLabel = "l'album",
            title = album.title,
            cover = album.cover,
            tracks = tracks,
            artist = null,
            onDismiss = { tagging = false },
        )
    }
    export?.Sheet()
}

/**
 * Crédits — lot MB7: one person's page. The route argument is the name the
 * credits spell (`/api/credits/person?name=`), decoded by the navigation graph.
 */
@Composable
fun CreditsEntry(name: String, nav: NzNavigator, modifier: Modifier = Modifier) {
    val core = NzBridge.core
    val screens: Screens? = remember(core) { core?.screens() }
    val service = remember(screens) { screens?.let(::NzCreditsService) }
    val player: EntityPlayer = remember { EntityPlayerHolder.api()?.let(::NzEntityPlayer) ?: NoEntityPlayer }
    val model = rememberEntryModel(core) { scope -> service?.let { PersonModel(it, player, scope) } }

    if (model == null) {
        Column(modifier.fillMaxSize()) {
            EmptyState(
                title = "Le noyau de l'application n'est pas disponible",
                body = NzBridge.failure ?: "Redémarre l'application.",
            )
        }
        return
    }

    LaunchedEffect(model, name) { model.open(name) }
    val state by model.state.collectAsState()

    CreditsScreen(
        state = state,
        actions = CreditsActions(
            retry = model::retry,
            role = model::selectRole,
            playAll = model::playAll,
            shuffleAll = model::shuffleAll,
            playFrom = { row -> TrackActions.tap(row, nav) { model.playFrom(row) } },
            queueNext = model::queueNext,
            more = { row -> TrackActions.open(row, nav) },
        ),
        modifier = modifier,
    )
}

/**
 * The track-credits sheet's host — **the door MB10's menu and MB11's player panel
 * open** ("Voir les crédits"), and the one place a sheet exists.
 *
 * The caller keeps the sheet's SUBJECT: `track` is the title to show, `null`
 * closes it. The last title is remembered so the exit has something to animate,
 * and the sheet's own model does the one request (kept on the device, painted
 * from the copy first). A name in it opens the artist's page or the person's
 * credits page, and following it closes the sheet (the SPA's `hashchange` rule).
 *
 * It is a composable of THIS module so a lot that shows the sheet only calls it:
 * `TrackCreditsHost(track = row, onDismiss = { open = null }, nav = nav)`.
 */
@Composable
fun TrackCreditsHost(
    track: TrackRow?,
    onDismiss: () -> Unit,
    nav: NzNavigator,
    modifier: Modifier = Modifier,
) {
    val core = NzBridge.core
    val screens: Screens? = remember(core) { core?.screens() }
    val service = remember(screens) { screens?.let(::NzCreditsService) }
    val scope = rememberCoroutineScope()
    val model = remember(service, scope) { service?.let { TrackCreditsModel(it, scope) } }
    val state = model?.state?.collectAsState()?.value ?: TrackCreditsModel.State()
    var shown by remember { mutableStateOf<TrackRow?>(null) }

    LaunchedEffect(track?.key) {
        if (track != null) {
            shown = track
            model?.load(track)
        } else {
            model?.clear()
        }
    }

    TrackCreditsSheet(
        state = state,
        track = shown,
        visible = track != null,
        onDismiss = onDismiss,
        onRetry = { model?.retry() },
        onArtist = { artistId ->
            onDismiss()
            nav.go(AppLink.Artist(artistId))
        },
        onPerson = { person ->
            onDismiss()
            nav.go(AppLink.Credits(person))
        },
        modifier = modifier,
    )
}

/**
 * The SPA's `$isAdmin`: `user.admin` from `/api/me`, kept by the session — no
 * request. The genre studio's writes are an administrator's (one library, one
 * model).
 */
private fun isAdmin(): Boolean =
    runCatching { NzBridge.core?.settings()?.identity()?.admin == true }.getOrDefault(false)

