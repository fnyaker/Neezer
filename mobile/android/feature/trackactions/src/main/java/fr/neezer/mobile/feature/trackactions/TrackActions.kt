package fr.neezer.mobile.feature.trackactions

import fr.neezer.mobile.designsystem.isDead
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import fr.neezer.mobile.bridge.NzBridge
import fr.neezer.mobile.bridge.NzNavigator
import fr.neezer.mobile.designsystem.NzToasts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uniffi.nz_ffi.Normalization
import uniffi.nz_ffi.PlayerCommand
import uniffi.nz_ffi.Screens
import uniffi.nz_ffi.TrackRow

/**
 * The ONE track-actions spec (lot MB10), shared by every list.
 *
 * Every surface that lists a title opens the SAME menu — a playlist row, an
 * album page, the queue, a search hit, a podcast's episode list, the history, the
 * "Je n'aime pas" list — so the actions cannot drift apart. What the menu
 * CONTAINS is decided in Rust (`nz-core::actions::menu`, the port of
 * `webapp/src/lib/trackmenu.js`); this object only says which row it is about and
 * where the sheet is drawn.
 *
 * A surface with facts the menu needs passes them in a [TrackActionsContext]: the
 * queue editor knows each row's position and the playhead, an episode list knows
 * it is showing episodes, a search result does not know the credits' artist ids.
 */
object TrackActions {
    /** One opening of the menu: the row, where a link goes, and the facts. */
    data class Request(
        val row: TrackRow,
        val nav: NzNavigator,
        val context: TrackActionsContext,
        /** Straight to « Ajouter à une playlist » (a row's « + »), no menu first. */
        val picker: Boolean = false,
        /** « Enregistrer la file en playlist »: the queue's keys, in order. */
        val queue: List<String>? = null,
        /** Straight to « Remplacer le titre » (a dead row's badge), no menu first. */
        val replace: Boolean = false,
        /** Straight to the share sheet (the player's « À propos »), no menu first. */
        val share: Boolean = false,
    )

    private val current = mutableStateOf<Request?>(null)

    /**
     * The credits sheet's door (MB7's `TrackCreditsHost`), installed by the shell.
     *
     * `:feature/entity` depends on THIS module (its rows open this menu), so this
     * module cannot depend on it: a Gradle project graph has no cycles. The shell
     * holds both, so it sets this once — `TrackActions.creditsSheet = { track,
     * dismiss -> TrackCreditsHost(track, dismiss, nav) }` — and until it does, the
     * menu simply has no "Voir les crédits" entry (a button that opens nothing is
     * a bug, rule 5).
     */
    var creditsSheet: (@Composable (TrackRow, () -> Unit) -> Unit)? = null

    /**
     * The genre sheet's door (MB18's `GenreTagHost`, « Étiqueter le genre… »),
     * installed by the shell for the same reason as [creditsSheet]: until it is,
     * the entry is not offered.
     */
    var genreSheet: (@Composable (TrackRow, () -> Unit) -> Unit)? = null

    /** What the host is drawing now, or `null`. Read by [TrackActionsHost]. */
    fun currentRequest(): Request? = current.value

    /**
     * Opens the context sheet for [row]. Called by a long press, a "..." button,
     * a right click on a Chromebook, or Shift+F10 from a hardware keyboard.
     */
    fun open(row: TrackRow?, nav: NzNavigator) {
        open(row, nav, TrackActionsContext())
    }

    /** The same, with the facts the surface knows. */
    fun open(row: TrackRow?, nav: NzNavigator, context: TrackActionsContext) {
        if (row == null) return
        current.value = Request(row, nav, context)
    }

    /**
     * A row's « + » (`TrackRow.svelte`'s `.add`): the playlist picker at once,
     * one tap from any list instead of « ⋯ » then « Ajouter à une playlist ».
     * Closing it closes everything — there is no menu behind it.
     */
    fun openPicker(row: TrackRow?, nav: NzNavigator, context: TrackActionsContext = TrackActionsContext()) {
        if (row == null) return
        current.value = Request(row, nav, context, picker = true)
    }

    /**
     * The queue's « Enregistrer en playlist » (`QueueList.svelte`'s `.qsave`):
     * the picker in its queue mode, the name form at once. [row] is the playing
     * title, only so the sheet has a subject; [keys] are the whole queue, in order.
     */
    fun openQueueSave(row: TrackRow?, keys: List<String>, nav: NzNavigator) {
        if (row == null) return
        current.value = Request(row, nav, TrackActionsContext(surface = "queue"), picker = true, queue = keys)
    }

    /**
     * A dead row's badge (`TrackRow.svelte`'s `.gonebadge` → `openReplace`): the
     * replacement sheet at once, and closing it closes everything.
     */
    fun openReplace(row: TrackRow?, nav: NzNavigator, context: TrackActionsContext = TrackActionsContext()) {
        if (row == null) return
        current.value = Request(row, nav, context, replace = true)
    }

    /**
     * The player's « À propos » share button: the share sheet at once (the link
     * first, the file second), and closing it closes everything.
     */
    fun openShare(row: TrackRow?, nav: NzNavigator, context: TrackActionsContext = TrackActionsContext()) {
        if (row == null) return
        current.value = Request(row, nav, context, share = true)
    }

    /**
     * A row's tap: a dead title (`isDead`) opens « Remplacer le titre » — it
     * cannot play, and the web's 13 px badge is no target for a finger — and
     * any other runs [play].
     */
    fun tap(row: TrackRow, nav: NzNavigator, play: () -> Unit) {
        if (row.isDead) openReplace(row, nav) else play()
    }

    /** Closes the sheet (the veil, Escape, or an entry that did its job). */
    fun close() {
        current.value = null
    }

    /**
     * Closes [request]'s sheet only while it is still the one drawn. A write
     * outlives its sheet (`NzWrites`) and closes it when it answers: by then the
     * person may have opened another title's menu, which must stay open.
     */
    fun close(request: Request) {
        if (current.value === request) current.value = null
    }

    /**
     * "Lire ensuite" — what a row's **swipe right** does (`webapp.md`: the row
     * follows the finger and a release past 72 dp queues it; `TrackRowView`'s
     * `onSwipeQueue` is the gesture, this is the verb every list passes it).
     */
    fun queueNext(row: TrackRow) {
        player()?.playNext(row)
        NzToasts.show("Lira ensuite « ${row.title} »")
    }

    /** The app's ONE player, or `null` before the core is built. */
    private fun player(): TrackActionPlayer? =
        TrackActionsPlayerHolder.api()?.let(::NzTrackActionPlayer)
}

/**
 * The facts a surface knows about its own rows — the menu's context.
 *
 * The defaults are the SPA's normal case: a locally-owned account looking at its
 * own list. A queue passes `surface = "queue"` with each row's index and the
 * playhead; an episode list passes `episode = true` and its show; a remote control
 * passes `canKeep = false`.
 */
data class TrackActionsContext(
    val surface: String = "list",
    val index: Int? = null,
    val currentIndex: Int? = null,
    val canKeep: Boolean = true,
    val canBrowse: Boolean = true,
    val remote: Boolean = false,
    val downloaded: Boolean = false,
    val episode: Boolean = false,
    val episodePlaying: Boolean = false,
    val channelId: String? = null,
    val offline: Boolean = false,
    val genreTag: Boolean = false,
    val markers: Boolean = false,
    /** Whether the episode was heard to the end, as the surface shows it. */
    val episodeHeard: Boolean = false,
    /**
     * « Marquer comme écouté » (`true`) / « non écouté »: the surface's own
     * writer (the show page updates its row at once). The entry exists only
     * when a surface hands this — one that would not show the change offers none.
     */
    val markHeard: ((Boolean) -> Unit)? = null,
    /**
     * « Marquer cette position »: what the surface does with the playhead. The
     * entry exists only when a surface hands this (the show page, while its
     * episode plays) — never a button that marks nothing.
     */
    val markPosition: (() -> Unit)? = null,
    /**
     * « Retirer de la playlist »: the page's own removal (its list, its undo).
     * The entry exists only when a page hands this, on a playlist one may edit.
     */
    val removeFromPlaylist: (() -> Unit)? = null,
)

/**
 * The sheet's host, placed once by the shell: one menu instance for the whole
 * app, so two lists can never show two menus.
 *
 * It builds the model over the REAL core (`Screens::track_menu` and this lot's
 * writes), the app's ONE player, the platform's share sheet, and the shell's
 * navigator — then draws whichever sheet the state says: the menu, the playlist
 * picker, or the replacement sheet.
 */
@Composable
fun TrackActionsHost(modifier: Modifier = Modifier) {
    val request = TrackActions.currentRequest() ?: return
    val core = NzBridge.core
    val screens = remember(core) { core?.screens() }
    val service = remember(screens) { screens?.let(::NzTrackActionsService) }
    val player = remember { TrackActionsPlayerHolder.api()?.let(::NzTrackActionPlayer) ?: NoTrackActionPlayer }
    val context = LocalContext.current
    val sharer = remember(context) { AndroidSharer(context) }
    val scope = rememberCoroutineScope()
    val downloads = remember(core) { core?.let(::NzTrackDownloads) ?: NoTrackDownloads }
    val creditsSheet = TrackActions.creditsSheet
    val credits = remember(creditsSheet) { creditsSheet != null }
    val genreSheet = TrackActions.genreSheet
    val genreDoor = remember(genreSheet) { genreSheet != null }
    // « Écouter » in the replacement sheet: its own player, one per opening.
    val audition = remember(request) { AndroidClipPreview() }
    val picked = remember(context) { AndroidPickedFiles(context) }
    val scratchDir = remember(context) { java.io.File(context.cacheDir, "preview") }

    if (service == null) {
        // A process whose core could not be built: no sheet rather than one that
        // does nothing; Aide says why (`NzBridge.failure`).
        LaunchedEffect(Unit) { TrackActions.close() }
        return
    }

    // Built on io, not in composition: the builder asks the core for the menu
    // (`track_menu`, the hearts' set), the actor, the store's « téléchargé » and,
    // for a « + », the picker's copy on disk — synchronous FFI that ran on the
    // main thread in the frame of the long press (audit finding 17). The sheet
    // draws once its menu exists, so its first frame is still the menu. Keyed on
    // the request (not `produceState`, whose value outlives its key): a second
    // long press never draws the first title's model for its own request.
    val built = remember(request) { mutableStateOf<TrackActionsModel?>(null) }
    LaunchedEffect(built) {
        built.value = withContext(Dispatchers.IO) {
            TrackActionsModel(
                service = service,
                player = player,
                nav = request.nav,
                sharer = sharer,
                context = menuContext(
                    surface = request.context.surface,
                    index = request.context.index,
                    currentIndex = request.context.currentIndex,
                    canKeep = request.context.canKeep,
                    canBrowse = request.context.canBrowse,
                    remote = request.context.remote,
                    // Asked of the store, not of each caller: a row drawn before its
                    // download finished still reads « Retirer le téléchargement ».
                    downloaded = request.context.downloaded || request.row.downloaded ||
                        downloads.isDownloaded(request.row.id),
                    episode = request.context.episode,
                    episodePlaying = request.context.episodePlaying,
                    channelId = request.context.channelId,
                    // The credits door is the shell's: hidden until it is installed.
                    credits = credits,
                    // Device-local, so every account may download (`trackmenu.js`);
                    // the core leaves it off a remote control.
                    offline = request.context.offline || downloads !== NoTrackDownloads,
                    // The core still asks for an administrator (one library, one model).
                    genreTag = request.context.genreTag || genreDoor,
                    // Offered only with somewhere to put the mark.
                    markers = request.context.markPosition != null,
                    // Offered only where the change shows (the show page's rows).
                    episodeHeard = request.context.episodeHeard.takeIf { request.context.markHeard != null },
                    removable = request.context.removeFromPlaylist != null,
                ),
                scope = scope,
                creditsDoor = credits,
                // This opening's sheet only: a write answering later must not
                // close the next title's menu.
                closeHost = { TrackActions.close(request) },
                downloads = downloads,
                initialRow = request.row,
                markPosition = request.context.markPosition,
                markHeard = request.context.markHeard,
                removeFromPlaylist = request.context.removeFromPlaylist,
                genreDoor = genreDoor,
                audition = audition,
                auditionQuality = { auditionQuality() },
                normalized = {
                    (TrackActionsPlayerHolder.api()?.audio()?.normalization ?: Normalization.OFF) != Normalization.OFF
                },
                auditionScratch = {
                    scratchDir.mkdirs()
                    java.io.File(scratchDir, "candidate.part").path
                },
                pickedFiles = picked,
            ).also { fresh ->
                val queue = request.queue
                when {
                    queue != null -> fresh.openQueueSave(queue)
                    request.picker -> fresh.openPicker()
                    request.replace -> fresh.openReplace()
                    request.share -> fresh.share()
                }
            }
        }
    }
    val model = built.value ?: return
    val state by model.state.collectAsState()
    // The candidate heard never outlives the sheet (a back gesture, a rotation).
    DisposableEffect(model) {
        onDispose {
            model.stopAudition()
            audition.release()
        }
    }
    val currentModel by rememberUpdatedState(model)
    val pickFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) currentModel.replaceWithFile(uri.toString())
    }

    val subject = state.credits
    if (creditsSheet != null && subject != null) {
        // MB7's own sheet, over the screen the menu came from: one component for
        // the full-screen player's « À propos » and for this menu.
        creditsSheet.invoke(subject) { model.dismissCredits() }
        return
    }

    val genreSubject = state.genre
    if (genreSheet != null && genreSubject != null) {
        genreSheet.invoke(genreSubject) { model.dismissGenre() }
        return
    }

    when (state.sheet) {
        // A « + » opens the picker: the menu's first frame must not flash first.
        TrackActionsModel.Sheet.Menu -> if (!request.picker) TrackMenuSheet(
            state = state,
            onRun = model::run,
            onToggleSub = model::toggleSub,
            onDismiss = model::close,
            modifier = modifier,
        )
        TrackActionsModel.Sheet.Picker -> PlaylistPickerSheet(
            state = state,
            onFilter = model::filter,
            onPick = { choice -> model.addToPlaylist(choice.id, choice.title) },
            onCreate = model::createPlaylist,
            onStartCreating = model::startCreating,
            onCancelCreating = model::cancelCreating,
            onName = model::namePlaylist,
            onRetry = model::loadPicker,
            onDismiss = if (request.picker) model::close else model::backToMenu,
            modifier = modifier,
        )
        TrackActionsModel.Sheet.Share -> TrackShareHost(
            row = state.row,
            screens = screens,
            sharer = model.sharer,
            onClose = model::close,
            modifier = modifier,
        )
        TrackActionsModel.Sheet.Replace -> ReplaceSheet(
            state = state,
            onSearch = model::searchReplace,
            onFallbacks = model::searchFallbacks,
            onCommit = model::commitReplace,
            onDelete = model::deleteTarget,
            onRetry = model::retryCandidates,
            onDismiss = if (request.replace) model::close else model::backToMenu,
            onAudition = model::toggleAudition,
            onImport = {
                try {
                    // `accept="audio/*,.mp3,.flac,.m4a,.ogg,.opus,.wav"`.
                    pickFile.launch(arrayOf("audio/*"))
                } catch (e: ActivityNotFoundException) {
                    NzToasts.show("Aucune application ne peut choisir un fichier sur cet appareil.")
                }
            },
            modifier = modifier,
        )
    }
}

/**
 * The share sheet over the real core: the link through `Screens`, the file
 * through the process's [ShareFiles], « Télécharger » through the Storage Access
 * Framework (the person picks where; no storage permission).
 */
@Composable
private fun TrackShareHost(
    row: TrackRow,
    screens: Screens?,
    sharer: TrackActionSharer,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val port = remember(screens) { screens?.let(::NzSharePort) } ?: return
    val files = remember(context) { ShareFiles.get(context) }
    val scope = rememberCoroutineScope()
    val model = remember(row.id, port) {
        ShareSheetModel(
            row = row,
            port = port,
            files = files,
            sharer = sharer,
            copy = { text -> copyToClipboard(context, text) },
            scope = scope,
            preview = AndroidClipPreview(),
            choices = SharedLastChoices(context),
            playhead = {
                val player = TrackActionsPlayerHolder.api()
                val now = player?.snapshot()?.current
                if (now != null && (now.id == row.id || now.key == row.id)) player.position().positionS else null
            },
            pauseMain = { TrackActionsPlayerHolder.api()?.command(PlayerCommand.Pause, 0uL) },
            normalized = {
                (TrackActionsPlayerHolder.api()?.audio()?.normalization ?: Normalization.OFF) != Normalization.OFF
            },
            level = { gain -> previewVolume(gain) },
        )
    }
    // The preview's player never outlives the sheet (a back gesture, a rotation).
    DisposableEffect(model) { onDispose { model.close() } }
    val state by model.state.collectAsState()
    val job by files.state.collectAsState()
    val currentModel by rememberUpdatedState(model)
    val saveAs = rememberLauncherForActivityResult(CreateShareDocument()) { uri ->
        if (uri != null) currentModel.save(uri.toString())
    }
    val close = {
        model.close()
        onClose()
    }
    ShareSheet(
        model = model,
        state = state,
        preparing = job != null,
        actions = ShareSheetActions(
            setMode = model::setMode,
            setFormat = model::setFormat,
            copy = model::copyLink,
            shareLink = model::shareLink,
            askRevoke = model::askRevoke,
            cancelRevoke = model::cancelRevoke,
            revoke = model::revoke,
            download = {
                try {
                    saveAs.launch(model.fileName())
                } catch (e: ActivityNotFoundException) {
                    NzToasts.show("Aucune application ne peut enregistrer le fichier sur cet appareil.")
                }
            },
            send = model::send,
            dismiss = close,
            setClipFormat = model::setClipFormat,
            setSelection = model::setSelection,
            setCursor = model::setCursor,
            edgeToCursor = model::edgeToCursor,
            togglePreview = model::togglePreview,
        ),
        modifier = modifier,
    )
}

/** `CreateDocument` whose MIME type follows the file's extension (FLAC, MP3, AAC). */
private class CreateShareDocument : ActivityResultContracts.CreateDocument("audio/*") {
    override fun createIntent(context: Context, input: String): Intent =
        super.createIntent(context, input).setType(shareMime(input))
}

private fun copyToClipboard(context: Context, text: String): Boolean = runCatching {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
    clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Lien de partage", text))
}.isSuccess

/**
 * The platform's share sheet: what "Partager…" hands the address to.
 *
 * A share is an INTENT, never a copy to the log (the ARL rule's spirit: a link is
 * the person's to send). `FLAG_ACTIVITY_NEW_TASK` because the context a Compose
 * host sees is not always an Activity.
 */
class AndroidSharer(private val context: Context) : TrackActionSharer {
    override fun share(text: String, title: String) {
        val send = Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, text)
        val chooser = Intent.createChooser(send, title)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(chooser) }
    }
}

/**
 * The `q` a candidate is heard at (`replace.js`: `get(quality)`, the quality
 * the person listens at): `null` — no `q`, the FLAC — for « FLAC » and for
 * « Auto », whose rung the web has no counterpart for.
 */
internal fun auditionQuality(): String? {
    val quality = runCatching { TrackActionsPlayerHolder.api()?.audio()?.quality }.getOrNull()
    return when (quality) {
        uniffi.nz_ffi.Quality.OPUS320 -> "OPUS_320"
        uniffi.nz_ffi.Quality.OPUS256 -> "OPUS_256"
        uniffi.nz_ffi.Quality.OPUS192 -> "OPUS_192"
        uniffi.nz_ffi.Quality.OPUS128 -> "OPUS_128"
        uniffi.nz_ffi.Quality.OPUS64 -> "OPUS_64"
        else -> null
    }
}

/**
 * The share preview's volume (`ShareSheet.svelte`: `preview.volume` follows the
 * player's volume and mute, and the audio graph normalizes it like the player):
 * the player's own level times `previewLevel` of the title's loudness at the
 * player's normalization (`loudness.js#normalizationGain`, in the core).
 */
internal fun previewVolume(gain: Double?): Float {
    val player = TrackActionsPlayerHolder.api() ?: return 1f
    val now = runCatching { player.snapshot() }.getOrNull()
    val volume = if (now == null) 1f else if (now.muted) 0f else now.volume
    val normalization = runCatching { player.audio().normalization }.getOrDefault(Normalization.OFF)
    val factor = runCatching { uniffi.nz_ffi.previewLevel(gain, normalization) }.getOrDefault(1.0)
    return (volume * factor.toFloat()).coerceIn(0f, 1f)
}
