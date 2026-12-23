package fr.neezer.mobile.feature.playlist

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.background
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import fr.neezer.mobile.bridge.NzBridge
import fr.neezer.mobile.bridge.NzErrors
import fr.neezer.mobile.bridge.NzNavigator
import fr.neezer.mobile.bridge.NzWrites
import fr.neezer.mobile.designsystem.CoverImage
import fr.neezer.mobile.designsystem.EmptyState
import fr.neezer.mobile.designsystem.Icon
import fr.neezer.mobile.designsystem.LoadFailed
import fr.neezer.mobile.designsystem.NzButton
import fr.neezer.mobile.designsystem.NzButtonKind
import fr.neezer.mobile.designsystem.NzChip
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzMinTouchTarget
import fr.neezer.mobile.designsystem.NzSheetActions
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.NzAppear
import fr.neezer.mobile.designsystem.NzSwap
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.designsystem.nzDangerInk
import fr.neezer.mobile.designsystem.nzDuration
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.nz_ffi.NzException
import uniffi.nz_ffi.PlaylistImportCount
import uniffi.nz_ffi.PlaylistImportItem
import uniffi.nz_ffi.PlaylistImportStatus
import uniffi.nz_ffi.TrackRow

/**
 * Importer une playlist — lot MB9 (`routes/Import.svelte`,
 * `neezer/webui/playlist_import.py`).
 *
 * A shared link (Deezer, Spotify, YouTube, Apple Music) is read and matched BY THE
 * SERVER as a background job (rule 2): this screen starts it, polls its progress,
 * shows every line's outcome and its CAUSE when there is none, and keeps it as a
 * local playlist only when the person asks (`/save`). Nothing waits on a request
 * thread, and nothing is written until « Enregistrer ».
 */
@Composable
fun ImportEntry(url: String?, nav: NzNavigator, modifier: Modifier = Modifier) {
    val screens = remember(NzBridge.core) { NzBridge.core?.screens() }
    val service = remember(screens) { screens?.let(::NZPlaylistService) }
    val player: PlaylistPlayer = remember {
        PlaylistPlayerHolder.api()?.let(::NZPlaylistPlayer) ?: NoPlaylistPlayer
    }
    val scope = rememberCoroutineScope()
    val model = remember(service, player, scope) {
        service?.let { ImportModel(it, player, scope, writes = NzWrites.scope) }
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

    LaunchedEffect(model, url) { model.start(url) }
    // `Import.svelte`'s `document.hidden`: no poll while nobody sees the screen
    // (the app in the background), one at once on the way back.
    LifecycleStartEffect(model) {
        model.setVisible(true)
        onStopOrDispose { model.setVisible(false) }
    }
    val state by model.state.collectAsState()

    // The shell's own top bar names the route; a second one would double it.
    ImportPhases(
        state = state,
        modifier = modifier.fillMaxSize(),
        onLink = model::onLink,
        onSubmit = model::submit,
        onRetry = { model.start(state.link) },
        onClear = model::clear,
        onPlay = model::playAll,
        onShuffle = model::shufflePlay,
        onKeep = model::openKeep,
        onTitle = model::onTitle,
        onSave = model::save,
        onCancelKeep = model::cancelKeep,
        onAnother = model::clear,
        onSearch = { line -> nav.go(uniffi.nz_ffi.AppLink.Search(q = line)) },
        onOpen = { id -> nav.go(uniffi.nz_ffi.AppLink.Playlist(id)) },
        onArchive = model::archiveAll,
        onRetryPoll = model::retryPoll,
    )
}

/** The import's three phases: a failure, the link box, the job (M7). */
internal const val IMPORT_FAILED = "echec"
internal const val IMPORT_INTRO = "intro"
internal const val IMPORT_BODY = "corps"

internal fun importPhase(state: ImportModel.State): String = when {
    state.failure != null && state.job == null -> IMPORT_FAILED
    state.job == null -> IMPORT_INTRO
    else -> IMPORT_BODY
}

/**
 * The screen's phase, replace-in-place (M7): the cause gives way to the link box,
 * which gives way to the job — 140 ms + 4 dp, and nothing at eco. Public to the
 * module's own test, which renders a [ImportModel.State] with no core behind it.
 */
@Composable
internal fun ImportPhases(
    state: ImportModel.State,
    modifier: Modifier = Modifier,
    onLink: (String) -> Unit = {},
    onSubmit: () -> Unit = {},
    onRetry: () -> Unit = {},
    onClear: () -> Unit = {},
    onPlay: () -> Unit = {},
    onShuffle: () -> Unit = {},
    onKeep: () -> Unit = {},
    onTitle: (String) -> Unit = {},
    onSave: () -> Unit = {},
    onCancelKeep: () -> Unit = {},
    onAnother: () -> Unit = {},
    onSearch: (String) -> Unit = {},
    onOpen: (String) -> Unit = {},
    onArchive: () -> Unit = {},
    onRetryPoll: () -> Unit = {},
) {
    Column(modifier = modifier) {
        NzSwap(targetState = importPhase(state), label = "import") { phase ->
            when (phase) {
                IMPORT_FAILED -> LoadFailed(
                    cause = state.failure.orEmpty(),
                    onRetry = onRetry,
                    modifier = Modifier.padding(NzSpacing.l),
                )
                IMPORT_INTRO -> ImportIntro(state, onLink, onSubmit, onClear)
                else -> ImportBody(
                    state = state,
                    onPlay = onPlay,
                    onShuffle = onShuffle,
                    onKeep = onKeep,
                    onTitle = onTitle,
                    onSave = onSave,
                    onCancelKeep = onCancelKeep,
                    onAnother = onAnother,
                    onSearch = onSearch,
                    onOpen = onOpen,
                    onArchive = onArchive,
                    onRetryPoll = onRetryPoll,
                )
            }
        }
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
private fun ImportIntro(
    state: ImportModel.State,
    onLink: (String) -> Unit,
    onSubmit: () -> Unit,
    onClear: () -> Unit,
) {
    val colors = Sillon.colors
    Column(
        modifier = Modifier.fillMaxWidth().padding(NzSpacing.l),
        verticalArrangement = Arrangement.spacedBy(NzSpacing.m),
    ) {
        Text("Importer une playlist", style = Sillon.type.displaySmall, color = colors.tx)
        // The web's `.bar`: the field and « Importer » on ONE row, no help
        // paragraph above them (a screen is clear without one: rule 5). The
        // field's own × clears it, as the search field does.
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ImportField(
                value = state.link,
                onValueChange = onLink,
                onClear = onClear,
                onGo = onSubmit,
                placeholder = "https://open.spotify.com/playlist/…",
                modifier = Modifier.weight(1f),
            )
            NzButton(
                text = if (state.starting) "…" else "Importer",
                onClick = onSubmit,
                glyph = NzGlyph.Link,
                enabled = state.link.isNotBlank() && !state.starting,
            )
        }
        if (state.failure != null) {
            Text(state.failure, style = Sillon.type.bodySmall, color = nzDangerInk())
        }
        state.detected?.let { label ->
            Text("Lien $label reconnu.", style = Sillon.type.labelSmall, color = colors.dim)
        }
        // The sources this reads — LABELS, as the web's `ul.sources` (`li` pills
        // on `--bg-card`), never chips: four buttons with an empty `onClick`
        // looked like a choice and did nothing (the device hunt measured it).
        // The one the pasted link was recognised as is lit.
        androidx.compose.foundation.layout.FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(top = 10.dp),
        ) {
            val detected = state.detected
            listOfNotNull("Deezer".takeIf { state.deezer }, "Spotify", "YouTube et YouTube Music", "Apple Music").forEach { source ->
                val lit = detected != null && source.startsWith(detected)
                Text(
                    text = source,
                    style = Sillon.type.labelSmall,
                    color = if (lit) colors.acText else colors.dim,
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(colors.s1)
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ImportBody(
    state: ImportModel.State,
    onPlay: () -> Unit,
    onShuffle: () -> Unit,
    onKeep: () -> Unit,
    onTitle: (String) -> Unit,
    onSave: () -> Unit,
    onCancelKeep: () -> Unit,
    onAnother: () -> Unit,
    onSearch: (String) -> Unit,
    onOpen: (String) -> Unit,
    onArchive: () -> Unit,
    onRetryPoll: () -> Unit,
) {
    val colors = Sillon.colors
    val job = state.job ?: return
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(NzSpacing.l),
        verticalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        item(key = "head") {
            Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
                Text(
                    text = job.sourceLabel.ifEmpty { "Import" },
                    style = Sillon.type.mono,
                    color = colors.dim,
                )
                Text(
                    text = job.name.ifEmpty { "Lecture de la playlist…" },
                    style = Sillon.type.title,
                    color = colors.tx,
                )
                if (job.running) {
                    Text(
                        text = if (job.state == "reading") {
                            "Lecture de la playlist…"
                        } else {
                            "Recherche des titres · ${job.done} / ${job.total} · ${job.matched} trouvés"
                        },
                        style = Sillon.type.bodySmall,
                        color = colors.dim,
                    )
                } else {
                    Text(
                        text = "${job.percent} % · ${job.matched} titres retrouvés sur ${job.total}",
                        style = Sillon.type.bodySmall,
                        color = colors.dim,
                    )
                }
                // `Import.svelte`'s `pollCause`: from the second failed poll in a
                // row, why the progress stopped moving, and « Réessayer ».
                NzAppear(visible = state.pollCause != null) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(glyph = NzGlyph.Alert, size = 15.dp, tint = nzDangerInk())
                        Text(
                            text = "Suivi interrompu : ${state.pollCause.orEmpty()}",
                            style = Sillon.type.bodySmall,
                            color = nzDangerInk(),
                            modifier = Modifier.weight(1f),
                        )
                        NzButton(text = "Réessayer", onClick = onRetryPoll, kind = NzButtonKind.Ghost)
                    }
                }
                // The row WRAPS: at 360 dp the three labelled buttons are wider
                // than the page, and a plain `Row` squeezed the third to 111.5 dp,
                // so « Enregistrer » was ellipsized to « Enregi… » (W-D2's native
                // half — measured: the button stays on screen and its LABEL is
                // cut, `NzButton` ellipsizes). `FlowRow` is the repo's own answer
                // to this class of overflow (`AdminParts.kt`'s actions), not a
                // second line of `Row`s.
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
                    verticalArrangement = Arrangement.spacedBy(NzSpacing.xs),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    NzButton(text = "Lire", onClick = onPlay, glyph = NzGlyph.Play, enabled = job.percent > 0u)
                    NzButton(
                        text = "Mélanger",
                        onClick = onShuffle,
                        glyph = NzGlyph.Shuffle,
                        kind = NzButtonKind.Secondary,
                    )
                    if (job.state == "saved" && job.playlistId != null) {
                        NzButton(
                            text = "Ouvrir",
                            onClick = { job.playlistId?.let(onOpen) },
                            glyph = NzGlyph.Check,
                        )
                    } else if (job.state == "done" && !state.keeping) {
                        NzButton(text = "Enregistrer", onClick = onKeep, glyph = NzGlyph.Plus, kind = NzButtonKind.Secondary)
                    }
                    // `TrackBrowser`'s « Télécharger la liste » over the matched
                    // titles (`{#if tracks.length}`), dimmed while its lots fly.
                    if (!job.running && job.items.any { it.track != null }) {
                        val dim by androidx.compose.animation.core.animateFloatAsState(
                            targetValue = if (state.archiving) 0.5f else 1f,
                            animationSpec = Sillon.motion.tween(fr.neezer.mobile.designsystem.NzDur.Fast),
                            label = "import-archive-busy",
                        )
                        fr.neezer.mobile.designsystem.NzIconButton(
                            glyph = NzGlyph.Download,
                            contentDescription = "Télécharger la liste",
                            outlined = true,
                            enabled = !state.archiving,
                            onClick = onArchive,
                            modifier = Modifier.alpha(dim),
                        )
                    }
                }
                if (state.keeping) {
                    ImportField(
                        value = state.title,
                        onValueChange = onTitle,
                        placeholder = "Nom de la playlist",
                        modifier = Modifier.fillMaxWidth(),
                        onGo = onSave,
                        keyboardType = KeyboardType.Text,
                    )
                    NzSheetActions(onCancel = onCancelKeep) {
                        NzButton(text = "Enregistrer", onClick = onSave, enabled = state.title.isNotBlank())
                    }
                }
                if (job.state == "saving") {
                    Text("Enregistrement…", style = Sillon.type.bodySmall, color = colors.dim)
                }
                job.error?.let {
                    Text(it, style = Sillon.type.bodySmall, color = nzDangerInk())
                }
                if (job.truncated) {
                    Text(
                        "Seuls les ${job.items.size} premiers titres de la playlist ont pu être lus.",
                        style = Sillon.type.labelSmall,
                        color = colors.dim,
                    )
                }
                CountsLine(job.counts)
                NzButton(
                    text = "Un autre lien",
                    onClick = onAnother,
                    kind = NzButtonKind.Ghost,
                    glyph = NzGlyph.Link,
                )
            }
        }
        // Keys are the line's position in the job, never its content: the server keeps
        // duplicate lines, and two rows with one key crash the lazy list.
        val indexed = job.items.withIndex().toList()
        val matched = indexed.filter { it.value.track != null }
        items(matched, key = { row -> "ok-${row.index}" }) { row ->
            ImportRow(row.value, streamable = true, onSearch = onSearch)
        }
        val unsure = matched.filter { !it.value.sure }
        if (unsure.isNotEmpty()) {
            item(key = "unsure-title") {
                Text(
                    "À vérifier · ${unsure.size}",
                    style = Sillon.type.titleSmall,
                    color = Sillon.colors.tx,
                    modifier = Modifier.padding(top = NzSpacing.m),
                )
            }
            items(unsure, key = { "unsure-${it.index}" }) { row ->
                ImportRow(row.value, streamable = true, onSearch = onSearch, unsure = true)
            }
        }
        val missing = indexed.filter { it.value.track == null }
        if (missing.isNotEmpty()) {
            item(key = "missing-title") {
                Text(
                    "Introuvables · ${missing.size}",
                    style = Sillon.type.titleSmall,
                    color = Sillon.colors.tx,
                    modifier = Modifier.padding(top = NzSpacing.m),
                )
            }
            items(missing, key = { "missing-${it.index}" }) { row ->
                ImportRow(row.value, streamable = false, onSearch = onSearch)
            }
        }
    }
}

@Composable
private fun CountsLine(counts: List<PlaylistImportCount>) {
    if (counts.isEmpty()) return
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        counts.forEach { count ->
            NzChip(text = "${count.count} ${viaLabel(count.via)}", selected = false, onClick = {})
        }
    }
}

/** « dans ta bibliothèque » / « sur Deezer » (`Import.svelte#viaText`). */
internal fun viaLabel(via: String): String = when (via) {
    "" -> "introuvable"
    "local" -> "dans ta bibliothèque"
    "deezer" -> "sur Deezer"
    "youtube" -> "sur YouTube"
    else -> "sur $via"
}

@Composable
private fun ImportRow(
    item: PlaylistImportItem,
    streamable: Boolean,
    onSearch: (String) -> Unit,
    unsure: Boolean = false,
) {
    val colors = Sillon.colors
    val track = item.track
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .padding(vertical = NzSpacing.xxs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.m),
    ) {
        if (track != null) {
            CoverImage(url = track.cover, sizeDp = 40.dp, seed = track.id)
        } else {
            Icon(glyph = NzGlyph.Search, size = 20.dp, tint = colors.dim, contentDescription = null)
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(NzSpacing.xxs)) {
            Text(
                item.line.title,
                style = Sillon.type.body,
                color = colors.tx,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val note = when {
                track == null -> item.line.artists.joinToString(", ")
                unsure -> "${track.title} · ${viaLabel(item.via)} · à vérifier"
                else -> track.artists
            }
            Text(
                note,
                style = Sillon.type.bodySmall,
                color = colors.dim,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (track != null && streamable) {
            Text(nzDuration(track.durationS.toInt()), style = Sillon.type.mono, color = colors.dim)
        } else {
            val query = listOfNotNull(item.line.artists.firstOrNull(), item.line.title)
                .filter { it.isNotBlank() }
                .joinToString(" ")
            NzButton(
                text = "Chercher",
                onClick = { onSearch(query) },
                kind = NzButtonKind.Ghost,
                glyph = NzGlyph.Search,
            )
        }
    }
}

@Composable
private fun ImportField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    onClear: (() -> Unit)? = null,
    onGo: (() -> Unit)? = null,
    keyboardType: KeyboardType = KeyboardType.Uri,
) {
    androidx.compose.material3.OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        placeholder = {
            Text(placeholder, style = Sillon.type.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        },
        singleLine = true,
        keyboardOptions = KeyboardOptions(
            keyboardType = keyboardType,
            imeAction = ImeAction.Go,
        ),
        keyboardActions = androidx.compose.foundation.text.KeyboardActions(onGo = { if (value.isNotBlank()) onGo?.invoke() }),
        trailingIcon = if (value.isEmpty() || onClear == null) null else {
            {
                Box(
                    modifier = Modifier
                        .sizeIn(minWidth = NzMinTouchTarget, minHeight = NzMinTouchTarget)
                        .semantics { contentDescription = "Effacer le lien" }
                        .clickable(role = Role.Button, onClick = onClear),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(glyph = NzGlyph.Close, size = 18.dp, tint = Sillon.colors.dim)
                }
            }
        },
        modifier = modifier,
        shape = androidx.compose.foundation.shape.RoundedCornerShape(fr.neezer.mobile.designsystem.NzRadius.chip),
    )
}

/**
 * The import's state machine (lot MB9).
 *
 * **The job is the server's**: this starts it, polls it every 700 ms
 * (`Import.svelte#POLL_MS`), and stops as soon as its state is final — so a
 * 1 000-line import costs no more than its own progress. The item list is only
 * there once the read is complete (the server's own rule), and the polls during
 * a save carry none, so the list on screen is kept rather than re-rendered.
 */
class ImportModel(
    private val service: PlaylistService,
    private val player: PlaylistPlayer,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val toast: (String) -> Unit = { fr.neezer.mobile.designsystem.NzToasts.show(it) },
    /** Where a write runs: it must end even if the screen is gone (the app passes `NzWrites.scope`). */
    private val writes: CoroutineScope = scope,
) {
    data class State(
        val link: String = "",
        val job: PlaylistImportStatus? = null,
        val failure: String? = null,
        val starting: Boolean = false,
        val keeping: Boolean = false,
        val saving: Boolean = false,
        val title: String = "",
        /** « Télécharger la liste » is sending its lots (`TrackBrowser`'s `dlBusy`). */
        val archiving: Boolean = false,
        /** Why the polls stopped answering, from the second failure in a row (`pollCause`). */
        val pollCause: String? = null,
        /** The server uses Deezer (`Import.svelte`'s `isOn`). */
        val deezer: Boolean = true,
    ) {
        /** The source a recognised link names, when it is one (`linkimport.js`). */
        val detected: String? get() = detectSource(link)
    }

    private val _state = MutableStateFlow(State(deezer = service.sourceIsOn("deezer")))
    val state: StateFlow<State> = _state.asStateFlow()

    private var startJob: kotlinx.coroutines.Job? = null
    private var pollJob: Job? = null

    /** The screen is seen (`!document.hidden`): only then does a poll leave. */
    private var visible = true

    /** Status polls that failed in a row (`Import.svelte#pollFailures`). */
    private var pollFailures = 0

    /** A link handed over by the shell (the search box, an app link): start at once. */
    fun start(url: String?) {
        val text = url?.trim().orEmpty()
        if (text.isEmpty()) return
        if (text == _state.value.link && (_state.value.job != null || _state.value.starting)) return
        _state.update { it.copy(link = text) }
        submit()
    }

    /**
     * The field's text. A recognised link that lands in one go in the empty field
     * was PASTED: it starts at once, there is nothing else to do with it here.
     * A link typed by hand waits for « Importer ».
     */
    fun onLink(text: String) {
        val pasted = _state.value.link.isBlank() && detectSource(text) != null
        _state.update { it.copy(link = text, failure = null) }
        if (pasted) submit()
    }

    fun clear() {
        // A link still being sent would come back over the emptied screen.
        startJob?.cancel()
        pollJob?.cancel()
        pollFailures = 0
        _state.value = State(deezer = _state.value.deezer)
    }

    /**
     * The screen came in front (or left it): `Import.svelte#onVisible`. Hidden,
     * the poll in its wait sends nothing when it wakes; back in front, a job
     * still running is read at once.
     */
    fun setVisible(visible: Boolean) {
        this.visible = visible
        val job = _state.value.job ?: return
        if (visible && job.running) poll(job.id)
    }

    /** « Réessayer » under « Suivi interrompu »: the count starts over, one poll now. */
    fun retryPoll() {
        val job = _state.value.job ?: return
        pollFailures = 0
        _state.update { it.copy(pollCause = null) }
        poll(job.id)
    }

    /** « Importer »: the server reads and matches it as a job. */
    fun submit() {
        val state = _state.value
        val url = state.link.trim()
        if (url.isEmpty() || state.starting) return
        _state.update { it.copy(starting = true, failure = null, job = null, keeping = false, pollCause = null) }
        pollFailures = 0
        startJob = scope.launch {
            try {
                val job = withContext(io) { service.importStart(url) }
                _state.update {
                    it.copy(
                        starting = false,
                        job = pending(job, url),
                    )
                }
                poll(job)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(starting = false, failure = NzErrors.text(e)) }
            }
        }
    }

    /**
     * `Import.svelte#poll`: every [POLL_MS] while the job runs; a failed poll
     * waits [failureDelay] (2 s doubling to 30 s) instead, and from the second
     * one in a row the screen says why; a `404` means the job is gone. Nothing
     * is sent while the screen is not seen ([setVisible]).
     */
    private fun poll(job: String) {
        pollJob?.cancel()
        pollJob = scope.launch {
            while (true) {
                // Nobody is looking: no request. `setVisible(true)` picks the job up again.
                if (!visible) return@launch
                val status = try {
                    withContext(io) { service.importStatus(job) }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val expired = e is NzException.Server && e.status.toInt() == 404
                    if (expired) {
                        // The server restarted, or the import sat unsaved for
                        // hours: the SPA says so and asks for another link.
                        pollFailures = 0
                        _state.update {
                            it.copy(job = null, pollCause = null, failure = "Cet import a expiré : relance-le.")
                        }
                        return@launch
                    }
                    pollFailures += 1
                    val cause = if (pollFailures >= SAY_AFTER) NzErrors.text(e) else null
                    _state.update { it.copy(pollCause = cause) }
                    delay(failureDelay(pollFailures))
                    continue
                }
                pollFailures = 0
                _state.update {
                    it.copy(
                        job = keepItems(status, it.job),
                        failure = null,
                        pollCause = null,
                        // A save's polls carry no item list: keep the one on screen.
                        keeping = it.keeping || status.state == "saving",
                    )
                }
                if (!status.running) {
                    if (status.state == "saved") onSaved(status)
                    return@launch
                }
                delay(POLL_MS)
            }
        }
    }

    fun openKeep() {
        val job = _state.value.job ?: return
        _state.update { it.copy(keeping = true, title = job.name) }
    }

    fun cancelKeep() = _state.update { it.copy(keeping = false) }

    fun onTitle(text: String) = _state.update { it.copy(title = text) }

    /** « Enregistrer »: the matched lines become a local playlist, on the server. */
    fun save() {
        val state = _state.value
        val job = state.job ?: return
        val title = state.title.trim()
        if (title.isEmpty() || state.saving || job.state == "saving") return
        _state.update { it.copy(saving = true) }
        writes.launch {
            try {
                val saved = withContext(io) { service.importSave(job.id, title, emptyList()) }
                _state.update { it.copy(job = keepItems(saved, it.job), keeping = false) }
                // The server saves in the background: follow it to « saved ».
                if (saved.running) poll(saved.id) else if (saved.state == "saved") onSaved(saved)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                toast("Impossible d'enregistrer la playlist : ${NzErrors.text(e)}")
            } finally {
                _state.update { it.copy(saving = false) }
            }
        }
    }

    /** A save's answers carry no item list (the server holds it back): the one on screen stays. */
    private fun keepItems(status: PlaylistImportStatus, shown: PlaylistImportStatus?): PlaylistImportStatus =
        if (status.items.isEmpty() && shown != null && shown.id == status.id && shown.items.isNotEmpty()) {
            status.copy(items = shown.items)
        } else {
            status
        }

    private fun onSaved(status: PlaylistImportStatus) {
        toast("Playlist enregistrée dans ta bibliothèque")
        _state.update { it.copy(job = keepItems(status, it.job), keeping = false) }
    }

    /**
     * « Télécharger la liste » over the matched titles (`Import.svelte` draws them
     * through `TrackBrowser`): the server archives the Deezer ones, in lots of
     * [ARCHIVE_LOT] — the web's requests and toasts ([archiveInLots]).
     */
    fun archiveAll() {
        val state = _state.value
        val job = state.job ?: return
        if (state.archiving) return
        val rows = job.tracks()
        _state.update { it.copy(archiving = true) }
        writes.launch {
            try {
                val ids = withContext(io) { service.archiveRefsOf(rows) }
                val outcome = archiveInLots(
                    ids = ids,
                    send = { lot -> withContext(io) { service.archiveTracks(lot) } },
                    cause = { NzErrors.text(it) },
                )
                toast(outcome.text)
            } finally {
                _state.update { it.copy(archiving = false) }
            }
        }
    }

    fun playAll() {
        val job = _state.value.job ?: return
        val rows = job.items.mapNotNull { it.track }
        if (rows.isEmpty()) return
        player.play(rows, "import", job.id)
    }

    fun shufflePlay() {
        val job = _state.value.job ?: return
        val rows = job.items.mapNotNull { it.track }
        if (rows.isEmpty()) return
        player.shuffle(rows, "import", job.id)
    }

    /** The job the sheet draws before the first poll lands. */
    private fun pending(job: String, url: String): PlaylistImportStatus = PlaylistImportStatus(
        id = job,
        state = "reading",
        source = "",
        sourceLabel = "",
        kind = "",
        url = url,
        name = "",
        cover = null,
        total = 0u,
        truncated = false,
        done = 0u,
        matched = 0u,
        error = null,
        playlistId = null,
        counts = emptyList(),
        items = emptyList(),
        running = true,
        percent = 0u,
    )

    companion object {
        /** `Import.svelte#POLL_MS`. */
        const val POLL_MS = 700L

        /** `lib/pollbackoff.js#failureDelay`'s base and cap. */
        const val FAILURE_BASE_MS = 2_000L
        const val FAILURE_CAP_MS = 30_000L

        /** `lib/pollbackoff.js#shouldSay`: one failed poll is a blip, two are worth a sentence. */
        const val SAY_AFTER = 2

        /** `lib/pollbackoff.js#failureDelay`: 2 s, 4 s, 8 s, 16 s, then 30 s. */
        fun failureDelay(failures: Int): Long {
            val n = failures.coerceAtLeast(1)
            return minOf(FAILURE_CAP_MS, FAILURE_BASE_MS shl minOf(n - 1, 10))
        }
    }
}

/** A service's links: its label, its hosts, and the paths that are a playlist or an album. */
private class LinkService(val label: String, host: String, path: String) {
    private val host = Regex(host)
    private val path = Regex(path)

    fun names(host: String, path: String) = this.host.containsMatchIn(host) && this.path.containsMatchIn(path)
}

/** `lib/linkimport.js#SERVICES`, the same hosts and paths (the apps' short share links included). */
private val LINK_SERVICES = listOf(
    LinkService("Deezer", """(^|\.)deezer\.com$""", """/(playlist|album)/\d+"""),
    LinkService("Deezer", """^(link\.deezer\.com|deezer\.page\.link|dzr\.page\.link)$""", "."),
    LinkService("Spotify", """^(open|play)\.spotify\.com$""", """/(playlist|album)/[A-Za-z0-9]{22}"""),
    LinkService("Spotify", """^(spotify\.link|spoti\.fi)$""", "."),
    LinkService("YouTube", """(^|\.)(youtube\.com|youtu\.be)$""", """[?&]list=|/browse/VL"""),
    LinkService("Apple Music", """^(embed\.)?music\.apple\.com$""", """/(playlist|album)/"""),
)

private val LINK_URL = Regex("""https?://([^\s"'<>/?#:]+)(?::\d+)?([^\s"'<>#]*)""", RegexOption.IGNORE_CASE)
private val SPOTIFY_URI = Regex("""(^|\s)spotify:(playlist|album):[A-Za-z0-9]{22}($|\s)""", RegexOption.IGNORE_CASE)

/**
 * The service a pasted link names, when it names one (`lib/linkimport.js`): the
 * same sources, recognised the same way, so the box can say « Lien Spotify
 * reconnu » before anything is sent. The server parses the link again and is
 * the only judge of what it reads.
 */
internal fun detectSource(text: String): String? {
    if (SPOTIFY_URI.containsMatchIn(text)) return "Spotify"
    val (host, path) = LINK_URL.find(text)?.destructured ?: return null
    return LINK_SERVICES.firstOrNull { it.names(host.lowercase(), path.ifEmpty { "/" }) }?.label
}

/** Opens a capability URL in the browser (the public page's own player). */
fun openStream(context: Context, url: String) {
    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { context.startActivity(intent) }
}

/** The tracks of an import, for the queue: kept here so both paths agree. */
internal fun PlaylistImportStatus.tracks(): List<TrackRow> = items.mapNotNull { it.track }

/** A row of the import that was matched but not surely. */
internal fun PlaylistImportItem.isUnsure(): Boolean = track != null && !sure

/** LocalContext's own reader for the shared page (kept out of the composable). */
fun Context.playShared(url: String) = openStream(this, url)
