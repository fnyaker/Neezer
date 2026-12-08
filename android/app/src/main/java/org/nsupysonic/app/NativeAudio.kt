package org.nsupysonic.app

import android.content.Context
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.DefaultAudioTrackBufferSizeProvider
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import org.json.JSONObject
import java.io.EOFException
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.Channels
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.util.concurrent.atomic.AtomicInteger

/**
 * The page's audio elements, played by Media3/ExoPlayer in the app's process.
 *
 * The web player keeps its whole logic — the queue, the crossfade, the
 * normalization riding the volume — and only the ELEMENT changes:
 * lib/audio/nativeplayer.js puts one of these players behind the
 * HTMLMediaElement interface Player.svelte is written against. Each player is
 * an id; the page sends commands (Bridge.naCmd) and gets its state back through
 * `window.__nsAudio(id, state)`, on every change and four times a second while
 * it plays. Every state echoes the sequence number of the last command applied
 * (`c`), which is how the page tells a report that predates its last pause or
 * seek from one that answers it.
 *
 * Rules the WebView's own media requests follow, kept here:
 *  - sources are the configured server's URLs only (Prefs.isServerUrl), read
 *    through Net (the session cookie to that server only, its pinned
 *    certificate, redirects followed by hand);
 *  - the audio focus is the APP's: ONE request for all the players, since a
 *    crossfade has two playing at once and two requests would make the first
 *    lose the focus to the second;
 *  - nothing outlives the page that made it: every player belongs to the
 *    document that made it (a token it draws at load), the first player a new
 *    document asks for releases the old document's, the page releases its own
 *    on `pagehide`, and the WebView going away releases them all (releaseAll).
 *
 * Two things the page cannot do for itself, because it may not be running:
 *  - CONTINUE. Hidden behind a locked screen the page is silent as far as
 *    Chromium knows (the sound comes out of here), and a hidden silent page is
 *    throttled and then frozen: the `ended` of a track reached a page that only
 *    ran again once somebody unlocked the phone. So while it is hidden the page
 *    names the track that follows (op `next`) and the player that finishes
 *    starts it on its own, reporting `adv`; the page catches up when it wakes
 *    (Player.svelte#onNativeAdvance).
 *  - SEEK IN A STREAM WITH NO LENGTH. A first play, or the first play at an
 *    Opus quality, is generated as it is sent: no Content-Length, no ranges, so
 *    ExoPlayer has no seek map and sends any seek back to 0. Such a seek is
 *    held (`chase`): the position reported is the target, the stream is read
 *    to its end (the buffer is sized to hold a whole track, which is also what
 *    lets the server finish its cached copy), then the same URL is opened
 *    again — now a file with ranges — at the target, muted until it lands.
 *
 * Everything runs on the main looper: the bridge's binder thread only posts.
 */
@OptIn(UnstableApi::class)
class NativeAudio(
    private val context: Context,
    private val prefs: Prefs,
    private val cookieFor: (String) -> String?,
    private val emit: (Int, String) -> Unit,
    // A download in the app's storage (OfflineStore), played off the disk.
    private val localFile: (String) -> File? = { null },
    // The analysis frames (NativeAnalysis), for lib/audio/engine.js.
    emitFrames: ((String) -> Unit)? = null,
    // A player went on to the next track by itself: what the page said of it
    // (title, artist, album, cover, duration), for the notification.
    private val onAdvance: (JSONObject?) -> Unit = {},
    // The list is low and the activity is stopped: the page may be running
    // enough to name more (bridge 10). It re-sends op `next` if it does.
    private val onNeedNext: (Int) -> Unit = {},
    // The list is empty and the player reached the end: the service must say
    // "paused" instead of leaving a playing notification over silence.
    private val onStalled: () -> Unit = {},
    // The app's own player needs (true) or no longer needs (false) the network:
    // the downloads' gate (OfflineStore/YieldGate), so a locked screen cannot
    // expire the lease it holds for the stream it is reading (LinkNeed).
    private val onLinkNeeded: (Boolean) -> Unit = {},
) {
    /** The rhythm analyser on what the players play; null without the native core. */
    val analysis: NativeAnalysis? = if (emitFrames != null && NsCore.available) NativeAnalysis(emitFrames) else null

    // The EQ and the bass lift every player's chain applies (NsProcessor).
    @Volatile private var fx = NsProcessor.Fx(0, FloatArray(10), 0f)
    // The mono fold and the balance of the app's own output (PanProcessor).
    @Volatile private var panMono = false
    @Volatile private var panBalance = 0f

    /** The page's effects: `{eq: [10 dB], bass: 0..1}` (graph.js's settings). */
    fun setFx(json: String) {
        val o = try {
            JSONObject(json)
        } catch (_: Exception) {
            return
        }
        val bands = FloatArray(10)
        o.optJSONArray("eq")?.let { a ->
            for (i in 0 until minOf(10, a.length())) {
                val v = a.optDouble(i, 0.0)
                bands[i] = if (v.isFinite()) v.toFloat().coerceIn(-16f, 16f) else 0f
            }
        }
        val amount = o.optDouble("bass", 0.0).let { if (it.isFinite()) it.coerceIn(0.0, 1.0) else 0.0 }
        fx = NsProcessor.Fx(fx.version + 1, bands, (amount * 12).toFloat())
        panMono = o.optBoolean("mono", panMono)
        panBalance = o.optDouble("balance", panBalance.toDouble())
            .let { if (it.isFinite()) it.coerceIn(-1.0, 1.0).toFloat() else 0f }
    }

    /** One command for the analyser (NativeAnalysis.command). */
    fun analyse(json: String) {
        val a = analysis ?: return
        main.post { a.command(json) }
    }

    private val main = Handler(Looper.getMainLooper())
    private val nextId = AtomicInteger(1)
    private val live = AtomicInteger(0)
    private val slots = HashMap<Int, Slot>()
    private var page = ""
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private var focusRequest: AudioFocusRequest? = null
    private var hasFocus = false
    private val pausedByFocus = HashSet<Int>()
    // The player the page told to play last: the one that goes on by itself.
    private var lastPlayed = 0
    // Whether the app's players, together, need the link for what they stream
    // (the downloads' gate): see noteLink().
    private var linkHeld = false
    // Whether the activity is started. Only while it is stopped do the players
    // follow the page's list and cut a trimmed track themselves: then the page
    // may be throttled or stopped by the OS, and a transition it starts there
    // stalls; while it is shown, the page does them as it always has.
    private var foreground = true

    /**
     * A media button's next / previous (the notification, a headset, the lock screen) while
     * the activity is stopped: this player makes the change itself, from the list the page
     * named, because the page it would otherwise be sent to is throttled, frozen or gone —
     * a hidden page's timers run once a minute after five minutes (developer.chrome.com,
     * "timer throttling in Chrome 88") and a frozen one runs nothing (Page Lifecycle API).
     * False when it is not ours to do (the page is shown, nothing to go to): the command
     * then goes to the page as it always did.
     */
    fun skip(forward: Boolean): Boolean = onMain { doSkip(forward) }

    private fun doSkip(forward: Boolean): Boolean =
        !foreground && slots[lastPlayed]?.skip(forward) == true

    /**
     * A media button's play / pause / seek (the notification, a headset, the lock screen,
     * the car card) while the activity is stopped: applied here, on the player the page
     * told to play last, for the same reason [skip] is (NativeRouting.transport). A
     * frozen page runs no task, so `evaluateJavascript` used to queue the pause until the
     * phone was unlocked while the MediaSession kept saying "playing". The player's state
     * carries the change back to the page, which adopts it when it runs (its `p`/`t`
     * fields, and an explicit `seeked` for a seek).
     *
     * False when it is not ours to do (the page is shown, or it plays through its own
     * `<audio>`): the command then goes to the page as it always did.
     */
    fun transport(cmd: String, value: Double?): Boolean = onMain { doTransport(cmd, value) }

    private fun doTransport(cmd: String, value: Double?): Boolean {
        val slot = slots[lastPlayed] ?: return false
        if (NativeRouting.transport(foreground, true, cmd) != TransportTarget.APP) return false
        return slot.transport(cmd, value)
    }

    /** Whether one of the app's own players is playing (or told to): false when the sound is the page's. */
    fun isPlaying(): Boolean = onMain { slots.values.any { it.player.isPlaying || it.player.playWhenReady } }

    /** Runs [block] on the main looper (where every player lives), bounded. */
    private fun onMain(block: () -> Boolean): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        var done = false
        val latch = java.util.concurrent.CountDownLatch(1)
        main.post {
            try {
                done = block()
            } finally {
                latch.countDown()
            }
        }
        latch.await(500, java.util.concurrent.TimeUnit.MILLISECONDS)
        return done
    }

    /** The activity was started (true) or stopped (false). */
    fun setForeground(fg: Boolean) {
        main.post {
            if (fg == foreground) return@post
            foreground = fg
            for (s in slots.values) s.onForeground()
        }
    }

    /** A new player's id; one the app cannot make answers with an error at once. */
    fun create(page: String): Int {
        val id = nextId.getAndIncrement()
        main.post {
            if (page != this.page) {
                // A new document: what the last one made answers to nobody.
                for (s in slots.values.toList()) s.release()
                slots.clear()
                pausedByFocus.clear()
                noteLink()
                this.page = page
            }
            // A page that leaks players is told on the first one it cannot have.
            if (live.get() >= MAX_PLAYERS) {
                refuse(id)
                return@post
            }
            live.incrementAndGet()
            try {
                slots[id] = Slot(id)
            } catch (_: Exception) {
                live.decrementAndGet()
                refuse(id)
            }
        }
        return id
    }

    private fun refuse(id: Int) =
        emit(id, JSONObject().put("c", 0).put("ev", "error").put("code", 4).put("msg", "no player").toString())

    fun command(id: Int, json: String) {
        val o = try {
            JSONObject(json)
        } catch (_: Exception) {
            return
        }
        main.post {
            val slot = slots[id]
            if (slot == null) {
                if (o.optString("op") != "release") refuse(id)
            } else slot.command(o)
        }
    }

    /** The page that owned the players is gone (reload, navigation, teardown). */
    fun releaseAll() {
        val run = Runnable {
            for (s in slots.values.toList()) s.release()
            slots.clear()
            pausedByFocus.clear()
            abandonFocus()
            analysis?.release()
            noteLink()
        }
        if (Looper.myLooper() == Looper.getMainLooper()) run.run() else main.post(run)
    }

    /**
     * The downloads' gate, from the app's side: while any of the players is
     * pulling a stream it needs the link, and `OfflineStore` holds it back for
     * us (LinkNeed). The page's own lease expires behind a locked screen — its
     * renewal is a `setInterval` and the element's events, and a frozen page
     * runs neither — so the player that actually reads the network keeps one
     * itself. One switch for every player: a crossfade has two, and a download
     * must yield to either.
     */
    private fun noteLink() {
        var want = false
        for (s in slots.values) if (s.linkOn) {
            want = true
            break
        }
        if (want == linkHeld) return
        linkHeld = want
        onLinkNeeded(want)
    }

    // --- the audio focus, for all the players at once ------------------------

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change -> onFocus(change) }

    private fun requestFocus() {
        if (hasFocus) return
        val req = focusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            // A notification ducking us is the system's job.
            .setWillPauseWhenDucked(false)
            .setOnAudioFocusChangeListener(focusListener, main)
            .build()
            .also { focusRequest = it }
        // Denied (a phone call): play anyway, as the WebView did.
        hasFocus = audioManager?.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun abandonFocus() {
        val req = focusRequest ?: return
        if (hasFocus) audioManager?.abandonAudioFocusRequest(req)
        hasFocus = false
    }

    private fun onFocus(change: Int) {
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                hasFocus = false
                pausedByFocus.clear()
                for (s in slots.values) s.player.playWhenReady = false
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                // Not held any more: the next `play` (a skip included) asks
                // again, instead of resuming into another app's audio.
                hasFocus = false
                for (s in slots.values) if (s.player.playWhenReady) {
                    pausedByFocus.add(s.id)
                    s.player.playWhenReady = false
                }
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                hasFocus = true
                for (id in pausedByFocus) slots[id]?.player?.playWhenReady = true
                pausedByFocus.clear()
            }
        }
    }

    // --- one player ----------------------------------------------------------

    /** What follows the current track, as the page named it (op `next`). */
    private class Next(
        val url: String, val atMs: Long, val endMs: Long, val vol: Float, val key: String, val meta: JSONObject?
    )

    private inner class Slot(val id: Int) : Player.Listener {
        val proc = NsProcessor(id, analysis) { fx }
        val pan = PanProcessor({ panMono }, { panBalance })
        val player: ExoPlayer = ExoPlayer.Builder(
            context,
            Renderers(
                context, proc, pan,
                // The sink's listener runs on the PLAYBACK thread: count and
                // report on the main looper, where every player lives.
                onUnderrun = {
                    main.post {
                        if (!released) {
                            underruns++
                            send(null)
                        }
                    }
                },
                onSink = { config ->
                    val ch = proc.channels.coerceAtLeast(1)
                    val ms = config.bufferSize.toLong() * 1000L /
                        (config.sampleRate.toLong() * 2L * ch)
                    main.post {
                        if (!released) {
                            sinkBufferMs = ms
                            sinkSampleRate = config.sampleRate
                            send(null)
                        }
                    }
                },
            ),
        )
            .setMediaSourceFactory(
                DefaultMediaSourceFactory(DataSource.Factory {
                    ServerDataSource(prefs, cookieFor, localFile) { u -> main.post { onSourceRead(u) } }
                })
            )
            // A whole track in memory rather than ExoPlayer's 50 s: a stream with
            // no length can only be sought once it has been read to its end, and
            // the server only keeps its copy of a stream somebody read whole.
            //
            // The two SHORT numbers are what a listener hears. `bufferForPlayback`
            // is how much is needed to START (a slow start is not a failure, but
            // 2.5 s of silence before every track was), and
            // `bufferForPlaybackAfterRebuffer` is how much is needed to RESUME.
            // It used to be 5 s: a source feeding at about realtime (a live Opus
            // transcode, a marginal link) reached 5 s of buffer, played it down
            // over the next 5 s, waited for 5 s again — the exact "every five
            // seconds, a few milliseconds of play/pause" report. Half a second
            // turns a refill into a blink instead of a stall. The 30 min / 32 MB
            // targets above are untouched: they are for seeking, not for this.
            .setLoadControl(
                DefaultLoadControl.Builder()
                    .setBufferDurationsMs(BUFFER_MS, BUFFER_MS, 1_000, 500)
                    .setTargetBufferBytes(BUFFER_BYTES)
                    .setPrioritizeTimeOverSizeThresholds(false)
                    .build()
            )
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                false // the focus is handled above, once for every player
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        private var lastCmd = 0L
        // What the output really did, for the journal: AudioTrack underruns
        // (the sink starving), rebuffers (the source starving) and the AudioTrack
        // buffer Media3 actually gave us. Nothing here changes playback.
        private var underruns = 0
        private var rebuffers = 0
        private var sinkBufferMs = 0L
        private var sinkSampleRate = 0
        private var everReady = false
        // The page's number of the last command THIS field has applied. lastCmd
        // only says what ARRIVED: ExoPlayer reports BUFFERING from inside
        // prepare(), and that state, read before playWhenReady was set, told the
        // page "paused" for every skip — the page then paused and resumed.
        private var pc = 0L
        private var tc = 0L
        private var hasItem = false
        private var prepared = false
        private var pendingSeek = false
        private var released = false
        private var url = ""
        // Whether `url` is a download read off the disk (no network to share): resolved
        // once per source, not on every tick.
        private var localSrc = false
        // The current source was read from its first byte to its last.
        private var complete = false
        // A seek held in a stream with no seek map (ms), -1 when none.
        private var chaseMs = -1L
        private var chaseTries = 0
        private var chaseReopened = false
        // The page's volume, kept while a chase holds the player muted.
        private var vol = 1f
        // What follows, in order, as the page last named it.
        private var next: List<Next> = emptyList()
        // The tracks this player went on to by itself, oldest first (the last is the one playing):
        // what "previous" goes back to while the page cannot be asked.
        private val trail = ArrayList<Next>()
        private var curAtMs = 0L
        // The key of the track this player went on to by itself, until the next source.
        private var curKey = ""
        // Where the current track's audio ends (the page's silence trim), 0 for its file's end.
        private var curEndMs = 0L
        // "off" | "one" | "all", as the page named it (bridge 10).
        private var repeatMode = "off"
        // Last time this player asked the page for more (elapsedRealtime).
        private var lastNeedAt = 0L
        // The end of the list has already been reported as paused.
        private var stalledSent = false
        // A network failure retried in the background (the page is frozen and
        // its own recovery ladder cannot run).
        private var retryCount = 0
        // Consecutive titles the app skipped because they could not be played
        // (NativeRouting.fault): a broken server must not burn the whole list.
        private var faultSkips = 0
        // The reason of a title this player is about to skip (bridge 10, `fault`
        // in the advancing state): the page learns it when it runs again.
        private var nextFault: String? = null
        // Whether this player needs the network right now (the downloads' gate).
        var linkOn = false
            private set
        private val retryEvent = Runnable { doRetry() }
        private val window = Timeline.Window()
        private val chaseTimeout = Runnable { endChase() }
        private val trimCheck = Runnable { checkTrim() }
        private val tick = object : Runnable {
            override fun run() {
                if (released || !player.isPlaying) return
                checkTrim()
                if (released) return
                // Four states a second into a frozen renderer queue up until the
                // phone is unlocked: a page that runs nothing reads none of them,
                // and the trimmed end is timed on this clock anyway.
                if (NativeRouting.tickToPage(foreground)) send("tick") else refreshLink()
                main.postDelayed(this, TICK_MS)
            }
        }

        init {
            player.addListener(this)
        }

        fun command(o: JSONObject) {
            if (released) return
            // Any command from the page means it is alive and owns the next
            // action: a native retry queued for a frozen page must not fight it.
            cancelRetry()
            lastCmd = maxOf(lastCmd, o.optLong("c", lastCmd))
            when (o.optString("op")) {
                "src" -> {
                    val url = o.optString("url")
                    cancelChase()
                    next = emptyList()
                    trail.clear()
                    curAtMs = 0L
                    curKey = ""
                    curEndMs = 0
                    repeatMode = "off"
                    stalledSent = false
                    retryCount = 0
                    main.removeCallbacks(trimCheck)
                    complete = false
                    everReady = false
                    setUrl(url)
                    pendingSeek = false
                    player.stop()
                    player.clearMediaItems()
                    hasItem = false
                    prepared = false
                    if (!prefs.isServerUrl(url)) {
                        error(4, "source refused")
                        return
                    }
                    player.playWhenReady = false
                    proc.startAt = 0.0
                    setVol(o.optDouble("v", 1.0))
                    player.setPlaybackSpeed(rate(o.optDouble("r", 1.0)))
                    player.setMediaItem(MediaItem.fromUri(url))
                    hasItem = true
                    if (o.optBoolean("pre", true)) prepare()
                    pc = lastCmd
                    tc = lastCmd
                    send(null)
                }
                "clear" -> {
                    cancelChase()
                    next = emptyList()
                    curKey = ""
                    curEndMs = 0
                    repeatMode = "off"
                    stalledSent = false
                    retryCount = 0
                    main.removeCallbacks(trimCheck)
                    complete = false
                    everReady = false
                    setUrl("")
                    pendingSeek = false
                    player.stop()
                    player.clearMediaItems()
                    hasItem = false
                    prepared = false
                    pc = lastCmd
                    tc = lastCmd
                    send(null)
                }
                "play" -> start()
                "pause" -> pauseNow()
                "seek" -> seekTo((o.optDouble("t", 0.0) * 1000).toLong().coerceAtLeast(0))
                "volume" -> setVol(o.optDouble("v", 1.0))
                "next" -> {
                    next = parseNext(o)
                    curEndMs = msOf(o.optDouble("end", 0.0))
                    repeatMode = o.optString("rep", "off").let {
                        if (it == "one" || it == "all") it else "off"
                    }
                    stalledSent = false
                    checkTrim()
                    // A refill that arrives after the list already ended is the
                    // app's next track: start it now instead of waiting for the
                    // page to come back and reload a source.
                    if (!foreground && player.playbackState == Player.STATE_ENDED && next.isNotEmpty()) {
                        advance(next.first())
                        return
                    }
                    maybeNeedNext()
                }
                "rate" -> {
                    player.setPlaybackSpeed(rate(o.optDouble("r", 1.0)))
                    send(null)
                }
                "state" -> send(null)
                "release" -> {
                    cancelRetry()
                    release()
                    slots.remove(id)
                    noteLink()
                }
            }
        }

        // The three transport commands, shared by the page's own commands and the
        // MediaSession's (NativeAudio.transport): the same code path, so a pause
        // from a headset and a pause from the page leave the player in one state.

        private fun start() {
            // Before prepare(): it reports BUFFERING from inside the call, and a
            // state read before playWhenReady was set said "paused" to a page
            // whose `play` was already on the wire.
            player.playWhenReady = true
            requestFocus()
            pausedByFocus.remove(id)
            retryCount = 0
            stalledSent = false
            // The analyser follows the player told to play last: the
            // incoming track of a crossfade, the one the page names.
            analysis?.analysed = id
            lastPlayed = id
            if (hasItem) prepare()
            if (chaseMs < 0 && player.playbackState == Player.STATE_ENDED) {
                proc.startAt = 0.0
                player.seekTo(0)
            }
            pc = lastCmd
            send(null)
        }

        private fun pauseNow() {
            pausedByFocus.remove(id)
            player.playWhenReady = false
            pc = lastCmd
            send(null)
        }

        private fun seekTo(ms: Long) {
            if (!hasItem) {
                send("seeked")
                return
            }
            tc = lastCmd
            prepare()
            if (knownUnseekable()) {
                startChase(ms)
                return
            }
            cancelChase()
            pendingSeek = true
            proc.startAt = ms / 1000.0
            player.seekTo(ms)
            // A seek that needs no buffering may never leave READY.
            if (player.playbackState == Player.STATE_READY) {
                pendingSeek = false
                send("seeked")
            } else send(null)
        }

        /**
         * One transport command from the MediaSession (NativeAudio.doTransport):
         * true when this player applied it. The sequence number is untouched —
         * the page is not the one asking — so its next state shows the change
         * and the page adopts it as it does the app's own advance (`p`, `t`, and
         * an explicit `seeked`).
         */
        fun transport(cmd: String, value: Double?): Boolean {
            if (released) return false
            when (cmd) {
                "play" -> {
                    if (!hasItem) return false
                    cancelRetry()
                    start()
                }
                "pause" -> {
                    if (!hasItem) return false
                    cancelRetry()
                    pauseNow()
                }
                "seek" -> {
                    if (!hasItem) return false
                    val t = value?.takeIf { it.isFinite() && it >= 0 } ?: return false
                    cancelRetry()
                    seekTo((t * 1000).toLong())
                }
                else -> return false
            }
            return true
        }

        /** The page answered (or a command arrived): no native retry is pending. */
        private fun cancelRetry() {
            main.removeCallbacks(retryEvent)
            retryCount = 0
        }

        /** One attempt at reopening the same source (the page is frozen). */
        private fun doRetry() {
            if (released || foreground || !hasItem) return
            prepared = false
            prepare()
            if (player.playWhenReady) player.play()
            send(null)
        }

        private fun scheduleRetry() {
            if (retryCount >= RETRY_MAX) return
            val delay = RETRY_DELAYS_MS[minOf(retryCount, RETRY_DELAYS_MS.size - 1)]
            retryCount++
            main.postDelayed(retryEvent, delay)
        }

        /** Whether a Media3 playback error is worth reopening the same source. */
        private fun isRetryable(e: PlaybackException): Boolean {
            val status = (e.cause as? androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException)
                ?.responseCode
            return NativeRouting.isRetryable(e.errorCode, status)
        }

        /** The app's list is low: ask the page, at most once every REFILL_MS. */
        private fun maybeNeedNext() {
            if (foreground || released || repeatMode == "one" || next.size > REFILL_LOW) return
            val now = SystemClock.elapsedRealtime()
            if (now - lastNeedAt < REFILL_MS) return
            lastNeedAt = now
            onNeedNext(id)
        }

        /** Repeat one, run by the app while the page cannot do it. */
        private fun restartCurrent() {
            if (!hasItem) return
            cancelRetry()
            stalledSent = false
            retryCount = 0
            main.removeCallbacks(trimCheck)
            cancelChase()
            pendingSeek = true
            proc.startAt = curAtMs / 1000.0
            player.seekTo(curAtMs)
            player.playWhenReady = true
            pc = lastCmd
            send(null)
        }

        /** The list is empty and the track ended: the service must stop saying "playing". */
        private fun reportStalled() {
            if (stalledSent) return
            stalledSent = true
            onStalled()
        }

        private fun prepare() {
            if (prepared) return
            prepared = true
            player.prepare()
        }

        private fun setVol(v: Double) {
            vol = if (v.isFinite()) v.toFloat().coerceIn(0f, 1f) else 1f
            if (!(chaseMs >= 0 && chaseReopened)) player.volume = vol
        }

        /** `{q: [{url, at, v, k, meta}]}`; anything that is not the server's ends the list. */
        private fun parseNext(o: JSONObject): List<Next> {
            val a = o.optJSONArray("q") ?: return emptyList()
            val out = ArrayList<Next>()
            for (i in 0 until minOf(a.length(), MAX_NEXT)) {
                val e = a.optJSONObject(i) ?: break
                val u = e.optString("url")
                if (u.isEmpty() || !prefs.isServerUrl(u)) break
                val at = msOf(e.optDouble("at", 0.0))
                val end = msOf(e.optDouble("e", 0.0)).let { if (it > at) it else 0L }
                val v = e.optDouble("v", 1.0).let { if (it.isFinite()) it.toFloat().coerceIn(0f, 1f) else 1f }
                out.add(Next(u, at, end, v, e.optString("k").take(128), e.optJSONObject("meta")))
            }
            return out
        }

        private fun msOf(s: Double): Long = if (s.isFinite() && s > 0) (s * 1000).toLong() else 0L

        /** The activity's state changed: the page learns it, a trim may now be ours. */
        fun onForeground() {
            if (released) return
            if (foreground) {
                main.removeCallbacks(trimCheck)
                cancelRetry()
            } else {
                checkTrim()
                maybeNeedNext()
            }
            send(null)
        }

        /**
         * Whether this player goes on by itself now: the activity is stopped,
         * it is the one playing, and the page named what follows.
         */
        private fun followsList(): Boolean =
            !foreground && !released && id == lastPlayed && player.playWhenReady && chaseMs < 0 &&
                (next.isNotEmpty() || repeatMode == "one")

        /** In the background, a trimmed track ends where its audio does, on this player's own clock. */
        private fun checkTrim() {
            main.removeCallbacks(trimCheck)
            if (curEndMs <= 0 || !followsList() || player.playbackState != Player.STATE_READY) return
            val rem = curEndMs - player.currentPosition
            if (rem <= TRIM_EARLY_MS) {
                if (next.isNotEmpty()) advance(next.first()) else restartCurrent()
                return
            }
            // The tick is 250 ms: the last stretch is timed, so the cut lands on the trim.
            if (rem < TICK_MS * 2) {
                val speed = player.playbackParameters.speed.takeIf { it > 0f } ?: 1f
                main.postDelayed(trimCheck, (rem / speed).toLong().coerceAtLeast(1))
            }
        }

        /** Whether the current source is known to have no seek map. */
        private fun knownUnseekable(): Boolean {
            val tl = player.currentTimeline
            if (tl.isEmpty) return false
            val i = player.currentMediaItemIndex
            if (i < 0 || i >= tl.windowCount) return false
            tl.getWindow(i, window)
            return !window.isPlaceholder && !window.isSeekable
        }

        // --- a seek in a stream with no length ---------------------------------

        private fun startChase(ms: Long) {
            val first = chaseMs < 0
            chaseMs = ms
            chaseTries = 0
            if (first) {
                main.removeCallbacks(chaseTimeout)
                main.postDelayed(chaseTimeout, CHASE_MAX_MS)
            }
            send(null)
            if (!chaseReopened && (complete || player.playbackState == Player.STATE_ENDED)) reopen()
        }

        /** The same URL again, which the server now has whole, at the target. */
        private fun reopen() {
            if (chaseMs < 0 || url.isEmpty()) return
            if (++chaseTries > CHASE_TRIES) {
                endChase()
                return
            }
            chaseReopened = true
            complete = false
            player.volume = 0f
            proc.startAt = chaseMs / 1000.0
            player.setMediaItem(MediaItem.fromUri(url), chaseMs)
            prepared = false
            prepare()
        }

        private fun onSourceRead(u: String) {
            if (released || u != url) return
            complete = true
            if (chaseMs >= 0) reopen()
        }

        private fun cancelChase() {
            if (chaseMs < 0) return
            chaseMs = -1
            chaseReopened = false
            main.removeCallbacks(chaseTimeout)
            player.volume = vol
        }

        /** Gave up: the position is where the sound really is. */
        private fun endChase() {
            if (chaseMs < 0) return
            cancelChase()
            send("seeked")
        }

        /** The page names the track that follows; this player goes on to it by itself. */
        private fun advance(n: Next, fault: String? = null) {
            cancelRetry()
            stalledSent = false
            retryCount = 0
            // The title just left behind was skipped here: the page hears why in
            // the state that announces the next one (never an `error`, which would
            // hand the whole app's player to the page's for a single bad file).
            nextFault = fault
            next = next.drop(1)
            trail.add(n)
            if (trail.size > 20) trail.removeAt(0)
            curAtMs = n.atMs
            main.removeCallbacks(trimCheck)
            curEndMs = n.endMs
            cancelChase()
            setUrl(n.url)
            complete = false
            everReady = false
            pendingSeek = false
            vol = n.vol
            player.volume = vol
            proc.startAt = n.atMs / 1000.0
            player.setMediaItem(MediaItem.fromUri(n.url), n.atMs)
            hasItem = true
            prepared = false
            prepare()
            curKey = n.key.ifEmpty { "-" }
            send("adv")
            onAdvance(n.meta)
            maybeNeedNext()
        }

        /** A media button's next (true) or previous (false), made here; false when it is not ours. */
        fun skip(forward: Boolean): Boolean {
            if (released || id != lastPlayed || chaseMs >= 0) return false
            cancelRetry()
            if (forward) {
                if (next.isEmpty()) {
                    if (repeatMode == "one") {
                        restartCurrent()
                        return true
                    }
                    return false
                }
                advance(next.first())
                return true
            }
            // Previous, as every player does it: past three seconds it restarts the track,
            // earlier it goes back to the one before — when this player went through it.
            if (!hasItem) return false
            if (player.currentPosition > PREV_RESTART_MS || trail.size < 2) {
                if (trail.isEmpty() && curAtMs == 0L && player.currentPosition <= PREV_RESTART_MS) return false
                cancelChase()
                pendingSeek = true
                proc.startAt = curAtMs / 1000.0
                player.seekTo(curAtMs)
                send(null)
                return true
            }
            val current = trail.removeAt(trail.size - 1)
            val back = trail.last()
            // The track we leave goes back in front of the list: "next" returns to it.
            next = listOf(current) + next
            main.removeCallbacks(trimCheck)
            curEndMs = back.endMs
            cancelChase()
            setUrl(back.url)
            complete = false
            everReady = false
            pendingSeek = false
            vol = back.vol
            player.volume = vol
            proc.startAt = back.atMs / 1000.0
            curAtMs = back.atMs
            player.setMediaItem(MediaItem.fromUri(back.url), back.atMs)
            hasItem = true
            prepared = false
            prepare()
            curKey = back.key.ifEmpty { "-" }
            send("adv")
            onAdvance(back.meta)
            return true
        }

        private fun rate(r: Double): Float =
            if (r.isNaN()) 1f else r.toFloat().coerceIn(0.25f, 4f)

        fun release() {
            if (released) return
            released = true
            main.removeCallbacks(tick)
            main.removeCallbacks(chaseTimeout)
            main.removeCallbacks(trimCheck)
            main.removeCallbacks(retryEvent)
            pausedByFocus.remove(id)
            live.decrementAndGet()
            if (linkOn) {
                linkOn = false
                noteLink()
            }
            try {
                player.removeListener(this)
                player.release()
            } catch (_: Exception) {
                /* already gone */
            }
        }

        private fun send(ev: String?) {
            if (released) return
            refreshLink()
            val chasing = chaseMs >= 0
            val o = JSONObject()
                .put("c", lastCmd)
                .put("pc", pc)
                .put("tc", tc)
                .put("st", player.playbackState)
                .put("p", player.playWhenReady)
                // A held seek reads as the element's would: at its target.
                .put("t", (if (chasing) chaseMs else player.currentPosition) / 1000.0)
                .put("b", player.bufferedPosition / 1000.0)
                .put("sk", hasItem && player.isCurrentMediaItemSeekable)
                // Any position can be asked for: a stream with no length is chased.
                .put("sc", true)
                // The activity is stopped: the transitions are this player's (bridge 8).
                .put("bg", !foreground)
            // What the output really did (bridge 12). `un` is an AudioTrack
            // underrun the sink reported (the audio thread starved), `br` a
            // rebuffer after the source had been ready, `bb` the AudioTrack
            // buffer Media3 actually gave us (ms). Read by nativeplayer.js into
            // the client journal — the one thing that tells these apart.
            if (underruns > 0) o.put("un", underruns)
            if (rebuffers > 0) o.put("br", rebuffers)
            if (sinkBufferMs > 0) o.put("bb", sinkBufferMs).put("bs", sinkSampleRate)
            // Every state says it, so a page that missed the first (frozen) still learns it.
            if (curKey.isNotEmpty()) o.put("k", curKey).put("u", url)
            // A title skipped here (it could not be played): told once, with the
            // state that announces the one now playing. The page logs it.
            nextFault?.let { o.put("fault", it); nextFault = null }
            val d = player.duration
            if (hasItem && d != C.TIME_UNSET && d > 0) o.put("d", d / 1000.0)
            if (ev != null) o.put("ev", ev)
            emit(id, o.toString())
        }

        /**
         * Whether this player needs the network now, for the downloads' gate
         * (LinkNeed): playing a source that is not on disk with less than 30 s
         * (or 15 s when it was not holding) ahead of the playhead. Recomputed
         * from the buffer ExoPlayer reports on every state and every tick, and
         * pushed to the process's gate when it flips.
         */
        private fun refreshLink() {
            val network = hasItem && url.isNotEmpty() && !localSrc
            val active = player.playWhenReady &&
                (player.playbackState == Player.STATE_BUFFERING || player.playbackState == Player.STATE_READY)
            val ahead = (player.bufferedPosition - player.currentPosition) / 1000.0
            val on = LinkNeed.wanted(active, network, ahead, linkOn)
            if (on == linkOn) return
            linkOn = on
            noteLink()
        }

        /** The source this player carries; resolves once whether it is a download on disk. */
        private fun setUrl(u: String) {
            url = u
            localSrc = u.isNotEmpty() && localFile(u) != null
        }

        private fun error(code: Int, msg: String) {
            if (released) return
            emit(id, JSONObject().put("c", lastCmd).put("ev", "error").put("code", code).put("msg", msg).toString())
        }

        override fun onPlaybackStateChanged(state: Int) {
            if (chaseMs >= 0) {
                if (chaseReopened && state == Player.STATE_READY) {
                    if (knownUnseekable()) {
                        // Still generated as it is sent: muted, read it whole again.
                        if (complete) reopen()
                        return
                    }
                    if (kotlin.math.abs(player.currentPosition - chaseMs) > 1_000) player.seekTo(chaseMs)
                    cancelChase()
                    send("seeked")
                    return
                }
                if (state == Player.STATE_ENDED) {
                    // Read to its end, so the server has it whole.
                    complete = true
                    reopen()
                    return
                }
                send(null)
                return
            }
            if (state == Player.STATE_ENDED) {
                if (followsList()) {
                    if (next.isNotEmpty()) advance(next.first()) else restartCurrent()
                    return
                }
                if (!foreground && id == lastPlayed && player.playWhenReady && hasItem) reportStalled()
                send(null)
                return
            }
            if (state == Player.STATE_READY) {
                retryCount = 0
                stalledSent = false
                everReady = true
                // This title plays: a run of skipped ones is over (NativeRouting.fault).
                faultSkips = 0
                checkTrim()
            }
            // A REBUFFER, not the first fill of a fresh source: the player had
            // been ready and now has to wait for the source again. Counted so
            // the journal can tell "the sink starved" from "the network did".
            if (state == Player.STATE_BUFFERING && hasItem && everReady && player.playWhenReady) rebuffers++
            if (state == Player.STATE_READY && pendingSeek) {
                pendingSeek = false
                send("seeked")
            } else send(null)
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) = send(null)

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            main.removeCallbacks(tick)
            if (isPlaying) main.postDelayed(tick, TICK_MS)
        }

        override fun onPlayerError(e: PlaybackException) {
            cancelChase()
            pendingSeek = false
            prepared = false // a play() after an error prepares again
            // HTMLMediaElement's codes: 2 network, 3 decode, 4 source not supported.
            val code = when (e.errorCode) {
                in 3000..3999 -> 4
                in 4000..5999 -> 3
                else -> 2
            }
            // Who decides, and what: NativeRouting.fault holds the rule. The page is
            // frozen behind a locked screen and its own recovery ladder (probe, skip
            // the title, move on) cannot run, so a verdict about ONE title advances
            // instead of ending the whole list the page named.
            val action = NativeRouting.fault(
                foreground = foreground,
                retryable = isRetryable(e),
                retriesLeft = retryCount < RETRY_MAX,
                hasNext = next.isNotEmpty(),
                repeatOne = repeatMode == "one",
                skipsLeft = faultSkips < FAULT_SKIPS_MAX,
            )
            if (action == FaultAction.RETRY) {
                scheduleRetry()
                return
            }
            if (action == FaultAction.ADVANCE) {
                // The page hears WHY in the state that announces the next title
                // (`fault`), never as an `error` event: an `error` hands the whole
                // app's player to the page's for a day on a decode error
                // (nativeplayer.js#noteNativeFault), which behind a locked screen
                // is the very silence this fixes. The failed title is consumed.
                faultSkips++
                retryCount = 0
                advance(next.first(), e.errorCodeName)
                return
            }
            error(code, e.errorCodeName)
            // A failed next title after the retry budget is silence too: stop
            // the notification claiming otherwise until the page recovers it.
            if (!foreground && id == lastPlayed && hasItem) reportStalled()
        }
    }

    /** A player whose audio sink runs its PCM through [proc], then through [pan]. */
    private class Renderers(
        context: Context,
        private val proc: NsProcessor,
        private val pan: PanProcessor,
        private val onUnderrun: () -> Unit,
        private val onSink: (AudioSink.AudioTrackConfig) -> Unit,
    ) : DefaultRenderersFactory(context) {
        override fun buildAudioSink(
            context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean
        ): AudioSink {
            // Media3 1.4.1 sizes the AudioTrack from 4x the platform minimum,
            // constrained to 250..750 ms: on most phones that lands on the 250 ms
            // floor. That is the margin a normal-priority playback thread has to
            // survive a WebView, a decoder burst or a GC, and it is why an
            // otherwise healthy player cut for a few milliseconds. 500 ms to 1 s
            // is the range Media3 itself moved to later ("a fixed 500 ms buffer,
            // less device dependent"); the cost is only how much audio is already
            // written when a pause or a seek flushes the sink, which is silent.
            val sink = DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(enableFloatOutput)
                .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                .setAudioProcessors(arrayOf<AudioProcessor>(proc, pan))
                .setAudioTrackBufferSizeProvider(NativeSink.provider())
                .build()
            return MeteredSink(sink, onUnderrun, onSink)
        }
    }

    /**
     * The sink, with its two useful facts counted. `onUnderrun` fires on the
     * playback thread when the AudioTrack had nothing to play (the audio thread
     * was not fed in time); `onTrack` carries the AudioTrack Media3 really
     * created, including the buffer size — the number that says whether the fix
     * is in force on this device.
     */
    private class MeteredSink(
        sink: AudioSink,
        private val onUnderrun: () -> Unit,
        private val onTrack: (AudioSink.AudioTrackConfig) -> Unit,
    ) : ForwardingAudioSink(sink) {
        override fun setListener(listener: AudioSink.Listener) {
            super.setListener(object : AudioSink.Listener {
                override fun onPositionDiscontinuity() = listener.onPositionDiscontinuity()
                override fun onPositionAdvancing(positionUs: Long) = listener.onPositionAdvancing(positionUs)
                override fun onUnderrun(bufferSize: Int, bufferSizeMs: Long, elapsedSinceLastFeedMs: Long) {
                    onUnderrun()
                    listener.onUnderrun(bufferSize, bufferSizeMs, elapsedSinceLastFeedMs)
                }
                override fun onSkipSilenceEnabledChanged(enabled: Boolean) =
                    listener.onSkipSilenceEnabledChanged(enabled)
                override fun onOffloadBufferEmptying() = listener.onOffloadBufferEmptying()
                override fun onOffloadBufferFull() = listener.onOffloadBufferFull()
                override fun onAudioSinkError(error: Exception) = listener.onAudioSinkError(error)
                override fun onAudioCapabilitiesChanged() = listener.onAudioCapabilitiesChanged()
                override fun onAudioTrackInitialized(config: AudioSink.AudioTrackConfig) {
                    onTrack(config)
                    listener.onAudioTrackInitialized(config)
                }
                override fun onAudioTrackReleased(config: AudioSink.AudioTrackConfig) =
                    listener.onAudioTrackReleased(config)
                override fun onSilenceSkipped() = listener.onSilenceSkipped()
            })
        }
    }

    companion object {
        private const val MAX_PLAYERS = 6
        private const val TICK_MS = 250L
        // A trimmed end this close is reached: the cut is in the silence anyway.
        private const val TRIM_EARLY_MS = 15L
        // The buffer: a whole track of anything but a very long lossless one.
        private const val BUFFER_MS = 30 * 60 * 1000
        private const val BUFFER_BYTES = 32 * 1024 * 1024
        // A held seek gives up after this, or after this many reopenings.
        private const val CHASE_MAX_MS = 60_000L
        private const val CHASE_TRIES = 4
        // How many tracks ahead the page may name (bridge 10: long enough for
        // hours behind a frozen page; the page sends 200 compact entries).
        private const val MAX_NEXT = 256
        // Ask the page for more when this few remain, at most this often.
        private const val REFILL_LOW = 4
        private const val REFILL_MS = 30_000L
        // A network failure is retried this many times, at these delays, while
        // the activity is stopped and the page cannot recover the track itself.
        private const val RETRY_MAX = 3
        private val RETRY_DELAYS_MS = longArrayOf(2_000L, 5_000L, 10_000L)
        // Consecutive titles the app skipped because they could not be played:
        // past this, a broken server must not burn the rest of the named list.
        private const val FAULT_SKIPS_MAX = 3
        // "Previous" restarts the track past this, goes back before it.
        private const val PREV_RESTART_MS = 3_000L
    }
}

/**
 * The AudioTrack buffer the app's players ask Media3 for (NativeAudio.Renderers).
 * 4x the platform minimum, constrained to 500 ms..1 s: the default (250..750 ms)
 * sits on its 250 ms floor on most phones, which a normal-priority playback
 * thread under the WebView's load cannot survive. A JVM test holds the numbers
 * (NativeSinkTest) — the number itself is the fix.
 */
@OptIn(UnstableApi::class)
internal object NativeSink {
    const val MIN_US = 500_000
    const val MAX_US = 1_000_000
    fun provider(): DefaultAudioTrackBufferSizeProvider =
        DefaultAudioTrackBufferSizeProvider.Builder()
            .setMinPcmBufferDurationUs(MIN_US)
            .setMaxPcmBufferDurationUs(MAX_US)
            .build()
}

/**
 * The server's audio, read through Net: Range requests for seeking, the session
 * cookie, the pinned certificate. A server that answers a ranged request with
 * the whole file (200) is read past the bytes before the range. A download's
 * URL (OfflineStore.PATH) is read from its file instead, with no network.
 */
@OptIn(UnstableApi::class)
class ServerDataSource(
    private val prefs: Prefs,
    private val cookieFor: (String) -> String?,
    private val localFile: (String) -> File? = { null },
    // The URL was read from its first byte to its last (NativeAudio's chase).
    private val onWhole: (String) -> Unit = {},
) : BaseDataSource(true) {
    private var conn: HttpURLConnection? = null
    private var fromStart = false
    private var input: InputStream? = null
    private var uri: Uri? = null
    private var remaining = C.LENGTH_UNSET.toLong()
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        fromStart = dataSpec.position == 0L && dataSpec.length == C.LENGTH_UNSET.toLong()
        transferInitializing(dataSpec)
        val url = dataSpec.uri.toString()
        if (!prefs.isServerUrl(url)) {
            throw androidx.media3.datasource.DataSourceException(PlaybackException.ERROR_CODE_IO_NO_PERMISSION)
        }
        val unset0 = C.LENGTH_UNSET.toLong()
        localFile(url)?.let { f ->
            val raf = RandomAccessFile(f, "r")
            raf.seek(dataSpec.position)
            input = Channels.newInputStream(raf.channel)
            val left = f.length() - dataSpec.position
            if (left < 0) throw EOFException()
            remaining = if (dataSpec.length != unset0) minOf(dataSpec.length, left) else left
            opened = true
            transferStarted(dataSpec)
            return remaining
        }
        val headers = HashMap<String, String>()
        // Compressed bytes would not match the byte offsets ExoPlayer asks for.
        headers["Accept-Encoding"] = "identity"
        val unset = C.LENGTH_UNSET.toLong()
        if (dataSpec.position > 0 || dataSpec.length != unset) {
            val end = if (dataSpec.length == unset) "" else (dataSpec.position + dataSpec.length - 1).toString()
            headers["Range"] = "bytes=${dataSpec.position}-$end"
        }
        val c = try {
            Net.get(prefs, url, cookieFor(url), CONNECT_MS, READ_MS, headers)
        } catch (e: HttpStatusException) {
            // Media3 files a bare IOException under "unspecified IO" (retried);
            // the typed one lets isRetryable see a 4xx as a verdict.
            throw androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException(
                e.code, null, e, emptyMap(), dataSpec, ByteArray(0),
            )
        }
        conn = c
        val stream = c.inputStream
        input = stream
        var skip = if (c.responseCode == 200) dataSpec.position else 0L
        val total = c.contentLengthLong
        val buf = ByteArray(16 * 1024)
        while (skip > 0) {
            val n = stream.read(buf, 0, minOf(buf.size.toLong(), skip).toInt())
            if (n < 0) throw EOFException()
            skip -= n
        }
        val skipped = if (c.responseCode == 200) dataSpec.position else 0L
        remaining = when {
            dataSpec.length != unset -> dataSpec.length
            total >= 0 -> total - skipped
            else -> unset
        }
        opened = true
        transferStarted(dataSpec)
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val unset = C.LENGTH_UNSET.toLong()
        if (remaining == 0L) return whole()
        val want = if (remaining == unset) length else minOf(length.toLong(), remaining).toInt()
        val n = input?.read(buffer, offset, want) ?: return C.RESULT_END_OF_INPUT
        if (n < 0) {
            if (remaining != unset) throw EOFException()
            return whole()
        }
        if (remaining != unset) remaining -= n
        bytesTransferred(n)
        return n
    }

    private fun whole(): Int {
        if (fromStart) {
            fromStart = false
            uri?.let { onWhole(it.toString()) }
        }
        return C.RESULT_END_OF_INPUT
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        try {
            input?.close()
        } catch (_: IOException) {
        } finally {
            input = null
            conn?.disconnect()
            conn = null
            if (opened) {
                opened = false
                transferEnded()
            }
        }
    }

    companion object {
        private const val CONNECT_MS = 15_000
        // A first play is the server fetching from Deezer as it streams.
        private const val READ_MS = 30_000
    }
}
