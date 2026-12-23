package fr.neezer.mobile.feature.settings

import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.Color
import kotlinx.coroutines.launch
import fr.neezer.mobile.bridge.NzBridge
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzThemeKind
import uniffi.nz_ffi.ArtistDislikeOutcome
import uniffi.nz_ffi.DislikesData
import uniffi.nz_ffi.AccessData
import uniffi.nz_ffi.ReleaseSettingsChange
import uniffi.nz_ffi.ReleaseSettingsData
import uniffi.nz_ffi.SharedLinkData
import uniffi.nz_ffi.AccountsData
import uniffi.nz_ffi.AudioSettings
import uniffi.nz_ffi.DeezerStatusData
import uniffi.nz_ffi.GrantData
import uniffi.nz_ffi.PersonData
import uniffi.nz_ffi.PlayerApi
import uniffi.nz_ffi.ServerSettingsData
import uniffi.nz_ffi.ServicesData
import uniffi.nz_ffi.SettingsApi
import uniffi.nz_ffi.SettingsData
import uniffi.nz_ffi.SourcesData
import uniffi.nz_ffi.Versions

/**
 * What Réglages asks of the core (lot MB16).
 *
 * An interface, not the generated `SettingsApi`, so the screen's logic is plain
 * Kotlin that `SettingsModelTest` runs on the JVM with a fake — no JNA, no
 * `.so`, no device. [NzSettingsService] is the one implementation, a one-to-one
 * delegation to `nz-ffi/src/settings.rs`.
 */
interface SettingsService {
    /** This device's settings — disk only, no request (the shell reads it at launch). */
    fun settings(): SettingsData

    /** Writes one local key (its value as JSON text, validated by the core). */
    suspend fun set(key: String, value: String)

    /** The two versions Aide shows. */
    fun versions(): Versions

    /** What *Assistance* shares. */
    fun diagnosticReport(): String

    // -- sources ------------------------------------------------------------
    fun cachedSources(): SourcesData?
    suspend fun sources(): SourcesData
    suspend fun saveSourcesOrder(order: List<String>): SourcesData
    suspend fun setSourceEnabled(id: String, on: Boolean): SourcesData

    // -- my accounts --------------------------------------------------------
    fun cachedAccounts(): AccountsData?
    suspend fun accounts(): AccountsData
    suspend fun linkDeezer(arl: String, mode: String?): AccountsData

    /** One's own account at any other source: [secret] is passed on, never kept. */
    suspend fun linkSource(id: String, secret: String): AccountsData
    suspend fun unlinkAccount(id: String): AccountsData
    suspend fun setAccountAuto(id: String, kinds: List<String>, on: Boolean): AccountsData
    suspend fun setDefaultAccount(id: String?): AccountsData
    suspend fun importAccount(id: String, kinds: List<String>): AccountsData

    /** An import ended with something new: the hearts, the playlists and Biblio's shelves follow. */
    suspend fun importLanded()

    /** « Choisir ce qui est importé »: one kind of an account's listing. */
    suspend fun accountItems(id: String, kind: String, fresh: Boolean): uniffi.nz_ffi.AccountItemsData

    /** Tick or untick items in one request; `true` when an import started now. */
    suspend fun setAccountItems(id: String, kind: String, refs: List<String>, on: Boolean): Boolean

    // -- who may use what ---------------------------------------------------
    fun cachedAccess(): AccessData?
    suspend fun access(): AccessData
    suspend fun setGrants(provider: String, account: String, feature: String, subjects: List<String>): List<GrantData>
    suspend fun createGroup(name: String): String
    suspend fun setGroupMembers(id: String, members: List<String>): List<PersonData>
    suspend fun deleteGroup(id: String)

    // -- export services ----------------------------------------------------
    fun cachedServices(): ServicesData?
    suspend fun services(): ServicesData
    suspend fun disconnectService(id: String): ServicesData
    suspend fun setSpotifyApp(clientId: String): ServicesData
    suspend fun spotifyAuthorize(): String
    suspend fun connectYoutube(headers: String): uniffi.nz_ffi.YoutubeLinked

    // -- the server's own settings (admin only) -----------------------------
    fun cachedServerSettings(): ServerSettingsData?
    suspend fun serverSettings(): ServerSettingsData
    suspend fun saveUploadQuota(gb: Double): ServerSettingsData
    suspend fun saveDeezerArl(arl: String): ServerSettingsData
    suspend fun clearDeezerArl(): ServerSettingsData
    fun cachedDeezerStatus(): DeezerStatusData?
    suspend fun deezerStatus(force: Boolean): DeezerStatusData

    // -- "Je n'aime pas" ----------------------------------------------------
    fun cachedDislikes(): DislikesData?
    suspend fun dislikes(): DislikesData
    suspend fun setDisliked(rowId: String, on: Boolean)

    /** « Retirer » on a disliked artist: one request, never throws. */
    suspend fun restoreArtist(id: String): ArtistDislikeOutcome
}

/** The one real implementation: this lot's `nz-ffi` methods. */
class NzSettingsService(private val api: SettingsApi) : SettingsService {
    override fun settings(): SettingsData = api.settings()

    override suspend fun set(key: String, value: String) = api.set(key, value)

    override fun versions(): Versions = api.versions()

    override fun diagnosticReport(): String = api.diagnosticReport()

    override fun cachedSources(): SourcesData? = api.cachedSources()

    override suspend fun sources(): SourcesData = api.sources()

    override suspend fun saveSourcesOrder(order: List<String>): SourcesData = api.saveSourcesOrder(order)

    override suspend fun setSourceEnabled(id: String, on: Boolean): SourcesData = api.setSourceEnabled(id, on)

    override fun cachedAccounts(): AccountsData? = api.cachedAccounts()

    override suspend fun accounts(): AccountsData = api.accounts()

    override suspend fun linkDeezer(arl: String, mode: String?): AccountsData = api.linkDeezer(arl, mode)

    override suspend fun linkSource(id: String, secret: String): AccountsData = api.linkSource(id, secret)

    override suspend fun unlinkAccount(id: String): AccountsData = api.unlinkAccount(id)

    override suspend fun setAccountAuto(id: String, kinds: List<String>, on: Boolean): AccountsData =
        api.setAccountAuto(id, kinds, on)

    override suspend fun setDefaultAccount(id: String?): AccountsData = api.setDefaultAccount(id)

    override suspend fun importAccount(id: String, kinds: List<String>): AccountsData =
        api.importAccount(id, kinds)

    override suspend fun importLanded() {
        api.importLanded()
        fr.neezer.mobile.bridge.NzLikes.reread()
        fr.neezer.mobile.bridge.NzLibrary.changed(
            fr.neezer.mobile.bridge.NzShelf.Favorites,
            fr.neezer.mobile.bridge.NzShelf.Playlists,
            fr.neezer.mobile.bridge.NzShelf.Albums,
            fr.neezer.mobile.bridge.NzShelf.Artists,
        )
    }

    override suspend fun accountItems(id: String, kind: String, fresh: Boolean): uniffi.nz_ffi.AccountItemsData =
        api.accountItems(id, kind, fresh)

    override suspend fun setAccountItems(id: String, kind: String, refs: List<String>, on: Boolean): Boolean =
        api.setAccountItems(id, kind, refs, on)

    override fun cachedAccess(): AccessData? = api.cachedAccess()

    override suspend fun access(): AccessData = api.access()

    override suspend fun setGrants(
        provider: String,
        account: String,
        feature: String,
        subjects: List<String>,
    ): List<GrantData> = api.setGrants(provider, account, feature, subjects)

    override suspend fun createGroup(name: String): String = api.createGroup(name)

    override suspend fun setGroupMembers(id: String, members: List<String>): List<PersonData> =
        api.setGroupMembers(id, members)

    override suspend fun deleteGroup(id: String) = api.deleteGroup(id)

    override fun cachedServices(): ServicesData? = api.cachedServices()

    override suspend fun services(): ServicesData = api.services()

    override suspend fun disconnectService(id: String): ServicesData = api.disconnectService(id)

    override suspend fun setSpotifyApp(clientId: String): ServicesData = api.setSpotifyApp(clientId)

    override suspend fun spotifyAuthorize(): String = api.spotifyAuthorize()

    override suspend fun connectYoutube(headers: String): uniffi.nz_ffi.YoutubeLinked = api.connectYoutube(headers)

    override fun cachedServerSettings(): ServerSettingsData? = api.cachedServerSettings()

    override suspend fun serverSettings(): ServerSettingsData = api.serverSettings()

    override suspend fun saveUploadQuota(gb: Double): ServerSettingsData = api.saveUploadQuota(gb)

    override suspend fun saveDeezerArl(arl: String): ServerSettingsData = api.saveDeezerArl(arl)

    override suspend fun clearDeezerArl(): ServerSettingsData = api.clearDeezerArl()

    override fun cachedDeezerStatus(): DeezerStatusData? = api.cachedDeezerStatus()

    override suspend fun deezerStatus(force: Boolean): DeezerStatusData = api.deezerStatus(force)

    override fun cachedDislikes(): DislikesData? = api.cachedDislikes()

    override suspend fun dislikes(): DislikesData = api.dislikes()

    override suspend fun setDisliked(rowId: String, on: Boolean) =
        fr.neezer.mobile.bridge.NzLibrary.after(fr.neezer.mobile.bridge.NzShelf.Dislikes) { api.setDisliked(rowId, on) }

    override suspend fun restoreArtist(id: String): ArtistDislikeOutcome =
        fr.neezer.mobile.bridge.NzLibrary.after(fr.neezer.mobile.bridge.NzShelf.Dislikes) { api.restoreArtist(id) }
}

/**
 * The app's settings service, or `null` when the native core could not be built
 * (Aide says so instead of the app crashing).
 */
object AppSettings {
    fun api(): SettingsApi? = runCatching { NzBridge.core?.settings() }.getOrNull()

    fun service(): SettingsService? = api()?.let { NzSettingsService(it) }

    /**
     * The player, for a setting that lives in the ENGINE — the quality.
     *
     * `player.quality` used to be written here and read by nobody: the player
     * reads `player.audio` (`nz-core/src/player/quality.rs:195`,
     * `persist.rs:144`), so the card's choice never reached the sound. One truth,
     * one writer: this port is that writer, and it is the SAME call the player's
     * own badge makes (`NowPlayingModel.kt:238`).
     *
     * `null` when the core or its player did not start: the screen then says so
     * instead of pretending it saved.
     */
    fun playback(): PlaybackAudio? = runCatching {
        NzBridge.core?.player()?.let(::NzPlaybackAudio)
    }.getOrNull()

    /** The discovery level's one owner (Accueil's Flow reads the same store). */
    fun discovery(): DiscoveryPrefs? = runCatching {
        NzBridge.core?.screens()?.let(::NzDiscoveryPrefs)
    }.getOrNull()

    /** « Liens partagés »: this account's public track links. */
    fun sharedLinks(): SharedLinks? = runCatching {
        NzBridge.core?.screens()?.let(::NzSharedLinks)
    }.getOrNull()

    /** The administrator's releases check (« Nouveautés », « Sources de découverte »). */
    fun releases(): ReleasesAdmin? = runCatching {
        NzBridge.core?.screens()?.let(::NzReleasesAdmin)
    }.getOrNull()
}

/**
 * `/api/releases/settings` (`neezer/releases.py`): how often the server looks for
 * new releases, whom it watches, and the open services that find close artists.
 * Admin routes: a member never opens them (the card is drawn for `admin` only).
 */
interface ReleasesAdmin {
    /** The last answer, from the device: the card paints with no request. */
    fun cached(): ReleaseSettingsData?

    /** `GET /api/releases/settings`. */
    suspend fun read(): ReleaseSettingsData

    /** `PUT` of the fields set, then the server's own clamped answer. */
    suspend fun save(change: ReleaseSettingsChange): ReleaseSettingsData

    /** `POST /api/releases/check`: the server's worker runs it, this answers at once. */
    suspend fun check(): ReleaseSettingsData
}

/**
 * `/api/track-shares` (`SharedLinks.svelte`): every live public link this
 * account holds, and « Révoquer ». A link is a capability — one track, no
 * account — so cutting it is the owner's own action, from here.
 */
interface SharedLinks {
    /** `GET /api/track-shares`, newest first. */
    suspend fun list(): List<SharedLinkData>

    /** `DELETE /api/track-shares/<id>`. */
    suspend fun revoke(id: String)
}

class NzSharedLinks(private val screens: uniffi.nz_ffi.Screens) : SharedLinks {
    override suspend fun list(): List<SharedLinkData> = screens.sharedLinks()

    override suspend fun revoke(id: String) = screens.revokeSharedLink(id)
}

class NzReleasesAdmin(private val screens: uniffi.nz_ffi.Screens) : ReleasesAdmin {
    override fun cached(): ReleaseSettingsData? = screens.cachedReleaseSettings()

    override suspend fun read(): ReleaseSettingsData = screens.releaseSettings()

    override suspend fun save(change: ReleaseSettingsChange): ReleaseSettingsData =
        screens.saveReleaseSettings(change)

    override suspend fun check(): ReleaseSettingsData = screens.checkReleases()
}

/**
 * Le niveau de découverte : the SAME store and the SAME `PUT /api/discover/prefs`
 * as Accueil's slider (`nz-ffi/src/home.rs`). Réglages used to write a local
 * key `discover.level` that the core refuses (it is not a device setting), and
 * read back its own default, so the slider never saved and always showed 0.35.
 */
interface DiscoveryPrefs {
    /** What the device holds now (no request). */
    fun level(): Double

    /** The device first, then ONE request; answers the level the server kept. */
    suspend fun setLevel(level: Double): Double
}

class NzDiscoveryPrefs(private val screens: uniffi.nz_ffi.Screens) : DiscoveryPrefs {
    override fun level(): Double = screens.discoveryLevel()

    override suspend fun setLevel(level: Double): Double = screens.setDiscoveryLevel(level)
}

/**
 * Le lecteur, pour un réglage qui vit dans le moteur (la qualité).
 *
 * An interface, not the generated `PlayerApi`, for the same reason as
 * [SettingsService]: the rule runs on the JVM in `SettingsModelTest` with a fake,
 * no JNA, no `.so`, no device.
 */
interface PlaybackAudio {
    fun audio(): AudioSettings
    fun setAudio(settings: AudioSettings)
}

/** The one real implementation: the player the core already owns (one per process). */
class NzPlaybackAudio(private val player: PlayerApi) : PlaybackAudio {
    override fun audio(): AudioSettings = player.audio()
    override fun setAudio(settings: AudioSettings) = player.setAudio(settings)
}

/**
 * What the shell paints BEFORE the first frame, and whenever Réglages changes it.
 *
 * This is the one seam between Réglages and `:app`'s `NzTheme` (the note's MB16
 * section says so, and `MainActivity` reads it): the theme, the person's accent,
 * Pochette's sleeve colour and the eco switch. It is a Compose state, so a
 * change in Réglages repaints every screen at once — no restart, no reload, the
 * SPA's `data-theme` attribute rule ported to one object.
 *
 * **Why it is loaded synchronously, once, at launch**: a person who chose Papier
 * must not see Encre for a frame. The read is ONE round of `SELECT`s on the
 * already-open WAL store (`SettingsApi::settings`: 197.6 µs for its 17 keys,
 * measured in `nz-core`, MB16's number), executed in `MainActivity.onCreate`
 * before `setContent` — never during a frame, and never on a network call.
 */
object NzAppearance {
    /** One resolved appearance: the four values `NzTheme` takes. */
    data class Appearance(
        val theme: NzThemeKind = NzThemeKind.Encre,
        val accent: Color? = null,
        val coverAccent: Color? = null,
        val motion: NzMotionLevel? = null,
        /** Eco's look (opaque surfaces, no sleeve backdrop): `viz.eco` alone. */
        val eco: Boolean = false,
        /** The person's accent as they typed it (`#RRGGBB`), `null` for the theme's. */
        val accentHex: String? = null,
    ) {
        /** The accent Pochette paints: the sleeve, or the designed fallback. */
        val sleeve: Color get() = coverAccent ?: P0CHETTE_FALLBACK
    }

    /** `lib/theme.js#ACCENT_FALLBACK`, the colour a sleeve-less title paints. */
    val P0CHETTE_FALLBACK: Color = Color(0xFFFF6B4A)

    private val state = mutableStateOf(Appearance())

    /** What `NzTheme` reads. */
    val current: State<Appearance> get() = state

    /**
     * Reads the device's settings ONCE. Called by `MainActivity.onCreate` before
     * the first frame; `null` (no core) keeps the defaults, which is Encre.
     */
    fun load(service: SettingsService?) {
        if (service == null) return
        store = service
        state.value = runCatching { of(service.settings()) }.getOrElse { Appearance() }
    }

    /** Where the sleeve colour is kept (`ui.coverAc`), set by [load]. */
    @Volatile
    private var store: SettingsService? = null

    /** The one writer of `ui.coverAc`, off the main thread; a newer colour cancels an older write. */
    private val writes = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO,
    )
    private var pendingWrite: kotlinx.coroutines.Job? = null

    /**
     * Applies what Réglages just saved. Called from the model after every write,
     * so the switch lands in the same frame as the tap.
     */
    fun apply(settings: SettingsData) {
        // The sleeve colour is the WATCHER's, not Réglages': a settings snapshot
        // read before the last title changed would put an older sleeve back.
        val live = state.value.coverAccent
        state.value = of(settings).let { fresh -> if (live != null) fresh.copy(coverAccent = live) else fresh }
    }

    /**
     * Sets the sleeve colour Pochette paints — `CoverAccentWatcher` calls this
     * on every title (`lib/theme.js#setAccent`). Like the web's
     * `localStorage.setItem(ACCENT_KEY, …)`, the colour is KEPT (`ui.coverAc`),
     * so the next launch's first frame already wears the last sleeve instead of
     * the orange fallback. Same colour twice: nothing happens.
     */
    fun applyCoverAccent(hex: String?) {
        val colour = hex?.let(::colourOf)
        if (colour == state.value.coverAccent) return
        state.value = state.value.copy(coverAccent = colour)
        val service = store ?: return
        val json = if (hex == null) "null" else "\"$hex\""
        pendingWrite?.cancel()
        pendingWrite = writes.launch {
            runCatching { service.set("ui.coverAc", json) }
        }
    }

    private fun of(settings: SettingsData): Appearance = Appearance(
        theme = themeKindOf(settings.theme),
        accent = settings.accent?.let(::colourOf),
        coverAccent = settings.coverAccent?.let(::colourOf),
        // `viz.eco` is the SPA's eco switch, and it means NO animation anywhere
        // (`lib/motion.js`, transitions.md): `NzMotionLevel.Off` is that value.
        // `ui.motionOff` stops the same transitions and keeps eco's look off.
        motion = if (settings.eco || settings.motionOff) NzMotionLevel.Off else null,
        eco = settings.eco,
        accentHex = settings.accent,
    )
}

/** `ui.theme`'s three names, as the design system's enum. */
fun themeKindOf(name: String?): NzThemeKind = when (name) {
    "papier" -> NzThemeKind.Papier
    "pochette" -> NzThemeKind.Pochette
    else -> NzThemeKind.Encre
}

/** `#RRGGBB` (the only shape the store accepts) as a Compose colour. */
fun colourOf(hex: String): Color? {
    val digits = hex.trim().removePrefix("#")
    if (digits.length != 6) return null
    val value = digits.toLongOrNull(16) ?: return null
    return Color(0xFF000000 or value)
}

