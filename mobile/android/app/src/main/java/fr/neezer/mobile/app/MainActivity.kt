package fr.neezer.mobile.app

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.ImageBitmap
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import fr.neezer.mobile.bridge.CoilCovers
import fr.neezer.mobile.bridge.NzBridge
import fr.neezer.mobile.bridge.NzErrors
import fr.neezer.mobile.designsystem.NzToasts
import fr.neezer.mobile.designsystem.LocalNzCoverLoader
import fr.neezer.mobile.designsystem.NzCoverLoader
import fr.neezer.mobile.feature.settings.AppSettings
import fr.neezer.mobile.feature.settings.NzAppearance
import fr.neezer.mobile.feature.settings.NzAppearanceTheme
import fr.neezer.mobile.feature.remote.RemoteHostKeeper
import fr.neezer.mobile.feature.nowplaying.NowPlayingState
import fr.neezer.mobile.feature.search.NzSearchPlayer
import fr.neezer.mobile.feature.search.SearchPlayerHolder
import fr.neezer.mobile.playback.NzMediaService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import uniffi.nz_ffi.nzSharedUrl
import uniffi.nz_ffi.nzSharedYoutubeVideo
import uniffi.nz_ffi.resolveLink

/**
 * The app's ONE activity (docs/agents/mobile.md, "Navigation, screens and the
 * UI"): a Compose shell, no fragments, no WebView, nothing to rebuild when a
 * renderer dies.
 *
 * `configChanges` in the manifest keeps a theme, font-size or language change
 * from recreating it; Compose re-reads the configuration itself.
 *
 * Incoming intents:
 *
 * - `ACTION_SEND` of `text/plain`: a text somebody shared ([SharedLinks]) — a
 *   YouTube video PLAYS at once (`GET /api/youtube/video`, the full-screen
 *   player opens), any other link the app opens becomes a route through
 *   [AppGraph.openLinkLater] (the import, a party, a playlist…);
 * - `ACTION_VIEW` of `neezer://…` or a `/app/#/…` URL: the same door.
 */
class MainActivity : ComponentActivity() {

    private lateinit var graph: AppGraph

    /** The share sheet's door: a YouTube video plays, another link opens. */
    private val shared: SharedLinks by lazy {
        SharedLinks(
            scope = lifecycleScope,
            videoId = { text -> nzSharedYoutubeVideo(text) },
            firstUrl = { text -> nzSharedUrl(text) },
            opensInApp = { url -> resolveLink(url) != null },
            openLink = { url -> graph.openLinkLater(url) },
            blocked = ::shareBlocked,
            fetch = { id ->
                val screens = NzBridge.core?.screens() ?: error(SharedLinks.NO_CORE)
                screens.youtubeVideo(id)
            },
            // The search's own tap (`SearchEntry`'s `playTrack`): the row alone,
            // then the player's refill — one queue rule for one kind of row.
            play = { row ->
                val api = SearchPlayerHolder.api()
                if (api == null) {
                    NzToasts.show(SharedLinks.NO_CORE)
                } else {
                    NzSearchPlayer(api).play(listOf(row), "radio", "track:${row.id}")
                }
            },
            openPlayer = { NowPlayingState.show() },
            toast = { text -> NzToasts.show(text) },
            describe = { e -> NzErrors.text(e) },
        )
    }

    /** Why a shared video cannot be asked for right now, or `null`. No request. */
    private fun shareBlocked(): String? {
        val core = NzBridge.core ?: return SharedLinks.NO_CORE
        if (core.server() == null) return SharedLinks.SIGN_IN
        if (core.me() == null && !core.hasSession()) return SharedLinks.SIGN_IN
        return null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // The phone's player surface: the session, the notification, the lock
        // screen, the headset keys, the car and a remote device all reach the
        // engine through ONE service, and nothing else starts it (measured: a tap
        // loaded the queue and opened no output — MB3c's service was only ever
        // created by its own tests). Started with the activity whose shell draws
        // every play control; the output itself opens on the first title that
        // plays, not here (see `NzMediaService.follow`).
        NzMediaService.start(this)
        graph = AppGraph(application)

        // BEFORE the first frame, and never inside one: the device's theme, its
        // accent and the eco switch, read from the `kv` store the core opened in
        // `Application.onCreate` (one indexed SELECT per key: 197.6 µs for all
        // 17, MB16's measured number). A person who chose Papier must not see
        // Encre first.
        NzAppearance.load(AppSettings.service())

        // A share is ACTED ON once: a process restored from the recents, or an
        // activity re-created from saved state, hands back the SAME intent, and
        // replaying it would start the shared video again.
        handleIntent(intent, replayed = savedInstanceState != null || launchedFromHistory(intent))

        setContent {
            // The theme, the accent and the eco switch are Réglages' (MB16):
            // `NzAppearance` read them ONCE in `onCreate` (above), before the
            // first frame, so a launch in Papier never flashes Encre, and every
            // change since then repaints through the same state — no reload.
            NzAppearanceTheme {
                // Le seam du design system, fourni UNE fois : sans ce
                // `CompositionLocalProvider` il reste `null` et chaque pochette
                // est sa rainure (mesuré par l'audit : le seul fournisseur de
                // l'arbre était un test).
                CompositionLocalProvider(
                    LocalNzCoverLoader provides CoilNzCoverLoader(applicationContext),
                ) {
                    NzApp(graph)
                }
            }
        }

        // AFTER the first frame, never in its way (rule 1): the downloads'
        // worker is bound (a queue the killed process left resumes from SQLite)
        // and the transfer's keep-alive is asked whenever the queue works. It was
        // only ever bound by the first download button drawn, and the keep-alive
        // never scheduled (audit 2026-12-04, defect 2).
        window.decorView.post {
            fr.neezer.mobile.feature.offline.OfflineStartup.launch(applicationContext)
        }

        // The battery exemption, offered ONCE ever (`BatteryExemption`): after
        // Android killed a playback or a lent player, or the moment the person
        // lends the player — a player another phone drives must keep answering
        // while it is paused behind the navigation app, which a phone that
        // freezes background apps refuses without it (2026-12-05: « Lecteur
        // déconnecté » after a minute of pause). The rule existed since MB3c and
        // no screen ever showed it.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                (RemoteHostKeeper.current?.lent ?: MutableStateFlow(false))
                    .collect { lent -> offerBatteryExemption(lent) }
            }
        }
    }

    /** The system's own dialog, when it is due and the app is not already exempt. */
    private fun offerBatteryExemption(lentNow: Boolean) {
        if (!NzMediaService.pendingBatteryOffer(this, lentNow)) return
        val intent = NzMediaService.batteryExemptionIntent(this) ?: return
        NzMediaService.markBatteryOfferShown(this)
        runCatching { startActivity(intent) }
    }

    /**
     * The car watch is armed by the app's own lifecycle, as the old app did
     * (`org.nsupysonic.app.MainActivity.onStop/onResume`): leaving Neezer for
     * the map is THE moment the navigation trigger must look, and a start made
     * while the activity is still on its way out is one Android allows (« your
     * app transitions from a user-visible state »). The port kept the receivers
     * and dropped these two calls, so the mode waited for the 15-minute job
     * (LISTEN-06, reported 2026-12-08: « il ne démarre pas tout seul »).
     * Idempotent, off the main thread (`CarWatch`'s own worker).
     */
    override fun onResume() {
        super.onResume()
        runCatching { fr.neezer.mobile.car.CarModeService.startIfEnabled(this) }
    }

    override fun onStop() {
        super.onStop()
        runCatching { fr.neezer.mobile.car.CarModeService.startIfEnabled(this) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // `singleTask`: a share while the app runs lands HERE, never in onCreate.
        // No `setIntent`: nothing reads the activity's intent again (a
        // re-creation is guarded by `savedInstanceState`), and swapping it loses
        // the activity for whoever tracks it by its launch intent
        // (`ActivityScenario`, AppLinkColdStartTest's warm link).
        handleIntent(intent, replayed = false)
    }

    /** Whether the system re-delivered an old intent from the recents. */
    private fun launchedFromHistory(intent: Intent?): Boolean =
        intent != null && (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0

    /** A share or a deep link, whichever the intent carries. */
    private fun handleIntent(intent: Intent?, replayed: Boolean) {
        if (intent == null) return
        when (intent.action) {
            Intent.ACTION_SEND -> {
                if (replayed) return
                // `getCharSequenceExtra`: a browser may share a styled text, which
                // `getStringExtra` reads as null.
                val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
                if (text.isNullOrBlank()) {
                    NzToasts.show(SharedLinks.NOT_A_VIDEO)
                    return
                }
                shared.handle(text)
            }
            Intent.ACTION_VIEW -> intent.dataString
                ?.takeIf { it.isNotBlank() }
                ?.let(graph::openLinkLater)
        }
    }
}

/**
 * Le seam des pochettes du design system, branché sur Coil (audit, bloqueur 3).
 *
 * Le design system déclare `LocalNzCoverLoader` avec `null` par défaut et peint la rainure
 * déterministe dessous : sans fournisseur, chaque pochette de l'app reste sa rainure et AUCUN test
 * n'échoue. Fourni UNE fois, ici, autour de `NzApp`.
 *
 * Le pont est dans `:app` et non dans `:bridge` parce que `:designsystem` dépend de `:bridge`
 * (`api(project(":bridge"))`, ses lignes dessinent des `TrackRow` UniFFI) : une interface de
 * `:designsystem` implémentée depuis `:bridge` serait un cycle de modules. `CoilCovers` reste dans
 * `:bridge` (le fetcher, le keyer et Coil y vivent déjà).
 */
private class CoilNzCoverLoader(private val context: Context) : NzCoverLoader {
    @Composable
    override fun Image(url: String, sizePx: Int) {
        CoilCovers.Image(url = url, sizePx = sizePx)
    }

    /**
     * Le fond du lecteur (JF) demande les PIXELS, pas une image composée : c'est
     * lui qui floute, en Kotlin, sur tous les niveaux d'API. Seul `:app` voit
     * `:designsystem` et `:bridge`, donc c'est ici que le pont se fait.
     */
    override suspend fun bitmap(url: String, sizePx: Int): ImageBitmap? =
        CoilCovers.bitmap(context, url, sizePx)
}
