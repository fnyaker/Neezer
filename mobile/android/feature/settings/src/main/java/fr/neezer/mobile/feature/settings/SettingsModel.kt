package fr.neezer.mobile.feature.settings

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import fr.neezer.mobile.bridge.NzErrors
import fr.neezer.mobile.bridge.ScreenState
import fr.neezer.mobile.bridge.keptAfterFailure
import fr.neezer.mobile.bridge.screenFlow
import fr.neezer.mobile.designsystem.NzToasts
import fr.neezer.mobile.feature.admin.pollJob
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import uniffi.nz_ffi.AccessData
import uniffi.nz_ffi.AccountData
import uniffi.nz_ffi.AccountsData
import uniffi.nz_ffi.LinkableSourceData
import uniffi.nz_ffi.DeezerStatusData
import uniffi.nz_ffi.ReleaseSettingsChange
import uniffi.nz_ffi.ReleaseSettingsData
import uniffi.nz_ffi.SharedLinkData
import uniffi.nz_ffi.ServerSettingsData
import uniffi.nz_ffi.ServicesData
import uniffi.nz_ffi.SettingsData
import uniffi.nz_ffi.SourceData
import uniffi.nz_ffi.SourcesData
import uniffi.nz_ffi.Versions

/**
 * Réglages' state machine (lot MB16).
 *
 * Every rule the SPA taught, in the order the person meets it, as plain Kotlin
 * over [SettingsService] — `SettingsModelTest` proves each one on the JVM with a
 * fake, no JNA, no `.so`, no device.
 *
 * - **Each server card loads with `screenFlow`**: the device's copy paints at
 *   once, the network replaces it, a dead link keeps the copy and says « Hors
 *   ligne · version mémorisée », and with nothing to show the cause and
 *   « Réessayer » ([Section] holds all four states).
 * - **A click answers in the same frame.** A theme, an accent, a switch or a
 *   slider move in [state] BEFORE anything else; the write follows, and a
 *   refused SERVER write puts the server's own answer back with a toast.
 * - **One request per action**, never a storm: a source's arrow is one `PUT`,
 *   an import is one `POST` and the progress is read from the copy the next
 *   `accounts()` brings (never a poll of its own while nothing runs).
 * - **A local write is one `kv` upsert**, and the shell hears it through
 *   [NzAppearance], so a theme change repaints the whole app without a reload.
 * - **Un réglage qui existe dans deux écrans a UNE clé ; le second écran lit la
 *   même.** La qualité est la seule qui vit dans le moteur : elle s'écrit par
 *   [PlaybackAudio] (`player.audio`) et `player.quality` n'en est qu'un miroir,
 *   lu par `LocalSettings` pour la carte.
 *
 * The numbers this lot is held to: a cold *Sources* is the SPA's three
 * requests, a warm one ZERO (the device's copy), and every card that is only
 * this device's preferences (appearance, animations, downloads, assistance)
 * asks nothing at all.
 */
class SettingsModel(
    private val service: SettingsService,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val toast: (String) -> Unit = { NzToasts.show(it) },
    private val clock: () -> Long = { System.currentTimeMillis() },
    /**
     * The player, for the one setting that lives in the engine. A fake in the
     * JVM tests; `null` when the core did not start, and the screen says so.
     */
    private val playback: PlaybackAudio? = AppSettings.playback(),
    /** The discovery level's store, shared with Accueil; `null` without a core. */
    private val discovery: DiscoveryPrefs? = AppSettings.discovery(),
    /** The administrator's releases check; `null` without a core. */
    private val releasesAdmin: ReleasesAdmin? = AppSettings.releases(),
    /** « Liens partagés »; `null` without a core. */
    private val sharedLinks: SharedLinks? = AppSettings.sharedLinks(),
    /** Where a write runs: it must end even if the screen is gone (the app passes `NzWrites.scope`). */
    private val writes: CoroutineScope = scope,
    /** A test's role; `null` reads the session's (`SettingsEntry`'s `isAdmin`). */
    private val role: Boolean? = null,
) {
    /** One card's four states (rule 3): the copy, the fresh answer, the cause. */
    data class Section<T>(
        val data: T? = null,
        val loading: Boolean = false,
        /** What is drawn came from the device and the refresh failed. */
        val stale: Boolean = false,
        val failure: String? = null,
    ) {
        val ready: Boolean get() = data != null && failure == null
    }

    data class State(
        /** The category open, `null` on the list (the phone's two levels). */
        val section: String? = null,
        /** The menu's filter — it narrows the LIST, never the page. */
        val query: String = "",
        /** This device's settings, resolved (never `null`: the defaults are the SPA's). */
        val settings: SettingsData? = null,
        val sources: Section<SourcesData> = Section(),
        val accounts: Section<AccountsData> = Section(),
        val access: Section<AccessData> = Section(),
        val services: Section<ServicesData> = Section(),
        /** The administrator's two cards; absent for a member (the server refuses them). */
        val server: ServerSettingsData? = null,
        val serverFailure: String? = null,
        /** What [server] shows is the device's copy: the fresh read failed or is still out. */
        val serverStale: Boolean = false,
        /**
         * An import runs and its progress could not be read again: the cause,
         * while the poll keeps trying (the numbers shown are the last ones read).
         */
        val importsLag: String? = null,
        val deezer: DeezerStatusData? = null,
        val deezerChecking: Boolean = false,
        /** « Relier YouTube Music » is open under the YouTube row. */
        val youtubeOpen: Boolean = false,
        /** The headers are being checked by the server (« Vérification… »). */
        val youtubeBusy: Boolean = false,
        /** Why the server refused the headers, said under the field. */
        val youtubeError: String? = null,
        /** « Choisir ce qui est importé » is open on this account. */
        val picker: AccountPickerModel? = null,
        val dislikes: Section<uniffi.nz_ffi.DislikesData> = Section(),
        val versions: Versions? = null,
        /** The text *Partager le diagnostic* hands to the platform's share sheet. */
        val report: String? = null,
        /** The discovery level, from MB5's own store (no request to paint it). */
        val discoveryLevel: Double = 0.35,
        /** What the discovery slider's last move will save (`lib/discovery.js`'s settle). */
        val discoveryPending: Double? = null,
        /** One write is in flight; a second tap on the same control is ignored. */
        val busy: Boolean = false,
        /**
         * « Nouveautés » and « Sources de découverte » (`Settings.svelte`'s `rel`):
         * `null` hides both cards, as the web does when the read failed.
         */
        val releases: ReleaseSettingsData? = null,
        /** A releases setting is being written: its controls wait (`relSaving`). */
        val releasesSaving: Boolean = false,
        /** « Vérification… » runs and its status could not be read again: the cause. */
        val releasesLag: String? = null,
        /** « Liens partagés » (`SharedLinks.svelte`): the list, or why it is not here. */
        val links: Section<List<SharedLinkData>> = Section(),
        /** The link « Révoquer » is cutting (`busy`): its buttons wait. */
        val revoking: String? = null,
        /**
         * `/api/me`'s `user.admin`, read from the SESSION — no request.
         *
         * Why the menu needs it: on a phone the list is a ROUTE of its own, so
         * opening Réglages builds a fresh model that has neither `/access` nor
         * `/settings`; the two administrator categories were therefore never
         * drawn until *Sources* had been opened once (measured on the emulator
         * by MB17, whose pages a person could not reach at all). The session
         * already knows the answer, for free.
         */
        val sessionAdmin: Boolean = false,
    ) {
        val categories get() = filterCategories(categoriesFor(isAdmin = admin), query)

        val admin: Boolean get() = sessionAdmin || server != null || access.data?.admin == true

        /** The sources in the order the card draws them: main, fallbacks, off. */
        val orderedSources: List<SourceData>
            get() = sources.data?.sources.orEmpty()
                .sortedWith(compareBy<SourceData> { when (it.place) { "main" -> 0; "fallback" -> 1; else -> 2 } }.thenBy { it.rank ?: 0 })
    }

    var state by mutableStateOf(State())
        private set

    /** The rows a removal from "Je n'aime pas" has hidden, so the list agrees at once. */
    val hiddenDislikes = mutableStateListOf<String>()
    val hiddenArtists = mutableStateListOf<String>()

    private var job: Job? = null
    private var discoveryJob: Job? = null
    private var releasesPoll: Job? = null
    private var importsPoll: Job? = null
    private var linksJob: Job? = null

    /** The device's own settings, before any section asks for anything. */
    fun start() {
        if (role != null) {
            state = state.copy(sessionAdmin = role)
        } else if (!state.sessionAdmin) {
            val identity = runCatching { fr.neezer.mobile.feature.admin.AppAdmin.service()?.identity() }
                .getOrNull()
            state = state.copy(sessionAdmin = identity?.admin == true)
            // No session in memory: a launch made offline left it empty. One
            // `/api/me` (zero sockets offline) — and the categories are back as
            // soon as the link is, on this visit or the next.
            if (identity == null) {
                scope.launch {
                    val restored = runCatching {
                        fr.neezer.mobile.feature.admin.AppAdmin.service()?.restoreSession()
                    }.getOrNull() == true
                    // A restored session is any session, a member's included: only
                    // the identity it brings back says whether it is the administrator's.
                    val admin = restored && runCatching {
                        fr.neezer.mobile.feature.admin.AppAdmin.service()?.identity()
                    }.getOrNull()?.admin == true
                    if (admin) {
                        state = state.copy(sessionAdmin = true)
                        if (state.section == "discovery" && state.releases == null) loadReleases()
                        if (state.section == "server") loadServices()
                    }
                }
            }
        }
        if (state.settings == null) {
            state = state.copy(settings = runCatching { service.settings() }.getOrNull())
            state.settings?.let(NzAppearance::apply)
        }
    }

    /** A category is opened (from the list, a deep link, or the wide rail). */
    fun open(section: String?) {
        if (state.section == section) return
        job?.cancel()
        releasesPoll?.cancel()
        // The imports' progress is drawn by *Sources* alone: no read for a page
        // nobody looks at. Opening *Sources* again resumes it (`loadSources`).
        importsPoll?.cancel()
        state = state.copy(section = section, versions = service.versions(), importsLag = null, releasesLag = null)
        if (section == null) return
        when (section) {
            "appearance", "viz", "downloads" -> start()
            "sources" -> loadSources()
            "account" -> {
                loadServices()
                loadSharedLinks()
                state = state.copy(versions = service.versions())
            }
            LINKS_PAGE -> loadSharedLinks()
            // « Application Spotify du serveur »; the other cards are AdminSections'.
            "server" -> if (state.admin) loadServices()
            "discovery" -> {
                loadDislikes()
                state = state.copy(discoveryLevel = readDiscoveryLevel())
                loadReleases()
            }
            "help" -> {
                // A fresh look at the counters: the state survives a trip back to
                // the menu, so keeping the old text would show a stale report on
                // the second visit (`buildReport` reuses what it finds).
                state = state.copy(versions = service.versions(), report = null)
                // The report is built when the screen OPENS, off the frame: it is
                // a handful of the core's own counters (`NzCore::stats()`,
                // `memory()`, the player's rebuffers), not a request, but reading
                // them on the UI thread would still cost the first frame and a
                // person (and MQ2's journey) must be able to READ it — the share
                // button is not the only door. `buildReport` keeps the text for
                // the share sheet too.
                scope.launch { buildReport() }
            }
        }
    }

    fun setQuery(query: String) {
        state = state.copy(query = query)
    }

    // --- the sources' card -------------------------------------------------

    private fun loadSources() {
        job = scope.launch {
            // The SPA fires the administrator's two reads in the SAME tick as the
            // three cards' (`Settings.svelte:315`, gated on `$user.admin` from
            // `/me`): a session already known to be the administrator's does the
            // same, instead of waiting one round trip for `/access` to say so
            // (docs/parity/07 row 16, contract `settings/sources-open`).
            val early = state.sessionAdmin
            if (early) launch { admin() }
            launch {
                screenFlow(
                    cached = { withContext(io) { service.cachedSources() } },
                    fresh = { withContext(io) { service.sources() } },
                ).collect { screen -> state = state.copy(sources = screen.over(state.sources)) }
            }
            launch {
                screenFlow(
                    cached = { withContext(io) { service.cachedAccounts() } },
                    fresh = { withContext(io) { service.accounts() } },
                ).collect { screen ->
                    state = state.copy(accounts = screen.over(state.accounts))
                    if (screen is ScreenState.Ready && !screen.stale) follow(screen.data)
                    // An import started elsewhere (another device, the daily
                    // sync, before the screen closed) is watched too — only on
                    // the server's own answer, a copy saying « en cours » may be
                    // hours old.
                    if (screen is ScreenState.Ready && !screen.stale) pollImports()
                }
            }
            val access = launch {
                screenFlow(
                    cached = { withContext(io) { service.cachedAccess() } },
                    fresh = { withContext(io) { service.access() } },
                ).collect { screen -> state = state.copy(access = screen.section().withDrawnGroup()) }
            }
            // The administrator's cards are the SPA's two (`/settings` and the
            // provider's verdict), and they are asked ONLY once `/access` said
            // this person is an administrator: a member's 403 is not an error to
            // shout about, and it is not a request worth sending either.
            access.join()
            if (!early && state.access.data?.admin == true) admin()
        }
    }

    /**
     * The administrator's server card: the device's copy paints, then the
     * server's answer REPLACES it (`screenFlow`). It used to be
     * `cachedServerSettings() ?: serverSettings()` — once a copy existed the
     * server was never asked again, so a quota or an ARL changed on the web
     * stayed wrong here for good. A dead link keeps the copy, flagged
     * [State.serverStale]; with no copy, the cause ([State.serverFailure]).
     */
    private suspend fun admin() = coroutineScope {
        // `refreshDeezerStatus()` leaves with `loadSettings()`, not after it: the
        // SPA's two reads are independent (Settings.svelte:317-318).
        val tests = deezerTests
        val status = async { withContext(io) { runCatching { service.deezerStatus(false) } } }
        if (state.deezer == null) {
            // The answer is read FIRST, then the state is copied as it is NOW. Written
            // `state = state.copy(deezer = withContext(io) { … })`, `state` was read
            // BEFORE the call suspended and that old copy was written back, erasing
            // what landed meanwhile: « Mes comptes » stayed on « Chargement… ». Every
            // write of this model that awaits a call follows this rule.
            val answered = withContext(io) { runCatching { service.cachedDeezerStatus() }.getOrNull() }
            state = state.copy(deezer = answered)
        }
        var settings: ServerSettingsData? = null
        // The flow ends by itself on a settled answer (the fresh one, or the
        // copy kept after a failure). A failure with nothing kept names the
        // cause and stops HERE (`takeWhile`): a member's 403 must not sit on a
        // retry signal, and « Réessayer » on the page reopens it.
        screenFlow(
            cached = { withContext(io) { service.cachedServerSettings() } },
            fresh = { withContext(io) { service.serverSettings() } },
        ).onEach { screen ->
            when (screen) {
                is ScreenState.Loading -> Unit
                is ScreenState.Ready -> {
                    settings = screen.data
                    state = state.copy(server = screen.data, serverStale = screen.stale, serverFailure = null)
                }
                is ScreenState.Failed -> state = state.copy(serverFailure = screen.cause)
            }
        }.takeWhile { it !is ScreenState.Failed }.collect { }
        if (settings == null) {
            status.cancel()
            return@coroutineScope
        }
        if (tests == deezerTests) state = state.copy(deezerChecking = true)
        val answered = status.await()
        // Tested since (« Tester », another ARL): that verdict is the newer one.
        if (tests != deezerTests) return@coroutineScope
        state = state.copy(
            deezer = answered.getOrNull() ?: state.deezer,
            deezerChecking = false,
        )
    }

    /**
     * One arrow, the lead source, a switch or *classer par qualité*. The card
     * moves in the SAME frame as the tap (the optimistic preview), and the
     * server's own answer replaces it; a refusal puts the old order back with
     * its cause.
     */
    fun saveSourceOrder(order: List<String>) {
        if (orders == ordersDone) sourcesSaved = state.sources
        val mine = ++orders
        state = state.copy(sources = state.sources.previews(order))
        serverWrite(queued = true) {
            try {
                // A later tap carries the whole order too: only the last one is sent.
                if (mine != orders) return@serverWrite
                val answered = Section(service.saveSourcesOrder(order))
                sourcesSaved = answered
                if (mine == orders) state = state.copy(sources = answered)
            } catch (e: Exception) {
                if (mine == orders) state = state.copy(sources = sourcesSaved)
                throw e
            } finally {
                ordersDone = mine
            }
        }
    }

    /** The orders asked, those answered, and the sources as the server last gave them. */
    private var orders = 0
    private var ordersDone = 0
    private var sourcesSaved: Section<SourcesData> = Section()

    fun setSourceEnabled(id: String, on: Boolean) = serverWrite {
        val before = state.sources
        val data = before.data
        if (data != null) {
            state = state.copy(
                sources = Section(data.copy(sources = data.sources.map { if (it.id == id) it.copy(enabled = on) else it })),
            )
        }
        try {
            val answered = Section(service.setSourceEnabled(id, on))
            state = state.copy(sources = answered)
        } catch (e: Exception) {
            // A refused write puts what the server holds back (as `saveSourceOrder`).
            state = state.copy(sources = before)
            throw e
        }
    }

    /** `SourceOrder.svelte#byBestQuality`: the fallbacks, best quality first. */
    fun sortFallbacksByQuality() {
        val data = state.sources.data ?: return
        val main = data.sources.firstOrNull { it.place == "main" }
        val off = data.sources.filter { it.place == "off" }
        saveSourceOrder((listOfNotNull(main) + fallbacksByQuality(data) + off).map { it.id })
    }

    /**
     * `SourceOrder.svelte#lead`: [id] becomes the main source, and the old main
     * becomes the first fallback — it still has its catalogue.
     */
    fun leadSource(id: String) {
        val data = state.sources.data ?: return
        val main = data.sources.firstOrNull { it.place == "main" } ?: return
        if (main.id == id || state.busy) return
        val fallbacks = data.sources.filter { it.place == "fallback" }.sortedBy { it.rank ?: 0 }
        val off = data.sources.filter { it.place == "off" }
        saveSourceOrder(listOf(id, main.id) + fallbacks.map { it.id }.filter { it != id } + off.map { it.id })
    }

    // --- my accounts -------------------------------------------------------

    fun retry(section: String) {
        state = state.copy(section = null)
        open(section)
    }

    /**
     * `MyAccounts.svelte#importNow`: `POST …/import` with `{}` — the server's own
     * kinds, never the account's whole list (`emptyList()` = no `kinds` key) —
     * then `schedule(true)`: ONE read 1.5 s later WHATEVER the answer said, since
     * the import has just started (an import that ended at once, a refused
     * credential, is only seen by that read). docs/parity/07 row 22.
     */
    fun importNow(account: AccountData) = serverWrite {
        val answered = Section(service.importAccount(account.id, emptyList()))
        state = state.copy(accounts = answered)
        // `importNow`: its end is announced even when no read ever sees it run.
        watchedImports += account.id
        pollImports(force = true)
    }

    /**
     * While an import runs, its progress is read every 1.5 s — the SPA's own
     * cadence (`MyAccounts.svelte#schedule`) — and NOT AT ALL when nothing runs
     * (rule 2: a job that is running says so, a screen never polls for nothing).
     *
     * ONE loop (a second import, or the picker closing, joins the running one
     * instead of doubling the reads). A read that fails does not end it — it
     * used to (`return@launch`), and « Import en cours… » then froze until the
     * page was reopened: the cause is shown ([State.importsLag]) and the read
     * comes back after a bounded backoff (`pollJob`), until no account runs.
     */
    private fun pollImports(force: Boolean = false) {
        if (importsPoll?.isActive == true) return
        if (!force && !importsRunning(state.accounts.data)) return
        importsPoll = scope.launch {
            pollJob(
                cadenceMs = IMPORT_POLL_MS,
                read = { withContext(io) { service.accounts() } },
                onAnswer = { fresh ->
                    state = state.copy(accounts = Section(fresh), importsLag = null)
                    follow(fresh)
                    importsRunning(fresh)
                },
                onMiss = { e -> state = state.copy(importsLag = POLL_LAG_PREFIX + NzErrors.text(e)) },
            )
        }
    }

    /** Accounts seen importing (`MyAccounts.svelte#watching`): their end is announced, once. */
    private val watchedImports = mutableSetOf<String>()

    /**
     * `adopt` + `announce`: an account that was importing and no longer is says
     * what it did, and what it brought in shows everywhere (the hearts, the
     * playlists), not only at the next launch.
     */
    private fun follow(data: AccountsData) {
        for (account in data.accounts) {
            if (account.runningPhase != null) {
                watchedImports += account.id
                continue
            }
            if (!watchedImports.remove(account.id)) continue
            importEnded(account)?.let(toast)
            // Its own job: leaving *Sources* must not lose the hearts.
            if (account.lastAdded.isNotEmpty()) scope.launch { runCatching { withContext(io) { service.importLanded() } } }
        }
    }

    private fun importsRunning(data: AccountsData?): Boolean =
        data?.accounts?.any { it.runningPhase != null } == true

    /** `MyAccounts.svelte#chooseDefault`: instant, and the server's answer replaces it. */
    fun chooseDefault(id: String?) = serverWrite {
        val before = state.accounts
        val data = before.data
        if (data != null) {
            state = state.copy(
                accounts = Section(
                    data.copy(
                        default = id,
                        accounts = data.accounts.map { it.copy(isDefault = it.id == id) },
                    ),
                ),
            )
        }
        try {
            val answered = Section(service.setDefaultAccount(id))
            state = state.copy(accounts = answered)
        } catch (e: Exception) {
            state = state.copy(accounts = before)
            throw e
        }
    }

    fun toggleAccountAuto(account: AccountData, kind: String) = serverWrite {
        val next = kind !in account.autoOn
        val before = state.accounts
        val data = before.data
        if (data != null) {
            state = state.copy(
                accounts = Section(
                    data.copy(
                        accounts = data.accounts.map {
                            if (it.id != account.id) it else it.copy(
                                autoOn = if (next) it.autoOn + kind else it.autoOn - kind,
                            )
                        },
                    ),
                ),
            )
        }
        try {
            val answered = Section(service.setAccountAuto(account.id, listOf(kind), next))
            state = state.copy(accounts = answered)
        } catch (e: Exception) {
            state = state.copy(accounts = before)
            throw e
        }
    }

    /** « Choisir les artistes… »: the sheet over this account's listing. */
    fun openPicker(account: AccountData) {
        if (account.status in setOf("auth", "broken")) return
        state = state.copy(picker = AccountPickerModel(account, service, scope, io, toast, writes))
    }

    /**
     * The sheet closed: the accounts are read again (`MyAccounts.svelte`'s
     * `onclose → load()`), a tick may have started an import.
     */
    fun closePicker() {
        val picker = state.picker ?: return
        picker.close()
        state = state.copy(picker = null)
        scope.launch {
            val fresh = withContext(io) { runCatching { service.accounts() } }
            fresh.getOrNull()?.let {
                state = state.copy(accounts = Section(it))
                follow(it)
            }
            pollImports()
        }
    }

    fun unlinkAccount(account: AccountData) = serverWrite {
        val answered = Section(service.unlinkAccount(account.id))
        state = state.copy(accounts = answered)
    }

    /** `MyAccounts.svelte#link`: the ARL is verified by the server before it is stored. */
    fun linkDeezer(arl: String, mode: String? = null) = serverWrite {
        if (arl.isBlank()) {
            toast("Colle d'abord un ARL")
            return@serverWrite
        }
        val accounts = service.linkDeezer(arl.trim(), mode)
        state = state.copy(accounts = Section(accounts))
        // The link starts the first import: its progress is read like any other.
        pollImports()
        val deezer = accounts.accounts.firstOrNull { it.provider == "deezer" }
        toast(
            if (deezer?.isDefault == true) {
                "Compte Deezer relié : import de tes artistes et titres aimés"
            } else {
                "Compte Deezer relié. Tes favoris restent synchronisés avec ta plateforme par défaut"
            },
        )
    }

    /**
     * `MyAccounts.svelte#linkOther`: [secret] goes to the server and nowhere
     * else — the state never holds it. The form keeps it until [onLinked], so a
     * refusal said in a toast can be corrected.
     */
    fun linkSource(source: LinkableSourceData, secret: String, onLinked: () -> Unit = {}) = serverWrite {
        if (secret.isBlank()) return@serverWrite
        val accounts = service.linkSource(source.id, secret.trim())
        state = state.copy(accounts = Section(accounts))
        pollImports()
        onLinked()
        toast("Compte ${source.name} relié")
    }

    // --- who may use what --------------------------------------------------

    fun setGrants(provider: String, account: String, feature: String, subjects: List<String>) = serverWrite {
        val grants = service.setGrants(provider, account, feature, subjects)
        val before = state.access.data ?: return@serverWrite
        state = state.copy(
            access = Section(
                before.copy(
                    providers = before.providers.map { p ->
                        when {
                            p.id != provider -> p
                            // « Sans compte » has no account row: its grants sit on the provider.
                            account.isEmpty() -> p.copy(anonymousGrants = grants)
                            else -> p.copy(
                                accounts = p.accounts.map { a ->
                                    if (a.id != account) a else a.copy(grants = grants)
                                },
                            )
                        }
                    },
                ),
            ),
        )
    }

    /** `AccessSettings.svelte#addGroup`; [onCreated] opens the new group on its members. */
    fun createGroup(name: String, onCreated: (String) -> Unit = {}) = serverWrite {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return@serverWrite
        val id = service.createGroup(trimmed)
        val answered = Section(service.access())
        state = state.copy(access = answered)
        onCreated(id)
    }

    /**
     * `AccessSettings.svelte#toggleMember`: [person] in or out of the group. The
     * chip turns in the same frame (rule 4); the server's list replaces it, and a
     * refusal puts the old members back with its cause.
     */
    fun toggleGroupMember(groupId: String, person: uniffi.nz_ffi.PersonData) {
        val before = state.access.data ?: return
        val group = before.groups.firstOrNull { it.id == groupId } ?: return
        if (state.busy) return
        val next = if (group.members.any { it.id == person.id }) {
            group.members.filter { it.id != person.id }
        } else {
            group.members + person
        }
        fun withMembers(members: List<uniffi.nz_ffi.PersonData>) {
            val data = state.access.data ?: return
            state = state.copy(
                access = state.access.copy(data = data.copy(groups = data.groups.map { if (it.id == groupId) it.copy(members = members) else it })),
            )
        }
        withMembers(next)
        groupDrawn = groupId to next
        serverWrite {
            try {
                withMembers(service.setGroupMembers(groupId, next.map { it.id }))
            } catch (e: Exception) {
                withMembers(group.members)
                throw e
            } finally {
                groupDrawn = null
            }
        }
    }

    /** The group whose members are on their way: a read that lands meanwhile does not turn the chip back. */
    private var groupDrawn: Pair<String, List<uniffi.nz_ffi.PersonData>>? = null

    private fun Section<AccessData>.withDrawnGroup(): Section<AccessData> {
        val (id, members) = groupDrawn ?: return this
        return copy(data = data?.let { d -> d.copy(groups = d.groups.map { if (it.id == id) it.copy(members = members) else it }) })
    }

    fun deleteGroup(id: String) = serverWrite {
        service.deleteGroup(id)
        val answered = Section(service.access())
        state = state.copy(access = answered)
    }

    // --- the export services ------------------------------------------------

    private fun loadServices() {
        job = scope.launch {
            screenFlow(
                cached = { withContext(io) { service.cachedServices() } },
                fresh = { withContext(io) { service.services() } },
            ).collect { screen -> state = state.copy(services = screen.section()) }
        }
    }

    // --- Liens partagés ------------------------------------------------------

    /** Without a core there is no list to load: the card is not drawn. */
    val canListSharedLinks: Boolean get() = sharedLinks != null

    /** `SharedLinks.svelte#load`: one request, the list or its cause (rule 3). */
    fun loadSharedLinks() {
        val port = sharedLinks ?: return
        linksJob?.cancel()
        state = state.copy(links = state.links.copy(loading = true, failure = null))
        linksJob = scope.launch {
            state = try {
                state.copy(links = Section(data = withContext(io) { port.list() }))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                state.copy(links = Section(data = state.links.data, stale = state.links.data != null, failure = NzErrors.text(e)))
            }
        }
    }

    /**
     * « Révoquer », after its confirmation: the row goes once the SERVER has
     * cut the link — a public page that still answers must not look revoked.
     */
    fun revokeSharedLink(id: String) {
        val port = sharedLinks ?: return
        if (state.revoking != null) return
        state = state.copy(revoking = id)
        writes.launch {
            try {
                withContext(io) { port.revoke(id) }
                val left = state.links.data.orEmpty().filterNot { it.id == id }
                state = state.copy(links = state.links.copy(data = left))
                toast("Lien révoqué")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast("Révocation impossible : ${NzErrors.text(e)}")
            } finally {
                state = state.copy(revoking = null)
            }
        }
    }

    fun disconnectService(id: String, name: String) = serverWrite {
        val answered = Section(service.disconnectService(id))
        state = state.copy(services = answered)
        toast("$name délié")
    }

    fun saveSpotifyApp(clientId: String) = serverWrite {
        val answered = try {
            Section(service.setSpotifyApp(clientId.trim()))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            toast("Application Spotify non enregistrée : ${NzErrors.text(e)}")
            return@serverWrite
        }
        state = state.copy(services = answered)
        toast(if (clientId.isBlank()) "Spotify désactivé" else "Application Spotify enregistrée")
    }

    /** Answers the consent URL; the caller opens it in the platform's browser. */
    suspend fun spotifyAuthorize(): String? = withContext(io) {
        runCatching { service.spotifyAuthorize() }
            .onFailure { toast(NzErrors.text(it)) }
            .getOrNull()
    }

    /**
     * « Relier » on one service (`ServicesSettings.svelte#connect`): Spotify hands
     * back a consent URL the platform's browser opens (PKCE, never a password in
     * the app); a service with no door — YouTube Music's pasted headers — says so
     * instead of pretending.
     */
    fun linkService(id: String) {
        when (id) {
            "spotify" -> scope.launch {
                val url = spotifyAuthorize() ?: return@launch
                consentPending = id
                emitServiceLink(ServiceLink(url))
            }
            "youtube" -> toggleYoutube()
            else -> toast("Ce service n'a pas de connexion depuis l'application.")
        }
    }

    /** The URL a screen must open, handed over once (the UI owns the browser). */
    val pendingLink = mutableStateListOf<ServiceLink>()

    private fun emitServiceLink(link: ServiceLink) {
        pendingLink.clear()
        pendingLink.add(link)
    }

    /** « Relier » / « Fermer » on the YouTube row (`ServicesSettings.svelte#openYt`). */
    fun toggleYoutube() {
        state = state.copy(youtubeOpen = !state.youtubeOpen, youtubeError = null)
    }

    /**
     * « Relier YouTube Music » (`YoutubeConnect.svelte#submit`): the pasted
     * headers, checked by the server; both cards' lists come back (the server
     * also creates the « Mes comptes » entry). A refusal stays under the field
     * with the server's own reason; one submission at a time.
     */
    fun connectYoutube(headers: String) {
        if (state.youtubeBusy) return
        if (headers.isBlank()) {
            state = state.copy(youtubeError = "Colle les en-têtes de la requête.")
            return
        }
        state = state.copy(youtubeBusy = true, youtubeError = null)
        writes.launch {
            try {
                val linked = withContext(io) { service.connectYoutube(headers) }
                state = state.copy(
                    services = Section(linked.services),
                    accounts = Section(linked.accounts),
                    youtubeOpen = false,
                    youtubeBusy = false,
                )
                toast("YouTube Music relié")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                state = state.copy(
                    youtubeBusy = false,
                    youtubeError = NzErrors.text(e).ifBlank { "Impossible de relier ce compte." },
                )
            }
        }
    }

    /** The service whose consent page the browser holds, until the app is back. */
    private var consentPending: String? = null

    /**
     * Back from the browser (`services.js`'s `visibilitychange`): ONE read of the
     * services, and only when a consent page was opened from here — a resume
     * without one costs nothing. « Compte Spotify relié » once the server says so.
     */
    fun onResumed() {
        val id = consentPending ?: return
        consentPending = null
        scope.launch {
            val fresh = withContext(io) { runCatching { service.services() } }.getOrNull() ?: return@launch
            state = state.copy(services = Section(fresh))
            val linked = fresh.services.firstOrNull { it.id == id }
            if (linked?.linked == true) toast("Compte ${linked.name} relié")
        }
    }

    // --- the server's own settings (admin) ---------------------------------

    fun saveQuota(gb: Double) = serverWrite {
        if (gb < 0 || gb.isNaN()) {
            toast("Valeur de quota invalide")
            return@serverWrite
        }
        val saved = service.saveUploadQuota(gb)
        state = state.copy(server = saved)
        toast(if (gb == 0.0) "Quota d'upload désactivé (illimité)" else "Quota d'upload réglé à ${saved.uploadQuotaGb} Go")
    }

    fun saveDeezerArl(arl: String) = serverWrite {
        if (arl.isBlank()) {
            toast("Colle d'abord un ARL")
            return@serverWrite
        }
        val answered = service.saveDeezerArl(arl.trim())
        state = state.copy(server = answered)
        toast("ARL Deezer enregistré et vérifié")
        refreshDeezer(force = true)
    }

    /**
     * « Se connecter avec mon compte Deezer » (`Settings.svelte#arlNative`): the
     * ARL the login screen handed back becomes the SERVER's, verified first.
     */
    fun saveDeezerLogin(arl: String) = serverWrite {
        if (arl.isBlank()) return@serverWrite
        val answered = service.saveDeezerArl(arl.trim())
        state = state.copy(server = answered)
        toast("Compte Deezer connecté")
        refreshDeezer(force = true)
    }

    fun clearDeezerArl() = serverWrite {
        val answered = service.clearDeezerArl()
        state = state.copy(server = answered)
        toast("ARL personnalisé supprimé")
        refreshDeezer(force = true)
    }

    fun testDeezer() {
        if (state.deezerChecking) return
        scope.launch { refreshDeezer(force = true) }
    }

    /** The tests asked: a verdict yields to the ones asked after it. */
    private var deezerTests = 0

    private suspend fun refreshDeezer(force: Boolean) {
        val mine = ++deezerTests
        state = state.copy(deezerChecking = true)
        val status = withContext(io) { runCatching { service.deezerStatus(force) } }
        if (mine != deezerTests) return
        state = state.copy(
            deezer = status.getOrNull() ?: state.deezer,
            deezerChecking = false,
        )
        status.exceptionOrNull()?.let { toast(NzErrors.text(it)) }
    }

    // --- Découverte -------------------------------------------------------

    private fun loadDislikes() {
        job = scope.launch {
            hiddenDislikes.clear()
            hiddenArtists.clear()
            screenFlow(
                cached = { withContext(io) { service.cachedDislikes() } },
                fresh = { withContext(io) { service.dislikes() } },
            ).collect { screen -> state = state.copy(dislikes = screen.section()) }
        }
    }

    // --- Nouveautés, Sources de découverte (admin) --------------------------

    /**
     * `Settings.svelte#loadReleases`: the kept answer paints at once, then ONE
     * read. A member asks nothing (the routes are the administrator's).
     */
    private fun loadReleases() {
        val port = releasesAdmin ?: return
        if (!state.admin) return
        if (state.releases == null) {
            state = state.copy(releases = runCatching { port.cached() }.getOrNull())
        }
        scope.launch {
            runCatching { withContext(io) { port.read() } }
                .onSuccess { state = state.copy(releases = it) }
            // A failed read keeps the kept copy; with none the cards stay hidden,
            // as the web's `rel = null`.
        }
    }

    /**
     * `Settings.svelte#saveReleases`: one control, one key. The switch moves
     * at once (rule 4); the server's clamped answer then replaces it, and a
     * refusal puts the server's own values back with « Réglage refusé ».
     */
    fun saveReleases(change: ReleaseSettingsChange) {
        val port = releasesAdmin ?: return
        if (state.releasesSaving) return
        state = state.copy(releasesSaving = true, releases = state.releases?.let { applyReleases(it, change) })
        writes.launch {
            try {
                val answered = withContext(io) { port.save(change) }
                state = state.copy(releases = answered)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast("Réglage refusé")
                runCatching { withContext(io) { port.read() } }.onSuccess { state = state.copy(releases = it) }
            } finally {
                state = state.copy(releasesSaving = false)
            }
        }
    }

    /**
     * « Enregistrer » the Last.fm key: 32 hexadecimal characters, checked here
     * first as the web does (`saveLastfm`). Answers whether it was sent.
     */
    fun saveLastfmKey(typed: String): Boolean {
        val key = typed.trim()
        if (!LASTFM_KEY.matches(key)) {
            toast("Une clé API Last.fm compte 32 caractères hexadécimaux")
            return false
        }
        saveReleases(ReleaseSettingsChange(lastfmKey = key))
        return true
    }

    /**
     * « Vérifier maintenant »: the server's worker runs the pass (rule 2); the
     * button says « Vérification… » at once and the card reads the status every
     * [RELEASES_POLL_MS] until it ends, as `checkReleases` polls — only while
     * this page is open.
     */
    fun checkReleases() {
        val port = releasesAdmin ?: return
        val now = state.releases ?: return
        if (now.running) return
        state = state.copy(releases = now.copy(running = true))
        releasesPoll?.cancel()
        releasesPoll = scope.launch {
            val started = try {
                withContext(io) { port.check() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                state = state.copy(releases = state.releases?.copy(running = false))
                toast(NzErrors.text(e))
                return@launch
            }
            state = state.copy(releases = started, releasesLag = null)
            if (!started.running) return@launch
            // A failed read is not the end of the pass (it used to `break`, and
            // the button stayed on « Vérification… » for good): the cause shows,
            // the read comes back after a bounded backoff, and only the server
            // saying the pass ended stops the loop.
            pollJob(
                cadenceMs = RELEASES_POLL_MS,
                read = { withContext(io) { port.read() } },
                onAnswer = { fresh ->
                    state = state.copy(releases = fresh, releasesLag = null)
                    fresh.running
                },
                onMiss = { e -> state = state.copy(releasesLag = POLL_LAG_PREFIX + NzErrors.text(e)) },
            )
        }
    }

    /** The level lives in MB5's own store (Accueil's); read, never a request. */
    private fun readDiscoveryLevel(): Double =
        discovery?.let { runCatching { it.level() }.getOrNull() } ?: state.discoveryLevel

    /**
     * `lib/discovery.js#setDiscovery`: the value moves at once, and the write
     * waits for the hand to settle (one request per drag, never one per pixel).
     */
    fun setDiscoveryLevel(level: Double) {
        val clamped = level.coerceIn(0.0, 1.0)
        state = state.copy(discoveryLevel = clamped, discoveryPending = clamped)
        discoveryJob?.cancel()
        discoveryJob = writes.launch {
            kotlinx.coroutines.delay(SETTLE_MS)
            val pending = state.discoveryPending ?: return@launch
            val prefs = discovery
            val saved = withContext(io) {
                runCatching { prefs?.setLevel(pending) ?: error("Le lecteur n'a pas démarré.") }
            }
            saved.onSuccess { kept ->
                if (state.discoveryPending == pending) state = state.copy(discoveryLevel = kept)
                // Accueil's ladder and the player's Flow picker read it again.
                fr.neezer.mobile.bridge.NzLibrary.changed(fr.neezer.mobile.bridge.NzShelf.Discovery)
            }
            saved.onFailure { toast(NzErrors.text(it)) }
            if (state.discoveryPending == pending) state = state.copy(discoveryPending = null)
        }
    }

    /**
     * *Retirer*: the row leaves the list at once, and comes back if the server
     * refuses. A list is cleared tap after tap: the writes wait for each other,
     * and no tap is dropped because the one before it is still on its way.
     */
    fun undislike(row: uniffi.nz_ffi.TrackRow) {
        if (row.key in hiddenDislikes) return
        hiddenDislikes.add(row.key)
        writes.launch {
            removals.withLock {
                try {
                    withContext(io) { service.setDisliked(row.id, false) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    hiddenDislikes.remove(row.key)
                    toast(NzErrors.text(e))
                }
            }
        }
    }

    private val removals = Mutex()

    /** The same for an artist: back in the list when the server refuses. */
    fun restoreArtist(id: String) {
        hiddenArtists.add(id)
        serverWrite(queued = true) {
            val answer = try {
                service.restoreArtist(id)
            } catch (e: Exception) {
                hiddenArtists.remove(id)
                throw e
            }
            if (answer.state == uniffi.nz_ffi.HeartState.REFUSED) {
                hiddenArtists.remove(id)
                toast("L'artiste n'a pas pu être rétabli : ${answer.cause.orEmpty()}.")
            }
        }
    }

    // --- this device's settings --------------------------------------------

    /** `ui.theme` — the SPA's `setTheme`: instant, and the shell repaints. */
    fun setTheme(name: String) = localWrite("ui.theme", "\"$name\"")

    /** `ui.accent` — `null` means "back to the theme's own". */
    fun setAccent(hex: String?) = localWrite("ui.accent", hex?.let { "\"$it\"" } ?: "null")

    /** `viz.eco` — the eco switch: no animation anywhere. */
    fun setEco(on: Boolean) = localWrite("viz.eco", on.toString())

    /** `ui.motionOff` — the interface's transitions off, the glass and the visualiser kept. */
    fun setAnimations(on: Boolean) = localWrite("ui.motionOff", (!on).toString())

    fun setVizMode(mode: String) = localWrite("viz.mode", "\"$mode\"")

    fun setVizPalette(palette: String) = localWrite("viz.palette", "\"$palette\"")

    fun setVizIntensity(value: Double) = localWrite("viz.intensity", value.coerceIn(0.0, 1.0).toString())

    fun setVizFps(fps: Int) = localWrite("viz.fps", fps.toString())

    fun setVizBeat(on: Boolean) = localWrite("viz.beat", on.toString())

    fun setScopeOrientation(value: String) = localWrite("viz.scope.orientation", "\"$value\"")

    fun setScopeColour(value: String) = localWrite("viz.scope.colour", "\"$value\"")

    /**
     * La qualité vit dans le LECTEUR (`player.audio`) : c'est lui qui la lit au
     * prochain titre. Réglages et le badge du lecteur écrivent donc la même
     * chose, et `player.quality` (le vocabulaire du SPA) n'est plus qu'un miroir
     * lu par `LocalSettings`, jamais une seconde vérité.
     *
     * Le titre en cours continue : `set_audio` s'applique au chargement suivant,
     * et la carte le dit (sous-titre de `PlaybackSection`).
     */
    fun setPlaybackQuality(id: String) {
        val rung = QUALITY_RUNGS[id] ?: return
        val player = playback
        val audio = runCatching { player?.audio() }.getOrNull()
        if (player == null || audio == null) {
            toast("Le lecteur n'a pas démarré — la qualité sera réglable après le premier titre.")
            return
        }
        val written = runCatching { player.setAudio(audio.copy(quality = rung)) }
        if (written.isFailure) {
            toast(NzErrors.text(written.exceptionOrNull()!!))
            return
        }
        state = state.copy(settings = state.settings?.copy(quality = id))
        toast("Qualité : ${qualityLabel(id)} · au prochain titre")
    }

    fun setDownloadQuality(id: String) = localWrite("offline.quality", "\"$id\"")

    fun setOfflineOnly(on: Boolean) = localWrite("offline.onlyDownloaded", on.toString())

    fun setCacheLimit(bytes: Long) = localWrite("cache.limit", bytes.toString())

    fun setPrefetch(on: Boolean) = localWrite("cache.prefetch", on.toString())

    fun setPrefetchCount(count: Int) = localWrite("cache.prefetchCount", count.coerceIn(1, 10).toString())

    /**
     * One local write: the value applies in [SettingsData] BEFORE the store is
     * touched, so the switch and the whole app move in the same frame; a
     * refused key is the only thing that can fail, and it raises its cause.
     */
    private fun localWrite(key: String, value: String) {
        val before = state.settings ?: return
        val next = before.with(key, value)
        if (next == null) {
            toast("Réglage inconnu : $key")
            return
        }
        state = state.copy(settings = next)
        NzAppearance.apply(next)
        writes.launch {
            val written = withContext(io) { runCatching { service.set(key, value) } }
            if (written.isFailure) {
                state = state.copy(settings = before)
                NzAppearance.apply(before)
                toast(NzErrors.text(written.exceptionOrNull()!!))
            }
        }
    }

    // --- Assistance -------------------------------------------------------

    /**
     * The diagnostic text: built when « Assistance » opens, reused by the share
     * sheet (the SPA's card builds once and hands the same text over). A
     * `null` report (the core refused) is retried here rather than returned.
     */
    suspend fun buildReport(): String? {
        state.report?.let { return it }
        val report = withContext(io) { runCatching { service.diagnosticReport() } }
        report.exceptionOrNull()?.let { toast(NzErrors.text(it)) }
        val text = report.getOrNull()
        state = state.copy(report = text)
        return text
    }

    // --- the plumbing -----------------------------------------------------

    /**
     * One server write at a time: [block] sends it, and a failure is a toast with
     * its cause. A tap while one runs is ignored (its button says so), unless it
     * is [queued]: what is already painted is always sent.
     */
    private fun serverWrite(queued: Boolean = false, block: suspend () -> Unit) {
        if (state.busy && !queued) return
        serverWrites++
        state = state.copy(busy = true)
        writes.launch {
            try {
                serverLane.withLock { block() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast(NzErrors.text(e))
            } finally {
                if (--serverWrites == 0) state = state.copy(busy = false)
            }
        }
    }

    private val serverLane = Mutex()
    private var serverWrites = 0

    /** `screenFlow`'s answer, as one card's [Section]. */
    private fun <T> ScreenState<T>.section(): Section<T> = when (this) {
        is ScreenState.Loading -> Section(loading = true)
        is ScreenState.Ready -> Section(data = data, stale = stale)
        is ScreenState.Failed -> Section(failure = cause)
    }

    /**
     * The same for a card whose switches move before the server answers: the copy
     * a failed refresh hands back does not know the one still on its way.
     */
    private fun <T> ScreenState<T>.over(drawn: Section<T>): Section<T> =
        if (keptAfterFailure && drawn.data != null) drawn.copy(stale = true) else section()

    companion object {
        /** `lib/discovery.js#SETTLE_MS`: one request per drag, not per pixel. */
        const val SETTLE_MS = 450L

        /** `MyAccounts.svelte#schedule`: how often a running import is read. */
        const val IMPORT_POLL_MS = 1500L

        /** `Settings.svelte#checkReleases`'s `setInterval(…, 2000)`. */
        const val RELEASES_POLL_MS = 2000L

        /** What a running job's line says while its progress cannot be read. */
        const val POLL_LAG_PREFIX = "Progression non actualisée : "

        private val LASTFM_KEY = Regex("^[0-9a-fA-F]{32}$")
    }
}

/** What a releases change shows before the server answers (its clamp then wins). */
internal fun applyReleases(data: ReleaseSettingsData, change: ReleaseSettingsChange): ReleaseSettingsData =
    data.copy(
        on = change.on ?: data.on,
        every = change.every ?: data.every,
        window = change.window ?: data.window,
        close = change.close ?: data.close,
        listened = change.listened ?: data.listened,
        ext = change.ext ?: data.ext,
    )

/** A consent URL the platform's browser must open (Spotify's PKCE door). */
data class ServiceLink(val url: String)

/**
 * This device's settings with ONE key replaced, or `null` when [key] is not one
 * this crate stores (`SettingsCopy`'s table and the core's whitelist agree;
 * a mismatch must never silently drop a tap).
 */
fun SettingsData.with(key: String, json: String): SettingsData? {
    fun bool() = json.toBooleanStrictOrNull()
    fun number() = json.toDoubleOrNull()
    fun text() = json.trim('"')
    return when (key) {
        "ui.theme" -> if (text() in listOf("encre", "papier", "pochette")) copy(theme = text()) else null
        "ui.accent" -> if (json == "null") copy(accent = null) else copy(accent = text())
        "viz.eco" -> bool()?.let { copy(eco = it) }
        "ui.motionOff" -> bool()?.let { copy(motionOff = it) }
        "viz.mode" -> copy(vizMode = text())
        "viz.palette" -> copy(vizPalette = text())
        "viz.intensity" -> number()?.let { copy(vizIntensity = it) }
        "viz.fps" -> number()?.let { copy(vizFps = it.toUInt()) }
        "viz.beat" -> bool()?.let { copy(vizBeat = it) }
        "viz.scope.orientation" -> copy(vizScopeOrientation = text())
        "viz.scope.colour" -> copy(vizScopeColour = text())
        "player.quality" -> copy(quality = text())
        "offline.quality" -> copy(downloadQuality = text())
        "offline.onlyDownloaded" -> bool()?.let { copy(offlineOnly = it) }
        "cache.limit" -> json.toLongOrNull()?.let { copy(cacheLimit = it.toULong()) }
        "cache.prefetch" -> bool()?.let { copy(prefetch = it) }
        "cache.prefetchCount" -> number()?.let { copy(prefetchCount = it.toUInt()) }
        else -> null
    }
}

/**
 * `SourceOrder.svelte#better`: best quality first — Deezer's class, then the
 * bit rate; equal notes keep their order (`sortedWith` is stable).
 */
fun fallbacksByQuality(data: SourcesData): List<SourceData> = data.sources
    .filter { it.place == "fallback" }
    .sortedBy { it.rank ?: 0 }
    .sortedWith(compareByDescending<SourceData> { it.qualityClass }.thenByDescending { it.qualityKbps })

/** True when the fallbacks already stand best first: « Classer » has nothing to do. */
fun fallbacksInQualityOrder(data: SourcesData): Boolean =
    fallbacksByQuality(data).map { it.id } == data.sources.filter { it.place == "fallback" }.sortedBy { it.rank ?: 0 }.map { it.id }

/** The sources as they will be once [order] is saved — the optimistic card. */
fun SettingsModel.Section<SourcesData>.previews(order: List<String>): SettingsModel.Section<SourcesData> {
    val data = data ?: return this
    val ranked = order.withIndex().associate { (index, id) -> id to index }
    val sources = data.sources.map { source ->
        // A reorder never switches a source on or off: the `off` ones ride at the
        // tail of the order and stay « Coupée » (the web's `arranged`).
        if (source.place == "off") return@map source
        val index = ranked[source.id] ?: return@map source.copy(place = "off", rank = null)
        if (index == 0) source.copy(place = "main", rank = 0L) else source.copy(place = "fallback", rank = index.toLong())
    }.sortedBy { ranked[it.id] ?: Int.MAX_VALUE }
    return copy(data = data.copy(main = order.firstOrNull(), sources = sources))
}
