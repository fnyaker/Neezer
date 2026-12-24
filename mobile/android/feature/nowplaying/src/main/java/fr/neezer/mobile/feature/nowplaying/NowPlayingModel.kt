package fr.neezer.mobile.feature.nowplaying

import fr.neezer.mobile.designsystem.NzRowSource
import fr.neezer.mobile.designsystem.NzToasts
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.nz_ffi.AudioSettings
import uniffi.nz_ffi.NowPlaying
import uniffi.nz_ffi.PlayState
import uniffi.nz_ffi.PlayerCommand
import uniffi.nz_ffi.PlayerSnapshot
import uniffi.nz_ffi.PositionInfo
import uniffi.nz_ffi.Quality
import uniffi.nz_ffi.Repeat
import uniffi.nz_ffi.SleepState
import uniffi.nz_ffi.SleepTimer

/**
 * The full-screen player's state machine (lot MB11).
 *
 * Everything the SPA's `MobileNowPlaying.svelte`, `QueueList.svelte`,
 * `SleepButton.svelte`, `QualityMenu.svelte` and `SpeedButton.svelte` decide, in
 * one plain-Kotlin object over [PlayerPort] and [NowPlayingService] — so
 * `NowPlayingModelTest` proves each rule on the JVM with a fake (no JNA, no
 * `.so`, no device) and the real components are thin.
 *
 * What is NOT here, on purpose: the transport's own rules (the queue, the
 * advance, the crossfade, gapless, the listen POST) are MB3b's `nz-core::player`.
 * A screen sends a command and draws the snapshot it was handed; a model that
 * second-guessed the engine is the bug MB3c measured (`PLAYING` over silence).
 *
 * The rules this file owns:
 *
 * - **Every click is optimistic.** [toggle], [cycleRepeat], [setShuffle],
 *   [seek], [move], [remove], [clearUpcoming] update [state] in the same frame
 *   and then send their command; the authoritative snapshot replaces the guess
 *   when it arrives. A played row is never moved or removed (`QueueList.svelte`:
 *   only what is AFTER the playhead can be), and a drag whose target did not
 *   change sends nothing.
 * - **The quality applies at the NEXT track and says so** (desktop's rule, the
 *   same badge): it is a setting, not a live re-open of the playing stream, and
 *   the toast is the sentence that explains the wait.
 * - **The sleep timer is the player's.** The menu sends `set_sleep`; the label
 *   reads `snapshot().sleep`, which the engine keeps against its own fade. A
 *   countdown here would disagree with the audio within a minute.
 * - **The queue is a LIST HANDLE, never a list.** [queue] re-asks the player's
 *   handle when Rust says the queue changed (`onQueueChanged`); the screen
 *   windows it (`rememberListWindow`), so 4 000 rows never cross whole.
 */
/** Never more than one read per frame of a 60 Hz screen. */
internal const val READ_FLOOR_MS = 16L

class NowPlayingModel(
    private val player: PlayerPort,
    private val service: NowPlayingService,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val toast: (String) -> Unit = { NzToasts.show(it) },
    /** A toast with « Annuler ». */
    private val undoable: (String, () -> Unit) -> Unit = { text, undo -> NzToasts.show(text, "Annuler", undo) },
) {
    data class State(
        /** What Rust last pushed (or asked once, for the first frame). */
        val snapshot: PlayerSnapshot? = null,
        /** The hot read's last value: only while a bar is on screen. */
        val position: PositionInfo = PositionInfo(0.0, 0.0, 0.0, false),
        /** The queue's windowed source, re-asked on every change. */
        val queue: NzRowSource? = null,
        /** Bumps when the handle is stale, so a `remember` re-creates the window. */
        val queueVersion: Long = 0,
        val audio: AudioSettings? = null,
        /** The episode's rate chip, when a show has one. */
        val speedRate: Float? = null,
        /** The header's `.ctx-s` line (« Ambient · 120 BPM ») and the title it is for. */
        val style: String? = null,
        val styleKey: String? = null,
        /** The playing episode's chapters (`chaptersByEpisode`) and the episode they are for. */
        val chapters: List<uniffi.nz_ffi.ChapterData> = emptyList(),
        val chaptersKey: String? = null,
    ) {
        val current: NowPlaying? get() = snapshot?.current
        val playing: Boolean get() = snapshot?.state == PlayState.PLAYING

        /**
         * The person WANTS sound: playing, or buffering towards it. What the
         * play/pause button shows and toggles — the web's `$playing` (the
         * intent), and what the media session already publishes as
         * `playWhenReady`. With [playing] alone the button read « Lecture » at
         * every track start and every « Suivant », and a tap meant to pause sent
         * « Play ».
         */
        val wantsPlay: Boolean
            get() = snapshot?.state == PlayState.PLAYING || snapshot?.state == PlayState.BUFFERING
        val busy: Boolean
            get() = snapshot?.state == PlayState.BUFFERING ||
                (snapshot?.state == PlayState.PLAYING && position.bufferedS <= 0.0 && position.durationS <= 0.0)
        val shuffle: Boolean get() = snapshot?.shuffle == true
        val repeat: Repeat get() = snapshot?.repeat ?: Repeat.OFF
        val sleep: SleepState? get() = snapshot?.sleep
        val len: Int get() = snapshot?.len?.toInt() ?: 0
        val index: Int get() = snapshot?.index?.toInt() ?: -1
        val upcoming: Int get() = (len - index - 1).coerceAtLeast(0)
        val durationS: Double
            get() = position.durationS.takeIf { it > 0.0 }
                ?: (current?.durationS ?: 0.0)
        // Not read yet: the core's default, the web's FLAC (`stores.js#quality`).
        val quality: Quality get() = audio?.quality ?: Quality.FLAC
    }

    private val _state = MutableStateFlow(State(snapshot = runCatching { player.snapshot() }.getOrNull()))
    val state: StateFlow<State> = _state.asStateFlow()

    /** The counted position reads — the acceptance's "0 FFI calls screen off". */
    val ticker: PositionTicker = PositionTicker { player.position() }

    /** Reads the whole picture: the snapshot, the queue handle and the audio set. */
    fun refresh() {
        val snapshot = runCatching { player.snapshot() }.getOrNull()
        val audio = runCatching { player.audio() }.getOrNull()
        val queue = runCatching { player.queueSource() }.getOrNull()
        if (snapshot != null) sayRearm(_state.value.snapshot?.sleep, snapshot.sleep)
        _state.update {
            it.copy(
                snapshot = snapshot?.let { read -> PlayerFeed.newer(it.snapshot, read) } ?: it.snapshot,
                audio = audio ?: it.audio,
                queue = queue ?: it.queue,
                speedRate = speedFor(snapshot, audio) ?: it.speedRate,
            )
        }
    }

    /** A TEST's player takes over ([PlayerFeed.usePortForTest]): nothing shown is its own. */
    internal fun forgetPlayerForTest() = _state.update { it.copy(snapshot = null) }

    /**
     * Rust pushed a new picture: replace what the guess said. Never by an OLDER
     * one: [refresh] reads the player directly, and the push it overtook would put
     * the title before back on screen ([PlayerFeed.newer]).
     */
    fun onSnapshot(snapshot: PlayerSnapshot) {
        val shown = _state.value.snapshot
        if (shown != null && PlayerFeed.newer(shown, snapshot) === shown) return
        val audio = runCatching { player.audio() }.getOrNull()
        sayRearm(_state.value.snapshot?.sleep, snapshot.sleep)
        _state.update {
            it.copy(
                snapshot = snapshot,
                audio = audio ?: it.audio,
                speedRate = speedFor(snapshot, audio),
            )
        }
    }

    /** The queue changed: the handle it drew is stale, so a new one is asked. */
    fun onQueueChanged(version: Long) {
        val queue = runCatching { player.queueSource() }.getOrNull()
        _state.update {
            it.copy(queue = queue ?: it.queue, queueVersion = version)
        }
    }

    private val _position = MutableStateFlow(_state.value.position)

    /**
     * The playhead, ON ITS OWN: read only by what draws it (the rail, the mini
     * bar's line, the words). It used to live in [state] alone, written every
     * frame — and the player and the mini bar are composed from [state], so the
     * whole sheet (cover pager, header, buttons: unstable FFI records, nothing
     * could be skipped) re-composed 60 times a second while it was open. That is
     * what made its gestures and transitions slow (reported 2026-12-01).
     */
    val position: StateFlow<PositionInfo> = _position.asStateFlow()

    /** One visible frame's hot read (the bar calls this, the ticker counts it). */
    fun framePosition(drawn: Boolean) {
        val position = ticker.frame(drawn) ?: return
        _position.value = position
        // [state] moves only when what the WHOLE player shows moves: the length
        // becoming known, the buffer emptying or filling (`busy`), play↔pause.
        val held = _state.value.position
        if (held.durationS != position.durationS ||
            (held.bufferedS <= 0.0) != (position.bufferedS <= 0.0) ||
            held.playing != position.playing
        ) {
            _state.update { it.copy(position = position) }
        }
    }

    /** The playhead as it stands: what the last read or the last seek said. */
    fun positionNow(): Double = _position.value.positionS

    /**
     * Reads the playhead for as long as it is called, every [stepMs] — and on the
     * dot of the next sung line, which [nextLineMs] gives from a position in ms:
     * the words change on their time whatever the rail's pace.
     */
    suspend fun followPosition(stepMs: Long, nextLineMs: (Double) -> Double? = { null }) {
        while (true) {
            framePosition(drawn = true)
            val line = nextLineMs(positionNow() * 1000.0)
            val wait = if (line == null) stepMs else minOf(stepMs, kotlin.math.ceil(line).toLong())
            kotlinx.coroutines.delay(wait.coerceAtLeast(READ_FLOOR_MS))
        }
    }

    // -- the transport --------------------------------------------------------

    fun toggle(tapNs: Long = System.nanoTime()) {
        val playing = _state.value.wantsPlay
        _state.update {
            it.copy(snapshot = it.snapshot?.copy(state = if (playing) PlayState.PAUSED else PlayState.PLAYING))
        }
        player.command(if (playing) PlayerCommand.Pause else PlayerCommand.Play, tapNs)
    }

    fun next(tapNs: Long = System.nanoTime()) {
        player.command(PlayerCommand.Next, tapNs)
    }

    fun prev(tapNs: Long = System.nanoTime()) {
        player.command(PlayerCommand.Prev, tapNs)
    }

    /**
     * A swipe back on the mini card: the title BEFORE this one, unconditionally,
     * as the cover strip's swipe does (`CoverStage`, the web's
     * `MobileNowPlaying#onSettled`: « NOT player.prev() »). The button keeps
     * [prev]'s rule (past 3 s it restarts the title); a card that slid to the
     * previous sleeve and then restarted the same title would contradict the
     * finger. The first title, or a queue that cannot answer, falls back to [prev].
     */
    fun previousTitle(tapNs: Long = System.nanoTime()) {
        val state = _state.value
        val index = state.index
        val key = if (index > 0) {
            runCatching { state.queue?.window(index - 1, 1)?.firstOrNull()?.key }.getOrNull()
        } else {
            null
        }
        if (key == null) prev(tapNs) else jump(index - 1, key, tapNs)
    }

    /**
     * « Radio » of the title being heard: it goes ON (never restarted), and the
     * station replaces what comes after it (`StartRadio`, whose core path keeps a
     * seed that is already playing). `false` when there is nothing to seed on.
     */
    fun startRadio(tapNs: Long = System.nanoTime()): Boolean {
        val now = _state.value.current ?: return false
        if (now.isEpisode || now.id.isBlank()) return false
        player.command(PlayerCommand.StartRadio(kind = "track", id = now.id), tapNs)
        return true
    }

    /**
     * « Marquer cette position » from the player's ⋯ (`markers.js#addMarkerAt`):
     * where the playhead is at the tap, whole seconds, one request, and the
     * web's own toast — « Marqueur ajouté à 12:34 », or the cause.
     */
    fun markPosition() {
        val now = _state.value.current ?: return
        if (!now.isEpisode) return
        val seconds = runCatching { player.position().positionS }.getOrNull()
            ?: _position.value.positionS
        val whole = seconds.coerceAtLeast(0.0).toInt()
        scope.launch {
            try {
                withContext(io) { service.addMarker(now.id, whole * 1000) }
                toast("Marqueur ajouté à ${markTime(whole)}")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast(NowPlayingCore.cause(e).ifBlank { "Échec de l'ajout du marqueur" })
            }
        }
    }

    /** `format.js#duration`: `m:ss`, and `h:mm:ss` past an hour (never « 92:15 »). */
    internal fun markTime(seconds: Int): String {
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        val s = (seconds % 60).toString().padStart(2, '0')
        return if (h > 0) "$h:${m.toString().padStart(2, '0')}:$s" else "$m:$s"
    }

    /** A tap on the rail: the position moves NOW, the engine chases it. */
    fun seek(seconds: Double) {
        _position.value = _position.value.copy(positionS = seconds.coerceAtLeast(0.0))
        _state.update { it.copy(position = it.position.copy(positionS = seconds.coerceAtLeast(0.0))) }
        player.command(PlayerCommand.Seek(seconds.coerceAtLeast(0.0)))
    }

    /** A row tapped (or a cover swiped to): play THAT entry of the queue. */
    fun jump(index: Int, key: String, tapNs: Long = System.nanoTime()) {
        if (index < 0) return
        player.command(PlayerCommand.Jump(index.toUInt(), key), tapNs)
    }

    fun cycleRepeat() {
        val next = when (_state.value.repeat) {
            Repeat.OFF -> Repeat.ALL
            Repeat.ALL -> Repeat.ONE
            Repeat.ONE -> Repeat.OFF
        }
        _state.update { it.copy(snapshot = it.snapshot?.copy(repeat = next)) }
        player.command(PlayerCommand.CycleRepeat)
    }

    fun setShuffle(on: Boolean) {
        _state.update { it.copy(snapshot = it.snapshot?.copy(shuffle = on)) }
        player.command(PlayerCommand.SetShuffle(on))
    }

    fun setVolume(value: Float) {
        val volume = value.coerceIn(0f, 1f)
        _state.update { it.copy(snapshot = it.snapshot?.copy(volume = volume, muted = false)) }
        player.command(PlayerCommand.SetVolume(volume))
    }

    fun toggleMute() {
        val muted = _state.value.snapshot?.muted == true
        _state.update { it.copy(snapshot = it.snapshot?.copy(muted = !muted)) }
        player.command(PlayerCommand.ToggleMute)
    }

    // -- the queue ------------------------------------------------------------

    /**
     * A drag's answer. **Only what is AFTER the playing row can move**
     * (`QueueList.svelte`): a target on or before the playhead is refused here,
     * because the queue's own rules are not something a gesture may break.
     */
    fun move(from: Int, to: Int) {
        if (from == to) return
        val index = _state.value.index
        if (from <= index || to <= index) return
        player.command(PlayerCommand.Move(from.toUInt(), to.toUInt()))
    }

    /** The ✕ on a row: only an upcoming one, and only once. */
    fun remove(index: Int, key: String) {
        val playing = _state.value.index
        if (index <= playing || index < 0) return
        player.command(PlayerCommand.Remove(index.toUInt(), key))
    }

    /**
     * « Vider la file »: everything after the playhead, in one tap with no
     * confirmation, so the toast takes it back. The rows stay in the core: the
     * undo of a 4 000-title queue sends one command and no row.
     */
    fun clearUpcoming() {
        if (_state.value.upcoming <= 0) return
        player.command(PlayerCommand.ClearUpcoming)
        undoable("File vidée") { player.command(PlayerCommand.UndoClear) }
    }

    /**
     * « Enregistrer en playlist »: the WHOLE queue, in order (`PlaylistPicker`'s
     * `queueRefs` is `player.queue`, played rows included). One read on [io], in
     * pages of [QUEUE_PAGE], only when the person asks — a 4 000-title queue is
     * eight pages, never a page per scroll.
     */
    suspend fun queueRows(): List<uniffi.nz_ffi.TrackRow> = withContext(io) {
        val source = _state.value.queue ?: return@withContext emptyList()
        val len = source.len()
        buildList {
            var at = 0
            while (at < len) {
                val page = source.window(at, minOf(QUEUE_PAGE, len - at))
                if (page.isEmpty()) break
                addAll(page)
                at += page.size
            }
        }
    }

    // -- the room -------------------------------------------------------------

    /**
     * The quality, applied at the NEXT track (the badge's rule, desktop D14a's
     * own): the setting is saved now, and the toast says when it takes effect —
     * a menu that offered a live switch would re-open a playing stream under the
     * person's ears.
     */
    fun setQuality(quality: Quality) {
        val audio = _state.value.audio ?: return
        if (audio.quality == quality) return
        val next = audio.copy(quality = quality)
        _state.update { it.copy(audio = next) }
        player.setAudio(next)
        toast("Qualité : ${qualityLabel(quality)} · au prochain titre")
    }

    /**
     * A timer appeared that [setSleep] did not ask for: the player set it again
     * because play was pressed right after it stopped the music (`sleep.js`'s
     * re-arm, core `Machine::rearm_sleep`). The person is told, as the web's
     * toast does; « Désactiver » is in the moon's menu.
     */
    @Volatile private var ownSleep = false

    private fun sayRearm(before: SleepState?, after: SleepState?) {
        if (before != null || after == null) return
        if (ownSleep) {
            ownSleep = false
            return
        }
        val what = if (after.atEndOfTrack) "fin du titre" else minutesName(after.minutes)
        toast("Minuteur relancé : $what")
    }

    /** A sleep timer: minutes, the end of the track, or `null` to cancel it. */
    fun setSleep(timer: SleepTimer?) {
        ownSleep = timer != null && _state.value.snapshot?.sleep == null
        player.setSleep(timer)
        val sentence = when (timer) {
            null -> "Minuteur désactivé"
            is SleepTimer.EndOfTrack -> "Le lecteur s'arrêtera à la fin de ce titre"
            is SleepTimer.Minutes -> "Le lecteur s'arrêtera dans ${minutesName(timer.minutes)}"
        }
        toast(sentence)
    }

    // -- a podcast's rate -----------------------------------------------------

    /** The show a rate belongs to: `channel` first, else the album's provider id. */
    fun showKey(now: NowPlaying?): String? = PodcastSpeed.keyOf(now)

    /** The rate the chip draws (`null` for anything that is not an episode). */
    fun speedRate(): Float? = _state.value.speedRate

    /**
     * A rate chosen for the playing show. It is remembered per show — the SPA's
     * rule — and applied through the player, which owns the engine's speed.
     */
    fun chooseSpeed(rate: Float) {
        val show = showKey(_state.value.current) ?: return
        service.setSpeed(show, rate)
        _state.update { it.copy(speedRate = rate) }
        val audio = _state.value.audio ?: return
        player.setAudio(audio.copy(speed = rate))
    }

    private fun speedFor(snapshot: PlayerSnapshot?, audio: AudioSettings?): Float? {
        val show = PodcastSpeed.keyOf(snapshot?.current) ?: return null
        val fromStore = runCatching { service.speed(show) }.getOrDefault(audio?.speed ?: 1f)
        return if (fromStore > 0f) fromStore else (audio?.speed ?: 1f)
    }

    /**
     * The lyrics of the playing title, asked when the audio is under way — the
     * SPA's `ladder.js` rule (nobody reads along before the song starts, and a
     * request that races its own audio spends the first second of a mobile link
     * on words). Returns the key to ask for, or `null`.
     */
    fun lyricsKeyWhenPlayable(): String? {
        val state = _state.value
        if (state.snapshot?.state != PlayState.PLAYING) return null
        return state.current?.key?.takeIf { it.isNotBlank() }
    }

    /** The title whose genre was answered: a pause does not ask again. */
    private var styleAsked: String? = null

    /**
     * The genre the server serves for [key] — `lib/trackverdict.js`: the copy on
     * disk first (0 requests), then the server once the audio is under way
     * ([playing], the same ladder rule as the lyrics). The core asks as the page
     * does (one empty question for a title in hand, the widening polls for one
     * being measured), and the line follows a genre given from the tag sheet
     * over the player. A failure or an old server leaves the line as it is: it
     * is a label, never an error. Ends with the caller's coroutine.
     */
    suspend fun loadStyle(key: String, playing: Boolean): Unit = coroutineScope {
        if (key.isBlank()) return@coroutineScope
        fun say(style: uniffi.nz_ffi.TrackStyleData) =
            _state.update { if (it.styleKey == key) it.copy(style = styleLine(style)) else it }
        if (_state.value.styleKey != key) {
            styleAsked = null
            val cached = withContext(io) { runCatching { service.cachedStyle(key) }.getOrNull() }
            _state.update { it.copy(style = styleLine(cached), styleKey = key) }
        }
        if (playing && styleAsked != key) {
            launch {
                withContext(io) { runCatching { service.trackStyle(key) }.getOrNull() }?.let {
                    styleAsked = key
                    say(it)
                }
            }
        }
        while (true) {
            say(withContext(io) { runCatching { service.styleChanged(key) }.getOrNull() } ?: break)
        }
    }

    /**
     * The playing episode's chapters (`chapters.js#loadChapters`): the disk's
     * copy at once, then ONE request per episode — the header names the chapter
     * and the rail marks them. A failure keeps what the disk had: the header
     * then says « À propos », never an error.
     */
    suspend fun loadChapters(episodeId: String) {
        if (episodeId.isBlank() || _state.value.chaptersKey == episodeId) return
        val cached = withContext(io) { runCatching { service.cachedChapters(episodeId) }.getOrNull() }
        _state.update { it.copy(chapters = cached?.chapters.orEmpty(), chaptersKey = episodeId) }
        val fresh = withContext(io) { runCatching { service.chapters(episodeId) }.getOrNull() } ?: return
        _state.update { if (it.chaptersKey == episodeId) it.copy(chapters = fresh.chapters) else it }
    }

    /** One save of the queue's order is the player's: nothing is written here. */
    suspend fun warmAudio() = withContext(io) { refresh() }
}

/**
 * The episode's `.ctx-s` (`MobileNowPlaying.svelte#ctxLine`): « Chapitre 3 ·
 * titre » inside a chapter, « Prochain chapitre · titre » before one, the
 * chapter count past the last one, else « À propos ».
 */
internal fun chapterLine(chapters: List<uniffi.nz_ffi.ChapterData>, positionS: Double): String {
    if (chapters.isEmpty()) return "À propos"
    val t = positionS.coerceAtLeast(0.0)
    val at = chapters.indexOfLast { it.start.toDouble() <= t }
    if (at >= 0) {
        val chapter = chapters[at]
        val end = chapter.end
        if (end == null || t < end.toDouble()) {
            // The core's own label (`chapters.js#chapterLabel`), rebuilt if absent.
            if (chapter.label.isNotBlank()) return chapter.label
            val base = "Chapitre ${at + 1}"
            return if (chapter.title.isNotBlank()) "$base · ${chapter.title.trim()}" else base
        }
    }
    val next = chapters.indexOfFirst { it.start.toDouble() > t }
    if (next >= 0) {
        return "Prochain chapitre · " + chapters[next].title.trim().ifBlank { "Chapitre ${next + 1}" }
    }
    return if (chapters.size > 1) "${chapters.size} chapitres" else "1 chapitre"
}

/** `{styleLabel} · {bpm} BPM`, the SPA's `.ctx-s`; `null` when there is no genre. */
internal fun styleLine(style: uniffi.nz_ffi.TrackStyleData?): String? {
    val label = style?.label?.trim().orEmpty()
    if (label.isEmpty()) return null
    return if (style!!.bpm > 0u) "$label · ${style.bpm} BPM" else label
}

/** The badge's own text: `Auto`, `FLAC`, `320`… (the SPA's `SHORT` map). */
fun qualityLabel(quality: Quality): String = when (quality) {
    Quality.AUTO -> "Auto"
    Quality.FLAC -> "FLAC"
    Quality.OPUS320 -> "Opus 320"
    Quality.OPUS256 -> "Opus 256"
    Quality.OPUS192 -> "Opus 192"
    Quality.OPUS128 -> "Opus 128"
    Quality.OPUS64 -> "Opus 64"
}

/** The badge's short form, in mono. */
fun qualityShort(quality: Quality): String = when (quality) {
    Quality.AUTO -> "AUTO"
    Quality.FLAC -> "FLAC"
    Quality.OPUS320 -> "320"
    Quality.OPUS256 -> "256"
    Quality.OPUS192 -> "192"
    Quality.OPUS128 -> "128"
    Quality.OPUS64 -> "64"
}

/** One line of French for a rung, the SPA's `HINT`. */
fun qualityHint(quality: Quality): String = when (quality) {
    Quality.AUTO -> "Selon le débit mesuré"
    Quality.FLAC -> "Sans perte"
    Quality.OPUS320 -> "Haute qualité"
    Quality.OPUS256 -> "Haute qualité"
    Quality.OPUS192 -> "Bon compromis"
    Quality.OPUS128 -> "Standard"
    Quality.OPUS64 -> "Données réduites"
}

/** « 5 minutes », « 1 heure », « 1 h 30 » — the sleep menu's own names. */
fun minutesName(minutes: UInt): String {
    val m = minutes.toInt()
    return when {
        m < 60 -> "$m minutes"
        m == 60 -> "1 heure"
        else -> "${m / 60} h ${(m % 60).toString().padStart(2, '0')}"
    }
}

/** « 12 min », « fin du titre » — what the moon's badge says. */
fun sleepLabel(sleep: SleepState?): String = when {
    sleep == null -> ""
    sleep.atEndOfTrack -> "fin du titre"
    else -> "${sleep.minutes} min"
}

/** « 1,25× » — French decimal comma, the speed chip's own label. */
fun speedLabel(rate: Float): String {
    if (rate == 1f) return "1×"
    val rounded = Math.round(rate * 100f) / 100f
    return rounded.toString().replace('.', ',') + "×"
}

/** The page a full read of the queue asks for (`queueRows`). */
internal const val QUEUE_PAGE = 500
