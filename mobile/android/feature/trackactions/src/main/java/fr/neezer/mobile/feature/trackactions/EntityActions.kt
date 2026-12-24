package fr.neezer.mobile.feature.trackactions

import fr.neezer.mobile.designsystem.NzArt
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import fr.neezer.mobile.bridge.LatePlayer
import fr.neezer.mobile.bridge.LateStart
import fr.neezer.mobile.bridge.NzBridge
import fr.neezer.mobile.bridge.NzErrors
import fr.neezer.mobile.bridge.NzNavigator
import fr.neezer.mobile.bridge.NzPlayChoice
import fr.neezer.mobile.bridge.NzWrites
import fr.neezer.mobile.bridge.chosenNow
import fr.neezer.mobile.bridge.heart
import fr.neezer.mobile.bridge.NzHearts
import fr.neezer.mobile.bridge.heartWrite
import fr.neezer.mobile.bridge.said
import fr.neezer.mobile.bridge.send
import fr.neezer.mobile.designsystem.CoverImage
import fr.neezer.mobile.designsystem.Icon
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzMinTouchTarget
import fr.neezer.mobile.designsystem.NzRadius
import fr.neezer.mobile.designsystem.NzSheet
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.NzToasts
import fr.neezer.mobile.designsystem.Sillon
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.nz_ffi.AppLink
import uniffi.nz_ffi.HeartOutcome
import uniffi.nz_ffi.HeartState
import uniffi.nz_ffi.NzCore
import uniffi.nz_ffi.PlayerCommand

/**
 * An album, an artist or a playlist as a CARD shows it (`Card.svelte`): the
 * kind, the id its page opens by (`entityRef`), and the labels a favourite needs
 * when the star is the first thing that ever named it (`trackmenu.js#entityMeta`).
 */
data class EntityTarget(
    /** `album`, `artist`, `playlist`, or `show` (a podcast card). */
    val kind: String,
    val id: String,
    val title: String,
    val cover: String? = null,
    /** Set on a catalogue row: what makes « Ajouter aux favoris » possible. */
    val deezerId: String? = null,
    val artist: String? = null,
    val artistId: String? = null,
    /**
     * Opened from the entity's OWN page (a long press on its sleeve): the page's
     * buttons already play, download and like it and « Ouvrir » would go nowhere,
     * so the menu keeps only what the page has no button for — the queue verbs.
     */
    val onPage: Boolean = false,
    /** Among what the person keeps (a card of their library): the menu lets it go. */
    val kept: Boolean = false,
)

/** The card with its heart as it is now: followed a moment ago, its menu offers « Ne plus suivre ». */
internal fun EntityTarget.asKept(): EntityTarget = copy(kept = NzHearts.kept(kind, id, kept))

/** One entry of a card's menu (`trackmenu.js#buildEntityMenu`), in its order. */
enum class EntityEntry(val label: String, val glyph: NzGlyph) {
    Play("Lire", NzGlyph.Play),
    /** The whole set right after what plays (Apple Music's « Play Next »). */
    PlayNext("Lire ensuite", NzGlyph.Next),
    /** The whole set at the end of the queue (Spotify's « Add to queue »). */
    AddToQueue("Ajouter à la file", NzGlyph.Queue),
    /** A Flow that plays this playlist's titles first (`flow.js#flowFrom`). */
    Flow("Lancer en Flow", NzGlyph.Radio),
    Open("Ouvrir", NzGlyph.Open),
    Download("Télécharger", NzGlyph.Download),
    Favorite("Ajouter aux favoris", NzGlyph.Heart),
    Unfavorite("Retirer des favoris", NzGlyph.HeartFilled),
    Follow("Suivre", NzGlyph.Heart),
    Unfollow("Ne plus suivre", NzGlyph.HeartFilled),
    Dislike("Je n'aime pas cet artiste", NzGlyph.ThumbsDown),
    Undislike("Retirer de « Je n'aime pas »", NzGlyph.ThumbsDownFilled),
    /** A catalogue show (`buildPodcastMenu`): subscribe, then its page. */
    SubscribeAndOpen("S'abonner et ouvrir", NzGlyph.Plus),
    /** A catalogue show, kept for later without leaving the results. */
    Subscribe("S'abonner", NzGlyph.Mic),
}

/**
 * `buildEntityMenu`'s list: « Lire », then « Lire ensuite » and « Ajouter à la
 * file » for an album or a playlist (the whole set, as Spotify, Apple Music and
 * YouTube Music offer on a card), « Ouvrir », « Télécharger » for what has
 * titles to keep, « Ajouter aux favoris » for a catalogue album or playlist, and
 * « Suivre » and « Je n'aime pas cet artiste » for an artist ([disliked]: its way
 * back instead; [EntityTarget.kept]: the heart's way back). The playlist's folder entries are the library's own
 * menu (its cards carry them); a card elsewhere does not know the library's tree.
 */
fun entityEntries(
    target: EntityTarget,
    canDownload: Boolean = true,
    disliked: Boolean = false,
): List<EntityEntry> = buildList {
    if (target.kind == "show") {
        // `buildPodcastMenu`: a show the library holds (its row id) plays or
        // opens; a catalogue one is subscribed first — and opened, or kept.
        if (showHeld(target)) {
            add(EntityEntry.Play)
            add(EntityEntry.Open)
        } else if (!target.deezerId.isNullOrEmpty()) {
            add(EntityEntry.SubscribeAndOpen)
            add(EntityEntry.Subscribe)
        }
        return@buildList
    }
    val listed = target.kind == "album" || target.kind == "playlist"
    if (!target.onPage) add(EntityEntry.Play)
    if (listed) {
        add(EntityEntry.PlayNext)
        add(EntityEntry.AddToQueue)
        // A list the library holds (its id is a row's, not a catalogue number):
        // the server reads its titles. Its own page has it in its « … ».
        if (target.kind == "playlist" && '-' in target.id && !target.onPage) add(EntityEntry.Flow)
    }
    val artist = target.kind == "artist" && target.id.isNotEmpty()
    val dislike = if (disliked) EntityEntry.Undislike else EntityEntry.Dislike
    if (target.onPage) {
        if (artist) add(dislike)
        return@buildList
    }
    add(EntityEntry.Open)
    if (listed && canDownload) add(EntityEntry.Download)
    if (listed && target.kept) {
        add(EntityEntry.Unfavorite)
    } else if (listed && !target.deezerId.isNullOrEmpty()) {
        add(EntityEntry.Favorite)
    }
    if (artist) {
        add(if (target.kept) EntityEntry.Unfollow else EntityEntry.Follow)
        add(dislike)
    }
}

/**
 * Every row of a list of [total], read in pages of [page]: a `ListHandle`
 * clamps one window to 128 rows (`MAX_WINDOW`), so a box set of 300 titles
 * asked in one window queued its first 128. Stops at a short page (the list
 * shrank meanwhile), never loops on an empty one.
 */
fun <T> readAllRows(total: Int, page: Int = 128, window: (start: Int, count: Int) -> List<T>): List<T> {
    if (total <= 0 || page <= 0) return emptyList()
    val out = ArrayList<T>(total)
    var start = 0
    while (start < total) {
        val rows = window(start, minOf(page, total - start))
        out += rows
        if (rows.size < minOf(page, total - start)) break
        start += rows.size
    }
    return out
}

/** A show card names a row of the library (`id` ≠ its Deezer id): nothing to subscribe to. */
internal fun showHeld(target: EntityTarget): Boolean =
    target.id.isNotBlank() && target.id != target.deezerId

/** What a card's menu does, behind a port so a JVM test counts the calls. */
interface EntityActionsPort : LatePlayer<EntityActionsPort> {
    fun play(kind: String, id: String)

    /**
     * « Lire » of a held show (`actions.js#playShow`): its episodes, begun where
     * the show page's own button begins. False when it has none.
     */
    suspend fun playShow(id: String): Boolean = false

    suspend fun download(target: EntityTarget)

    suspend fun favorite(target: EntityTarget, on: Boolean): HeartOutcome

    /**
     * `actions.js#subscribeToPodcast`: ONE `POST /api/podcasts {url}` for a
     * catalogue show; answers the library's row id ("" when none came back).
     */
    suspend fun subscribe(target: EntityTarget): String = ""

    /**
     * « Lire ensuite » ([next]) or « Ajouter à la file » of a whole album or
     * playlist: its titles read once (the page's own `GET`, kept for its next
     * visit), then ONE queue command. Answers how many titles were queued.
     */
    suspend fun queue(target: EntityTarget, next: Boolean): Int = 0
}

/** The real one: the app's player, the core's offline store and its favourite write. */
class NzEntityActionsPort(
    private val core: NzCore,
    private val choice: NzPlayChoice? = null,
) : EntityActionsPort {
    override fun atTap(): EntityActionsPort =
        NzEntityActionsPort(core, TrackActionsPlayerHolder.api()?.chosenNow())

    override fun stillChosen(): Boolean = choice?.stands() ?: true

    override fun tappedAgain(): Boolean = choice?.stands(again = true) ?: true

    private val downloads = NzTrackDownloads(core)

    override fun play(kind: String, id: String) {
        TrackActionsPlayerHolder.api()?.command(PlayerCommand.PlayEntity(kind = kind, id = id, shuffle = false), 0uL)
    }

    override suspend fun playShow(id: String): Boolean {
        val screens = core.screens()
        // An episode in progress is known from the disk and starts at once; the
        // newest one is only known by asking, the kept page answering without a link.
        val kept = screens.cachedPodcastShow(id)?.takeIf { screens.podcastShowStart(id).resumes }
        val page = kept ?: try {
            screens.podcastShow(id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            screens.cachedPodcastShow(id) ?: throw e
        }
        val start = screens.podcastShowStart(id).index
        val episodes = readAllRows(page.loaded.toInt(), page = 200) { from, count ->
            screens.podcastEpisodeCards(id, from.toUInt(), count.toUInt())
        }
        if (episodes.isEmpty()) return false
        val player = TrackActionsPlayerHolder.api() ?: return false
        player.send(
            choice,
            PlayerCommand.PlayQueue(
                tracks = episodes.map { queueRef(it.row).copy(episode = true) },
                start = start.coerceAtMost(episodes.lastIndex.toUInt()),
                context = uniffi.nz_ffi.PlayContext(kind = "podcast", id = id),
            ),
            0uL,
        )
        return true
    }

    override suspend fun download(target: EntityTarget) {
        downloads.downloadSet(target.kind, target.id, target.title)
    }

    override suspend fun favorite(target: EntityTarget, on: Boolean) =
        core.screens().heart(target.kind, target.id, on, target.title, target.artist, target.artistId)

    override suspend fun queue(target: EntityTarget, next: Boolean): Int {
        val handle = when (target.kind) {
            "album" -> core.screens().album(target.id).tracks
            "playlist" -> core.screens().playlist(target.id).tracks
            else -> return 0
        }
        val tracks = readAllRows(handle.len().toInt()) { start, count ->
            handle.window(start.toUInt(), count.toUInt())
        }.map(::queueRef)
        if (tracks.isEmpty()) return 0
        val player = TrackActionsPlayerHolder.api() ?: return 0
        player.command(
            if (next) PlayerCommand.PlayNext(tracks = tracks) else PlayerCommand.AddToQueue(tracks = tracks),
            0uL,
        )
        return tracks.size
    }

    /** A page row, as the queue's own reference (the credits travel with it). */
    private fun queueRef(row: uniffi.nz_ffi.TrackRow): uniffi.nz_ffi.TrackRef = uniffi.nz_ffi.TrackRef(
        key = row.key,
        id = row.id,
        title = row.title,
        artists = row.artists,
        album = row.album,
        albumId = row.albumId,
        artistId = null,
        cover = row.cover,
        durationS = row.durationS,
        episode = false,
        liked = row.liked,
        artistRefs = row.artistRefs,
        gain = row.gain,
    )

    override suspend fun subscribe(target: EntityTarget): String =
        fr.neezer.mobile.bridge.NzLibrary.after(fr.neezer.mobile.bridge.NzShelf.Podcasts) {
            core.screens().subscribePodcast("https://www.deezer.com/show/${target.deezerId}").id
        }
}

/**
 * Runs one entry: each is ONE call, and its answer is a toast in the web's own
 * words (`actions.js`: « Ajouté à tes favoris », « Échec de la mise à jour »).
 *
 * The calls run on [writes], a scope that outlives the menu: the menu closes
 * BEFORE the entry runs, and on the sheet's own scope « Télécharger », « Ajouter
 * aux favoris » and « Suivre » were cancelled the next frame — after the core had
 * flipped its stored copy, with no toast (audit 2026-12-03, finding 1). The FFI
 * calls themselves go through [io]: UniFFI polls an async call on the calling
 * thread.
 */
class EntityMenuRunner(
    private val port: EntityActionsPort,
    private val writes: CoroutineScope = NzWrites.scope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /** [ArtistDislikeWriter.set]: the artist's id, their name, and which way. */
    private val dislike: (id: String, name: String, on: Boolean) -> Unit = { _, _, _ -> },
    private val toast: (String) -> Unit,
) {
    private val shows = LateStart<EntityActionsPort>(writes)

    fun run(entry: EntityEntry, target: EntityTarget, nav: NzNavigator) {
        when (entry) {
            EntityEntry.Play -> if (target.kind != "show") {
                port.play(target.kind, target.id)
            } else {
                shows.begin(target.id, port, { toast("Lecture impossible : ${NzErrors.text(it)}") }) { port ->
                    val found = withContext(io) { port.playShow(target.id) }
                    if (!found && port.stillChosen()) toast("Rien à lire ici")
                }
            }
            EntityEntry.Flow -> port.play(FLOW_FROM, target.id)
            EntityEntry.PlayNext, EntityEntry.AddToQueue -> writes.launch {
                val next = entry == EntityEntry.PlayNext
                try {
                    val queued = withContext(io) { port.queue(target, next) }
                    toast(
                        when {
                            queued == 0 -> "Rien à lire ici"
                            next -> "Lira ensuite « ${target.title} »"
                            else -> "« ${target.title} » ajouté à la file"
                        },
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    toast("Impossible d'ajouter à la file : ${NzErrors.text(e)}")
                }
            }
            EntityEntry.Open -> entityLink(target)?.let(nav::go)
            EntityEntry.Download -> writes.launch {
                try {
                    withContext(io) { port.download(target) }
                    toast("« ${target.title} » ajouté aux téléchargements")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    toast("Téléchargement impossible : ${NzErrors.text(e)}")
                }
            }
            EntityEntry.SubscribeAndOpen, EntityEntry.Subscribe -> writes.launch {
                try {
                    val id = withContext(io) { port.subscribe(target) }
                    toast("Podcast ajouté")
                    if (entry == EntityEntry.SubscribeAndOpen && id.isNotBlank()) nav.go(AppLink.Podcast(id))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    toast("Le podcast n'a pas pu être ajouté : ${NzErrors.text(e)}.")
                }
            }
            EntityEntry.Dislike, EntityEntry.Undislike ->
                dislike(target.id, target.title, entry == EntityEntry.Dislike)
            EntityEntry.Unfavorite, EntityEntry.Unfollow -> writes.launch {
                heartWrite(io, on = false) { port.favorite(target, on = false) }?.let { toast(it.said()) }
            }
            EntityEntry.Favorite, EntityEntry.Follow -> writes.launch {
                val heart = heartWrite(io, on = true) { port.favorite(target, on = true) } ?: return@launch
                val followed = entry == EntityEntry.Follow && heart.state == HeartState.DONE
                toast(if (followed) "Artiste suivi" else heart.said())
            }
        }
    }
}

/**
 * The player's name for a Flow started from a list (`nz-core`'s `player/flow.rs`):
 * the id is a playlist's, or `favorites`.
 */
const val FLOW_FROM = "flow-from"

/** The page a card opens. */
fun entityLink(target: EntityTarget): AppLink? = when (target.kind) {
    "album" -> AppLink.Album(target.id)
    "artist" -> AppLink.Artist(target.id)
    "playlist" -> AppLink.Playlist(target.id)
    "show" -> AppLink.Podcast(target.id)
    else -> null
}

/**
 * The cards' ONE menu, like [TrackActions] for the rows: a long press on any
 * album, artist or playlist card opens it, and the shell draws it once
 * ([EntityActionsHost]).
 */
object EntityActions {
    data class Request(val target: EntityTarget, val nav: NzNavigator)

    private val current = mutableStateOf<Request?>(null)

    fun currentRequest(): Request? = current.value

    fun open(target: EntityTarget, nav: NzNavigator) {
        // No id, or nothing to offer: no empty sheet.
        if (target.id.isEmpty() || entityEntries(target).isEmpty()) return
        current.value = Request(target, nav)
    }

    fun close() {
        current.value = null
    }

    /** A card's round « Lire » (`Card.svelte#play`): the entity at once. */
    fun play(kind: String, id: String) {
        if (id.isEmpty()) return
        NzBridge.core?.let(::NzEntityActionsPort)?.play(kind, id)
    }
}

/** Placed once by the shell, next to [TrackActionsHost]. */
@Composable
fun EntityActionsHost() {
    val request = EntityActions.currentRequest() ?: return
    val core = NzBridge.core ?: return
    // No `rememberCoroutineScope()` here: the host leaves composition the frame
    // after `close()`, and its scope took the entry's write with it.
    val runner = remember(core) {
        val artists = ArtistDislikeWriter(
            write = core.screens()::setArtistDislike,
            drop = { ids -> TrackActionsPlayerHolder.api()?.dropArtist(ids) ?: false },
            writes = NzWrites.scope,
        ) { text, label, run -> NzToasts.show(text, label, run) }
        EntityMenuRunner(NzEntityActionsPort(core), dislike = artists::set) { NzToasts.show(it) }
    }
    val target = request.target.asKept()
    // In the core's memory: no request, no disk.
    val disliked = remember(request) { target.kind == "artist" && core.screens().artistDisliked(target.id) }
    EntityMenuSheet(
        target = target,
        entries = entityEntries(target, disliked = disliked),
        onRun = { entry ->
            EntityActions.close()
            runner.run(entry, target, request.nav)
        },
        onDismiss = EntityActions::close,
    )
}

/** The menu itself, the track menu's look: the sleeve frosted behind, one row per entry. */
@Composable
fun EntityMenuSheet(
    target: EntityTarget,
    entries: List<EntityEntry>,
    onRun: (EntityEntry) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = Sillon.colors
    NzSheet(
        visible = true,
        onDismiss = onDismiss,
        backdrop = { CoverImage(url = target.cover, sizeDp = 640.dp, seed = target.id, art = null) },
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 440.dp)
                .fillMaxWidth()
                .align(Alignment.CenterHorizontally)
                .semantics { contentDescription = ENTITY_MENU_MARKER },
            verticalArrangement = Arrangement.spacedBy(NzSpacing.xxs),
        ) {
            Text(
                text = target.title,
                style = Sillon.type.titleSmall,
                color = colors.tx,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = NzSpacing.s, end = NzSpacing.s, bottom = NzSpacing.s),
            )
            entries.forEach { entry ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .sizeIn(minHeight = NzMinTouchTarget)
                        .clip(RoundedCornerShape(NzRadius.field))
                        .clickable(role = Role.Button) { onRun(entry) }
                        .padding(horizontal = NzSpacing.m, vertical = NzSpacing.s),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(NzSpacing.m),
                ) {
                    Icon(glyph = entry.glyph, size = 18.dp, tint = colors.tx, contentDescription = null)
                    Text(entry.label, style = Sillon.type.body, color = colors.tx)
                }
            }
        }
    }
}

/** The label a test waits for. */
const val ENTITY_MENU_MARKER = "Actions de la carte"

/**
 * A card's round « Lire » (`Card.svelte .play`): always visible (a touch screen
 * has no hover to reveal it), the accent fill, a soft drop. The FINGER always
 * gets 44 dp; the disc follows the sleeve — the web's 44 px sits on a ~160 px
 * card (28 %), and the same disc on an 82 dp sleeve (three columns at 360 dp,
 * text at 130 %) covered half of it. So the disc is 28 % of [sleeve], kept
 * between 32 and 44 dp, drawn in the touch box's bottom-right corner.
 */
@Composable
fun EntityPlayButton(
    kind: String,
    id: String,
    title: String,
    modifier: Modifier = Modifier,
    sleeve: Dp = 160.dp,
    /** What it plays, when the page already holds the titles. */
    onPlay: () -> Unit = { EntityActions.play(kind, id) },
) {
    val colors = Sillon.colors
    val disc = (sleeve * 0.28f).coerceIn(32.dp, 44.dp)
    Box(
        modifier = modifier
            .size(44.dp)
            .clip(CircleShape)
            .clickable(role = Role.Button, onClick = onPlay)
            .semantics { contentDescription = "Lire $title" },
        contentAlignment = Alignment.BottomEnd,
    ) {
        Box(
            modifier = Modifier
                .size(disc)
                .shadow(10.dp, CircleShape)
                .clip(CircleShape)
                .background(colors.btn),
            contentAlignment = Alignment.Center,
        ) {
            Icon(glyph = NzGlyph.Play, size = if (disc < 40.dp) 14.dp else 18.dp, tint = colors.onbtn, contentDescription = null)
        }
    }
}
