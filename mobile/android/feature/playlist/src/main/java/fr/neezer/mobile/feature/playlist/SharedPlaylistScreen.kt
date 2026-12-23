package fr.neezer.mobile.feature.playlist

import fr.neezer.mobile.designsystem.NzArt
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import fr.neezer.mobile.bridge.NzBridge
import fr.neezer.mobile.bridge.NzErrors
import fr.neezer.mobile.bridge.NzNavigator
import fr.neezer.mobile.bridge.NzWrites
import fr.neezer.mobile.designsystem.CoverImage
import fr.neezer.mobile.designsystem.EmptyState
import fr.neezer.mobile.designsystem.LoadFailed
import fr.neezer.mobile.designsystem.NzAppear
import fr.neezer.mobile.designsystem.NzButton
import fr.neezer.mobile.designsystem.NzButtonKind
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzIconButton
import fr.neezer.mobile.designsystem.NzRadius
import fr.neezer.mobile.designsystem.NzSelect
import fr.neezer.mobile.designsystem.NzSlider
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.NzToasts
import fr.neezer.mobile.designsystem.NzTrackNumber
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.designsystem.nzCount
import fr.neezer.mobile.designsystem.nzDuration
import fr.neezer.mobile.feature.trackactions.ListContext
import fr.neezer.mobile.feature.trackactions.ListPlayback
import fr.neezer.mobile.feature.trackactions.NzPlayAllButton
import fr.neezer.mobile.feature.trackactions.PlayingList
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.nz_ffi.Normalization
import uniffi.nz_ffi.PlaylistSharedData
import uniffi.nz_ffi.PlaylistSharedRow
import uniffi.nz_ffi.SharedChoices
import uniffi.nz_ffi.SharedFailure

/**
 * Playlist partagée — `routes/SharedPlaylist.svelte`, ported (parity row 45).
 *
 * The public, read-only view of a capability link: whoever holds the token sees
 * the playlist and plays the titles the owner archived. The page is a real
 * player at the web's parity:
 *
 * - « Lire », « Mélanger » and a tap on a row hand the page to the app's ONE
 *   player (`PlayerApi.playShared`): its queue is the page's streamable rows,
 *   and the notification, the lock screen, the headset keys and the mini bar
 *   are the player's own — auto-advance, previous/next and the seek bar
 *   included. The link's token never leaves Rust's memory: not the queue, not
 *   the notification, not the device's database (`nz_core::player::public`);
 * - the listening strip is the page's: its normalisation level (« Élevée » by
 *   default, `loudness.js`), its volume and mute, kept on this device apart from
 *   the person's own settings;
 * - « Télécharger » saves one tagged MP3 where the person chooses (the Storage
 *   Access Framework, as the ZIP export does), after the core's `HEAD` said the
 *   server allows it;
 * - a title that cannot play says why in the page's words, with « Réessayer »
 *   when it can help (rule 3).
 */
@Composable
fun SharedPlaylistEntry(id: String, nav: NzNavigator, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val screens = remember(NzBridge.core) { NzBridge.core?.screens() }
    val service = remember(screens) { screens?.let(::NZPlaylistService) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val model = remember(service, scope, context) {
        service?.let {
            val app = context.applicationContext
            SharedModel(
                service = it,
                scope = scope,
                playback = NZSharedPlayback { PlaylistPlayerHolder.api() },
                feed = PlayingList.now,
                scratch = FileArchiveScratch(File(app.cacheDir, "shared-titles")),
                destination = ContentArchiveDestination(app.contentResolver),
            )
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
    val state by model.state.collectAsState()
    // The title « Télécharger » was pressed on, kept across a recreated
    // activity while the picker is open (its mid: a position can move).
    val pending = rememberSaveable { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(MP3_MIME)) { uri ->
        val mid = pending.value
        pending.value = null
        if (uri != null && mid != null) model.download(mid, uri.toString())
    }

    SharedPlaylistScreen(
        state = state,
        onRetry = model::retry,
        onPlayAll = model::playAll,
        onShuffle = model::shuffle,
        onRow = model::tapRow,
        onRetryPlay = model::retryPlay,
        onLevel = model::setLevel,
        onVolume = model::setVolume,
        onMute = model::toggleMute,
        onDownload = { row ->
            val mid = row.mid
            if (mid != null) {
                pending.value = mid
                runCatching { picker.launch(sharedFileName(row)) }.onFailure {
                    pending.value = null
                    NzToasts.show("Aucune application ne peut enregistrer ce titre")
                }
            }
        },
        modifier = modifier,
    )
}

/** The public page as a pure function of its state. */
@Composable
fun SharedPlaylistScreen(
    state: SharedModel.State,
    onRetry: () -> Unit,
    onPlayAll: () -> Unit,
    onShuffle: () -> Unit,
    onRow: (Int) -> Unit,
    onRetryPlay: () -> Unit,
    onLevel: (Normalization) -> Unit,
    onVolume: (Float) -> Unit,
    onMute: () -> Unit,
    onDownload: (PlaylistSharedRow) -> Unit,
    modifier: Modifier = Modifier,
    feed: StateFlow<ListPlayback?> = PlayingList.now,
) {
    val colors = Sillon.colors
    // The shell's own top bar names the route; a second one would double it.
    Column(modifier = modifier.fillMaxSize()) {
        when {
            state.failure != null -> LoadFailed(
                cause = state.failure,
                onRetry = onRetry,
                modifier = Modifier.padding(NzSpacing.l),
            )

            state.missing -> EmptyState(
                title = "Ce lien n'existe plus",
                body = "Le propriétaire l'a révoqué, ou la playlist n'est plus partagée.",
                glyph = NzGlyph.Link,
                modifier = Modifier.padding(NzSpacing.l),
            )

            state.data == null -> Column(
                modifier = Modifier.fillMaxWidth().padding(NzSpacing.l),
                verticalArrangement = Arrangement.spacedBy(NzSpacing.s),
            ) {
                // The hero's own sleeve and the rows' own height: the page lands
                // in place, nothing resizes when the list arrives.
                Box(
                    Modifier
                        .size(HERO_COVER)
                        .clip(RoundedCornerShape(NzRadius.cover))
                        .background(colors.s2),
                )
                repeat(5) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(ROW_HEIGHT)
                            .clip(RoundedCornerShape(NzRadius.cover))
                            .background(colors.s1),
                    )
                }
            }

            else -> {
                val data = state.data
                val listState = rememberLazyListState()
                LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                    item(key = "hero") {
                        SharedHero(data, onPlayAll, onShuffle, feed)
                    }
                    item(key = "strip") {
                        ListeningStrip(state.choices, onLevel, onVolume, onMute)
                    }
                    item(key = "failure") {
                        NzAppear(visible = state.playFailure != null) {
                            state.playFailure?.let { failure -> PlayFailure(failure, onRetryPlay) }
                        }
                    }
                    if (data.rows.isEmpty()) {
                        item(key = "empty") {
                            Text(
                                "Cette playlist ne contient aucun titre.",
                                style = Sillon.type.body,
                                color = colors.dim,
                                modifier = Modifier.padding(NzSpacing.l),
                            )
                        }
                    }
                    itemsIndexed(data.rows, key = { _, row -> sharedRowKey(row) }) { index, row ->
                        val current = state.isCurrent(row)
                        val mid = row.mid
                        SharedRowView(
                            index = index,
                            row = row,
                            current = current,
                            playing = current && state.now?.playing == true,
                            canDownload = data.download,
                            downloading = mid != null && mid in state.downloading,
                            saved = mid != null && mid == state.saved,
                            onTap = { onRow(index) },
                            onDownload = { onDownload(row) },
                        )
                    }
                    item(key = "tail") {
                        Box(Modifier.height(NzSpacing.xl))
                    }
                }
            }
        }
    }
}

@Composable
private fun SharedHero(
    data: PlaylistSharedData,
    onPlayAll: () -> Unit,
    onShuffle: () -> Unit,
    feed: StateFlow<ListPlayback?>,
) {
    val colors = Sillon.colors
    val playable = data.playable.toInt() > 0
    Column(
        modifier = Modifier.padding(start = NzSpacing.l, end = NzSpacing.l, top = NzSpacing.l, bottom = NzSpacing.m),
        verticalArrangement = Arrangement.spacedBy(NzSpacing.m),
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(NzSpacing.m),
            verticalAlignment = Alignment.Bottom,
        ) {
            CoverImage(url = data.header.cover, sizeDp = HERO_COVER, seed = data.contextId.ifEmpty { data.header.title }, art = NzArt.Playlist)
            Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.xxs)) {
                Text("Playlist", style = Sillon.type.labelSmall, color = colors.dim)
                Text(
                    text = data.header.title,
                    style = Sillon.type.title,
                    color = colors.tx,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = sharedByline(data),
                    style = Sillon.type.mono,
                    color = colors.dim,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (data.header.description.isNotEmpty()) {
            Text(data.header.description, style = Sillon.type.bodySmall, color = colors.dim)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(NzSpacing.s), verticalAlignment = Alignment.CenterVertically) {
            NzPlayAllButton(
                context = ListContext(SHARED_KIND, data.contextId),
                onPlay = onPlayAll,
                enabled = playable,
                feed = feed,
            )
            NzButton(
                text = "Mélanger",
                onClick = onShuffle,
                kind = NzButtonKind.Secondary,
                glyph = NzGlyph.Shuffle,
                enabled = playable,
            )
        }
        if (!playable && data.rows.isNotEmpty()) {
            Text(
                "Aucun titre n’est sur le serveur pour l’instant.",
                style = Sillon.type.bodySmall,
                color = colors.dim,
            )
        }
    }
}

/**
 * The page's own chain (`publicchain.js`): mute, volume, normalisation level —
 * the web's `.tools`, kept on this device apart from the person's settings.
 */
@Composable
private fun ListeningStrip(
    choices: SharedChoices,
    onLevel: (Normalization) -> Unit,
    onVolume: (Float) -> Unit,
    onMute: () -> Unit,
) {
    val silent = choices.muted || choices.volume <= 0f
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = NzSpacing.m, vertical = NzSpacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        NzIconButton(
            glyph = if (silent) NzGlyph.Mute else NzGlyph.Volume,
            contentDescription = if (choices.muted) "Rétablir le son" else "Couper le son",
            onClick = onMute,
        )
        NzSlider(
            value = if (choices.muted) 0f else choices.volume,
            onValueChange = onVolume,
            label = "Volume",
            modifier = Modifier.weight(1f),
        )
        NzSelect(
            options = LEVELS,
            selected = choices.level,
            onSelect = onLevel,
            label = "Normalisation",
            modifier = Modifier.width(LEVEL_WIDTH),
        )
    }
}

/** Why the shared title stopped (`failureText`), and « Réessayer » when it can help. */
@Composable
private fun PlayFailure(failure: SharedFailure, onRetry: () -> Unit) {
    val colors = Sillon.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = NzSpacing.l, vertical = NzSpacing.xs)
            .clip(RoundedCornerShape(NzRadius.card))
            .background(colors.s1)
            .padding(horizontal = NzSpacing.m, vertical = NzSpacing.s),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.m),
    ) {
        Text(
            failure.text,
            style = Sillon.type.bodySmall,
            color = colors.tx,
            modifier = Modifier.weight(1f),
        )
        if (failure.retry) {
            NzButton(text = "Réessayer", onClick = onRetry, kind = NzButtonKind.Secondary, glyph = NzGlyph.Refresh)
        }
    }
}

@Composable
private fun SharedRowView(
    index: Int,
    row: PlaylistSharedRow,
    current: Boolean,
    playing: Boolean,
    canDownload: Boolean,
    downloading: Boolean,
    saved: Boolean,
    onTap: () -> Unit,
    onDownload: () -> Unit,
) {
    val colors = Sillon.colors
    val title = row.row.title
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = ROW_HEIGHT)
            .clickable(
                enabled = row.streamable,
                role = Role.Button,
                onClickLabel = if (playing) "Pause : $title" else "Lire : $title",
                onClick = onTap,
            )
            .padding(start = NzSpacing.s, end = if (canDownload) NzSpacing.xxs else NzSpacing.m),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        NzTrackNumber(number = index + 1, playing = playing)
        CoverImage(url = row.row.cover, sizeDp = 40.dp, seed = row.row.id)
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(NzSpacing.xxs)) {
            Text(
                title,
                style = Sillon.type.rowTitle,
                color = when {
                    current -> colors.acText
                    row.streamable -> colors.tx
                    else -> colors.dim
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                row.row.artists,
                style = Sillon.type.rowSub,
                color = colors.dim,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (!row.streamable) {
            Text(
                "Non archivé",
                style = Sillon.type.labelSmall,
                color = colors.dim,
                maxLines = 1,
                modifier = Modifier
                    .border(1.dp, colors.ln, RoundedCornerShape(NzRadius.chip))
                    .padding(horizontal = NzSpacing.s, vertical = NzSpacing.xxs),
            )
        }
        Text(nzDuration(row.row.durationS.toInt()), style = Sillon.type.mono, color = colors.dim)
        if (canDownload) {
            if (row.streamable) {
                NzIconButton(
                    glyph = if (saved) NzGlyph.Check else NzGlyph.Download,
                    contentDescription = "Télécharger : $title",
                    onClick = onDownload,
                    size = 18.dp,
                    enabled = !downloading,
                    selected = saved,
                )
            } else {
                // The button's room, so the durations stay in one column.
                Box(Modifier.size(DOWNLOAD_ROOM))
            }
        }
    }
}

/**
 * The public page's model: its read (the copy this device kept paints first,
 * then the network; a `404` is the answer « dead link »), and what the page
 * does with the player and the downloads.
 *
 * [feed] is the player's state as list headers read it (`PlayingList.now`):
 * whether THIS page is what plays, which row, and the cause it stopped on.
 * [downloadScope] is where a download runs: the process's ([NzWrites]) unless
 * a test injects its own, so leaving the page never cuts a file half-way.
 */
class SharedModel(
    private val service: PlaylistService,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val playback: SharedPlayback = NoSharedPlayback,
    private val feed: StateFlow<ListPlayback?> = MutableStateFlow(null),
    private val scratch: ArchiveScratch? = null,
    private val destination: ArchiveDestination? = null,
    private val downloadScope: CoroutineScope? = null,
    private val toast: (String) -> Unit = { text -> NzToasts.show(text) },
) {
    data class State(
        val data: PlaylistSharedData? = null,
        val failure: String? = null,
        /** The link is dead (revoked, or never existed): a page, not a retry loop. */
        val missing: Boolean = false,
        val token: String = "",
        /** The player's state, as the page reads it. */
        val now: ListPlayback? = null,
        /** Why the page's title stopped, while it is stopped on it. */
        val playFailure: SharedFailure? = null,
        val choices: SharedChoices = NoSharedPlayback.choices(),
        /** The `mid`s being downloaded right now. */
        val downloading: Set<String> = emptySet(),
        /** The `mid` just saved: its button shows the tick for a moment. */
        val saved: String? = null,
    ) {
        /** The player plays THIS page (its context is the page's). */
        val ours: Boolean
            get() = data != null && now != null && now.hasCurrent &&
                now.kind == SHARED_KIND && now.id == data.contextId

        fun isCurrent(row: PlaylistSharedRow): Boolean =
            ours && row.queueKey != null && row.queueKey == now?.currentKey
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()
    private var watching = false

    fun start(token: String) {
        if (token.isEmpty()) return
        _state.value = State(token = token, choices = playback.choices())
        load()
        watch()
    }

    fun retry() = load()

    // -- the player ---------------------------------------------------------

    /** « Lire »: the page from its first streamable title. */
    fun playAll() {
        val data = _state.value.data ?: return
        hideFailure()
        playback.play(data, null, false)
    }

    /** « Mélanger »: every streamable title, shuffled, from the first. */
    fun shuffle() {
        val data = _state.value.data ?: return
        hideFailure()
        playback.play(data, null, true)
    }

    /**
     * A tap on a row (`SharedPlaylist.svelte#toggleRow`): the row being heard
     * pauses or resumes; another row of the page already playing is jumped to
     * (the queue, shuffled or not, is kept); otherwise the page plays from it.
     */
    fun tapRow(index: Int) {
        val current = _state.value
        val data = current.data ?: return
        val row = data.rows.getOrNull(index) ?: return
        if (!row.streamable) return
        val key = row.queueKey
        when {
            current.isCurrent(row) -> playback.toggle(current.now?.playing == true)
            current.ours && key != null -> {
                hideFailure()
                playback.jump(data.rows.take(index).count { it.streamable }, key)
            }
            else -> {
                hideFailure()
                playback.play(data, index, false)
            }
        }
    }

    /** « Réessayer » under a title that stopped. */
    fun retryPlay() {
        hideFailure()
        playback.retry()
    }

    fun setLevel(level: Normalization) = choose(_state.value.choices.copy(level = level))

    /** The bar moved: it un-mutes (`publicchain.js#onVolume`). */
    fun setVolume(volume: Float) = choose(_state.value.choices.copy(volume = volume.coerceIn(0f, 1f), muted = false))

    /** `toggleMute`: a bar at 0 comes back at half, else the mute flips. */
    fun toggleMute() {
        val choices = _state.value.choices
        choose(
            if (choices.volume <= 0f) choices.copy(volume = 0.5f, muted = false) else choices.copy(muted = !choices.muted),
        )
    }

    private fun choose(choices: SharedChoices) {
        _state.update { it.copy(choices = choices) }
        playback.setChoices(choices)
    }

    private fun hideFailure() = _state.update { it.copy(playFailure = null) }

    private fun watch() {
        if (watching) return
        watching = true
        scope.launch {
            feed.collect { now ->
                _state.update { shown ->
                    val next = shown.copy(now = now)
                    next.copy(playFailure = if (next.ours && now?.error != null) playback.failure() else null)
                }
            }
        }
    }

    // -- the downloads ------------------------------------------------------

    /**
     * « Télécharger » the title [mid] into the document [to] the person chose:
     * the core writes it into an app-private file (after its `HEAD`), which is
     * copied into the document, then deleted. A refusal removes the empty
     * document and says the page's sentence.
     */
    fun download(mid: String, to: String) {
        val current = _state.value
        // The token, not the page: a picker answered after a recreated activity
        // arrives before the page is read again, and must still save.
        val token = current.token.ifEmpty { return }
        val scratch = scratch ?: return
        val destination = destination ?: return
        if (mid in current.downloading) return
        val row = current.data?.rows?.firstOrNull { it.mid == mid }
        _state.update { it.copy(downloading = it.downloading + mid) }
        (downloadScope ?: NzWrites.scope).launch {
            var path: String? = null
            try {
                val file = withContext(io) { scratch.newFile() }
                path = file
                val saved = withContext(io) { service.sharedDownload(token, mid, file) }
                val failure = saved.failure
                if (failure != null) {
                    withContext(NonCancellable + io) { runCatching { destination.discard(to) } }
                    toast(failure.text)
                } else {
                    withContext(io) { destination.copy(file, to) {} }
                    val name = withContext(io) { runCatching { destination.name(to) }.getOrNull() }
                        ?.takeIf { it.isNotBlank() } ?: row?.let(::sharedFileName) ?: "Titre"
                    toast("$name enregistré")
                    _state.update { it.copy(saved = mid) }
                }
            } catch (e: CancellationException) {
                withContext(NonCancellable + io) { runCatching { destination.discard(to) } }
                throw e
            } catch (e: Exception) {
                withContext(NonCancellable + io) { runCatching { destination.discard(to) } }
                toast("Le titre n'a pas pu être enregistré : ${NzErrors.text(e)}")
            } finally {
                path?.let { file -> withContext(NonCancellable + io) { runCatching { scratch.delete(file) } } }
                _state.update { it.copy(downloading = it.downloading - mid) }
            }
            if (_state.value.saved == mid) {
                delay(SAVED_MS)
                _state.update { if (it.saved == mid) it.copy(saved = null) else it }
            }
        }
    }

    private fun load() {
        val token = _state.value.token
        if (token.isEmpty()) return
        scope.launch {
            val kept = withContext(io) { service.cachedSharedPlaylist(token) }
            if (kept != null) _state.update { it.copy(data = kept, failure = null) }
            try {
                val fresh = withContext(io) { service.sharedPlaylist(token) }
                _state.update { it.copy(data = fresh, failure = null, missing = false) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val status = (e as? uniffi.nz_ffi.NzException.Server)?.status?.toInt()
                _state.update {
                    when {
                        status == 404 -> it.copy(missing = true, failure = null)
                        it.data != null -> it.copy(failure = null)
                        else -> it.copy(failure = NzErrors.text(e))
                    }
                }
            }
        }
    }

    companion object {
        /** How long a saved title's button shows the tick (the web's `doneMid`). */
        const val SAVED_MS = 2_600L
    }
}

/** The player's context kind while a shared page plays (`public::KIND`). */
const val SHARED_KIND = "shared"

/** The MIME type the picker is asked for: the server's tagged MP3. */
const val MP3_MIME = "audio/mpeg"

private val HERO_COVER = 120.dp
private val ROW_HEIGHT = 56.dp
private val LEVEL_WIDTH = 132.dp
private val DOWNLOAD_ROOM = 48.dp

/** `publicchain.js#LEVEL_LABELS`, in the menu's order. */
internal val LEVELS: List<Pair<Normalization, String>> = listOf(
    Normalization.OFF to "Désactivée",
    Normalization.LOW to "Faible",
    Normalization.MEDIUM to "Moyenne",
    Normalization.HIGH to "Élevée",
)

/** « bench · 20 titres · 1 h 02 min » — the web's `.by` line. */
internal fun sharedByline(data: PlaylistSharedData): String {
    val count = data.header.nbTracks.toInt()
    val parts = mutableListOf<String>()
    if (data.header.owner.isNotEmpty()) parts += data.header.owner
    parts += nzCount(count, "titre")
    if (data.rows.isNotEmpty()) parts += listLength(data.rows.sumOf { it.row.durationS.toLong() })
    return parts.joinToString(" · ")
}

/** `SharedPlaylist.svelte#listLength`: « 42 min », « 1 h 05 min ». */
internal fun listLength(seconds: Long): String {
    val hours = seconds / 3600
    val minutes = Math.round((seconds % 3600) / 60.0)
    return if (hours > 0) "$hours h ${minutes.toString().padStart(2, '0')} min" else "$minutes min"
}

/** « Artiste - Titre.mp3 », without the characters a provider refuses. */
internal fun sharedFileName(row: PlaylistSharedRow): String {
    val base = listOf(row.row.artists, row.row.title).filter { it.isNotBlank() }.joinToString(" - ")
    val clean = base
        .map { c -> if (c.code < 32 || c in "/\\:*?\"<>|") '_' else c }
        .joinToString("")
        .trim()
        .trim('.')
        .take(MAX_FILE_NAME)
        .trim()
    return clean.ifEmpty { "Titre" } + ".mp3"
}

private const val MAX_FILE_NAME = 120

/**
 * The list key of a public row. `row.key` is `<source>:<id>`, the same for a title
 * the owner added twice (the server allows it), and a lazy list throws on a repeated
 * key: the position, set by the core in playlist order, is unique.
 */
internal fun sharedRowKey(row: PlaylistSharedRow): String = "${row.row.key}#${row.row.position}"
