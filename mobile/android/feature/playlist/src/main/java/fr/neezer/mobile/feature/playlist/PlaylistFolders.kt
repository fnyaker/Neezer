package fr.neezer.mobile.feature.playlist

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import fr.neezer.mobile.bridge.NzErrors
import fr.neezer.mobile.car.CarPrefs
import fr.neezer.mobile.car.PinnedPlaylist
import fr.neezer.mobile.designsystem.Icon
import fr.neezer.mobile.designsystem.NzButton
import fr.neezer.mobile.designsystem.NzButtonKind
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzMinTouchTarget
import fr.neezer.mobile.designsystem.NzRadius
import fr.neezer.mobile.designsystem.NzSheet
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.Sillon
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import uniffi.nz_ffi.FolderRow
import uniffi.nz_ffi.LibraryTree
import uniffi.nz_ffi.PlaylistRow
import uniffi.nz_ffi.Screens

/**
 * The playlist page's « Déplacer vers un dossier… », « Retirer du dossier » and
 * « Épingler pour la voiture » (`Playlist.svelte#playlistMenu`,
 * `MoveToFolderSheet.svelte`, `lib/car.js#carPin`).
 *
 * The folders are the library's own tree, read from the core's cache first (no
 * request: the library screen keeps it warm) and fetched once only when the
 * cache is empty. A move is the core's `movePlaylistTo`, which also rewrites
 * that cache, so the library shows the playlist where it went without a reload.
 */
interface PlaylistFolderService {
    fun cached(): LibraryTree?

    suspend fun tree(): LibraryTree

    suspend fun move(playlistId: String, folder: String?): LibraryTree

    suspend fun createFolder(title: String): LibraryTree
}

class NzPlaylistFolderService(private val screens: Screens) : PlaylistFolderService {
    override fun cached(): LibraryTree? = runCatching { screens.cachedLibraryPlaylists() }.getOrNull()

    override suspend fun tree(): LibraryTree = screens.libraryPlaylists()

    override suspend fun move(playlistId: String, folder: String?): LibraryTree =
        screens.movePlaylistTo(playlistId, folder)

    override suspend fun createFolder(title: String): LibraryTree = screens.createFolder(title)
}

/** This device's car pins (`CarPrefs`): the native side of `carPin`. */
interface PlaylistCarPins {
    fun isPinned(id: String): Boolean

    /** `false` past the 24-pin ceiling (`CarPins.add`). */
    fun pin(id: String, title: String, tracks: Int): Boolean

    fun unpin(id: String)
}

class AndroidCarPins(context: Context) : PlaylistCarPins {
    private val prefs = CarPrefs(context)

    override fun isPinned(id: String): Boolean = prefs.isPinned(id)

    override fun pin(id: String, title: String, tracks: Int): Boolean =
        prefs.pin(PinnedPlaylist(id, title.take(200), tracks.coerceAtLeast(0)))

    override fun unpin(id: String) = prefs.unpin(id)
}

/** The web shows the filter past eight destinations (`manyTargets`). */
const val FOLDER_FILTER_FROM = 8

class PlaylistFolderModel(
    private val service: PlaylistFolderService,
    private val pins: PlaylistCarPins?,
    private val scope: CoroutineScope,
    private val toast: (String) -> Unit,
) {
    data class State(
        val playlistId: String = "",
        val tree: LibraryTree? = null,
        /** « Déplacer vers » is open. */
        val moving: Boolean = false,
        val query: String = "",
        val busy: Boolean = false,
        /** « Nouveau dossier… »'s name, `null` while the row is a row. */
        val naming: String? = null,
        val nameError: String = "",
        val pinned: Boolean = false,
    ) {
        /** `myEntry`: the playlist as the person's library lists it. */
        val entry: PlaylistRow? get() = tree?.playlists?.firstOrNull { it.id == playlistId }
        val current: String? get() = entry?.folderId?.takeIf { id -> tree?.folders?.any { it.id == id } == true }
        val currentName: String? get() = tree?.folders?.firstOrNull { it.id == current }?.title
        val manyTargets: Boolean get() = (tree?.folders?.size ?: 0) + 1 > FOLDER_FILTER_FROM

        /** `rootCount`: the playlists outside every folder. */
        val rootCount: Int
            get() {
                val ids = tree?.folders?.map { it.id }?.toSet().orEmpty()
                return tree?.playlists?.count { it.folderId == null || it.folderId !in ids } ?: 0
            }

        val shownFolders: List<FolderRow>
            get() {
                val all = tree?.folders.orEmpty()
                val term = query.trim().lowercase()
                return if (term.isEmpty()) all else all.filter { it.title.lowercase().contains(term) }
            }
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()
    private var fetching = false

    /** The page opened: the cache now, the network only if it holds nothing. */
    fun start(playlistId: String) {
        _state.update {
            State(playlistId = playlistId, tree = service.cached(), pinned = pins?.isPinned(playlistId) == true)
        }
        if (_state.value.tree == null) refresh()
    }

    /** One read of the tree, never two at once (the sheet's `userPlaylists()`). */
    fun refresh() {
        if (fetching) return
        fetching = true
        scope.launch {
            try {
                val tree = service.tree()
                _state.update { it.copy(tree = tree) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The menu simply keeps no folder entry: a page offline still opens.
            } finally {
                fetching = false
            }
        }
    }

    fun openMove() {
        _state.update { it.copy(moving = true, query = "", busy = false, naming = null, nameError = "") }
        refresh()
    }

    fun closeMove() {
        if (_state.value.busy) return
        _state.update { it.copy(moving = false, naming = null, nameError = "") }
    }

    fun filter(query: String) = _state.update { it.copy(query = query) }

    /** `choose`: the current folder only closes; anything else is one move. */
    fun choose(folder: String?) {
        val s = _state.value
        if (s.busy || s.entry == null) return
        if (s.current == folder) {
            _state.update { it.copy(moving = false) }
            return
        }
        move(folder, closeAfter = true)
    }

    /** « Retirer du dossier » (`movePlaylistTo(id, null)`), straight from the menu. */
    fun removeFromFolder() {
        if (_state.value.current == null) return
        move(null, closeAfter = false)
    }

    private fun move(folder: String?, closeAfter: Boolean) {
        val id = _state.value.playlistId
        _state.update { it.copy(busy = true) }
        scope.launch {
            try {
                val tree = service.move(id, folder)
                _state.update {
                    it.copy(tree = tree, busy = false, moving = if (closeAfter) false else it.moving, naming = null)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(busy = false) }
                toast("Impossible de déplacer la playlist : ${NzErrors.text(e)}")
            }
        }
    }

    fun startNaming() = _state.update { it.copy(naming = "", nameError = "") }

    fun onName(name: String) = _state.update { it.copy(naming = name, nameError = "") }

    fun cancelNaming() {
        if (_state.value.busy) return
        _state.update { it.copy(naming = null, nameError = "") }
    }

    /** `createAndMove`: the folder, then the playlist into it. */
    fun createAndMove() {
        val s = _state.value
        val title = s.naming?.trim() ?: return
        if (s.busy) return
        if (title.isEmpty()) {
            _state.update { it.copy(nameError = "Le nom du dossier ne peut pas être vide.") }
            return
        }
        val before = s.tree?.folders?.map { it.id }?.toSet().orEmpty()
        _state.update { it.copy(busy = true, nameError = "") }
        scope.launch {
            val created = try {
                service.createFolder(title)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(busy = false, nameError = "${NzErrors.text(e)}. Réessayer.") }
                return@launch
            }
            _state.update { it.copy(tree = created) }
            val folder = created.folders.firstOrNull { it.id !in before && it.title == title }
                ?: created.folders.firstOrNull { it.id !in before }
            if (folder == null) {
                _state.update { it.copy(busy = false, naming = null) }
                return@launch
            }
            move(folder.id, closeAfter = true)
        }
    }

    /** « Épingler pour la voiture » / « Retirer de la voiture ». */
    fun toggleCar(title: String, tracks: Int) {
        val pins = pins ?: return
        val s = _state.value
        if (s.pinned) {
            pins.unpin(s.playlistId)
            _state.update { it.copy(pinned = false) }
            toast("« $title » retirée de la voiture")
        } else if (pins.pin(s.playlistId, title, tracks)) {
            _state.update { it.copy(pinned = true) }
            toast("« $title » épinglée pour la voiture")
        } else {
            toast("Impossible d'épingler : 24 playlists au maximum")
        }
    }

    val hasCar: Boolean get() = pins != null
}

/** « Déplacer vers » (`MoveToFolderSheet.svelte`). */
@Composable
fun PlaylistMoveSheet(
    state: PlaylistFolderModel.State,
    title: String,
    model: PlaylistFolderModel,
) {
    val colors = Sillon.colors
    NzSheet(visible = state.moving, onDismiss = model::closeMove) {
        Text("Déplacer vers", style = Sillon.type.titleSmall, color = colors.tx)
        Text(
            title,
            style = Sillon.type.bodySmall,
            color = colors.dim,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        val tree = state.tree
        if (tree == null) {
            Text("Chargement des playlists…", style = Sillon.type.bodySmall, color = colors.dim)
            return@NzSheet
        }
        if (state.manyTargets) {
            PlaylistField(
                value = state.query,
                onValueChange = model::filter,
                placeholder = "Filtrer les dossiers…",
                singleLine = true,
            )
        }
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = 380.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            FolderChoice(
                glyph = NzGlyph.FolderMinus,
                title = "Sans dossier",
                count = state.rootCount,
                current = state.current == null,
                enabled = !state.busy,
                onChoose = { model.choose(null) },
            )
            state.shownFolders.forEach { folder ->
                FolderChoice(
                    glyph = NzGlyph.Folder,
                    title = folder.title,
                    count = folder.count.toInt(),
                    current = state.current == folder.id,
                    enabled = !state.busy,
                    onChoose = { model.choose(folder.id) },
                )
            }
            if (state.query.isNotBlank() && state.shownFolders.isEmpty()) {
                Text(
                    "Aucun dossier ne correspond à « ${state.query.trim()} ».",
                    style = Sillon.type.bodySmall,
                    color = colors.dim,
                    modifier = Modifier.padding(vertical = NzSpacing.s),
                )
            }
            val naming = state.naming
            if (naming == null) {
                FolderChoice(
                    glyph = NzGlyph.FolderPlus,
                    title = "Nouveau dossier…",
                    count = null,
                    current = false,
                    enabled = !state.busy,
                    onChoose = model::startNaming,
                )
            } else {
                Column(
                    Modifier.padding(top = NzSpacing.s),
                    verticalArrangement = Arrangement.spacedBy(NzSpacing.s),
                ) {
                    val focus = remember { FocusRequester() }
                    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
                    PlaylistField(
                        modifier = Modifier.focusRequester(focus),
                        value = naming,
                        onValueChange = model::onName,
                        placeholder = "Nom du dossier",
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.Sentences,
                            imeAction = ImeAction.Done,
                        ),
                    )
                    if (state.nameError.isNotEmpty()) {
                        Text(state.nameError, style = Sillon.type.bodySmall, color = colors.hrt)
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s, Alignment.End),
                    ) {
                        NzButton(
                            text = "Annuler",
                            onClick = model::cancelNaming,
                            kind = NzButtonKind.Ghost,
                            enabled = !state.busy,
                        )
                        NzButton(
                            text = "Créer et déplacer",
                            onClick = model::createAndMove,
                            enabled = !state.busy,
                        )
                    }
                }
            }
        }
        state.currentName?.let { name ->
            Text("Dossier actuel · $name", style = Sillon.type.mono, color = colors.dim)
        }
    }
}

/** One destination: the whole row is the button, the current one carries the tick. */
@Composable
private fun FolderChoice(
    glyph: NzGlyph,
    title: String,
    count: Int?,
    current: Boolean,
    enabled: Boolean,
    onChoose: () -> Unit,
) {
    val colors = Sillon.colors
    val detail = count?.let { "$it playlist${if (it > 1) "s" else ""}" }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = NzMinTouchTarget + 8.dp)
            .clip(RoundedCornerShape(NzRadius.field))
            .clickable(enabled = enabled, role = Role.Button, onClick = onChoose)
            .semantics {
                contentDescription = if (detail != null) "Déplacer vers $title, $detail" else title
                selected = current
            }
            .padding(horizontal = NzSpacing.s, vertical = NzSpacing.xxs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.m),
    ) {
        Icon(glyph = glyph, size = 20.dp, tint = if (current) colors.acText else colors.dim)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                title,
                style = Sillon.type.body,
                color = colors.tx,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            detail?.let { Text(it, style = Sillon.type.mono, color = colors.dim) }
        }
        if (current) Icon(glyph = NzGlyph.Check, size = 18.dp, tint = colors.acText)
    }
}
