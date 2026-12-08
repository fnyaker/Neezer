package org.nsupysonic.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.webkit.CookieManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.media.session.MediaButtonReceiver
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * Foreground media service for the WebView player.
 *
 * The AUDIO stays in the WebView (all the webapp's cache/offline/recovery
 * logic keeps working); this service is the part Android actually requires to
 * keep that audio alive: a foreground service with a MediaSession, which
 * yields the media notification, lockscreen controls, Bluetooth buttons — and
 * a process the OS won't freeze/kill after a long pause in the background.
 */
class PlayerService : Service() {

    data class State(
        val active: Boolean,
        val playing: Boolean,
        val title: String,
        val artist: String,
        val album: String,
        val cover: String,
        val position: Double, // seconds
        val duration: Double, // seconds
    ) {
        companion object {
            fun fromJson(json: String): State? = try {
                val o = JSONObject(json)
                State(
                    active = o.optBoolean("active"),
                    playing = o.optBoolean("playing"),
                    title = o.optString("title"),
                    artist = o.optString("artist"),
                    album = o.optString("album"),
                    cover = o.optString("cover"),
                    position = o.optDouble("position", 0.0),
                    duration = o.optDouble("duration", 0.0),
                )
            } catch (_: Exception) {
                null
            }
        }
    }

    companion object {
        const val CHANNEL_ID = "playback"
        const val NOTIFICATION_ID = 1
        const val ACTION_DISMISS = "org.nsupysonic.app.DISMISS"
        /** Longest edge (px) a decoded cover is allowed to keep. */
        const val ART_MAX = 1024
        /** Ceiling on the encoded cover we're willing to buffer (8 MB). */
        const val ART_BYTES_MAX = 8 * 1024 * 1024
        /** Ceiling on one JS expression handed to the page (car mode). */
        const val JS_MAX = 16 * 1024

        /**
         * Whether OUR player (native or the page's `<audio>`) is playing, as the
         * last published state says. Process-wide so the car watch reads it
         * without a binding; `AudioManager.isMusicActive` is true for any app.
         */
        @Volatile
        var ownPlaying = false
            private set
    }

    inner class LocalBinder : Binder() {
        val service: PlayerService get() = this@PlayerService
    }

    /**
     * Next (true) / previous (false) made by the native player itself, true when it did:
     * set by MainActivity on bind. With the activity stopped the page is throttled or
     * frozen and a command sent to it waits, or is lost when no activity is bound.
     */
    var nativeSkip: ((Boolean) -> Boolean)? = null

    /**
     * Play / pause / seek made by the native player itself, true when it did: set by
     * MainActivity on bind, for the same reason as [nativeSkip]. A frozen page runs no
     * `evaluateJavascript` task, so a pause from the notification, a headset, the lock
     * screen or the car card used to sit in the renderer queue until the phone was
     * unlocked, while this session kept saying "playing" over silence.
     */
    var nativeTransport: ((String, Double?) -> Boolean)? = null

    /** Transport commands back to the WebView; set by MainActivity on bind. */
    var commandSink: ((String, Double?) -> Unit)? = null

    /**
     * A JS expression for the page, set by MainActivity while its WebView is
     * alive. The car mode's own service binds this service without owning a
     * WebView: this is how it reaches the SPA hooks (`__nsCarPlay`,
     * `__nsCarFav`) without a second player or a second origin.
     *
     * The optional callback carries the page's ANSWER (`__nsCarPlay` returns a
     * boolean): a null callback keeps the old fire-and-forget path. A sink that
     * cannot evaluate at all must call it with false, so the car mode never
     * announces a launch the page never made.
     */
    var jsSink: ((String, ((Boolean) -> Unit)?) -> Unit)? = null

    /** Last state published by the page (or by the native player), for a late binder. */
    private var lastState: State? = null
        set(value) {
            field = value
            ownPlaying = value != null && value.active && value.playing
        }

    /** One observer (the car mode service); called on the main thread. */
    private var stateListener: ((State) -> Unit)? = null

    private val binder = LocalBinder()
    private lateinit var session: MediaSessionCompat
    private var foregrounded = false
    private var hasClient = false // the activity (WebView owner) is bound
    private var notifKey = "" // last (title|artist|playing|art) actually rendered
    private var metaKey = "" // last metadata actually pushed to the MediaSession

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private val artExecutor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    // Read by the art worker thread to decide whether its download is still
    // wanted, written on the main thread — @Volatile so the worker actually
    // sees the new track instead of a stale cached value (which left the
    // notification on the previous cover, or raced a newer fetch to the field).
    @Volatile
    private var artUrl: String? = null
    private var artBitmap: Bitmap? = null
    // The MediaSession is released in onDestroy; using it afterwards throws.
    private var released = false

    override fun onBind(intent: Intent?): IBinder {
        hasClient = true
        return binder
    }

    override fun onUnbind(intent: Intent?): Boolean {
        hasClient = false
        return false
    }

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID, getString(R.string.channel_playback),
                NotificationManager.IMPORTANCE_LOW
            ).apply { setShowBadge(false) }
        )

        session = MediaSessionCompat(this, "Neezer")
        session.setCallback(object : MediaSessionCompat.Callback() {
            override fun onPlay() = send("play")
            override fun onPause() = send("pause")
            override fun onSkipToNext() {
                if (nativeSkip?.invoke(true) != true) send("next")
            }
            override fun onSkipToPrevious() {
                if (nativeSkip?.invoke(false) != true) send("prev")
            }
            override fun onSeekTo(pos: Long) = send("seek", pos / 1000.0)
            override fun onStop() = send("pause")
        })
        session.setSessionActivity(
            PendingIntent.getActivity(
                this, 0, Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        )
        session.isActive = true

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "neezer:playback")
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        @Suppress("DEPRECATION")
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "neezer:stream")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        MediaButtonReceiver.handleIntent(session, intent)
        if (intent?.action == ACTION_DISMISS) {
            // Swiped away while paused: stop playback state, drop foreground.
            send("pause")
            stopForeground(STOP_FOREGROUND_REMOVE)
            foregrounded = false
            notifKey = ""
            return START_NOT_STICKY
        }
        // Started by a stray media button (BT/headset) with no activity bound
        // and no playback state — e.g. the process was gone. Satisfy the FGS
        // contract (a startForegroundService MUST call startForeground) and then
        // stop, instead of parking a dead notification with useless controls.
        if (!hasClient && lastState == null) {
            goForeground()
            stopForeground(STOP_FOREGROUND_REMOVE)
            foregrounded = false
            stopSelf()
            return START_NOT_STICKY
        }
        // startForegroundService contract: go foreground right away.
        goForeground()
        // Sticky while the WebView is bound and the session has a state: an OS
        // kill can bring the service back, and a restart with neither a client
        // nor a state is stopped above (onStartCommand(null) on the next
        // process) instead of parking a zombie notification.
        return START_STICKY
    }

    /**
     * targetSdk 34: the service type must be explicit at startForeground time
     * (and match the manifest's foregroundServiceType) — via ServiceCompat.
     */
    private fun goForeground() {
        if (foregrounded) return
        try {
            ServiceCompat.startForeground(
                this, NOTIFICATION_ID, buildNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
            foregrounded = true
        } catch (_: Exception) {
            // Background FGS-start restriction: the session stays usable, the
            // next update from a foregrounded app will promote us again.
        }
    }

    /**
     * One transport command: first the app's own player, when it is the one that
     * owns the sound and the activity is stopped ([nativeTransport], the same
     * routing as next/previous); otherwise the page, as it always did.
     */
    private fun send(cmd: String, value: Double? = null) {
        if (nativeTransport?.invoke(cmd, value) == true) {
            // The session and the notification must answer the button too: the page
            // that would have published the new state is exactly the one not asked.
            markTransport(cmd, value)
            return
        }
        commandSink?.invoke(cmd, value)
    }

    /**
     * The state the app's player just made true (a pause / play / seek it applied
     * itself). The page's next publish replaces it when it runs again; until then
     * the notification and the lock screen say what is actually happening.
     */
    private fun markTransport(cmd: String, value: Double?) {
        val s = lastState ?: return
        if (!s.active) return
        when (cmd) {
            "play" -> if (!s.playing) update(s.copy(playing = true))
            "pause" -> if (s.playing) update(s.copy(playing = false))
            "seek" -> {
                val t = value?.takeIf { it.isFinite() && it >= 0 } ?: return
                update(s.copy(position = t))
            }
        }
    }

    /**
     * The state the page last published, or null before the first publish.
     * A service that binds late (the car mode) reads this instead of waiting
     * for the page's next update.
     */
    fun state(): State? = lastState

    /**
     * The app's native player reached the end of the list it was given (the
     * WebView is frozen and cannot name more): the sound is over, so the
     * media session and the notification must stop saying "playing". The
     * track and position stay for the page that will move the queue on.
     */
    fun stalled() {
        val s = lastState ?: return
        if (!s.active) return
        update(s.copy(playing = false))
    }

    /**
     * Observe every state update, on the main thread. Passing null detaches.
     * The current state is delivered immediately, so a binder never renders a
     * blank player until the page happens to publish again.
     */
    fun onState(listener: ((State) -> Unit)?) {
        stateListener = listener
        val s = lastState
        if (listener != null && s != null) notifyState(listener, s)
    }

    private fun notifyState(listener: (State) -> Unit, s: State) {
        if (released) return
        try {
            listener(s)
        } catch (_: Exception) {
            // An observer must never take the player down; the next update
            // still reaches the others.
        }
    }

    /**
     * Run one transport command with the same routing as the MediaSession:
     * next/previous first ask the native player that owns the playlist, then
     * fall back to the page; play/pause/seek reach it through [send] the same
     * way while the activity is stopped. Only the commands the car UI can
     * produce are accepted; values are clamped so a malformed one cannot seek
     * past a day.
     */
    fun transport(cmd: String, value: Double? = null) {
        when (cmd) {
            "play" -> send("play")
            "pause" -> send("pause")
            "toggle" -> send(if (lastState?.playing == true) "pause" else "play")
            "next" -> if (nativeSkip?.invoke(true) != true) send("next")
            "prev" -> if (nativeSkip?.invoke(false) != true) send("prev")
            "seek" -> {
                val t = value?.takeIf { it.isFinite() } ?: return
                send("seek", t.coerceIn(0.0, 24.0 * 60 * 60))
            }
            else -> return
        }
    }

    /**
     * Evaluate one JS expression in the page, when a WebView is bound. False
     * when no page is there to run it (the car mode then says why instead of
     * pretending the tap did something). MainActivity owns the origin check.
     *
     * [onResult] is the page's boolean answer, and is also called with false
     * when there is no sink or the sink throws, so a caller can trust it as
     * "the hook ran and said yes". It runs on whichever thread the sink uses
     * (MainActivity answers on the main thread).
     */
    fun evalJs(js: String, onResult: ((Boolean) -> Unit)? = null): Boolean {
        if (js.isEmpty() || js.length > JS_MAX) {
            onResult?.invoke(false)
            return false
        }
        val sink = jsSink
        if (sink == null) {
            onResult?.invoke(false)
            return false
        }
        return try {
            sink(js, onResult)
            true
        } catch (_: Exception) {
            onResult?.invoke(false)
            false
        }
    }

    /** Called from MainActivity (main thread) with each bridge state. */
    fun update(s: State) {
        if (released) return // a late art callback after onDestroy
        lastState = s
        stateListener?.let { notifyState(it, s) }
        if (!s.active) {
            // Playback wound down (queue emptied / logged out): drop the
            // notification and locks rather than leaving a stale card up.
            releaseLocks()
            if (foregrounded) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                foregrounded = false
                notifKey = ""
            }
            return
        }

        // Resolve the art FIRST: a track change clears the previous bitmap, so
        // the metadata/notification below never carry the old track's cover.
        fetchArtIfNeeded(s.cover)

        // Only push metadata when it actually changed: setMetadata parcels the
        // whole bundle — album-art bitmap included — across Binder on every
        // call, which is far too heavy to repeat for mere position updates.
        val mk = "${s.title}|${s.artist}|${s.album}|${s.duration}|${artBitmap != null}"
        if (mk != metaKey) {
            metaKey = mk
            session.setMetadata(
                MediaMetadataCompat.Builder()
                    .putString(MediaMetadataCompat.METADATA_KEY_TITLE, s.title)
                    .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, s.artist)
                    .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, s.album)
                    .putLong(
                        MediaMetadataCompat.METADATA_KEY_DURATION,
                        if (s.duration > 0) (s.duration * 1000).toLong() else -1
                    )
                    .apply { artBitmap?.let { putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, it) } }
                    .build()
            )
        }
        session.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setActions(
                    PlaybackStateCompat.ACTION_PLAY or
                        PlaybackStateCompat.ACTION_PAUSE or
                        PlaybackStateCompat.ACTION_PLAY_PAUSE or
                        PlaybackStateCompat.ACTION_SEEK_TO or
                        PlaybackStateCompat.ACTION_STOP or
                        PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                        PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS
                )
                .setState(
                    if (s.playing) PlaybackStateCompat.STATE_PLAYING
                    else PlaybackStateCompat.STATE_PAUSED,
                    (s.position * 1000).toLong(),
                    if (s.playing) 1f else 0f
                )
                .build()
        )

        if (s.playing) acquireLocks() else releaseLocks()

        // Re-render the notification only on real changes — the position bar
        // reads live from the session, not from the notification itself.
        val key = "${s.title}|${s.artist}|${s.playing}|${artBitmap != null}"
        if (!foregrounded) {
            goForeground()
            notifKey = key
        } else if (key != notifKey) {
            notifKey = key
            notifySafe()
        }
    }

    private fun notifySafe() {
        try {
            NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, buildNotification())
        } catch (_: SecurityException) {
            // Notifications denied — playback still works, just uncontrollable
            // from the shade. The foreground service itself is unaffected.
        }
    }

    private fun buildNotification(): Notification {
        val s = lastState
        val contentIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val dismissIntent = PendingIntent.getService(
            this, 1,
            Intent(this, PlayerService::class.java).setAction(ACTION_DISMISS),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_note)
            .setContentTitle(s?.title?.ifEmpty { getString(R.string.app_name) }
                ?: getString(R.string.app_name))
            .setContentText(s?.artist ?: "")
            .setLargeIcon(artBitmap)
            .setContentIntent(contentIntent)
            .setDeleteIntent(dismissIntent)
            .setOngoing(s?.playing == true)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setStyle(
                androidx.media.app.NotificationCompat.MediaStyle()
                    .setMediaSession(session.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )

        builder.addAction(
            R.drawable.ic_prev, getString(R.string.action_prev),
            MediaButtonReceiver.buildMediaButtonPendingIntent(
                this, PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS
            )
        )
        if (s?.playing == true) {
            builder.addAction(
                R.drawable.ic_pause, getString(R.string.action_pause),
                MediaButtonReceiver.buildMediaButtonPendingIntent(
                    this, PlaybackStateCompat.ACTION_PAUSE
                )
            )
        } else {
            builder.addAction(
                R.drawable.ic_play, getString(R.string.action_play),
                MediaButtonReceiver.buildMediaButtonPendingIntent(
                    this, PlaybackStateCompat.ACTION_PLAY
                )
            )
        }
        builder.addAction(
            R.drawable.ic_next, getString(R.string.action_next),
            MediaButtonReceiver.buildMediaButtonPendingIntent(
                this, PlaybackStateCompat.ACTION_SKIP_TO_NEXT
            )
        )
        return builder.build()
    }

    // -- album art ------------------------------------------------------------

    private fun fetchArtIfNeeded(url: String) {
        if (url == artUrl) return
        // New art (or none): drop the previous track's bitmap RIGHT AWAY — the
        // old code kept it on an empty url, so the notification/lockscreen
        // showed the previous track's cover after a track change.
        artUrl = url
        artBitmap = null
        if (url.isEmpty()) return
        val prefs = Prefs(this)
        // Same-origin /api/cover needs the WebView's session cookie (Net only
        // ever sends it to the configured server).
        val cookies = try {
            CookieManager.getInstance().getCookie(url)
        } catch (_: Exception) {
            null
        }
        artExecutor.execute {
            var bmp: Bitmap? = null
            for (attempt in 0 until 3) {
                if (url != artUrl) return@execute // superseded by a newer track
                bmp = try {
                    val conn = Net.get(prefs, url, cookies, 8000, 8000)
                    try {
                        conn.inputStream.use { decodeBounded(readCapped(it)) }
                    } finally {
                        conn.disconnect()
                    }
                } catch (_: Exception) {
                    null
                }
                if (bmp != null) break
                try {
                    Thread.sleep(600L * (attempt + 1))
                } catch (_: InterruptedException) {
                    return@execute
                }
            }
            if (bmp != null && url == artUrl) {
                val art = bmp
                main.post {
                    if (!released && url == artUrl) {
                        artBitmap = art
                        lastState?.let { update(it) } // re-render metadata + notification
                    }
                }
            }
        }
    }

    /** Read at most ART_BYTES_MAX; a longer body is not cover art. */
    private fun readCapped(input: java.io.InputStream): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > ART_BYTES_MAX) return null
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    /**
     * Decode cover bytes with a hard ceiling on the resulting bitmap.
     *
     * The art comes off the network, so its dimensions are not ours to trust:
     * an unbounded decode turns an oversized image into tens of MB of heap that
     * then gets parcelled across Binder on every metadata update. ART_MAX is
     * well past what a notification, lockscreen or car head unit displays.
     */
    private fun decodeBounded(bytes: ByteArray?): Bitmap? {
        if (bytes == null || bytes.isEmpty()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w <= 0 || h <= 0) return null
        var sample = 1
        while (w / (sample * 2) >= ART_MAX || h / (sample * 2) >= ART_MAX) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }

    // -- locks ------------------------------------------------------------------
    // A partial wakelock + wifi lock while actually PLAYING keeps Doze from
    // freezing the WebView's decode/stream loop on aggressive OEM builds. Both
    // are released on pause — while paused, the foreground service alone is
    // what keeps the process (and the paused player) alive.

    private fun acquireLocks() {
        try {
            if (wakeLock?.isHeld != true) wakeLock?.acquire(4 * 60 * 60 * 1000L)
            if (wifiLock?.isHeld != true) wifiLock?.acquire()
        } catch (_: Exception) {
        }
    }

    private fun releaseLocks() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Exception) {
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Task swiped away: the WebView (and its audio) died with the activity.
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        // Set BEFORE releasing the session: a queued art callback runs update(),
        // and setMetadata on a released MediaSession throws.
        released = true
        lastState = null
        jsSink = null
        commandSink = null
        nativeSkip = null
        nativeTransport = null
        stateListener = null
        main.removeCallbacksAndMessages(null)
        releaseLocks()
        session.isActive = false
        session.release()
        artExecutor.shutdownNow()
        super.onDestroy()
    }
}
