package fr.neezer.mobile.feature.trackactions

import fr.neezer.mobile.bridge.NzBridge
import fr.neezer.mobile.bridge.NzLibrary
import fr.neezer.mobile.bridge.NzShelf
import fr.neezer.mobile.designsystem.NzGlyph
import uniffi.nz_ffi.ArtistDislikeOutcome
import uniffi.nz_ffi.DislikeArtistHint
import uniffi.nz_ffi.MenuActor
import uniffi.nz_ffi.MenuContext
import uniffi.nz_ffi.MenuEntry
import uniffi.nz_ffi.MenuPerson
import uniffi.nz_ffi.MutationReport
import uniffi.nz_ffi.NzCore
import uniffi.nz_ffi.OfflineApi
import uniffi.nz_ffi.offlineAttach
import uniffi.nz_ffi.PlaylistChoice
import uniffi.nz_ffi.PlayerApi
import uniffi.nz_ffi.PlayerCommand
import uniffi.nz_ffi.ReplaceAnswer
import uniffi.nz_ffi.Screens
import uniffi.nz_ffi.TrackRef
import uniffi.nz_ffi.TrackRow
import uniffi.nz_ffi.UploadReplacement

/**
 * What the track actions ask of the core (lot MB10, `nz-ffi/src/actions.rs`).
 *
 * An interface, not the generated `Screens`, so the model is plain Kotlin that
 * `TrackActionsModelTest` runs on the JVM with a fake — no JNA, no `.so`, no
 * device — and every rule of the menu is an assertion over counted calls.
 * [NzTrackActionsService] is the one implementation, a one-to-one delegation.
 */
interface TrackActionsService {
    /** The admin flag and the last playlist used: no request. */
    fun actor(): MenuActor

    /** The menu of [row] — the ONE spec, built in Rust: **0 requests**. */
    fun menu(row: TrackRow, ctx: MenuContext): List<MenuEntry>

    /** The picker's list as the device last saw it: disk only, 0 requests. */
    fun cachedPlaylists(): List<PlaylistChoice>?

    /** `GET /api/me/playlists` — one request. */
    suspend fun playlists(): List<PlaylistChoice>

    /** `GET /api/track/<id>/playlists` — the ids of the lists that already hold [key]. */
    suspend fun playlistsHolding(key: String): Set<String> = emptySet()

    /** `POST /api/playlist/<id>/tracks` — one request; answers how many were added. */
    suspend fun addToPlaylist(playlistId: String, title: String, keys: List<String>): Int

    /** `POST /api/playlists` — one request. */
    suspend fun createPlaylist(title: String, keys: List<String>): PlaylistChoice

    suspend fun like(key: String)

    suspend fun unlike(key: String)

    /**
     * `POST /api/dislike`. Not null on the third title of one artist that is not
     * muted yet: the toast then offers « Ne plus le recommander ».
     */
    suspend fun dislike(key: String): DislikeArtistHint?

    suspend fun undislike(key: String)

    /** « Je n'aime pas cet artiste » / back — one request, never throws. */
    suspend fun dislikeArtist(id: String, on: Boolean, name: String, follow: Boolean): ArtistDislikeOutcome

    /** `GET /api/replace/candidates/<id>` — one request. */
    suspend fun replaceCandidates(key: String, query: String, fallbacks: Boolean): ReplaceAnswer

    /** `POST /api/replace` — one request; the rewrite is the server's job. */
    suspend fun replace(key: String, candidate: String): MutationReport

    /** `GET /api/replace/status/<job>` — the job's progress. */
    suspend fun replaceStatus(job: String): MutationReport

    /**
     * « Écouter » on a candidate (`replace.js#togglePreview`): `GET
     * /api/stream/<id>[?q=]` at the quality the person listens at, on the
     * `User` lane, no `X-NS-Background` — the web's own `Audio` element. The
     * stream lands in [scratch]; the source is closed by the sheet.
     */
    suspend fun openAudition(key: String, quality: String?, scratch: String): PreviewSource

    /**
     * « Importer mon fichier » (`ReplaceSheet.svelte#onFile`): `POST
     * /api/upload` (one file, no `X-NS-Background`: `api.upload` sends none),
     * then the imported row replaces [key] — [replace]'s request, refreshes and
     * job. A file the server set aside is an `NzException.Invalid`.
     */
    suspend fun replaceWithUpload(key: String, path: String, name: String): UploadReplacement

    /** `POST /api/tracks/delete` — the bulk deletion of dead titles. */
    suspend fun deleteTracks(keys: List<String>): MutationReport

    /**
     * `DELETE /api/track/<id>` — the sheet's « Supprimer ce titre », one
     * request; the job it answers is read with [deleteStatus].
     */
    suspend fun deleteTrack(key: String): MutationReport

    suspend fun deleteStatus(job: String): MutationReport

    /** `DELETE /api/local/<id>` — one of your own uploads. */
    suspend fun deleteUploads(keys: List<String>): MutationReport

    /** The address to share for `(kind, id)`. */
    suspend fun shareLink(kind: String, id: String): String
}

/**
 * The one real implementation: this lot's `nz-ffi` methods. Each write says
 * what it changed ([NzLibrary]) once it is accepted — here, not in the model,
 * so the tests' fakes have nothing to imitate.
 */
class NzTrackActionsService(private val screens: Screens) : TrackActionsService {
    override fun actor(): MenuActor = screens.menuActor()

    override fun menu(row: TrackRow, ctx: MenuContext): List<MenuEntry> = screens.trackMenu(row, ctx)

    override fun cachedPlaylists(): List<PlaylistChoice>? = screens.cachedMenuPlaylists()

    override suspend fun playlists(): List<PlaylistChoice> = screens.menuPlaylists()

    override suspend fun playlistsHolding(key: String): Set<String> = screens.playlistsHolding(key).toSet()

    override suspend fun addToPlaylist(
        playlistId: String,
        title: String,
        keys: List<String>,
    ): Int = NzLibrary.after(NzShelf.Playlists) { screens.addToPlaylist(playlistId, title, keys).toInt() }
        // An open page of this playlist re-reads on resume instead of writing
        // over a version it no longer has (a 409, then the edit undone).
        .also { NzLibrary.playlistChanged(playlistId) }

    override suspend fun createPlaylist(title: String, keys: List<String>): PlaylistChoice =
        NzLibrary.after(NzShelf.Playlists) { screens.createPlaylistFrom(title, keys) }
            .also { NzLibrary.playlistChanged(it.id) }

    override suspend fun like(key: String) = screens.like(key)

    override suspend fun unlike(key: String) = screens.unlike(key)

    override suspend fun dislike(key: String) = fr.neezer.mobile.bridge.NzLibrary.after(fr.neezer.mobile.bridge.NzShelf.Dislikes) { screens.dislike(key) }

    override suspend fun undislike(key: String) = fr.neezer.mobile.bridge.NzLibrary.after(fr.neezer.mobile.bridge.NzShelf.Dislikes) { screens.undislike(key) }

    override suspend fun dislikeArtist(id: String, on: Boolean, name: String, follow: Boolean) =
        screens.setArtistDislike(id, on, name, follow)

    override suspend fun replaceCandidates(
        key: String,
        query: String,
        fallbacks: Boolean,
    ): ReplaceAnswer = screens.replaceCandidates(key, query, fallbacks)

    // A replacement or a deletion rewrites the favourites, the playlists and the
    // albums that held the title: those shelves move when the write is accepted,
    // and again when its server job ends (the tab read in between is stale).
    override suspend fun replace(key: String, candidate: String): MutationReport =
        NzLibrary.after(*REWRITTEN) { screens.replace(key, candidate) }

    override suspend fun replaceStatus(job: String): MutationReport = ended(screens.replaceStatus(job))

    override suspend fun openAudition(key: String, quality: String?, scratch: String): PreviewSource =
        NzPreviewSource(screens.openAudition(key, quality, scratch))

    override suspend fun replaceWithUpload(key: String, path: String, name: String): UploadReplacement =
        NzLibrary.after(*REWRITTEN) { screens.replaceWithUpload(key, path, name) }

    override suspend fun deleteTracks(keys: List<String>): MutationReport =
        NzLibrary.after(*REWRITTEN) { screens.deleteTracks(keys) }

    override suspend fun deleteTrack(key: String): MutationReport =
        NzLibrary.after(*REWRITTEN) { screens.deleteTrack(key) }

    override suspend fun deleteStatus(job: String): MutationReport = ended(screens.deleteStatus(job))

    override suspend fun deleteUploads(keys: List<String>): MutationReport =
        screens.deleteUploads(keys)

    override suspend fun shareLink(kind: String, id: String): String = screens.shareLink(kind, id)

    /** A job that ended well changed the shelves it rewrote. */
    private fun ended(report: MutationReport): MutationReport {
        if (!report.running && report.ok) NzLibrary.changed(*REWRITTEN)
        return report
    }

    private companion object {
        val REWRITTEN = arrayOf(NzShelf.Favorites, NzShelf.Playlists, NzShelf.Albums)
    }
}

/**
 * What a menu entry asks of the PLAYER (MB3b's `PlayerApi`): the verbs that never
 * touch the network themselves, so a JVM test asserts the COMMAND a tap sends.
 * The play rules (the queue, the radio's refill, a removal that follows the
 * playhead) stay the player's — this seam only names them.
 */
/**
 * « Télécharger » / « Retirer le téléchargement » of ONE title
 * (`lib/actions.js#downloadTrackTo`, `#undownloadTrack`), over the same queue
 * as an album's `DownloadButton`: a `track:<id>` set on the `Bulk` lane, so it
 * yields to what is playing (rule 1).
 */
interface TrackDownloads {
    /** From the published set: no statement, no request. */
    fun isDownloaded(id: String): Boolean

    /** Queues the title; answers at once, the worker runs in the background. */
    suspend fun download(row: TrackRow, quality: String)

    /** Its file off the device, and its own set if it had one. */
    suspend fun remove(id: String)
}

/** No core: nothing is downloaded, and the menu does not offer it. */
object NoTrackDownloads : TrackDownloads {
    override fun isDownloaded(id: String): Boolean = false
    override suspend fun download(row: TrackRow, quality: String) = Unit
    override suspend fun remove(id: String) = Unit
}

/** The real port: `OfflineApi`, bound once per process (`offline_attach` is idempotent). */
class NzTrackDownloads(private val core: NzCore) : TrackDownloads {
    private suspend fun api(): OfflineApi {
        if (!attached.get()) {
            offlineAttach(core)
            attached.set(true)
        }
        return core.offline()
    }

    override fun isDownloaded(id: String): Boolean =
        runCatching { core.offline().isDownloaded(id) }.getOrDefault(false)

    override suspend fun download(row: TrackRow, quality: String) {
        api().addSet("track", row.id, quality, row.title, row.artists)
    }

    /** A card's « Télécharger »: the album's or the playlist's whole set (its page carries the labels). */
    suspend fun downloadSet(kind: String, id: String, title: String) {
        api().addSet(kind, id, "", title, "")
    }

    override suspend fun remove(id: String) {
        val api = api()
        // The title FIRST: `id` may be the row's UUID, which the core resolves
        // to the stream id it is stored under through the aliases its set
        // recorded — and taking the `track:` set back forgets them. A title the
        // device does not hold answers its cause (the toast no longer says
        // « retiré » for nothing, audit 2026-12-04, defect 7).
        api.removeDownload(id)
        // A title queued from this menu is its own `track:` set: taken back so the
        // worker does not fetch it again. One that came with an album has none.
        runCatching { api.removeSet("track", id) }
    }

    private companion object {
        val attached = java.util.concurrent.atomic.AtomicBoolean(false)
    }
}

interface TrackActionPlayer {
    /** "Lire ensuite" — right after the playing title. */
    fun playNext(row: TrackRow)

    /** "Ajouter à la file". */
    fun addToQueue(row: TrackRow)

    /** "Retirer de la file", by KEY: a playhead that moved cannot remove the wrong row. */
    fun removeFromQueue(key: String, index: Int)

    /** "Lancer la radio": the player fetches the station and owns the queue. */
    fun startRadio(row: TrackRow)

    /** The swipe right on a row (its own gesture in `TrackRowView`). */
    fun swipeQueue(row: TrackRow) = playNext(row)

    /**
     * « Je n'aime pas » on the title PLAYING in a queue the server generated
     * (`actions.js#toggleDislike`, `GENERATED`: the Flow, a radio, a mix): skip
     * it now. True when it was. A port without a player skips nothing.
     */
    fun skipIfGenerated(row: TrackRow): Boolean = false

    /** [ArtistDislikeWriter]'s own: the core's `Player::drop_artist`. */
    fun dropArtist(ids: List<String>): Boolean = false
}

/** The queues the server generates (`actions.js`'s `GENERATED`): a dislike there means « not this one ». */
internal val GENERATED_QUEUES = setOf("flow", "radio", "artist-radio", "reco", "genre-radio", "mood", "releases", "discover")

/** A port that does nothing, for a process whose core could not be built. */
object NoTrackActionPlayer : TrackActionPlayer {
    override fun playNext(row: TrackRow) = Unit

    override fun addToQueue(row: TrackRow) = Unit

    override fun removeFromQueue(key: String, index: Int) = Unit

    override fun startRadio(row: TrackRow) = Unit
}

/** The real port: `PlayerCommand`, on the player's own worker (never blocks a click). */
class NzTrackActionPlayer(private val player: PlayerApi) : TrackActionPlayer {
    override fun playNext(row: TrackRow) {
        player.command(PlayerCommand.PlayNext(tracks = listOf(ref(row))), 0uL)
    }

    override fun addToQueue(row: TrackRow) {
        player.command(PlayerCommand.AddToQueue(tracks = listOf(ref(row))), 0UL)
    }

    override fun removeFromQueue(key: String, index: Int) {
        player.command(
            PlayerCommand.Remove(index = index.coerceAtLeast(0).toUInt(), key = key),
            0uL,
        )
    }

    override fun startRadio(row: TrackRow) {
        // `lib/actions.js#startTrackRadio`: the core asks `GET /api/radio/track/<id>`
        // first and plays the SEED first, the station behind it (`StartTrackRadio`;
        // the title being heard keeps playing). The wire contract `playback/radio`
        // pins the order against the SPA's.
        player.command(PlayerCommand.StartTrackRadio(seed = ref(row)), System.nanoTime().toULong())
    }

    override fun skipIfGenerated(row: TrackRow): Boolean {
        val driven = fr.neezer.mobile.bridge.NzLoan.driven
        if (driven != null) {
            if (driven.key != row.key || driven.contextKind !in GENERATED_QUEUES) return false
        } else {
            val snapshot = runCatching { player.snapshot() }.getOrNull() ?: return false
            val current = snapshot.current ?: return false
            if (current.key != row.key && current.id != row.id) return false
            if (snapshot.contextKind !in GENERATED_QUEUES) return false
        }
        player.command(PlayerCommand.Next, System.nanoTime().toULong())
        return true
    }

    override fun dropArtist(ids: List<String>): Boolean = player.dropArtist(ids)

    /** A screen row, as the queue's own reference. */
    private fun ref(row: TrackRow): TrackRef = TrackRef(
        key = row.key,
        id = row.id,
        title = row.title,
        artists = row.artists,
        album = row.album,
        albumId = row.albumId,
        artistId = null,
        cover = row.cover,
        durationS = row.durationS,
        episode = row.source == "podcast",
        liked = row.liked,
        // The credits travel with the title: the player and the queue open
        // the artist tapped in « A, B », as this list did.
        artistRefs = row.artistRefs,
        gain = row.gain,
    )
}

/** Where a share address goes: the platform's own sheet (never a copy to a log). */
interface TrackActionSharer {
    /** Hands `text` to the platform's share sheet, titled [title]. */
    fun share(text: String, title: String)
}

/** A sharer that only records: the JVM tests', and the shell's fallback. */
class RecordingSharer : TrackActionSharer {
    val shared = mutableListOf<Pair<String, String>>()

    override fun share(text: String, title: String) {
        shared += text to title
    }
}

/**
 * The app's player, asked of the core. `NzCore::player()` is ONE per process
 * (MB3c's measurement), so asking it per opening is correct and cheap (the same
 * holder shape MB5's home and MB7's entity use, in this module's own file).
 */
object TrackActionsPlayerHolder {
    fun api(): PlayerApi? = runCatching { NzBridge.core?.player() }.getOrNull()
}

/**
 * The Sillon glyph of an entry's icon name.
 *
 * The core carries the SPA's own icon NAMES (`trackmenu.js`'s vocabulary), so the
 * menu's labels and its glyphs come from the same spec; this table is the one
 * place a name becomes a glyph, and an unknown name falls back to a neutral mark
 * rather than inventing a shape.
 */
fun TrackActionsGlyph(name: String): NzGlyph = when (name) {
    "next" -> NzGlyph.Next
    "queue" -> NzGlyph.Queue
    "close" -> NzGlyph.Close
    "plus" -> NzGlyph.Plus
    "minusCircle" -> NzGlyph.MinusCircle
    "music" -> NzGlyph.Music
    "refresh" -> NzGlyph.Refresh
    "check" -> NzGlyph.Check
    "tag" -> NzGlyph.Tag
    "download" -> NzGlyph.Download
    "downloaded" -> NzGlyph.Downloaded
    "share" -> NzGlyph.Share
    "radio" -> NzGlyph.Radio
    "heart" -> NzGlyph.Heart
    "heartFilled" -> NzGlyph.HeartFilled
    "thumbsDown" -> NzGlyph.ThumbsDown
    "thumbsDownFilled" -> NzGlyph.ThumbsDownFilled
    "users" -> NzGlyph.Users
    "user" -> NzGlyph.User
    "disc" -> NzGlyph.Disc
    "mic" -> NzGlyph.Mic
    "bookmarkPlus" -> NzGlyph.BookmarkPlus
    "trash" -> NzGlyph.Trash
    "remote" -> NzGlyph.Remote
    else -> NzGlyph.More
}

/** A queue's context, as the menu's own record (the FFI's `MenuContext`). */
internal fun menuContext(
    surface: String = "list",
    index: Int? = null,
    currentIndex: Int? = null,
    canKeep: Boolean = true,
    canBrowse: Boolean = true,
    admin: Boolean = false,
    remote: Boolean = false,
    downloaded: Boolean = false,
    lastPlaylistId: String? = null,
    lastPlaylistTitle: String? = null,
    lastPlaylistEditable: Boolean = false,
    artists: List<MenuPerson> = emptyList(),
    episode: Boolean = false,
    episodePlaying: Boolean = false,
    channelId: String? = null,
    credits: Boolean = true,
    offline: Boolean = false,
    genreTag: Boolean = false,
    markers: Boolean = false,
    episodeHeard: Boolean? = null,
    removable: Boolean = false,
    loanOwner: String? = fr.neezer.mobile.bridge.NzLoan.owner,
): MenuContext = MenuContext(
    surface = surface,
    index = index?.coerceAtLeast(0)?.toUInt(),
    currentIndex = currentIndex,
    canKeep = canKeep,
    canBrowse = canBrowse,
    admin = admin,
    remote = remote,
    downloaded = downloaded,
    lastPlaylistId = lastPlaylistId,
    lastPlaylistTitle = lastPlaylistTitle,
    lastPlaylistEditable = lastPlaylistEditable,
    artists = artists,
    episode = episode,
    episodePlaying = episodePlaying,
    channelId = channelId,
    credits = credits,
    offline = offline,
    genreTag = genreTag,
    markers = markers,
    episodeHeard = episodeHeard,
    removable = removable,
    loanOwner = loanOwner,
)
