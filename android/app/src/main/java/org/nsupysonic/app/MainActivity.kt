package org.nsupysonic.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.net.http.SslError
import android.content.ContentValues
import android.os.Build
import android.provider.MediaStore
import android.provider.Settings
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.os.IBinder
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.ServiceWorkerClient
import android.webkit.ServiceWorkerController
import android.webkit.SslErrorHandler
import android.webkit.URLUtil
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.Executors
import org.json.JSONObject

/**
 * Full-screen WebView hosting the Neezer SPA (<server>/app/), bridged to
 * PlayerService so playback gets a real MediaSession + foreground service.
 *
 * The bridge is injected from HERE (assets/nsshim.js replaces
 * navigator.mediaSession before the page runs), so it works with whatever SPA
 * version the server ships — no webapp change or server rebuild required.
 */
class MainActivity : AppCompatActivity() {

    companion object {
        /**
         * Bridge.bridgeVersion: what the page may ask of this APK (2 installUpdate,
         * 3 nativeCore, 4 the native player: nativeAudio / naCreate / naCmd,
         * 5 downloads in the app's storage: off*, 6 the native player's
         * analysis and effects: naAnalysis / naFx, 7 the native player goes on
         * to the next track by itself (op `next`) and seeks in a stream with
         * no length, 8 it keeps that list while the page is shown, follows it
         * only while the activity is stopped, cuts a trimmed track there itself
         * and says `bg` in every state, 9 the car mode: carAvailable /
         * openCarSettings / carPin, and the overlay's launch hook), 10 the app
         * can hold a long list, repeat one/all, ask the page for more when it
         * runs low (`__nsNeedNext`) and say when the list is exhausted, 11 its
         * player answers a state probe (op `state`) and can fold the sound to
         * mono and pan it (the `mono` / `balance` of op `fx`), 12 its state
         * carries the output's own numbers (`un` AudioTrack underruns, `br`
         * rebuffers, `bb` the AudioTrack buffer in ms), its sink buffer is
         * 500 ms..1 s and it resumes 0.5 s after a rebuffer.
         */
        private const val BRIDGE_VERSION = 12
        /** Upper bound on one analyser command (the family table is ~16 kB). */
        private const val MAX_ANALYSIS_CMD = 64 * 1024
        /** Upper bound on one piece of a download moved into the app (base64 chars). */
        private const val MAX_OFF_PIECE = 2 * 1024 * 1024
        /** Upper bound on one native player command (a long list, bridge 10). */
        private const val MAX_AUDIO_CMD = 128 * 1024
        /** Upper bound on a single Bridge.saveText payload (16 MB of chars). */
        private const val MAX_SAVE_TEXT = 16 * 1024 * 1024
        /** Upper bound on one car-mode JS expression (`__nsCarPlay` + a payload). */
        private const val MAX_CAR_JS = 16 * 1024
        /** How long away counts as "long enough that the page may be gone". */
        private const val PING_AFTER_MS = 45_000L
        /** How long the page gets to answer that ping before we rebuild it. */
        private const val PING_TIMEOUT_MS = 5_000L
    }

    private lateinit var prefs: Prefs
    private var updater: Updater? = null
    // The page's audio elements when it plays through the app (NativeAudio).
    private var nativeAudio: NativeAudio? = null
    // The downloads' audio, in the app's own storage (OfflineStore).
    private var offline: OfflineStore? = null
    private val offlineSink: (String) -> Unit = { json -> pushOffline(json) }
    private lateinit var webView: WebView
    private lateinit var errorView: View
    private lateinit var shimJs: String

    private var service: PlayerService? = null
    private var bound = false
    private var serviceStarted = false
    private var pendingState: PlayerService.State? = null
    private var mainFrameFailed = false
    private val shareExecutor = Executors.newSingleThreadExecutor()
    // Set the moment the WebView is destroyed (renderer death or activity
    // teardown). TOUCHING a destroyed WebView — evaluateJavascript, loadUrl,
    // even leaving it in the view tree to be drawn — is a native use-after-free
    // in the WebView provider, which is exactly what a memory-tagging /
    // hardened-allocator build turns from "usually gets away with it" into a
    // hard crash. Every entry point below checks this first.
    private var webViewDead = false
    // Last renderer priority policy asked for (null: a fresh WebView).
    private var rendererWanted: Boolean? = null
    // The WebView must be rebuilt before there is anything to look at: the
    // renderer died while we were in the background, and rebuilding is deferred
    // to the moment the user actually comes back (see onRenderProcessGone).
    private var pendingRebuild = false
    // Last in-app URL the page reached, so a rebuild puts the user back on the
    // screen they left instead of at the app's front door.
    private var lastAppUrl: String? = null
    // When we were last stopped, so onResume can tell a quick trip to the
    // settings from hours in the background.
    private var leftAt = 0L
    private var pingToken = 0
    // Which output the music goes to, pushed to the page as it changes (the
    // page plays direct on Bluetooth — see AudioRoute).
    private var audioRoute: AudioRoute? = null
    // Whether the top-level page is the configured server's. addJavascriptInterface
    // puts NSNative on EVERY page the WebView loads, so each bridge method checks
    // this first: a foreign page that got in somehow (a redirect, a link the
    // guard missed) finds a bridge that answers nothing and does nothing.
    @Volatile private var onServerPage = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = (binder as PlayerService.LocalBinder).service
            service?.commandSink = { cmd, value -> runOnUiThread { runJsCommand(cmd, value) } }
            service?.nativeSkip = { forward -> nativeAudio?.skip(forward) == true }
            // The notification's, a headset's, the lock screen's and the car
            // card's play/pause/seek: the app's player answers them while this
            // activity is stopped, because the page they used to reach is then
            // throttled, frozen or gone (NativeAudio.transport).
            service?.nativeTransport = { cmd, value ->
                val done = nativeAudio?.transport(cmd, value) == true
                // Paused from a media button, the renderer no longer has to stay
                // important: the default policy may let Android reclaim it.
                if (done && cmd == "pause") setRendererWanted(false)
                done
            }
            // The car overlay runs in CarModeService, which binds the same
            // PlayerService: this is its only way back into the SPA.
            service?.jsSink = { js, onResult ->
                runOnUiThread { evalCarJs(js, onResult) }
            }
            pendingState?.let { service?.update(it) }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            // The sink closes over THIS activity's WebView; a service that comes
            // back (onServiceConnected) installs a fresh one.
            service?.commandSink = null
            service?.nativeSkip = null
            service?.nativeTransport = null
            service?.jsSink = null
            service = null
        }
    }

    private val notifPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted) toastNotificationsHint()
        }

    // Réglages → "Se connecter avec mon compte Deezer": DeezerLoginActivity
    // hosts Deezer's own login page and hands back nothing but the resulting
    // ARL, which the SPA then saves through /api/settings.
    private var deezerLoginPending = false
    private val deezerLoginLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            deezerLoginPending = false
            val arl = result.data?.getStringExtra(DeezerLoginActivity.EXTRA_ARL)
            deliverArl(if (result.resultCode == RESULT_OK) arl else null)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        updater = Updater(
            this, prefs,
            cookieFor = { url ->
                try {
                    CookieManager.getInstance().getCookie(url)
                } catch (_: Exception) {
                    null
                }
            },
            report = { msg -> pushUpdate(msg.toString()) },
        )
        val store = OfflineStore.shared(this)
        store.sink = offlineSink
        offline = store
        nativeAudio = NativeAudio(
            applicationContext, prefs,
            cookieFor = { url ->
                try {
                    CookieManager.getInstance().getCookie(url)
                } catch (_: Exception) {
                    null
                }
            },
            emit = { id, json -> pushNativeAudio(id, json) },
            localFile = { url -> store.fileFor(url)?.first },
            emitFrames = { json -> pushFrames(json) },
            onAdvance = { meta -> nativeAdvanced(meta) },
            onNeedNext = { id -> requestNativeNext(id) },
            onStalled = { nativeStalled() },
            // The app's own player is pulling a stream: the downloads wait
            // (YieldGate), and a locked screen cannot expire this hold the way
            // it expires the page's lease.
            onLinkNeeded = { needed -> store.holdLink(needed) },
        )
        if (!prefs.configured) {
            startActivity(Intent(this, SetupActivity::class.java))
            finish()
            return
        }
        setContentView(R.layout.activity_main)
        webView = findViewById(R.id.webview)
        errorView = findViewById(R.id.error_view)
        findViewById<View>(R.id.btn_retry).setOnClickListener { reload() }
        findViewById<View>(R.id.btn_settings).setOnClickListener { openSettings() }

        shimJs = assets.open("nsshim.js").bufferedReader().use { it.readText() }

        askNotificationPermission()

        // Bind (without starting) right away so the command sink is wired
        // before the first playback state shows up.
        bound = bindService(
            Intent(this, PlayerService::class.java), connection, Context.BIND_AUTO_CREATE
        )

        configureWebView(webView)

        audioRoute = AudioRoute(this) { json -> pushAudioRoute(json) }.also { it.start() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!webViewDead && webView.canGoBack()) webView.goBack()
                // Keep the process (and the music) alive instead of finishing.
                else moveTaskToBack(true)
            }
        })

        loadServer(webView, prefs.appUrl())
    }

    /**
     * Everything that makes a bare WebView *our* WebView. Split out of onCreate
     * so a WebView whose renderer the system killed can be replaced by an
     * identically configured one, in place, without restarting the activity.
     */
    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView(wv: WebView) {
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            // Auto-advance to the next track must not require a tap.
            mediaPlaybackRequiresUserGesture = false
            // Mixed content only exists on an https page, and an https server
            // never needs an http sub-resource: everything it serves is its
            // own, and the CSP's outside hosts (Deezer's CDN) are https. An
            // http server's page is http, where this does not apply at all.
            // So never — it was ALWAYS_ALLOW with verification off, which let
            // anyone on the network rewrite whatever loaded over http.
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            userAgentString = "$userAgentString NeezerApp/1.0"
        }
        wv.addJavascriptInterface(Bridge(), "NSNative")

        // A plain WebView silently drops any navigation whose response is
        // Content-Disposition: attachment (the share sheet's "Télécharger"
        // button, and its Web Share fallback on devices without navigator.share)
        // — without this listener nothing visible happens at all. Hand the
        // request off to the system DownloadManager instead, carrying the
        // session cookie so the auth-protected /api/share/* URLs still work.
        wv.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            // Only the server's own files: the download carries its cookie.
            if (isServerUrl(url)) startDownload(url, userAgent, contentDisposition, mimeType)
            else Toast.makeText(this, R.string.download_failed, Toast.LENGTH_SHORT).show()
        }

        // Install the mediaSession-capturing shim before any page script runs,
        // scoped to the configured server's origin — NOT "*", which handed the
        // shim (and the NSNative bridge it drives) to any page or cross-origin
        // frame the WebView happened to load. The onPageStarted fallback below
        // covers WebViews without the feature, and any origin rule the API
        // rejects (the shim is idempotent, double injection is harmless).
        val origin = shimOriginRule()
        if (origin != null &&
            WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
        ) {
            try {
                WebViewCompat.addDocumentStartJavaScript(wv, shimJs, setOf(origin))
            } catch (_: Exception) {
                // Unsupported origin rule — onPageStarted still injects it.
            }
        }

        // A request the service worker lets through reaches its own client, not
        // the page's: the same rules apply to it (a download's file, cleartext).
        try {
            ServiceWorkerController.getInstance().setServiceWorkerClient(object : ServiceWorkerClient() {
                override fun shouldInterceptRequest(request: WebResourceRequest?): WebResourceResponse? =
                    intercept(request)
            })
        } catch (_: Exception) {
            /* no service worker support in this WebView */
        }
        wv.webViewClient = object : WebViewClient() {
            override fun onPageStarted(
                view: WebView?, url: String?, favicon: android.graphics.Bitmap?
            ) {
                val ours = isServerUrl(url)
                onServerPage = ours
                if (ours) view?.evaluateJavascript(shimJs, null)
            }

            override fun onReceivedSslError(
                view: WebView?, handler: SslErrorHandler?, error: SslError?
            ) {
                when (sslVerdict(error)) {
                    SslVerdict.PROCEED -> handler?.proceed()
                    SslVerdict.REFUSE -> handler?.cancel()
                    SslVerdict.INVALID -> {
                        handler?.cancel()
                        showError(getString(R.string.error_ssl))
                    }
                    SslVerdict.CHANGED -> {
                        handler?.cancel()
                        showError(getString(R.string.error_ssl_changed))
                    }
                }
            }

            // Cleartext only to the configured server (see Net): the manifest
            // must allow http for a LAN server it cannot name in advance, so
            // the narrowing is done here, for every request the page makes.
            override fun shouldInterceptRequest(
                view: WebView?, request: WebResourceRequest?
            ): WebResourceResponse? {
                return intercept(request)
            }

            override fun onReceivedError(
                view: WebView?, request: WebResourceRequest?, error: WebResourceError?
            ) {
                if (request?.isForMainFrame == true)
                    showError(getString(R.string.error_unreachable, prefs.baseUrl()))
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?, request: WebResourceRequest?
            ): Boolean {
                val url = request?.url ?: return false
                // Keep the app's own origin inside; hand anything else to the
                // system. Compares scheme/host/port (a bare startsWith let
                // "https://host.evil.com" or "https://host:57223" masquerade as
                // the configured "https://host[:5722]").
                if (isServerUri(url)) {
                    if (request?.isForMainFrame == true) onServerPage = true
                    return false
                }
                return try {
                    startActivity(Intent(Intent.ACTION_VIEW, url))
                    true
                } catch (_: Exception) {
                    true
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                if (!mainFrameFailed) errorView.visibility = View.GONE
            }

            // Every navigation the page makes, hash routes included: the screen
            // a rebuilt WebView should come back to.
            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                val ours = isServerUrl(url)
                onServerPage = ours
                if (ours) lastAppUrl = url
            }

            override fun onRenderProcessGone(
                view: WebView?, detail: RenderProcessGoneDetail?
            ): Boolean {
                // The renderer died (OOM kill). The WebView is now unusable: it
                // must be detached and destroyed BEFORE anything else touches
                // it. Merely leaving it in the layout until the activity is torn
                // down means the view system keeps measuring/drawing a WebView
                // whose renderer is gone — a native use-after-free, and one of
                // the few crashes an app hosting a WebView can actually cause.
                //
                // The AUDIO DOES NOT DIE WITH IT when the app's own player is
                // playing: keep the native players and the media notification,
                // and let the page rebuild on return. The new document releases
                // the old slots on its first naCreate. Killing the audio here is
                // what made a renderer kill look like "the next track never
                // started" until the app was reopened.
                disposeWebView(releaseAudio = false)
                if (nativeAudio?.isPlaying() != true) {
                    // Nothing of ours is playing: the old card would be dead.
                    dropPlayback()
                }
                // Rebuild only for a user who is there to see it. Reloading the
                // page with the screen off is what turned a long background
                // pause into "I have to restart the app": the reload can fail
                // (off the home network, no connectivity), parking the app on an
                // error screen, and the fresh renderer it built is every bit as
                // killable as the one we just lost — so it could die again, and
                // again, until the user came back to a blank page. With the
                // app's player in charge, waiting costs nothing: the music
                // continues and the list already named covers the gap.
                pendingRebuild = true
                if (!isFinishing && !isDestroyed &&
                    lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
                ) {
                    // Posted: we are inside a callback from the WebView provider
                    // whose WebView we just destroyed — let that stack unwind
                    // before building its replacement.
                    errorView.post { rebuildWebView() }
                }
                return true
            }
        }
    }

    /**
     * Replace a dead (or wedged) WebView with a fresh one, on the screen the
     * user was last on.
     *
     * This is the whole answer to "I left it paused in the background and had to
     * restart the app": the audio, the queue and the UI all live in the
     * renderer process, which Android is free to kill while nobody is looking at
     * it, and a destroyed WebView can only ever show a blank page again. The
     * SPA persists its session, so a rebuilt page comes back on the same track
     * at the same position.
     */
    private fun rebuildWebView() {
        if (isFinishing || isDestroyed) return
        // The renderer is dead or wedged, but the app's player may still be
        // playing: keep it until the new document's first naCreate releases
        // the old slots (it does that when its PAGE token changes).
        disposeWebView(releaseAudio = false)
        val root = findViewById<FrameLayout>(R.id.root) ?: return
        val wv = WebView(this)
        wv.layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        )
        // Index 0: under the error overlay, exactly where the XML had it.
        root.addView(wv, 0)
        webView = wv
        webViewDead = false
        onServerPage = false
        pendingRebuild = false
        pingToken++ // a liveness ping still in flight is about a WebView that's gone
        mainFrameFailed = false
        errorView.visibility = View.GONE
        configureWebView(wv)
        val back = lastAppUrl?.takeIf { isServerUrl(it) } ?: prefs.appUrl()
        loadServer(wv, back)
        offerBatteryExemptionOnce()
    }

    /**
     * We just caught Android killing the player in the background — the one
     * moment where asking about battery optimization is neither nagging nor a
     * guess. Offered once, ever; the setup screen keeps the same button for
     * anyone who says no here.
     */
    @SuppressLint("BatteryLife")
    private fun offerBatteryExemptionOnce() {
        if (prefs.batteryOffered) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) return
        prefs.batteryOffered = true
        try {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.battery_killed_title)
                .setMessage(R.string.battery_killed_message)
                .setNegativeButton(R.string.battery_killed_later, null)
                .setPositiveButton(R.string.battery_killed_action) { _, _ ->
                    try {
                        startActivity(
                            Intent(
                                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                Uri.parse("package:$packageName")
                            )
                        )
                    } catch (_: Exception) {
                        startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                    }
                }
                .show()
        } catch (_: Exception) {
            // Activity going away under us — the offer isn't worth a crash.
        }
    }

    /**
     * The page (and with it the audio) is gone: take the media notification down
     * rather than leave a card up whose buttons reach nothing.
     */
    private fun dropPlayback() {
        serviceStarted = false
        pendingState = null
        service?.update(
            PlayerService.State(
                active = false, playing = false, title = "", artist = "", album = "",
                cover = "", position = 0.0, duration = 0.0
            )
        )
    }

    /**
     * Ask the page whether it is still alive, and rebuild it if it isn't.
     *
     * onRenderProcessGone catches a renderer the system kills outright, but not
     * every way a long background stay can leave the page unusable (a renderer
     * frozen past waking up, a WebView provider updated out from under us). What
     * the user sees is a blank or frozen screen whose only cure used to be
     * killing the app — so when we come back from a long absence, one round trip
     * through the renderer settles it.
     */
    private fun pingPage() {
        if (webViewDead || !::webView.isInitialized) return
        // Never worth asking when the page is audibly alive — music playing IS
        // the answer, and a rebuild would be the very outage we're preventing.
        if (pendingState?.playing == true) return
        // Nothing to suspect on the first resume of a launch: the page is still
        // loading, and a load slower than the timeout is not a dead renderer.
        if (leftAt == 0L) return
        if (SystemClock.elapsedRealtime() - leftAt < PING_AFTER_MS) return
        val token = ++pingToken
        var answered = false
        try {
            webView.evaluateJavascript("1") { answered = true }
        } catch (_: Exception) {
            return // torn down under us; onRenderProcessGone owns that case
        }
        // Posted on the error overlay, not on the WebView: a WebView that gets
        // destroyed in the meantime takes its pending messages with it, and this
        // is precisely the message that has to survive that.
        errorView.postDelayed({
            if (!answered && token == pingToken && !webViewDead &&
                !isFinishing && !isDestroyed
            ) rebuildWebView()
        }, PING_TIMEOUT_MS)
    }

    // Reopening the settings relaunches us (singleTask) via onNewIntent rather
    // than onCreate, so the WebView keeps showing the OLD server until the app
    // is killed. Reload here when the configured origin no longer matches what's
    // loaded, so a host/port/SSL change takes effect immediately.
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (!prefs.configured) return
        // The server settings may have just re-pinned a certificate: forget
        // what the WebView decided under the old one, and retry a load that
        // the old pin refused.
        if (::webView.isInitialized && !webViewDead) webView.clearSslPreferences()
        if (::webView.isInitialized && !webViewDead &&
            (mainFrameFailed || !isServerUrl(webView.url))
        ) {
            mainFrameFailed = false
            errorView.visibility = View.GONE
            loadServer(webView, prefs.appUrl())
        }
    }

    override fun onStart() {
        super.onStart()
        nativeAudio?.setForeground(true)
        // The page names what follows for a stopped activity (bridge 10): tell
        // it the activity is started again, and that it may stop naming the long
        // list. The `bg` field of the native states says the same thing, but only
        // when a player exists — this hook is the one that always arrives.
        pushAppState(false)
        // Visible again: the default policy is enough (the renderer is
        // important while it is shown). onStop raises it if music is playing.
        setRendererWanted(false)
    }

    override fun onStop() {
        super.onStop()
        leftAt = SystemClock.elapsedRealtime()
        // BEFORE the players are told: the page is still running now, and this is
        // its one chance to name the long list (200 entries) before Chromium
        // throttles it and then freezes it. `visibilitychange` alone cannot be
        // trusted on a screen-off (the WebView is deliberately not paused).
        pushAppState(true)
        // From here the page may be throttled or stopped: the app's player
        // makes the track changes itself (NativeAudio.followsList).
        nativeAudio?.setForeground(false)
        // The FGS keeps the app process, not the WebView's renderer. While the
        // app owns the sound, keep the renderer out of the "waived when not
        // visible" bucket so Android is far less likely to freeze or kill it.
        setRendererWanted(pendingState?.playing == true)
        // Leaving Neezer for the map is when the car watch must be armed:
        // `onResume` alone let the ladder be spent inside the app. `watch`
        // refreshes a running service instead of starting a second one.
        if (prefs.configured) CarModeService.startIfEnabled(this)
    }

    /**
     * `window.__nsAppBackground` / `window.__nsAppForeground`: the hooks
     * `Player.svelte` installs to know the ACTIVITY is stopped, which a
     * `visibilitychange` does not always say in a WebView (the page is
     * deliberately never paused) and which the native `bg` state only reports
     * once a player exists and its state can go through. Called on the same
     * origin guard as the other hooks: only our own page.
     */
    private fun pushAppState(background: Boolean) {
        if (webViewDead || !::webView.isInitialized || !onServerPage) return
        val hook = if (background) "__nsAppBackground" else "__nsAppForeground"
        try {
            webView.evaluateJavascript("window.$hook && window.$hook()", null)
        } catch (_: Exception) {
            /* WebView torn down under us */
        }
    }

    override fun onResume() {
        super.onResume()
        // Coming back to a page that died while we were away: rebuild it now
        // that there is someone to see it (onRenderProcessGone deferred this),
        // or retry a load that failed in the background — off the home network,
        // say — instead of parking the user on an error screen with a button.
        if (pendingRebuild || webViewDead) rebuildWebView()
        else if (mainFrameFailed) reload()
        else pingPage()
        // Back from "allow installs from this app": install what was waiting.
        updater?.resume()

        // Start the car mode only once the person's settings say it has
        // something to watch and the base permissions are there; the call is
        // idempotent and also re-reads triggers after a permission dialog.
        // onResume (not onCreate): the notification permission result lands
        // here, and the first run would otherwise start nothing.
        if (prefs.configured) CarModeService.startIfEnabled(this)

        // The login screen can go away without ever delivering a result — the
        // launcher icon re-entering this singleTask activity clears it off the
        // top, and so does a low-memory kill. Answer the SPA anyway, or its
        // promise stays pending and the button stays stuck on "Connexion en
        // cours…". Posted so a real result still in flight wins the race
        // (onActivityResult runs before onResume, but not before this post).
        if (deezerLoginPending && ::webView.isInitialized && !webViewDead) {
            webView.post {
                if (!deezerLoginPending) return@post
                deezerLoginPending = false
                deliverArl(null)
            }
        }
    }

    // NOTE: webView.onPause() is deliberately NOT called from onPause() — that
    // is precisely what killed background playback in the browser. The
    // foreground service keeps the process alive; the WebView keeps decoding.

    private fun askNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        else if (!NotificationManagerCompat.from(this).areNotificationsEnabled())
            toastNotificationsHint()
    }

    private fun toastNotificationsHint() {
        Toast.makeText(this, R.string.notifications_hint, Toast.LENGTH_LONG).show()
    }

    private fun reload() {
        if (webViewDead || !::webView.isInitialized) return
        mainFrameFailed = false
        errorView.visibility = View.GONE
        loadServer(webView, prefs.appUrl())
    }

    /**
     * Load one of the server's pages. The bridge flag is raised HERE, before
     * the page exists, because the shim talks to NSNative at document start —
     * typically before onPageStarted has reached this thread — and a flag
     * raised there would refuse the page its own first calls (appVersion).
     * The navigation guard keeps the top frame on the server from then on;
     * onPageStarted / doUpdateVisitedHistory lower it if anything else shows.
     */
    private fun loadServer(wv: WebView, url: String) {
        onServerPage = isServerUrl(url)
        wv.loadUrl(url)
    }

    // -- origin checks ---------------------------------------------------------
    // One place decides what "our server" means, so the navigation guard, the
    // shim injection and the JS bridge can't drift apart.

    // Prefs.originOf is the definition (scheme, host and port — a bare
    // startsWith let "https://host.evil.com" pass for "https://host").
    private fun isServerUri(u: Uri): Boolean = prefs.isServerUrl(u.toString())

    private fun isServerUrl(url: String?): Boolean = prefs.isServerUrl(url)

    private enum class SslVerdict { PROCEED, REFUSE, INVALID, CHANGED }

    /**
     * What to do with a certificate the system refused. With verification on:
     * nothing gets through. Off: trust on first use — the configured server's
     * first certificate is pinned (unless the setup screen already pinned
     * one), then only that exact certificate passes. Any OTHER host is never
     * relaxed: the setting is about the user's own server, not the internet.
     */
    private fun sslVerdict(error: SslError?): SslVerdict {
        if (prefs.verifySsl) return SslVerdict.INVALID
        if (!isServerUrl(error?.url)) return SslVerdict.REFUSE
        val origin = prefs.serverOrigin() ?: return SslVerdict.REFUSE
        val seen = Ssl.fingerprint(error?.certificate) ?: return SslVerdict.INVALID
        val pinned = prefs.pinFor(origin)
        return when {
            pinned == null -> {
                prefs.setPin(origin, seen)
                SslVerdict.PROCEED
            }
            pinned == seen -> SslVerdict.PROCEED
            else -> SslVerdict.CHANGED
        }
    }

    /** "scheme://host[:port]" of the configured server, for the shim's origin rule. */
    private fun shimOriginRule(): String? {
        val u = Uri.parse(prefs.baseUrl())
        val scheme = u.scheme ?: return null
        val host = u.host ?: return null
        if (host.isEmpty()) return null
        return if (u.port > 0) "$scheme://$host:${u.port}" else "$scheme://$host"
    }

    /**
     * Keep the WebView renderer important while the app owns the sound. The
     * default policy treats it as WAIVED when it is not visible; that is the
     * state in which Android/Chromium is free to freeze or kill it, which is
     * exactly what a long screen-off used to do to the page's next list.
     */
    private fun setRendererWanted(on: Boolean) {
        if (webViewDead || !::webView.isInitialized) return
        if (rendererWanted == on) return
        rendererWanted = on
        try {
            webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, !on)
        } catch (_: Exception) {
            /* a WebView provider without the API: the audio is unaffected */
        }
    }

    /** Detach + destroy the WebView exactly once. */
    private fun disposeWebView(releaseAudio: Boolean = true) {
        if (webViewDead || !::webView.isInitialized) return
        webViewDead = true
        rendererWanted = null
        // The page drove the players, but when the renderer merely died the
        // app's own player must keep playing: the new document releases the
        // old slots on its first naCreate. Only the activity really going away
        // (onDestroy) releases them here.
        if (releaseAudio) nativeAudio?.releaseAll()
        try {
            // Nothing else may touch the WebView here — after a renderer death
            // even stopLoading() goes through the dead process. Detach, destroy.
            // Removing it from the view tree BEFORE destroy() is required — a
            // destroyed WebView left attached is drawn from freed native memory.
            (webView.parent as? android.view.ViewGroup)?.removeView(webView)
            webView.destroy()
        } catch (_: Exception) {
            /* already gone */
        }
    }

    private fun openSettings() {
        startActivity(
            Intent(this, SetupActivity::class.java).putExtra(SetupActivity.EXTRA_FORCE, true)
        )
    }

    private fun showError(message: String) {
        mainFrameFailed = true
        findViewById<TextView>(R.id.error_message).text = message
        errorView.visibility = View.VISIBLE
    }

    /** Save `text` as `name` in the public Downloads folder. */
    private fun writeToDownloads(name: String, text: String) {
        val safe = name.replace(Regex("[^A-Za-z0-9._-]"), "_").take(120)
            .ifEmpty { "neezer.txt" }
        try {
            val bytes = text.toByteArray(Charsets.UTF_8)
            if (Build.VERSION.SDK_INT >= 29) {
                // Scoped storage: MediaStore owns Downloads, no permission needed.
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, safe)
                    put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val resolver = contentResolver
                val uri = resolver.insert(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI, values
                ) ?: throw java.io.IOException("no download uri")
                resolver.openOutputStream(uri)?.use { it.write(bytes) }
                    ?: throw java.io.IOException("no output stream")
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            } else {
                // No WRITE_EXTERNAL_STORAGE before Android 10: the app's own
                // external folder needs none.
                val dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                    ?: throw java.io.IOException("no downloads dir")
                dir.mkdirs()
                java.io.File(dir, safe).writeBytes(bytes)
            }
            Toast.makeText(this, getString(R.string.download_started, safe), Toast.LENGTH_SHORT).show()
        } catch (_: Exception) {
            Toast.makeText(this, R.string.download_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun startDownload(
        url: String, userAgent: String?, contentDisposition: String?, mimeType: String?
    ) {
        val fileName = DispositionName.parse(contentDisposition)
            ?: URLUtil.guessFileName(url, contentDisposition, mimeType)
        try {
            val cookie = CookieManager.getInstance().getCookie(url)
            val request = DownloadManager.Request(Uri.parse(url)).apply {
                if (!cookie.isNullOrEmpty()) addRequestHeader("Cookie", cookie)
                if (!userAgent.isNullOrEmpty()) addRequestHeader("User-Agent", userAgent)
                setMimeType(mimeType?.takeIf { it.isNotEmpty() } ?: "application/octet-stream")
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
                } else {
                    // Before Android 10 the public Downloads folder needs
                    // WRITE_EXTERNAL_STORAGE, which the app does not ask for.
                    setDestinationInExternalFilesDir(this@MainActivity, Environment.DIRECTORY_DOWNLOADS, fileName)
                }
                setTitle(fileName)
            }
            (getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(request)
            Toast.makeText(this, getString(R.string.download_started, fileName), Toast.LENGTH_SHORT).show()
        } catch (_: Exception) {
            // A full Downloads dir, DownloadManager disabled by the user, etc.
            // — surface it rather than silently doing nothing.
            Toast.makeText(this, R.string.download_failed, Toast.LENGTH_SHORT).show()
        }
    }

    // Web Share API file support is spotty inside a plain android.webkit.WebView
    // (unlike Chrome proper, it typically has no file-sharing plumbing wired up,
    // only text/url) — so ShareSheet.svelte calls this bridge directly instead
    // of navigator.share when it detects window.NSNative.shareFile. Fetching +
    // handing off natively guarantees a real OS share sheet regardless of the
    // hosting WebView's Web Share API completeness.
    private fun startShare(rawUrl: String) {
        // The bridge is reachable from any frame the WebView runs, so the URL is
        // untrusted input: without this it would fetch ANY host with that host's
        // cookies and hand the body to the OS share sheet. Only our own server.
        if (!isServerUrl(rawUrl)) {
            Toast.makeText(this, R.string.share_failed, Toast.LENGTH_SHORT).show()
            return
        }
        val cookie = try {
            CookieManager.getInstance().getCookie(rawUrl)
        } catch (_: Exception) {
            null
        }
        shareExecutor.execute {
            try {
                // Net follows redirects by hand and sends the cookie to the
                // server only: a redirect elsewhere no longer carries it along.
                val conn = Net.get(prefs, rawUrl, cookie, 15000, 60000)
                val mimeType =
                    conn.contentType?.substringBefore(";")?.trim().takeUnless { it.isNullOrEmpty() }
                        ?: "application/octet-stream"
                // The name comes from a response header: keep it a plain file
                // name inside the share directory, whatever it says.
                val fileName =
                    (DispositionName.parse(conn.getHeaderField("Content-Disposition"))
                        ?: URLUtil.guessFileName(rawUrl, conn.getHeaderField("Content-Disposition"), mimeType))
                        .replace(Regex("[^A-Za-z0-9._ -]"), "_").trimStart('.').take(120)
                        .ifEmpty { "neezer" }

                // One slot: a fresh share replaces whatever was queued before —
                // nothing here needs to outlive the single chooser it feeds.
                val dir = File(cacheDir, "shared").apply { mkdirs() }
                dir.listFiles()?.forEach { it.delete() }
                val outFile = File(dir, fileName)
                try {
                    conn.inputStream.use { input -> outFile.outputStream().use { input.copyTo(it) } }
                } finally {
                    conn.disconnect()
                }

                val uri = FileProvider.getUriForFile(
                    this@MainActivity, "$packageName.fileprovider", outFile
                )
                runOnUiThread {
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = mimeType
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(send, null))
                }
            } catch (_: Exception) {
                runOnUiThread {
                    Toast.makeText(this@MainActivity, R.string.share_failed, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    /**
     * Hand the captured ARL (or null, when the user backed out) to the SPA's
     * pending `window.__nsDeezerArl` callback.
     *
     * The ARL is a full-account credential, so it is only ever delivered to a
     * page served by the CONFIGURED server — never to whatever else the WebView
     * may be showing at the moment the login screen closes.
     */
    private fun deliverArl(arl: String?) {
        if (webViewDead || !::webView.isInitialized) return
        if (!isServerUrl(webView.url)) return
        val payload =
            if (arl.isNullOrEmpty()) "null"
            else org.json.JSONObject().put("arl", arl).toString()
        try {
            webView.evaluateJavascript(
                "window.__nsDeezerArl && window.__nsDeezerArl($payload)", null
            )
        } catch (_: Exception) {
            /* WebView torn down under us */
        }
    }

    /**
     * Tell the page where the music is going. A page that is not listening yet
     * (still loading, or rebuilt) reads it through Bridge.audioRoute instead.
     * `json` is AudioRoute's own output: built by JSONObject from a device name
     * already reduced to printable characters.
     */
    private fun pushAudioRoute(json: String) {
        if (webViewDead || !::webView.isInitialized) return
        if (!isServerUrl(webView.url)) return
        try {
            webView.evaluateJavascript(
                "window.__nsAudioRoute && window.__nsAudioRoute($json)", null
            )
        } catch (_: Exception) {
            /* WebView torn down under us */
        }
    }

    /** A download's progress or outcome (OfflineStore), for lib/offline.js. */
    private fun pushOffline(json: String) {
        runOnUiThread {
            if (webViewDead || !::webView.isInitialized || !onServerPage) return@runOnUiThread
            try {
                webView.evaluateJavascript("window.__nsOffline && window.__nsOffline($json)", null)
            } catch (_: Exception) {
                /* WebView torn down under us */
            }
        }
    }

    /**
     * Every request the page makes, and the ones its service worker lets
     * through: a download's audio is answered from the app's storage, and
     * cleartext goes to the configured server only (see Net: the manifest must
     * allow http for a LAN server it cannot name in advance).
     */
    private fun intercept(request: WebResourceRequest?): WebResourceResponse? {
        val url = request?.url ?: return null
        val store = offline
        if (store != null && isServerUri(url) && store.isOfflineUrl(url.toString())) {
            val range = request.requestHeaders?.entries
                ?.firstOrNull { it.key.equals("Range", ignoreCase = true) }?.value
            return store.serve(url.toString(), range)
        }
        if (!url.scheme.equals("http", ignoreCase = true)) return null
        if (isServerUri(url)) return null
        return WebResourceResponse(
            "text/plain", "utf-8", 403, "Cleartext refused", emptyMap(),
            ByteArrayInputStream(ByteArray(0))
        )
    }

    /** A native player's state, for lib/audio/nativeplayer.js. [json] is JSONObject's output. */
    private fun pushNativeAudio(id: Int, json: String) {
        if (webViewDead || !::webView.isInitialized) return
        if (!onServerPage) return
        try {
            webView.evaluateJavascript("window.__nsAudio && window.__nsAudio($id, $json)", null)
        } catch (_: Exception) {
            /* WebView torn down under us */
        }
    }

    /** Analysis frames of the native players (NativeAnalysis), for lib/audio/engine.js. */
    private fun pushFrames(json: String) {
        runOnUiThread {
            if (webViewDead || !::webView.isInitialized || !onServerPage) return@runOnUiThread
            try {
                webView.evaluateJavascript("window.__nsFrames && window.__nsFrames($json)", null)
            } catch (_: Exception) {
                /* WebView torn down under us */
            }
        }
    }

    /** Updater's progress and outcome, for lib/appversion.js. [json] is JSONObject's output. */
    private fun pushUpdate(json: String) {
        if (webViewDead || !::webView.isInitialized) return
        if (!isServerUrl(webView.url)) return
        try {
            webView.evaluateJavascript("window.__nsUpdate && window.__nsUpdate($json)", null)
        } catch (_: Exception) {
            /* WebView torn down under us */
        }
    }

    /**
     * One car-mode expression, from CarModeService through PlayerService's
     * jsSink. Only our own origin's page qualifies: the overlay reads the
     * page's `__nsCarPlay` / `__nsCarFav`, never a foreign page the WebView
     * might be showing after a redirect.
     *
     * [onResult] gets the page's answer (`__nsCarPlay` returns a boolean), and
     * false when this page cannot evaluate at all, so the service never turns
     * "no page" into "Lecture : X".
     */
    private fun evalCarJs(js: String, onResult: ((Boolean) -> Unit)? = null) {
        if (webViewDead || !::webView.isInitialized || !onServerPage) {
            onResult?.invoke(false)
            return
        }
        if (isFinishing || isDestroyed) {
            onResult?.invoke(false)
            return
        }
        if (js.isEmpty() || js.length > MAX_CAR_JS) {
            onResult?.invoke(false)
            return
        }
        try {
            webView.evaluateJavascript(js) { result ->
                // evaluateJavascript answers with a JSON value: a boolean hook
                // is the literal "true"/"false", a missing hook is "null".
                onResult?.invoke(result == "true")
            }
        } catch (_: Exception) {
            /* WebView torn down under us */
            onResult?.invoke(false)
        }
    }

    private fun runJsCommand(cmd: String, value: Double?) {
        // A media-button command is posted to the main looper, so it can land
        // AFTER the activity tore its WebView down (or after the renderer died).
        // Evaluating JS on a destroyed WebView is a native use-after-free.
        if (webViewDead || !::webView.isInitialized) return
        val arg = value?.let { ", $it" } ?: ""
        try {
            webView.evaluateJavascript(
                "window.__nsNativeCmd && window.__nsNativeCmd('$cmd'$arg)", null
            )
        } catch (_: Exception) {
            /* WebView torn down under us */
        }
    }

    /**
     * The app's list of what follows is low and the activity is stopped: ask
     * the page to name more (bridge 10). A frozen page queues the call and
     * answers when it wakes; the long list named before the stop covers the
     * gap. Nothing is awaited, and an older SPA simply has no hook.
     */
    private fun requestNativeNext(id: Int) {
        if (webViewDead || !::webView.isInitialized || !onServerPage) return
        try {
            webView.evaluateJavascript("window.__nsNeedNext && window.__nsNeedNext($id)", null)
        } catch (_: Exception) {
            /* WebView torn down under us */
        }
    }

    /**
     * The app reached the end of its list: the sound is over, so the media
     * notification must stop claiming it is playing. The service keeps its
     * last track and position; the page (when it comes back) moves the queue on.
     */
    private fun nativeStalled() {
        val s = pendingState ?: return
        if (!s.active) return
        pendingState = s.copy(playing = false)
        setRendererWanted(false)
        if (serviceStarted) service?.stalled()
    }

    /**
     * A native player went on to the next track while the page may be frozen:
     * the notification names it now, from what the page said of it, instead of
     * whenever the page runs again. The page's own publish replaces it then.
     */
    private fun nativeAdvanced(meta: JSONObject?) {
        val base = pendingState ?: return
        if (meta == null || !base.active) return
        fun text(k: String) = meta.optString(k).take(300)
        val cover = meta.optString("cover").let { if (isServerUrl(it)) it else "" }
        val d = meta.optDouble("duration", 0.0)
        handleState(
            base.copy(
                playing = true,
                title = text("title"),
                artist = text("artist"),
                album = text("album"),
                cover = cover,
                position = 0.0,
                duration = if (d.isFinite() && d > 0) d else 0.0,
            )
        )
    }

    private fun handleState(state: PlayerService.State) {
        // The renderer only needs to stay important while the app is actually
        // playing and its activity is stopped; otherwise the default policy.
        if (!state.playing) setRendererWanted(false)
        else if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) setRendererWanted(true)
        if (!state.active) {
            // Playback wound down (queue emptied / logged out): let the service
            // clear its media notification instead of leaving a stale one up.
            if (serviceStarted) service?.update(state)
            pendingState = state
            return
        }
        // Promote to a foreground service on the FIRST actual playback — not on
        // mere app open with a restored (paused) session, which would flash a
        // pointless notification.
        if (!serviceStarted) {
            if (!state.playing) {
                pendingState = state
                return
            }
            try {
                ContextCompat.startForegroundService(this, Intent(this, PlayerService::class.java))
            } catch (_: Exception) {
                // Background FGS-start can be blocked (Android 12+) if we slipped
                // to the background between the play tap and this call — retry on
                // the next state once we're foregrounded again.
                pendingState = state
                return
            }
            serviceStarted = true
        }
        pendingState = state
        service?.update(state)
    }

    inner class Bridge {
        /** Only the configured server's page may use the bridge (see onServerPage). */
        private fun allowed(): Boolean = onServerPage

        /**
         * This app's versionName, read by the web player (lib/appversion.js) at
         * startup: it compares it against the version the server publishes and,
         * when this one is older, offers the download. Read from the package
         * manager rather than BuildConfig so it always matches what is actually
         * installed.
         */
        @JavascriptInterface
        fun appVersion(): String =
            if (!allowed()) "" else try {
                packageManager.getPackageInfo(packageName, 0).versionName ?: ""
            } catch (_: Exception) {
                ""
            }

        /**
         * The output the music is going to right now, as JSON (AudioRoute):
         * read once by the page at startup (lib/audio/output.js); later changes
         * are pushed to window.__nsAudioRoute.
         */
        /**
         * What this native side can do for the page, as a number the page
         * compares against (lib/appversion.js): 2 = installUpdate. An APK older
         * than this method answers nothing, which the page reads as 1.
         */
        @JavascriptInterface
        fun bridgeVersion(): Int = if (!allowed()) 0 else BRIDGE_VERSION

        /**
         * Download this app's update from the server and install it (Updater).
         * Progress goes to window.__nsUpdate.
         */
        /**
         * Whether this APK carries the native audio core, and which analyser
         * sources it was built from (the same hash rhythm.wasm reports), as JSON.
         */
        @JavascriptInterface
        fun nativeCore(): String = if (!allowed()) "{\"available\":false}" else NsCore.describe()

        /** Whether the page may play through the app's own player (NativeAudio). */
        @JavascriptInterface
        fun nativeAudio(): Boolean = allowed() && this@MainActivity.nativeAudio != null

        /**
         * A new native player's id, 0 when none can be made. [page] is a token
         * the document drew at load: the first player a NEW document makes
         * releases every player an earlier one left behind.
         */
        @JavascriptInterface
        fun naCreate(page: String): Int =
            if (!allowed() || page.isEmpty() || page.length > 64) 0
            else this@MainActivity.nativeAudio?.create(page) ?: 0

        /** A command for player [id] (lib/audio/nativeplayer.js). */
        @JavascriptInterface
        fun naCmd(id: Int, json: String) {
            if (!allowed() || json.length > MAX_AUDIO_CMD) return
            this@MainActivity.nativeAudio?.command(id, json)
        }

        /** Whether the native players' sound can be analysed here (NativeAnalysis). */
        @JavascriptInterface
        fun naAnalysisAvailable(): Boolean = allowed() && this@MainActivity.nativeAudio?.analysis != null

        /** A command for the analyser (the worklet's messages, as JSON). */
        @JavascriptInterface
        fun naAnalysis(json: String) {
            if (!allowed() || json.length > MAX_ANALYSIS_CMD) return
            this@MainActivity.nativeAudio?.analyse(json)
        }

        /** The EQ and the bass lift for the native players: `{eq: [10], bass: 0..1}`. */
        @JavascriptInterface
        fun naFx(json: String) {
            if (!allowed() || json.length > MAX_AUDIO_CMD) return
            this@MainActivity.nativeAudio?.setFx(json)
        }

        /** Whether downloads may go to the app's storage (OfflineStore). */
        @JavascriptInterface
        fun offAvailable(): Boolean = allowed() && offline != null

        /** Downloads [url] (the server's) as [key]; progress to window.__nsOffline. */
        @JavascriptInterface
        fun offDownload(key: String, url: String): Boolean =
            allowed() && offline?.download(key, url) == true

        /**
         * The page's lease on the network for what is playing: downloads
         * trickle for the next [ms] milliseconds (capped), 0 lets them go.
         */
        @JavascriptInterface
        fun offYield(ms: Double) {
            if (allowed()) offline?.yieldFor(ms.toLong())
        }

        @JavascriptInterface
        fun offCancel(key: String) {
            if (allowed()) offline?.cancel(key)
        }

        /** One base64 piece of a download moved in from the page, at [offset]. */
        @JavascriptInterface
        fun offPut(key: String, offset: Double, b64: String): Boolean =
            allowed() && b64.length <= MAX_OFF_PIECE && offset >= 0 &&
                offline?.put(key, offset.toLong(), b64) == true

        /** Finishes [offPut]'s file; its size, or -1. */
        @JavascriptInterface
        fun offCommit(key: String, type: String): Double =
            if (!allowed()) -1.0 else (offline?.commit(key, type) ?: -1L).toDouble()

        @JavascriptInterface
        fun offRemove(key: String) {
            if (allowed()) offline?.remove(key)
        }

        @JavascriptInterface
        fun offClear() {
            if (allowed()) offline?.clear()
        }

        /** Every stored download, `[{id, type, size}]`. */
        @JavascriptInterface
        fun offList(): String = if (!allowed()) "[]" else offline?.list() ?: "[]"

        /** Bytes free for downloads. */
        @JavascriptInterface
        fun offFree(): Double = if (!allowed()) 0.0 else (offline?.free() ?: 0L).toDouble()

        @JavascriptInterface
        fun installUpdate() {
            if (!allowed()) return
            runOnUiThread { updater?.start() }
        }

        @JavascriptInterface
        fun audioRoute(): String =
            if (!allowed()) "{\"kind\":\"unknown\",\"name\":\"\"}" else try {
                this@MainActivity.audioRoute?.current() ?: "{\"kind\":\"unknown\",\"name\":\"\"}"
            } catch (_: Exception) {
                "{\"kind\":\"unknown\",\"name\":\"\"}"
            }

        @JavascriptInterface
        fun publish(json: String) {
            if (!allowed()) return
            val state = PlayerService.State.fromJson(json) ?: return
            runOnUiThread { handleState(state) }
        }

        /**
         * Whether this APK has the car mode. The SPA shows its "Mode voiture"
         * card only when this returns true; an older APK answers nothing,
         * which the page reads as false and simply hides the card.
         */
        @JavascriptInterface
        fun carAvailable(): Boolean = allowed()

        /**
         * Open the native car settings (trigger, keyboard, pins, opacity).
         * Returns true only when the launch was accepted: the page shows its
         * "indisponible" toast otherwise, instead of treating a void call as a
         * success (an older APK had no return value at all).
         */
        @JavascriptInterface
        fun openCarSettings(): Boolean {
            if (!allowed()) return false
            return try {
                // ONE door: CarModeService detaches the overlay first, then
                // launches the full-screen activity. Launching it here would
                // leave the card on top, eating every touch. The helper is a
                // binder call; the service does its UI work on the main thread.
                CarModeService.openSettings(this@MainActivity)
            } catch (_: Exception) {
                false
            }
        }

        /**
         * Pin a playlist for the car overlay. Idempotent: the page's action
         * says "Épingler", never "désépingler" (the native settings screen owns
         * unpinning and the order). The id is a server id, not a path.
         *
         * Two arities on purpose (the WebView bridge resolves an overload by
         * argument count): an older SPA calls `carPin(id, title)` and keeps
         * working, a newer one passes the track count so the tile says
         * "42 titres" instead of "playlist" before the first list read.
         */
        @JavascriptInterface
        fun carPin(id: String?, title: String?): Boolean = carPin(id, title, -1)

        @JavascriptInterface
        fun carPin(id: String?, title: String?, nbTracks: Int): Boolean {
            if (!allowed()) return false
            val cleanId = id?.trim() ?: return false
            if (cleanId.isEmpty() || cleanId.length > 200) return false
            val cleanTitle = title?.trim().orEmpty().take(200).ifBlank { cleanId }
            val count = nbTracks.coerceAtLeast(0)
            // The cap lives in CarPrefs.pin (MAX_PINS): a full list answers
            // false, which the SPA already shows as "Impossible d'épingler".
            return CarPrefs(this@MainActivity)
                .pin(PinnedPlaylist(cleanId, cleanTitle, count))
        }

        /** The page's one option for the swipes that change the title. */
        @JavascriptInterface
        fun setSwipeInverted(inverted: Boolean) {
            if (!allowed()) return
            CarPrefs(this@MainActivity).swipeInverted = inverted
        }

        @JavascriptInterface
        fun openServerSettings() {
            if (!allowed()) return
            runOnUiThread { openSettings() }
        }

        /**
         * Open Deezer's login page and report the captured ARL back through
         * `window.__nsDeezerArl({arl})` — or `null` if the user gave up.
         *
         * Detected by the SPA (lib/nativeDeezer.js) to offer "se connecter avec
         * mon compte Deezer" instead of pasting an ARL by hand. There is no
         * email/password endpoint left at Deezer that a server could call, so
         * signing in on Deezer's own page is both the only thing that works and
         * the only design where the password never reaches us.
         */
        @JavascriptInterface
        fun deezerLogin() {
            if (!allowed()) return
            runOnUiThread {
                try {
                    deezerLoginPending = true
                    deezerLoginLauncher.launch(
                        Intent(this@MainActivity, DeezerLoginActivity::class.java)
                    )
                } catch (_: Exception) {
                    // Activity missing / launch refused: unblock the caller
                    // rather than leaving its promise pending for ever.
                    deezerLoginPending = false
                    deliverArl(null)
                }
            }
        }

        // Detected by ShareSheet.svelte (window.NSNative.shareFile) in preference
        // to navigator.share/canShare, which is unreliable for files in a plain
        // WebView. `url` is the absolute /api/share/(file|clip)/... URL.
        @JavascriptInterface
        fun shareFile(url: String) {
            if (!allowed()) return
            runOnUiThread { startShare(url) }
        }

        /**
         * Write a text file straight to Downloads.
         *
         * The web path builds a Blob and clicks an <a download>, which reaches
         * setDownloadListener as a `blob:` URL — and DownloadManager only speaks
         * http(s), so saving the diagnostic log from the app failed with nothing
         * to show for it. There is no way to read a blob: URL from the native
         * side, so the text comes across the bridge instead.
         */
        @JavascriptInterface
        fun saveText(name: String, text: String) {
            if (!allowed()) return
            // Bounded: the diagnostic log is a few hundred KB at most, and this
            // writes to the shared Downloads folder.
            if (text.length > MAX_SAVE_TEXT) {
                runOnUiThread {
                    Toast.makeText(
                        this@MainActivity, R.string.download_failed, Toast.LENGTH_SHORT
                    ).show()
                }
                return
            }
            runOnUiThread { writeToDownloads(name, text) }
        }
    }

    override fun onDestroy() {
        audioRoute?.stop()
        audioRoute = null
        service?.commandSink = null
        service?.nativeSkip = null
        service?.nativeTransport = null
        service?.jsSink = null
        if (bound) {
            try {
                unbindService(connection)
            } catch (_: Exception) {
            }
            bound = false
        }
        // The WebView (the actual audio) dies with us — take both services
        // down. The car service goes first: it is bound to PlayerService, and
        // a stopService on a still-bound player would otherwise be ignored.
        if (isFinishing) {
            CarModeService.stop(this)
            stopService(Intent(this, PlayerService::class.java))
        }
        shareExecutor.shutdownNow()
        updater?.shutdown()
        disposeWebView()
        nativeAudio?.releaseAll()
        nativeAudio = null
        offline?.let { if (it.sink === offlineSink) it.sink = null }
        offline = null
        super.onDestroy()
    }
}
