package fr.neezer.mobile.feature.trackactions

import fr.neezer.mobile.bridge.NzErrors
import fr.neezer.mobile.bridge.NzLikes
import fr.neezer.mobile.bridge.NzNavigator
import fr.neezer.mobile.bridge.NzWrites
import fr.neezer.mobile.designsystem.NzToasts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.nz_ffi.AppLink
import uniffi.nz_ffi.DislikeArtistHint
import uniffi.nz_ffi.MenuAction
import uniffi.nz_ffi.MenuEntry
import uniffi.nz_ffi.MenuContext
import uniffi.nz_ffi.MenuItem
import uniffi.nz_ffi.MutationReport
import uniffi.nz_ffi.NzException
import uniffi.nz_ffi.PlaylistChoice
import uniffi.nz_ffi.ReplaceCandidate
import uniffi.nz_ffi.TrackRow

/**
 * The track menu's state machine (lot MB10), `webapp/src/lib/trackmenu.js` +
 * `lib/actions.js` + `PlaylistPicker.svelte` + `ReplaceSheet.svelte` PORTED.
 *
 * - **The menu is built by the core**, never here: `open()` asks
 *   `Screens::track_menu` once (0 requests, 0 sockets) and draws what it is
 *   handed. A like flips the row the builder reads, so the next opening shows
 *   "Retirer des favoris" without a second request.
 * - **A write answers first, then talks.** The heart and the thumb set the state
 *   before their request and roll back with a toast whose "Réessayer" runs the
 *   same call again — `webapp.md`'s rule and the desktop's.
 * - **The picker paints the copy, then asks** (`cachedPlaylists()` then
 *   `playlists()`): a warm opening costs 0 requests, a dead link keeps the list
 *   with « Hors ligne · version mémorisée », and no copy is a `LoadFailed` with
 *   the cause and "Réessayer".
 * - **A ticket is an action, not a stored membership** (the SPA's note): the box
 *   shows what THIS opening added, and ticking twice never adds twice.
 * - **The replacement sheet listens before it commits**, and the rewrite is the
 *   server's job: the sheet polls [`MutationReport`] and names the playlist and
 *   favourites counts, or the cause.
 */
class TrackActionsModel(
    private val service: TrackActionsService,
    private val player: TrackActionPlayer,
    private val nav: NzNavigator,
    /** The platform's share sheet, which the share sheet's « Partager le lien » hands to. */
    val sharer: TrackActionSharer,
    private val context: MenuContext,
    /** The sheet's own scope: the READS that die with it (the picker's list, the candidates). */
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /**
     * Where the WRITES run, and the server job they start is watched: a scope
     * that outlives the sheet. On the sheet's scope a « Je n'aime pas » toast's
     * « Annuler » ran on a dead scope, a tick in the picker followed by a swipe
     * down cancelled the add mid-flight, and « Mis à jour dans 2 playlists »
     * never came (audit 2026-12-03, finding 4).
     */
    private val writes: CoroutineScope = NzWrites.scope,
    private val toast: (String, String?, (() -> Unit)?) -> Unit = { text, label, run ->
        NzToasts.show(text, label, run)
    },
    /**
     * The French sentence of a failure. `NzErrors.text` is the app's ONE register
     * (`nz_error_text` in Rust), and it is a port here because it is the only call
     * of the FFI surface a JVM test cannot make: `nzErrorText` reads the native
     * library, and a test that fails a fake's promise must still see its toast.
     */
    private val causeText: (Throwable) -> String = { NzErrors.text(it) },
    /** Whether the shell installed the credits sheet's door (MB7's component). */
    private val creditsDoor: Boolean = false,
    private val closeHost: () -> Unit = {},
    /** One title's download (`track:<id>`), the same queue as an album's. */
    private val downloads: TrackDownloads = NoTrackDownloads,
    /**
     * The row this opening is about. The menu is built in the constructor, so the
     * sheet's very first frame is the menu — not a title with no entries.
     */
    initialRow: TrackRow? = null,
    /** « Marquer cette position »: the surface's own writer (the show page's). */
    private val markPosition: (() -> Unit)? = null,
    /** « Marquer comme écouté / non écouté »: the surface's own writer. */
    private val markHeard: ((Boolean) -> Unit)? = null,
    /** Whether the shell installed the genre sheet's door (MB18's component). */
    private val genreDoor: Boolean = false,
    /** The pause between two reads of a server job (a test asks for 0). */
    private val watchBeatMs: Long = WATCH_BEAT_MS,
    /**
     * « Écouter »'s own player (`replace.js`'s dedicated `Audio` element): never
     * the app's queue, so a candidate heard neither hijacks nor is hijacked by
     * what is playing. [NoClipPreview] (a test, a host without it) hides the button.
     */
    private val audition: ClipPreview = NoClipPreview,
    /** The `q` the person listens at (`get(quality)`); `null` is the FLAC, no `q`. */
    private val auditionQuality: () -> String? = { null },
    /** Whether the player normalizes (`get(normalization) !== "off"`). */
    private val normalized: () -> Boolean = { false },
    /** Where a candidate's stream lands: app-private, replaced by the next one. */
    private val auditionScratch: () -> String = { "" },
    /** « Importer mon fichier »: the picked document as an app-private file. */
    private val pickedFiles: PickedFiles = NoPickedFiles,
    /** How often a candidate heard is checked for its end (`ended`). */
    private val auditionTickMs: Long = AUDITION_TICK_MS,
) {
    /** Which sheet the one host is drawing. */
    enum class Sheet { Menu, Picker, Replace, Share }

    /** The picker's own state (`PlaylistPicker.svelte`). */
    data class Picker(
        /** The writable lists, `null` while the first answer is on its way. */
        val lists: List<PlaylistChoice>? = null,
        /** What is shown is the device's copy (offline, or a refresh that failed). */
        val stale: Boolean = false,
        /** Why the list could not be read at all. */
        val error: String? = null,
        val query: String = "",
        /** The ids this opening added: the tick, and the "never twice" rule. */
        val added: Set<String> = emptySet(),
        val creating: Boolean = false,
        val name: String = "",
        val busy: Boolean = false,
        /**
         * « Enregistrer la file en playlist » (`PlaylistPicker.svelte`'s `queue`
         * mode): the queue's keys IN ORDER, or `null` in the add-a-title mode.
         */
        val queue: List<String>? = null,
    ) {
        /** `editableList`: a viewer's list is not a target. */
        val targets: List<PlaylistChoice>
            get() = (lists ?: emptyList()).filter { it.editable }

        /** `filterList` + the « récente » row pinned first. */
        val shown: List<PlaylistChoice>
            get() {
                var list = targets
                val term = query.trim().lowercase()
                if (term.isNotEmpty()) {
                    list = list.filter { it.title.lowercase().contains(term) }
                }
                val at = list.indexOfFirst { it.recent }
                if (at > 0) {
                    list = listOf(list[at]) + list.take(at) + list.drop(at + 1)
                }
                return list
            }

        /** `manyPlaylists`: the filter only appears past six lists. */
        val filterShown: Boolean get() = targets.size > 6

        /** `suggestName`: "Ma playlist 8" for eight playlists, never an existing name. */
        val suggestion: String
            get() {
                val used = (lists ?: emptyList()).map { it.title.trim().lowercase() }.toSet()
                var n = (lists?.size ?: 0) + 1
                while (used.contains("ma playlist $n")) n++
                return "Ma playlist $n"
            }
    }

    /** The replacement sheet's own state (`ReplaceSheet.svelte`). */
    data class Replace(
        val candidates: List<ReplaceCandidate> = emptyList(),
        val loading: Boolean = true,
        /** Why the candidates could not be read (the sheet's line, not a toast). */
        val error: String? = null,
        /** The query the server actually searched. */
        val query: String = "",
        /** The search box's text. */
        val searched: String = "",
        /** The fallback source that answered unprompted. */
        val fallbackAuto: String? = null,
        val fallbacksAsked: Boolean = false,
        val fallbacksLoading: Boolean = false,
        val fallbacksFailed: Boolean = false,
        val busy: Boolean = false,
        /** "Supprimer ce titre" asks once before it deletes. */
        val confirming: Boolean = false,
        /** The candidate heard (`previewing`, its key), or `null`. */
        val previewing: String? = null,
        /** « Import… »: the person's own file is going up. */
        val uploading: Boolean = false,
        /** Whether « Écouter » exists (a player to hear it with). */
        val canAudition: Boolean = false,
        /** Whether « Importer mon fichier » exists (a picker to choose it with). */
        val canImport: Boolean = false,
    )

    data class State(
        val row: TrackRow,
        val entries: List<MenuEntry> = emptyList(),
        val liked: Boolean = false,
        val disliked: Boolean = false,
        val sheet: Sheet = Sheet.Menu,
        val picker: Picker? = null,
        val replace: Replace? = null,
        /** The credits sheet's subject, when the shell installed its door. */
        val credits: TrackRow? = null,
        /** The genre sheet's subject (« Étiqueter le genre… »), when its door exists. */
        val genre: TrackRow? = null,
        /** The host draws nothing once this is true. */
        val closed: Boolean = false,
        /** The open accordion's label, if any (`openSub` in the SPA). */
        val expanded: String? = null,
    )

    private val _state = MutableStateFlow(
        State(row = TrackRow(
            key = "",
            id = "",
            title = "",
            artists = "",
            album = "",
            albumId = null,
            durationS = 0u,
            cover = null,
            explicit = false,
            liked = false,
            disliked = false,
            unavailable = false,
            downloaded = false,
            source = "",
            position = 0u,
        )),
    )
    val state: StateFlow<State> = _state.asStateFlow()

    init {
        if (initialRow != null) open(initialRow)
    }

    private var pickerJob: Job? = null
    private var replaceJob: Job? = null
    private var jobWatch: Job? = null

    /**
     * The writes the menu started and that have not answered. The menu stays up
     * (unchanged) until the answer, so the same tap twice must not be two requests —
     * « Ajouter à « X » » twice added the title twice (audit MOBILEKT09-02).
     */
    private val inFlight = mutableSetOf<String>()

    /** Whether the credits sheet's door exists on this build (MB7's component). */
    val hasCreditsDoor: Boolean get() = creditsDoor

    // -- opening --------------------------------------------------------------

    /**
     * Opens the menu of [row]: one call to the core, no request, no socket.
     *
     * The row is put in the state FIRST, so the context the builder reads (a
     * downloaded title, a queue index) is this row's and not the default one's.
     */
    fun open(row: TrackRow) {
        // The hearts' truth, not the flag the row had when its list was read.
        _state.value = State(row = row, liked = NzLikes.liked(row.key, row.liked), disliked = row.disliked)
        val merged = mergedContext()
        val entries = runCatching { service.menu(row, merged) }.getOrDefault(emptyList())
        _state.update { it.copy(entries = entries) }
    }

    /**
     * The context the builder reads, with the platform's facts filled in (the
     * admin flag from the restored session, the last playlist used, and whether
     * the credits sheet's door exists). Public so a test asserts what a surface's
     * facts became, and so a later lot can print it.
     */
    fun mergedContext(): MenuContext {
        val actor = runCatching { service.actor() }.getOrNull()
        val admin = actor?.admin ?: context.admin
        val last = actor?.lastPlaylist
        return MenuContext(
            surface = context.surface,
            index = context.index,
            currentIndex = context.currentIndex,
            canKeep = context.canKeep,
            canBrowse = context.canBrowse,
            admin = admin,
            remote = context.remote,
            downloaded = context.downloaded || _state.value.row.downloaded,
            lastPlaylistId = last?.id ?: context.lastPlaylistId,
            lastPlaylistTitle = last?.title ?: context.lastPlaylistTitle,
            lastPlaylistEditable = last?.editable ?: context.lastPlaylistEditable,
            artists = context.artists,
            episode = context.episode,
            episodePlaying = context.episodePlaying,
            channelId = context.channelId,
            credits = context.credits && hasCreditsDoor,
            offline = context.offline,
            genreTag = context.genreTag && genreDoor,
            markers = context.markers,
            episodeHeard = context.episodeHeard,
            loanOwner = context.loanOwner,
        )
    }

    /**
     * Closes the whole host (Escape, the veil, or an entry that did its job).
     * The reads stop with it; a write and the job it started do not — they run
     * on [writes] and still say what they did.
     */
    fun close() {
        pickerJob?.cancel()
        replaceJob?.cancel()
        stopAudition()
        _state.update { it.copy(closed = true) }
        closeHost()
    }

    /** The accordion: one submenu open at a time, and a second tap closes it. */
    fun toggleSub(item: MenuItem) {
        if (item.sub.isEmpty()) return
        _state.update { state ->
            state.copy(expanded = if (state.expanded == item.label) null else item.label)
        }
    }

    // -- running an entry -----------------------------------------------------

    /**
     * Runs one entry. The menu closes first — the SPA's `run()` — and an entry
     * that opens a sheet reopens the host on that sheet.
     */
    fun run(action: MenuAction) {
        val row = _state.value.row
        when (action) {
            is MenuAction.PlayNext -> {
                player.playNext(row)
                toast("Lira ensuite « ${row.title} »", null, null)
                close()
            }
            is MenuAction.AddToQueue -> {
                player.addToQueue(row)
                toast("Ajouté à la file", null, null)
                close()
            }
            is MenuAction.LoanPlayNext, is MenuAction.LoanAddToQueue -> {
                val next = action is MenuAction.LoanPlayNext
                val owner = context.loanOwner.orEmpty()
                if (fr.neezer.mobile.bridge.NzLoan.send(listOf(row), next)) {
                    toast(
                        if (next) "Lira ensuite « ${row.title} » chez $owner" else "Ajouté à la file de $owner",
                        null,
                        null,
                    )
                } else {
                    toast("Le contrôle du lecteur de $owner est terminé", null, null)
                }
                close()
            }
            is MenuAction.RemoveFromQueue -> {
                val at = context.index?.toInt() ?: row.position.toInt()
                player.removeFromQueue(action.key, at)
                close()
            }
            is MenuAction.AddToLastPlaylist ->
                addToPlaylist(action.playlistId, action.title)
            is MenuAction.OpenPlaylistPicker -> openPicker()
            is MenuAction.OpenReplace -> openReplace()
            is MenuAction.Share -> share()
            is MenuAction.StartRadio -> {
                player.startRadio(row)
                close()
            }
            is MenuAction.Favorite -> setFavorite(action.on)
            is MenuAction.Dislike -> setDislike(action.on)
            is MenuAction.OpenCredits -> {
                if (creditsDoor) {
                    // The host draws MB7's sheet over this screen; the menu steps
                    // aside until it is dismissed (`TrackCreditsHost`'s contract).
                    _state.update { it.copy(credits = row) }
                } else {
                    // The gate hides this entry; reaching here means a surface
                    // passed its own context, and a silent no-op would be a bug.
                    toast("Les crédits ne sont pas encore disponibles ici", null, null)
                    close()
                }
            }
            is MenuAction.GoToArtist -> {
                close()
                nav.go(AppLink.Artist(action.id))
            }
            is MenuAction.GoToAlbum -> {
                close()
                nav.go(AppLink.Album(action.id))
            }
            is MenuAction.OpenPodcast -> {
                close()
                nav.go(AppLink.Podcast(action.id))
            }
            is MenuAction.Download -> download(action.quality)
            is MenuAction.Undownload -> undownload()
            is MenuAction.MarkPosition -> {
                val mark = markPosition
                if (mark != null) {
                    // The show page's `addMarkerAt`: it says « Marqueur ajouté à
                    // 12:34 » itself, or why the server refused it.
                    mark()
                } else {
                    toast("Cette action arrivera dans une prochaine version", null, null)
                }
                close()
            }
            is MenuAction.MarkHeard -> {
                // The surface writes (the player's mirror, then the server) and
                // repaints its row; the change on screen is the answer.
                markHeard?.invoke(action.on)
                    ?: toast("Cette action arrivera dans une prochaine version", null, null)
                close()
            }
            is MenuAction.TagGenre -> if (genreDoor) {
                // MB18's sheet over this screen; the menu steps aside until it
                // is dismissed, as the credits sheet does.
                _state.update { it.copy(genre = row) }
            } else {
                // Gated off until its lot lands (MB15, MB13, MB18): a button
                // that does nothing is a bug, so saying so is the honest path.
                toast("Cette action arrivera dans une prochaine version", null, null)
                close()
            }
        }
    }

    // -- one title's download --------------------------------------------------

    /**
     * `lib/actions.js#downloadTrackTo`: « Téléchargement de « X »… » at once, the
     * set queued in the background (`Bulk`: it waits on what is playing). The
     * progress and a failure's cause are the downloads' own (their listener and
     * Réglages → Téléchargements); a refused queueing says why here, with
     * « Réessayer ».
     */
    fun download(quality: String?) {
        val row = _state.value.row
        close()
        toast("Téléchargement de « ${row.title} »…", null, null)
        writes.launch {
            try {
                withContext(io) { downloads.download(row, quality.orEmpty()) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast("Téléchargement refusé : ${causeText(e)}", "Réessayer") { download(quality) }
            }
        }
    }

    /** `lib/actions.js#undownloadTrack`: the file off the device, then « Téléchargement retiré ». */
    fun undownload() {
        val row = _state.value.row
        close()
        writes.launch {
            try {
                withContext(io) { downloads.remove(row.id) }
                toast("Téléchargement retiré", null, null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast("Retrait impossible : ${causeText(e)}", "Réessayer") { undownload() }
            }
        }
    }

    // -- the heart and the thumb ---------------------------------------------

    /** `lib/actions.js#toggleFavorite`: state first, one request, rollback + « Réessayer ». */
    fun setFavorite(on: Boolean) {
        val row = _state.value.row
        val tag = "fav:$on:${row.key}"
        if (!inFlight.add(tag)) return
        _state.update { it.copy(liked = on) }
        // Every heart of this title follows in the same frame (`stores.js#favorites`).
        NzLikes.touch(row.key, on)
        writes.launch {
            try {
                withContext(io) { if (on) service.like(row.key) else service.unlike(row.key) }
                toast(if (on) "Ajouté aux favoris" else "Retiré des favoris", null, null)
                close()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(liked = !on) }
                if (NzLikes.liked(row.key, on) == on) NzLikes.touch(row.key, !on)
                toast(
                    "Échec de la mise à jour du favori : ${causeText(e)}",
                    "Réessayer",
                ) { setFavorite(on) }
            } finally {
                inFlight.remove(tag)
            }
        }
    }

    /**
     * `lib/actions.js#toggleDislike`. Optimistic, with "Annuler" in the toast: a
     * third title of one artist offers to stop recommending the artist — the
     * server's `artist_hint`, posted back to `/api/discover/mute`, the same two
     * requests as the SPA's.
     *
     * Disliking the title PLAYING in a queue the server generated (the Flow, a
     * radio, a mix) skips it at once, before the request (`GENERATED`: « not this
     * one », Pandora's thumbs down); in an album or a playlist the person chose
     * it, and it plays on.
     */
    fun setDislike(on: Boolean) = dislike(on, quiet = false)

    /**
     * The dislike toast's « Annuler »: `toggleDislike(track, { quiet: true })` —
     * the write back, and no toast of its own when it lands (the SPA's). A
     * refusal still says so.
     */
    fun undoDislike() = dislike(false, quiet = true)

    /** [row] is captured by the toast's « Annuler »: the title disliked, whatever opened since. */
    private fun dislike(on: Boolean, quiet: Boolean, row: TrackRow = _state.value.row) {
        val tag = "dislike:$on:${row.key}"
        if (!inFlight.add(tag)) return
        _state.update { it.copy(disliked = on) }
        val skipped = on && runCatching { player.skipIfGenerated(row) }.getOrDefault(false)
        writes.launch {
            try {
                val hint = withContext(io) {
                    if (on) service.dislike(row.key) else service.undislike(row.key).let { null }
                }
                if (quiet) {
                    // The undo: nothing to say.
                } else if (hint != null) {
                    toast("${hint.count} titres de ${hint.name} que vous n'aimez pas", "Ne plus le recommander") {
                        muteArtist(hint)
                    }
                } else if (on) {
                    toast(
                        if (skipped) "Titre passé, il ne sera plus proposé" else "Ce titre ne sera plus proposé",
                        "Annuler",
                    ) { dislike(false, quiet = true, row = row) }
                } else {
                    toast("Ce titre peut de nouveau être proposé", null, null)
                }
                close()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(disliked = !on) }
                val what = if (on) "Le titre n'a pas pu être écarté" else "Le titre n'a pas pu être rétabli"
                toast("$what : ${causeText(e)}.", "Réessayer") { dislike(on, quiet, row) }
            } finally {
                inFlight.remove(tag)
            }
        }
    }

    /** « Ne plus le recommander » — the SPA's sentences, success and failure. */
    private fun muteArtist(hint: DislikeArtistHint) {
        writes.launch {
            try {
                withContext(io) { service.muteArtist(hint.provider, hint.id) }
                toast("${hint.name} ne sera plus recommandé", null, null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast(
                    "${hint.name} n'a pas pu être écarté des recommandations : ${causeText(e)}.",
                    "Réessayer",
                ) { muteArtist(hint) }
            }
        }
    }

    // -- the playlist picker --------------------------------------------------

    /** Opens the picker: the copy paints at once, the answer replaces it. */
    fun openPicker() {
        _state.update { it.copy(sheet = Sheet.Picker, picker = Picker()) }
        readPicker(withCopy = true)
    }

    /**
     * The queue mode: the name form at once (no list to tick), over the lists so
     * the suggested name never repeats one (`suggestName`).
     */
    fun openQueueSave(keys: List<String>) {
        _state.update {
            it.copy(sheet = Sheet.Picker, picker = Picker(queue = keys.filter(String::isNotEmpty), creating = true))
        }
        readPicker(withCopy = true)
    }

    /** `PlaylistPicker.svelte#loadList` — one request, or the copy kept with a cause. */
    fun loadPicker() = readPicker(withCopy = false)

    /**
     * The device's copy first when [withCopy] (a disk read: on [io], never on
     * the main thread — audit finding 17), then the one request.
     */
    private fun readPicker(withCopy: Boolean) {
        pickerJob?.cancel()
        _state.update { state ->
            state.copy(picker = (state.picker ?: Picker()).copy(error = null))
        }
        pickerJob = scope.launch {
            if (withCopy) {
                val cached = withContext(io) { runCatching { service.cachedPlaylists() }.getOrNull() }
                if (cached != null) {
                    _state.update { state ->
                        val picker = state.picker
                        if (picker == null || picker.lists != null) state
                        else state.copy(picker = picker.copy(lists = cached, stale = true))
                    }
                }
            }
            try {
                val lists = withContext(io) { service.playlists() }
                _state.update { state ->
                    state.copy(picker = state.picker?.copy(lists = lists, stale = false, error = null))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val kept = _state.value.picker?.lists
                _state.update { state ->
                    state.copy(
                        picker = state.picker?.copy(
                            lists = kept,
                            stale = kept != null,
                            error = if (kept == null) causeText(e) else null,
                        ),
                    )
                }
            }
        }
    }

    fun filter(query: String) {
        _state.update { it.copy(picker = it.picker?.copy(query = query)) }
    }

    /** The create form's field, and its two doors. */
    fun startCreating() {
        _state.update { it.copy(picker = it.picker?.copy(creating = true, name = "")) }
    }

    fun cancelCreating() {
        _state.update { it.copy(picker = it.picker?.copy(creating = false, name = "")) }
    }

    fun namePlaylist(name: String) {
        _state.update { it.copy(picker = it.picker?.copy(name = name)) }
    }

    /**
     * A tick is the action: it adds NOW, and a refusal unticks. Also the menu's
     * « Ajouter à « X » » (the last playlist used), which has no picker: it used
     * to return here and the entry did nothing.
     */
    fun addToPlaylist(playlistId: String, title: String) {
        val picker = _state.value.picker
        if (picker != null && (picker.busy || picker.added.contains(playlistId))) return
        val key = _state.value.row.key
        val tag = "add:$playlistId:$key"
        if (!inFlight.add(tag)) return
        _state.update { state ->
            state.copy(picker = state.picker?.copy(added = state.picker.added + playlistId))
        }
        writes.launch {
            try {
                withContext(io) { service.addToPlaylist(playlistId, title, listOf(key)) }
                toast("Ajouté à « $title »", null, null)
                close()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { state ->
                    state.copy(picker = state.picker?.copy(added = state.picker.added - playlistId))
                }
                toast("Échec de l'ajout à « $title » : ${causeText(e)}", "Réessayer") {
                    addToPlaylist(playlistId, title)
                }
            } finally {
                inFlight.remove(tag)
            }
        }
    }

    /**
     * `createPlaylistFrom(title, [trackRef])` — one request, and only the answer
     * closes the sheet (the SPA's own rule: the server decides the rows).
     */
    fun createPlaylist() {
        val picker = _state.value.picker ?: return
        if (picker.busy) return
        val name = (picker.name.trim().ifEmpty { picker.suggestion }).trim()
        if (name.isEmpty()) return
        val queue = picker.queue
        if (queue != null) {
            saveQueue(name, queue)
            return
        }
        val key = _state.value.row.key
        _state.update { state -> state.copy(picker = state.picker?.copy(busy = true)) }
        writes.launch {
            try {
                withContext(io) { service.createPlaylist(name, listOf(key)) }
                toast("Ajouté à « $name »", null, null)
                close()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { state -> state.copy(picker = state.picker?.copy(busy = false)) }
                toast("Impossible de créer « $name » : ${causeText(e)}", "Réessayer") {
                    createPlaylist()
                }
            }
        }
    }

    /**
     * `saveQueueAsPlaylist`: the queue's titles, in order, become a new playlist
     * in ONE request; only the answer closes the sheet.
     */
    private fun saveQueue(name: String, keys: List<String>) {
        if (keys.isEmpty()) return
        _state.update { state -> state.copy(picker = state.picker?.copy(busy = true)) }
        writes.launch {
            try {
                withContext(io) { service.createPlaylist(name, keys) }
                val count = "${keys.size} titre" + if (keys.size > 1) "s" else ""
                toast("File enregistrée dans « $name » · $count", null, null)
                close()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { state -> state.copy(picker = state.picker?.copy(busy = false)) }
                toast("Impossible d'enregistrer la file dans « $name » : ${causeText(e)}", "Réessayer") {
                    createPlaylist()
                }
            }
        }
    }

    // -- the replacement sheet ------------------------------------------------

    /** Opens the sheet and reads its candidates (ONE request). */
    fun openReplace() {
        val replace = Replace(canAudition = audition !== NoClipPreview, canImport = pickedFiles !== NoPickedFiles)
        _state.update { it.copy(sheet = Sheet.Replace, replace = replace) }
        loadCandidates("", false)
    }

    /** The search box's "Chercher": a typed query replaces the server's own. */
    fun searchReplace(query: String) {
        val text = query.trim().replace(Regex("\\s+"), " ")
        if (text.isEmpty()) return
        _state.update { it.copy(replace = it.replace?.copy(searched = text)) }
        loadCandidates(text, false)
    }

    /** "Chercher aussi sur …": the fallback sources, on request. */
    fun searchFallbacks() {
        val current = _state.value.replace ?: return
        if (current.fallbacksLoading || current.fallbacksAsked) return
        loadCandidates(current.searched, true)
    }

    /** "Réessayer" of a candidates read that failed. */
    fun retryCandidates() {
        val current = _state.value.replace ?: return
        _state.update { it.copy(replace = current.copy(error = null, loading = true)) }
        loadCandidates(current.searched, false)
    }

    private fun loadCandidates(query: String, fallbacks: Boolean) {
        replaceJob?.cancel()
        replaceGeneration += 1
        val generation = replaceGeneration
        val row = _state.value.row
        _state.update { state ->
            state.copy(
                replace = state.replace?.copy(
                    loading = !fallbacks,
                    error = null,
                    fallbacksLoading = fallbacks,
                ),
            )
        }
        replaceJob = scope.launch {
            try {
                val answer = withContext(io) {
                    service.replaceCandidates(row.key, query, fallbacks)
                }
                if (generation != replaceGeneration) return@launch
                _state.update { state ->
                    val current = state.replace ?: return@update state
                    val merged = if (fallbacks) {
                        val have = current.candidates.map { it.key }.toSet()
                        current.candidates + answer.candidates.filter { !have.contains(it.key) }
                    } else {
                        answer.candidates
                    }
                    state.copy(
                        replace = current.copy(
                            candidates = merged,
                            loading = false,
                            error = null,
                            query = answer.query,
                            searched = current.searched.ifEmpty { answer.query },
                            fallbackAuto = answer.fallbackAuto ?: current.fallbackAuto,
                            fallbacksAsked = current.fallbacksAsked || fallbacks,
                            fallbacksLoading = false,
                            fallbacksFailed = false,
                        ),
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (generation != replaceGeneration) return@launch
                _state.update { state ->
                    val current = state.replace ?: return@update state
                    state.copy(
                        replace = current.copy(
                            loading = false,
                            fallbacksLoading = false,
                            error = if (fallbacks) null else causeText(e),
                            fallbacksFailed = fallbacks,
                        ),
                    )
                }
            }
        }
    }

    private var replaceGeneration = 0

    /** "Remplacer" on one candidate: one request, then the server's job. */
    fun commitReplace(candidate: ReplaceCandidate) {
        val current = _state.value.replace ?: return
        if (current.busy) return
        val row = _state.value.row
        // `applyReplacement` → `stopPreview()`: the candidate heard stops first.
        stopAudition()
        _state.update { it.copy(replace = it.replace?.copy(busy = true)) }
        writes.launch {
            try {
                val report = withContext(io) { service.replace(row.key, candidate.id) }
                replaced(report, candidate.title, row)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { state -> state.copy(replace = state.replace?.copy(busy = false)) }
                toast("Le remplacement a échoué : ${causeText(e)}", "Réessayer") {
                    commitReplace(candidate)
                }
            }
        }
    }

    /** A replacement the server accepted: said, then its job followed. */
    private fun replaced(report: MutationReport, title: String, row: TrackRow) {
        val job = report.job
        if (job == null) {
            toast("« $title » remplace « ${row.title} »", null, null)
            close()
            return
        }
        // The rewrite touched playlists the person cannot see from here
        // yet: say it started, then what it changed (rule 2).
        toast("Remplacement en cours…", null, null)
        watchJob(job, "Le remplacement a échoué côté serveur", service::replaceStatus)
        close()
    }

    // -- hearing a candidate --------------------------------------------------

    private var auditionJob: Job? = null
    private var auditionSource: PreviewSource? = null
    private var auditionGeneration = 0

    /**
     * « Écouter » / « Arrêter l'écoute » (`replace.js#togglePreview`, PORTED):
     * the candidate's `GET /api/stream/<id>[?q=]` at the quality the person
     * listens at, at the level the player would give it — `10^(gain/20)`, at
     * most 1, when normalization is on and the row carries its gain — so a
     * candidate does not win by merely sounding louder. One candidate at a
     * time: a second one stops the first, a second tap stops it.
     */
    fun toggleAudition(candidate: ReplaceCandidate) {
        val current = _state.value.replace ?: return
        if (!current.canAudition) return
        if (current.previewing == candidate.key) {
            stopAudition()
            return
        }
        stopAudition()
        _state.update { it.copy(replace = it.replace?.copy(previewing = candidate.key)) }
        val generation = ++auditionGeneration
        val before = auditionJob
        auditionJob = scope.launch {
            try {
                // The settings are read off the main thread (synchronous FFI).
                var level = 1f
                val source = withContext(io) {
                    level = auditionLevel(candidate.gain)
                    service.openAudition(candidate.key, auditionQuality(), auditionScratch())
                }
                if (generation != auditionGeneration) {
                    runCatching { source.close() }
                    return@launch
                }
                auditionSource = source
                // The one stopped just before may still be opening: its late
                // player is let go before this one starts, never after.
                before?.join()
                val started = try {
                    withContext(io) { audition.play(source, 0.0, level) }
                } catch (e: CancellationException) {
                    // `play` blocks while the decoder opens, and the player it
                    // starts is only reachable once it returns: let it go here.
                    letPlayerGo()
                    throw e
                }
                if (generation != auditionGeneration) {
                    letPlayerGo()
                    return@launch
                }
                if (!started) {
                    cannotHear(generation)
                    return@launch
                }
                // `ended`: the element went quiet by itself (the title's end, or
                // a stream the core gave up on).
                while (generation == auditionGeneration) {
                    kotlinx.coroutines.delay(auditionTickMs)
                    if (audition.position() == null) break
                }
                if (generation == auditionGeneration) stopAudition()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                cannotHear(generation)
            }
        }
    }

    /** The web's `fail`: said, and the row back to « Écouter ». */
    private fun cannotHear(generation: Int) {
        if (generation != auditionGeneration) return
        toast("Lecture impossible pour ce titre", null, null)
        stopAudition()
    }

    /** `stopPreview()`: the player, the stream and the scratch file let go. */
    fun stopAudition() {
        auditionGeneration++
        auditionJob?.cancel()
        val source = auditionSource
        auditionSource = null
        // The stream first: a decoder blocked on a dead link holds its player.
        source?.let { runCatching { it.close() } }
        if (source != null || _state.value.replace?.previewing != null) letPlayerGo()
        if (_state.value.replace?.previewing != null) {
            _state.update { it.copy(replace = it.replace?.copy(previewing = null)) }
        }
    }

    private fun letPlayerGo() {
        runCatching { audition.pause() }
        runCatching { audition.release() }
    }

    /** `el.volume`: 1, or `10^(gain/20)` in 0..1 when the player normalizes. */
    private fun auditionLevel(gain: Double?): Float {
        if (gain == null || !gain.isFinite() || !normalized()) return 1f
        return Math.pow(10.0, gain / 20.0).coerceIn(0.0, 1.0).toFloat()
    }

    // -- the person's own file ------------------------------------------------

    /**
     * « Importer mon fichier » (`ReplaceSheet.svelte#onFile`, PORTED): the
     * picked document copied to an app-private file, `POST /api/upload`, then
     * the imported row replaces the title exactly like a candidate (its toast,
     * its job). A file the server set aside says « Fichier refusé (format non
     * géré ou quota atteint) »; any other failure « Import impossible : … ».
     * It runs on [writes]: the upload outlives a sheet swiped away.
     */
    fun replaceWithFile(document: String) {
        val current = _state.value.replace ?: return
        if (current.busy || current.uploading || !current.canImport) return
        val row = _state.value.row
        stopAudition()
        _state.update { it.copy(replace = it.replace?.copy(uploading = true)) }
        writes.launch {
            var copy: PickedFile? = null
            try {
                val picked = withContext(io) { pickedFiles.copy(document) }
                copy = picked
                val done = withContext(io) { service.replaceWithUpload(row.key, picked.path, picked.name) }
                replaced(done.report, done.title, row)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { state -> state.copy(replace = state.replace?.copy(uploading = false)) }
                toast(importCause(e), null, null)
            } finally {
                copy?.let { picked -> runCatching { pickedFiles.delete(picked.path) } }
            }
        }
    }

    private fun importCause(cause: Exception): String = when (cause) {
        is NzException.Invalid -> cause.detail.ifBlank { "Fichier refusé (format non géré ou quota atteint)" }
        else -> "Import impossible : ${causeText(cause)}"
    }

    /**
     * "Supprimer ce titre" — the third answer, and the only one that asks twice
     * (`ReplaceSheet.svelte#removeTrack`, PORTED request for request): ONE
     * `DELETE /api/track/<id>`. The server re-checks BOTH sources before it
     * answers, so a success IS the removal — said at once, « « titre » retiré de
     * la bibliothèque » — and its job only takes the title out of the lists,
     * followed like a replacement's (« Mis à jour dans … », or the failure). A
     * `409` is the title turning out playable, with its own sentence.
     */
    fun deleteTarget() {
        val current = _state.value.replace ?: return
        if (current.busy) return
        if (!current.confirming) {
            _state.update { it.copy(replace = current.copy(confirming = true)) }
            return
        }
        val row = _state.value.row
        _state.update { it.copy(replace = current.copy(busy = true)) }
        writes.launch {
            try {
                val report = withContext(io) { service.deleteTrack(row.key) }
                toast("« ${row.title} » retiré de la bibliothèque", null, null)
                report.job?.let { job ->
                    watchJob(job, "La suppression a échoué côté serveur", service::deleteStatus)
                }
                close()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { state ->
                    state.copy(replace = state.replace?.copy(busy = false, confirming = false))
                }
                toast(deleteCause(e), null, null)
            }
        }
    }

    /**
     * What a refused deletion says (`removeTrack`'s catch): the one error worth
     * spelling out is the `409` — the server found the title playable after all.
     */
    private fun deleteCause(cause: Exception): String = when (cause) {
        is NzException.Conflict -> "Ce titre est en fait disponible — rien n'a été supprimé"
        else -> "Suppression impossible : ${causeText(cause)}"
    }

    /** The credits sheet was dismissed: back to the screen the menu came from. */
    fun dismissGenre() {
        _state.update { it.copy(genre = null, closed = true) }
        closeHost()
    }

    fun dismissCredits() {
        _state.update { it.copy(credits = null, closed = true) }
        closeHost()
    }

    fun backToMenu() {
        stopAudition()
        _state.update { it.copy(sheet = Sheet.Menu, picker = null, replace = null) }
    }

    // -- sharing --------------------------------------------------------------

    /**
     * « Partager… » opens the share sheet (`ShareSheet.svelte`): the public link
     * first, the whole file second. Opening it sends nothing from here — the
     * sheet reads the live link itself, once.
     */
    fun share() {
        _state.update { it.copy(sheet = Sheet.Share, expanded = null) }
    }

    // -- a server job ---------------------------------------------------------

    /**
     * Watches a rewrite's job until it ends, then says what it changed — or its
     * cause. Rule 2: a long job says where it is; nothing here is a bare count.
     * It runs on [writes]: the sheet is closed by then, and [close] leaves it be.
     *
     * The reads are `replace.js#watchJob` → `followJobToEnd` (`lib/jobpoll.js`),
     * request for request: the first one beat AFTER the write (`later(every)`:
     * the job has had a second to run), one per beat while it runs, at most
     * [WATCH_POLLS] answers; a failed read waits `beat × 2^failures` (15 s at
     * most) and [WATCH_MISSES] failures in a row end the watch, as does a
     * `401`/`403`/`404` at once (the server forgot the job, or the session). The
     * old watch read at once, then on a flat beat, and gave up after 3 misses.
     * Where the SPA then goes silent, this says the job goes on (rule 2).
     */
    private fun watchJob(
        job: String,
        failure: String,
        status: suspend (String) -> MutationReport,
        verdict: ((MutationReport) -> String?)? = null,
    ) {
        jobWatch?.cancel()
        jobWatch = writes.launch {
            var misses = 0
            var answers = 0
            var lastCause: Throwable? = null
            var wait = watchBeatMs
            while (true) {
                kotlinx.coroutines.delay(wait)
                val report = try {
                    withContext(io) { status(job) }.also { misses = 0 }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // One dropped poll (a tunnel) is not the end of the watch.
                    lastCause = e
                    misses += 1
                    if (misses >= WATCH_MISSES || lostJob(e)) {
                        toast(unreadable(e), null, null)
                        return@launch
                    }
                    wait = minOf(WATCH_MAX_WAIT_MS, watchBeatMs * (1L shl misses))
                    continue
                }
                answers += 1
                if (!report.running) {
                    if (report.ok) {
                        val bits = mutableListOf<String>()
                        if (report.playlists > 0u) {
                            val plural = if (report.playlists > 1u) "s" else ""
                            bits += "${report.playlists} playlist$plural"
                        }
                        if (report.favorites > 0u) bits += "favoris"
                        val said = verdict?.invoke(report)
                        val touched = if (bits.isNotEmpty()) "Mis à jour dans " + bits.joinToString(" et ") else null
                        when {
                            said != null && touched != null -> toast("$said · $touched", null, null)
                            said != null -> toast(said, null, null)
                            touched != null -> toast(touched, null, null)
                        }
                    } else {
                        toast(report.error?.takeIf { it.isNotBlank() }?.let { "$failure : $it" } ?: failure, null, null)
                    }
                    return@launch
                }
                if (answers >= WATCH_POLLS) break
                wait = watchBeatMs
            }
            // The watch gave up before the job ended: say so, and that it goes on.
            toast(unreadable(lastCause), null, null)
        }
    }

    /** `followJobToEnd`'s final refusals: the server no longer knows the job, or the session ended. */
    private fun lostJob(cause: Exception): Boolean =
        cause is NzException.Session ||
            (cause is NzException.Server && cause.status.toInt() in setOf(401, 403, 404))

    private fun unreadable(cause: Throwable?): String =
        "Le travail continue sur le serveur ; son résultat n'a pas pu être lu" +
            (cause?.let { " : ${causeText(it)}" } ?: "")

    private companion object {
        /** `watchJob`'s `max: 40`. */
        const val WATCH_POLLS = 40
        /** `pollJob`'s `maxFailures: 6`. */
        const val WATCH_MISSES = 6
        /** `followJobToEnd`'s `every`: 1 s. */
        const val WATCH_BEAT_MS = 1000L
        /** `followJobToEnd`'s `maxDelay`: 15 s. */
        const val WATCH_MAX_WAIT_MS = 15_000L
        /** How often a candidate heard is checked for its end. */
        const val AUDITION_TICK_MS = 500L
    }
}
