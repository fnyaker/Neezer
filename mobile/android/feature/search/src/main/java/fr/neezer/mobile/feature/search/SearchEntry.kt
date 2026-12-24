package fr.neezer.mobile.feature.search

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import fr.neezer.mobile.bridge.EpisodePanelRequests
import fr.neezer.mobile.bridge.LoadWhenShown
import fr.neezer.mobile.bridge.NzBridge
import fr.neezer.mobile.bridge.NzNavigator
import fr.neezer.mobile.designsystem.EmptyState
import fr.neezer.mobile.designsystem.NzBackHandler
import fr.neezer.mobile.designsystem.NzTabReselect
import fr.neezer.mobile.feature.discovery.rememberExplorerModel
import fr.neezer.mobile.feature.trackactions.EntityActions
import fr.neezer.mobile.feature.trackactions.EntityTarget
import fr.neezer.mobile.feature.trackactions.TrackActions
import kotlinx.coroutines.flow.filter
import uniffi.nz_ffi.AppLink
import uniffi.nz_ffi.EntityKind
import uniffi.nz_ffi.Screens
import uniffi.nz_ffi.SearchScope
import uniffi.nz_ffi.TranscriptHit

/**
 * Rechercher — lot MB6 (docs/agents/mobile.md, feature inventory).
 *
 * The screen itself is [SearchScreen], a pure function of the model's state;
 * this entry only wires it to the app: the core's screens, the player behind
 * [SearchPlayer], and the shell's routes. Every door a person can take is here,
 * so nothing on the screen reaches for a `NavController` of its own:
 *
 * - an entity card opens its route through [NzNavigator]'s `AppLink`s (the one
 *   way a tap and a deep link land on the same screen);
 * - a row's ⋯ opens **MB10's** one context menu;
 * - a title taps into its own radio (`playThenRadio`: the row alone, then the
 *   player's refill), and « Lancer la radio » hands the plan to the same player;
 * - a pasted playlist link opens **MB9's** import route.
 */
@Composable
fun SearchEntry(q: String?, nav: NzNavigator, visible: Boolean = true, modifier: Modifier = Modifier) {
    val core = NzBridge.core
    val screens: Screens? = remember(core) { core?.screens() }
    val service = remember(screens) { screens?.let(::NzSearchService) }
    val player: SearchPlayer = remember { SearchPlayerHolder.api()?.let(::NzSearchPlayer) ?: NoSearchPlayer }
    val scope = rememberCoroutineScope()
    val model = remember(service, player, scope) { service?.let { SearchModel(it, player, scope) } }
    // The landing's Explorer section is a row of the list below, disposed each
    // time an answer replaces the landing: its model lives HERE, so coming back
    // keeps the tiles and the sheet's answers and asks nothing again.
    val explorer = rememberExplorerModel()

    if (model == null) {
        Column(modifier.fillMaxSize()) {
            EmptyState(
                title = "Le noyau de l'application n'est pas disponible",
                body = NzBridge.failure ?: "Redémarre l'application.",
            )
        }
        return
    }

    LoadWhenShown(visible, q) { model.start(q) }

    // Leaving remembers what was really searched (the SPA's `onDestroy`). La
    // page n'est plus DISPOSÉE (SB2) : « quitter la recherche » est « la page
    // cesse d'être visible ». `leave()` ne fait rien si aucun terme n'a été
    // cherché, donc la composition initiale (`visible = false`) est sans effet.
    //
    // La page reste composée : ses champs gardent donc le focus, et le clavier,
    // quand un résultat ouvre l'album. Le clavier restait sur l'album, par-dessus
    // le mini-lecteur (capture du banc, run 50178242465) : quitter le rend aussi.
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    LaunchedEffect(visible) {
        if (!visible) {
            model.leave()
            focus.clearFocus()
            keyboard?.hide()
        }
    }

    LaunchedEffect(model) {
        NzTabReselect.reselections.filter { it == NzTabReselect.EXPLORE }.collect {
            focus.clearFocus()
            keyboard?.hide()
            model.home()
        }
    }

    val state by model.state.collectAsState()
    // Back empties what was typed here first; the term of a link is the page itself.
    NzBackHandler(enabled = state.query.isNotEmpty() && state.query != q) { model.onQuery("") }
    LaunchedEffect(state.openShow) {
        state.openShow?.let { id ->
            model.consumeOpenShow()
            nav.go(AppLink.Podcast(id))
        }
    }
    SearchScreen(
        state = state,
        actions = SearchActions(
            query = model::onQuery,
            submit = model::submit,
            retry = model::retry,
            chooseScope = model::chooseScope,
            toggleYoutube = model::toggleYoutube,
            tab = model::chooseTab,
            useRecent = model::useRecent,
            clearRecent = model::clearRecent,
            forgetRecent = { term ->
                model.forgetRecent(term)
                fr.neezer.mobile.designsystem.NzToasts.show("« $term » retiré des récents", "Annuler") {
                    model.undoForgetRecent()
                }
            },
            launchRadio = model::launchRadio,
            retryFallback = model::retryFallback,
            searchWide = model::searchWide,
            // A title plays and then its radio: the queue is that title alone with
            // the `radio` context, and the player's own refill tops it up.
            playTrack = { row -> TrackActions.tap(row, nav) { player.play(listOf(row), "radio", "track:${row.id}") } },
            more = { row -> TrackActions.open(row, nav) },
            addTo = { row -> TrackActions.openPicker(row, nav) },
            // The keyboard goes with the tap itself, whether or not the page's
            // visibility has flipped by the time the album paints.
            openEntity = { kind, id ->
                focus.clearFocus()
                keyboard?.hide()
                nav.go(linkOf(kind, id))
            },
            openShow = model::openShow,
            entityMenu = { row ->
                EntityActions.open(
                    EntityTarget(
                        kind = kindName(row.kind),
                        id = row.id,
                        title = row.title,
                        cover = row.cover,
                        deezerId = row.deezerId.ifEmpty { null },
                        artist = row.subtitle.ifEmpty { null }.takeIf { row.kind == EntityKind.ALBUM },
                    ),
                    nav,
                )
            },
            playTop = { top ->
                if (top.kind == EntityKind.ARTIST) {
                    player.playEntity("artist", top.row.id)
                } else {
                    model.openShow(top.row)
                }
            },
            // `pickPassage`: the episode plays at that moment, and its show opens
            // with the episode's panel on « Transcription ». A hit whose show
            // the answer did not name still plays; it has no page to open.
            openPassage = { hit -> pickPassage(hit, player, nav::go) },
            importLink = { offer -> nav.go(AppLink.Import(offer.url)) },
        ),
        modifier = modifier,
        explorer = explorer,
    )
}

/**
 * `Search.svelte#pickPassage`: the episode plays at the passage's moment, and its
 * show opens with the episode's panel on « Transcription ». A hit whose show the
 * answer did not name still plays; it has no page to open.
 */
internal fun pickPassage(hit: TranscriptHit, player: SearchPlayer, go: (AppLink) -> Unit) {
    val at = hit.startS.toDouble()
    player.playEpisodeAt(hit, at)
    if (hit.channelId.isNotBlank()) {
        EpisodePanelRequests.request(hit.channelId, hit.episodeId, at)
        go(AppLink.Podcast(hit.channelId))
    }
}

/** The route an entity card opens: the tab the person tapped names the kind. */
private fun linkOf(kind: EntityKind, id: String): AppLink = when (kind) {
    EntityKind.ARTIST -> AppLink.Artist(id)
    EntityKind.ALBUM -> AppLink.Album(id)
    EntityKind.PLAYLIST -> AppLink.Playlist(id)
    EntityKind.SHOW -> AppLink.Podcast(id)
}

/** The scope a chip selects, in the strings the model and the screen share. */
internal fun scopeOf(podcasts: Boolean): SearchScope =
    if (podcasts) SearchScope.PODCASTS else SearchScope.LIBRARY
