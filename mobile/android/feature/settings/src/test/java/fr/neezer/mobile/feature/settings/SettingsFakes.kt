package fr.neezer.mobile.feature.settings

import kotlinx.coroutines.CompletableDeferred
import uniffi.nz_ffi.ArtistDislikeOutcome
import uniffi.nz_ffi.HeartState
import uniffi.nz_ffi.AccessData
import uniffi.nz_ffi.AccessAccountData
import uniffi.nz_ffi.AccessData as Access
import uniffi.nz_ffi.AccountData
import uniffi.nz_ffi.AccountsData
import uniffi.nz_ffi.LinkableSourceData
import uniffi.nz_ffi.AudioSettings
import uniffi.nz_ffi.DeezerCard
import uniffi.nz_ffi.DeezerStatusData
import uniffi.nz_ffi.FeatureData
import uniffi.nz_ffi.GrantData
import uniffi.nz_ffi.GroupData
import uniffi.nz_ffi.Normalization
import uniffi.nz_ffi.PersonData
import uniffi.nz_ffi.ProviderData
import uniffi.nz_ffi.Quality
import uniffi.nz_ffi.ServerSettingsData
import uniffi.nz_ffi.ServiceData
import uniffi.nz_ffi.ServicesData
import uniffi.nz_ffi.SettingsData
import uniffi.nz_ffi.SourceData
import uniffi.nz_ffi.SourcesData
import uniffi.nz_ffi.Versions

/**
 * The screen's fixtures: the SPA's own shapes, one of each, so a test and a
 * screenshot draw what a real server sends (`sourceapi.py#sources_payload`,
 * `myaccounts.py`, `accessapi.py`, `services.py`).
 */
object SettingsFixtures {
    fun settings(
        theme: String = "encre",
        accent: String? = null,
        eco: Boolean = false,
        vizMode: String = "bars",
        downloadQuality: String = "OPUS_320",
        quality: String = "FLAC",
        prefetch: Boolean = true,
        prefetchCount: Int = 1,
        cacheLimit: Long = 1024L * 1024 * 1024,
        offlineOnly: Boolean = true,
        vizIntensity: Double = 0.7,
        vizFps: Int = 60,
        motionOff: Boolean = false,
    ) = SettingsData(
        theme = theme,
        accent = accent,
        coverAccent = null,
        eco = eco,
        motionOff = motionOff,
        vizMode = vizMode,
        vizPalette = "cover",
        vizIntensity = vizIntensity,
        vizFps = vizFps.toUInt(),
        vizBeat = true,
        vizScopeOrientation = "horizontal",
        vizScopeColour = "duo",
        quality = quality,
        downloadQuality = downloadQuality,
        offlineOnly = offlineOnly,
        cacheLimit = cacheLimit.toULong(),
        prefetch = prefetch,
        prefetchCount = prefetchCount.toUInt(),
    )

    fun source(
        id: String,
        name: String,
        place: String,
        rank: Long? = null,
        enabled: Boolean = true,
        configured: Boolean = true,
        canLead: Boolean = false,
        quality: String = "",
        qualityClass: Int = 0,
        kbps: Int = 0,
        lossless: Boolean = false,
        resting: Int = 0,
        restingWhy: String = "",
        setup: String = "",
    ) = SourceData(
        id = id,
        name = name,
        place = place,
        rank = rank,
        enabled = enabled,
        configured = configured,
        canLead = canLead,
        switchable = true,
        qualityLabel = quality,
        qualityClass = qualityClass.toUInt(),
        qualityKbps = kbps.toUInt(),
        lossless = lossless,
        restingS = resting.toUInt(),
        restingWhy = restingWhy,
        setup = setup,
    )

    fun sources(admin: Boolean = true) = SourcesData(
        admin = admin,
        main = "deezer",
        sources = listOf(
            source("deezer", "Deezer", "main", quality = "FLAC", qualityClass = 40, kbps = 1411, lossless = true, canLead = true),
            source("youtube", "YouTube", "fallback", rank = 1, quality = "Opus 160", qualityClass = 10, kbps = 160, resting = 120, restingWhy = "n'a pas répondu"),
            source("qobuz", "Qobuz", "off", enabled = false, configured = false, canLead = true, setup = "Ajoutez vos identifiants Qobuz."),
        ),
    )

    fun account(
        id: String = "acc-1",
        provider: String = "deezer",
        name: String = "Deezer",
        isDefault: Boolean = true,
        status: String = "ok",
        runningPhase: String? = null,
        // The server writes a NAIVE local time (`db.now().isoformat()`), never a `Z`.
        lastAt: String? = "2026-11-17T10:00:00",
    ) = AccountData(
        id = id,
        provider = provider,
        name = name,
        label = "nadia",
        server = false,
        status = status,
        isDefault = isDefault,
        kinds = listOf("artists", "tracks"),
        autoOn = listOf("tracks"),
        runningPhase = runningPhase,
        runningKind = if (runningPhase == "import") "tracks" else null,
        runningDone = if (runningPhase == "import") 40u else 0u,
        runningTotal = if (runningPhase == "import") 120u else 0u,
        lastAt = lastAt,
        lastReason = null,
        lastError = null,
        lastAdded = emptyList(),
        lastKept = emptyList(),
        lossless = true,
        error = null,
        pickable = listOf("artists", "albums"),
    )

    fun item(ref: String, title: String, on: Boolean = true, inLibrary: Boolean = false, detail: String? = null, disliked: Boolean = false) =
        uniffi.nz_ffi.AccountItemData(reference = ref, title = title, detail = detail, cover = null, on = on, inLibrary = inLibrary, disliked = disliked)

    val shelf = LinkableSourceData(id = "shelf", name = "Ma discothèque", label = "Jeton", help = "")

    fun accounts(
        accounts: List<AccountData> = listOf(account()),
        linkable: List<LinkableSourceData> = emptyList(),
    ) = AccountsData(
        accounts = accounts,
        canLink = listOf("youtube"),
        linkable = linkable,
        default = accounts.firstOrNull { it.isDefault }?.id,
    )

    fun access(admin: Boolean = true) = AccessData(
        admin = admin,
        users = listOf(PersonData("u2", "Léo")),
        groups = listOf(GroupData("g1", "Maison", listOf(PersonData("u2", "Léo")))),
        providers = listOf(
            ProviderData(
                id = "deezer",
                name = "Deezer",
                role = "main",
                accounts = listOf(
                    AccessAccountData(
                        id = "acc-1",
                        mode = "server",
                        label = "serveur",
                        server = true,
                        owner = null,
                        mine = true,
                        editable = true,
                        // `access.grants_of`: the whole account to everyone, « Recherche » to the
                        // group, « Écoute » to the holder only (a `none` row).
                        grants = listOf(
                            GrantData("*", listOf("all")),
                            GrantData("search", listOf("g:g1")),
                            GrantData("stream", emptyList()),
                        ),
                    ),
                ),
                allowed = listOf("search", "stream"),
                anonymousGrants = emptyList(),
                anonymousEditable = false,
                features = listOf(FeatureData("search", "Recherche", "none", "shared"), FeatureData("stream", "Écoute", "account", "shared")),
            ),
        ),
    )

    fun services() = ServicesData(
        services = listOf(
            ServiceData("deezer", "Deezer", linked = false, ready = true, account = null, file = false, clientId = null),
            ServiceData("spotify", "Spotify", linked = false, ready = false, account = null, file = false, clientId = ""),
            ServiceData("youtube", "YouTube Music", linked = true, ready = true, account = "nadia", file = false, clientId = null),
        ),
        formats = listOf("M3U", "CSV (ISRC)"),
    )

    fun serverSettings(quota: Double = 12.5) = ServerSettingsData(
        uploadQuotaGb = quota,
        deezer = DeezerCard(
            arlSet = true,
            arlSource = "database",
            arlHint = "…a1b2",
            enabled = true,
            archiveDirSet = true,
        ),
    )

    fun deezerStatus(ok: Boolean = true) = DeezerStatusData(
        ok = ok,
        reason = if (ok) null else "arl",
        message = null,
        admin = true,
    )

    fun versions() = Versions(app = "0.1.0", server = "9.9.9")
}

/**
 * The core, faked: every call counted, every answer replaceable, and one gate
 * that holds a write so a test can read the state BEFORE the store answered
 * (the optimistic rule) without a clock.
 */
class FakeSettingsService(
    var settings: SettingsData = SettingsFixtures.settings(),
    var sources: SourcesData = SettingsFixtures.sources(),
    var accounts: AccountsData = SettingsFixtures.accounts(),
    var access: AccessData = SettingsFixtures.access(),
    var services: ServicesData = SettingsFixtures.services(),
    var server: ServerSettingsData? = SettingsFixtures.serverSettings(),
    var deezer: DeezerStatusData? = SettingsFixtures.deezerStatus(),
) : SettingsService {
    /** What was asked, by route — the acceptance counts these. */
    // Thread-safe: the screen's model reads its sources, accounts and access on
    // REAL IO threads at once (`Dispatchers.IO`), and an `ArrayList.add` racing
    // another while it grows throws — which `screenFlow` turned into a failed
    // « Mes comptes » card (`deezerArlAt360`, red in CI three times).
    val calls: MutableList<String> = java.util.concurrent.CopyOnWriteArrayList()

    /** Failure to raise for one call, by route (`"sources"`, `"set"`, …). */
    val failures = mutableMapOf<String, Throwable>()

    /** When set, a local write waits on it: the optimistic state is observable. */
    var writeGate: CompletableDeferred<Unit>? = null

    /** When set, a server READ waits on it: the kept copy is observable first. */
    var readGate: CompletableDeferred<Unit>? = null

    /** Hold `/access` and the opening's verdict, whose answers are the ones of when they were asked. */
    var accessGate: CompletableDeferred<Unit>? = null
    var accessFailure: Throwable? = null
    var statusGate: CompletableDeferred<Unit>? = null

    /** `(account, feature, subjects)` of every `setGrants`, as they travelled. */
    val grantWrites: MutableList<Triple<String, String, List<String>>> = java.util.concurrent.CopyOnWriteArrayList()

    /** The values written, in order, for a test that reads what travelled. */
    val writes: MutableList<Pair<String, String>> = java.util.concurrent.CopyOnWriteArrayList()

    private fun record(route: String) {
        calls.add(route)
        failures[route]?.let { throw it }
    }

    override fun settings(): SettingsData = settings

    override suspend fun set(key: String, value: String) {
        // The gate FIRST: a test reads the optimistic state while the store is
        // still thinking, and the failure (if any) lands after it.
        writeGate?.await()
        record("set")
        writes.add(key to value)
        settings = settings.with(key, value) ?: settings
    }

    override fun versions(): Versions = SettingsFixtures.versions()

    override fun diagnosticReport(): String {
        record("diagnosticReport")
        return "Neezer — diagnostic\napplication : 0.1.0\n" +
            "mémoire comptée : file 0 o, listes 0 o\nrebuffers : 0\n" +
            "requêtes par écran :\n"
    }

    override fun cachedSources(): SourcesData? = sourcesCache

    override suspend fun sources(): SourcesData {
        record("sources")
        readGate?.await()
        return sources
    }

    /** The server's own re-placing (`sourcesapi.py#sources_put` + a re-read). */
    /** The orders as they travelled, what holds them, and the refusals to come. */
    val orders: MutableList<List<String>> = java.util.concurrent.CopyOnWriteArrayList()
    var orderGate: CompletableDeferred<Unit>? = null
    val orderFailures = ArrayDeque<Exception>()

    override suspend fun saveSourcesOrder(order: List<String>): SourcesData {
        record("saveSourcesOrder")
        orders += order
        orderGate?.await()
        orderFailures.removeFirstOrNull()?.let { throw it }
        val ranked = order.withIndex().associate { (index, id) -> id to index }
        sources = sources.copy(
            main = order.firstOrNull(),
            sources = sources.sources
                .map { source ->
                    val index = ranked[source.id] ?: return@map source.copy(place = "off", rank = null)
                    if (index == 0) {
                        source.copy(place = "main", rank = 0L)
                    } else {
                        source.copy(place = "fallback", rank = index.toLong())
                    }
                }
                .sortedBy { ranked[it.id] ?: Int.MAX_VALUE },
        )
        return sources
    }

    override suspend fun setSourceEnabled(id: String, on: Boolean): SourcesData {
        record("setSourceEnabled")
        sources = sources.copy(sources = sources.sources.map { if (it.id == id) it.copy(enabled = on) else it })
        return sources
    }

    override fun cachedAccounts(): AccountsData? = accountsCache

    override suspend fun accounts(): AccountsData {
        record("accounts")
        return accounts
    }

    override suspend fun linkDeezer(arl: String, mode: String?): AccountsData {
        record("linkDeezer")
        return accounts
    }

    /** The credentials the server was handed; [failLinkSource] refuses the next. */
    val secrets = mutableListOf<Pair<String, String>>()
    var failLinkSource: Throwable? = null

    override suspend fun linkSource(id: String, secret: String): AccountsData {
        record("linkSource")
        secrets += id to secret
        failLinkSource?.let { throw it }
        return accounts
    }

    override suspend fun unlinkAccount(id: String): AccountsData {
        record("unlinkAccount")
        return accounts
    }

    override suspend fun setAccountAuto(id: String, kinds: List<String>, on: Boolean): AccountsData {
        record("setAccountAuto")
        return accounts
    }

    override suspend fun setDefaultAccount(id: String?): AccountsData {
        record("setDefaultAccount")
        accounts = accounts.copy(default = id, accounts = accounts.accounts.map { it.copy(isDefault = it.id == id) })
        return accounts
    }

    /** The `kinds` of each `importAccount` call (empty = the body `{}`). */
    val importKinds = mutableListOf<List<String>>()

    /** `false`: the import ends inside its own answer (a refused credential). */
    var importRuns = true

    override suspend fun importAccount(id: String, kinds: List<String>): AccountsData {
        record("importAccount")
        importKinds += kinds
        if (importRuns) {
            accounts = accounts.copy(accounts = accounts.accounts.map { it.copy(runningPhase = "import") })
        }
        return accounts
    }

    override suspend fun importLanded() = record("importLanded")

    /** `kind` → what the account lists; `refreshingReads` reads answer « refreshing ». */
    var listings: MutableMap<String, List<uniffi.nz_ffi.AccountItemData>> = mutableMapOf(
        "artists" to listOf(
            SettingsFixtures.item("27", "Daft Punk", inLibrary = true),
            SettingsFixtures.item("75", "Justice", on = false),
            SettingsFixtures.item("80", "Émilie Simon"),
        ),
        "albums" to listOf(SettingsFixtures.item("301", "Discovery", detail = "Daft Punk")),
    )
    var refreshingReads = 0
    var importedOnTick = true

    override suspend fun accountItems(id: String, kind: String, fresh: Boolean): uniffi.nz_ffi.AccountItemsData {
        record(if (fresh) "accountItems:$kind:fresh" else "accountItems:$kind")
        val refreshing = refreshingReads > 0
        if (refreshing) refreshingReads--
        return uniffi.nz_ffi.AccountItemsData(items = listings[kind].orEmpty(), refreshing = refreshing, notice = null)
    }

    override suspend fun setAccountItems(id: String, kind: String, refs: List<String>, on: Boolean): Boolean {
        record("setAccountItems")
        writes += "items:$kind:$on" to refs.joinToString(",")
        writeGate?.await()
        return on && importedOnTick
    }

    override fun cachedAccess(): AccessData? = accessCache

    override suspend fun access(): AccessData {
        record("access")
        val answered = access
        accessGate?.await()
        accessFailure?.let { throw it }
        return answered
    }

    override suspend fun setGrants(
        provider: String,
        account: String,
        feature: String,
        subjects: List<String>,
    ): List<GrantData> {
        record("setGrants")
        grantWrites.add(Triple(account, feature, subjects))
        // What the server answers: the account's grants, `{feature: subjects}` as rows.
        val given = listOf(GrantData(feature, subjects))
        // The core's copy follows the write.
        accessCache = accessCache?.let { copy ->
            copy.copy(
                providers = copy.providers.map { p ->
                    p.copy(accounts = p.accounts.map { if (p.id == provider && it.id == account) it.copy(grants = given) else it })
                },
            )
        }
        return given
    }

    override suspend fun createGroup(name: String): String {
        record("createGroup")
        return "g2"
    }

    override suspend fun setGroupMembers(id: String, members: List<String>): List<PersonData> {
        writeGate?.await()
        record("setGroupMembers")
        return members.map { PersonData(it, it) }
    }

    override suspend fun deleteGroup(id: String) {
        record("deleteGroup")
    }

    override fun cachedServices(): ServicesData? = servicesCache

    override suspend fun services(): ServicesData {
        record("services")
        return services
    }

    override suspend fun disconnectService(id: String): ServicesData {
        record("disconnectService")
        services = services.copy(services = services.services.map { if (it.id == id) it.copy(linked = false) else it })
        return services
    }

    override suspend fun setSpotifyApp(clientId: String): ServicesData {
        record("setSpotifyApp")
        return services
    }

    override suspend fun spotifyAuthorize(): String {
        record("spotifyAuthorize")
        return "https://accounts.spotify.com/authorize?x=1"
    }

    override suspend fun connectYoutube(headers: String): uniffi.nz_ffi.YoutubeLinked {
        record("connectYoutube")
        writes += "youtube" to headers
        services = services.copy(
            services = services.services.map { if (it.id == "youtube") it.copy(linked = true, account = "nadia") else it },
        )
        accounts = accounts.copy(accounts = accounts.accounts + SettingsFixtures.account(id = "yt-1", provider = "youtube", name = "YouTube", isDefault = false))
        return uniffi.nz_ffi.YoutubeLinked(services, accounts)
    }

    override fun cachedServerSettings(): ServerSettingsData? = serverCache

    override suspend fun serverSettings(): ServerSettingsData {
        record("serverSettings")
        return server ?: throw IllegalStateException("403")
    }

    override suspend fun saveUploadQuota(gb: Double): ServerSettingsData {
        record("saveUploadQuota")
        server = SettingsFixtures.serverSettings(gb)
        return server!!
    }

    override suspend fun saveDeezerArl(arl: String): ServerSettingsData {
        record("saveDeezerArl")
        return server!!
    }

    override suspend fun clearDeezerArl(): ServerSettingsData {
        record("clearDeezerArl")
        return server!!
    }

    override fun cachedDeezerStatus(): DeezerStatusData? = deezerCache

    override suspend fun deezerStatus(force: Boolean): DeezerStatusData {
        record("deezerStatus")
        val answered = deezer
        if (!force) statusGate?.await()
        return answered ?: throw IllegalStateException("hors ligne")
    }

    override fun cachedDislikes(): uniffi.nz_ffi.DislikesData? = null

    /** What « Retirer » on an artist answers. */
    var artistAnswer = ArtistDislikeOutcome(HeartState.DONE, false, false, emptyList(), null)
    var restoreGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    override suspend fun restoreArtist(id: String): ArtistDislikeOutcome {
        record("restoreArtist:$id")
        restoreGate?.await()
        return artistAnswer
    }

    override suspend fun dislikes(): uniffi.nz_ffi.DislikesData {
        record("dislikes")
        throw IllegalStateException("un handle ne se fabrique pas sur la JVM")
    }

    val dislikeWrites = mutableListOf<String>()
    var dislikeGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    override suspend fun setDisliked(rowId: String, on: Boolean) {
        record("setDisliked")
        dislikeWrites += rowId
        dislikeGate?.await()
        failures["setDisliked $rowId"]?.let { throw it }
    }

    /** The device's copies a warm open paints from (the SPA's `localStorage`). */
    var sourcesCache: SourcesData? = null
    var accountsCache: AccountsData? = null
    var accessCache: AccessData? = null
    var servicesCache: ServicesData? = null
    var serverCache: ServerSettingsData? = null
    var deezerCache: DeezerStatusData? = null

    /** After one successful read, the device has a copy (a second visit paints it). */
    fun keepCopies() {
        sourcesCache = sources
        accountsCache = accounts
        accessCache = access
        servicesCache = services
        serverCache = server
        deezerCache = deezer
    }
}

/**
 * The player, faked: one [AudioSettings] the test reads back, and every write in
 * order. No JNA, no `.so`, no device — the same seam as [FakeSettingsService].
 *
 * Its default is what a real fresh device answers: `Auto`, which is the player's
 * own default and NOT the card's old `FLAC` (`SettingsFixtures.settings()`'s
 * default, the SPA's — the two disagreeing is the bug this lot fixes).
 */
class FakePlaybackAudio(
    var settings: AudioSettings = AudioSettings(
        quality = Quality.AUTO,
        crossfadeS = 0f,
        trimSilence = false,
        normalization = Normalization.OFF,
        eqDb = List(10) { 0f },
        eqPreset = null,
        bassDb = 0f,
        mono = false,
        balance = 0f,
        speed = 1f,
        meteredCap = Quality.OPUS128,
    ),
) : PlaybackAudio {
    /** Every settings value written, in order (a test asserts there was one). */
    val writes = mutableListOf<AudioSettings>()

    override fun audio(): AudioSettings = settings

    override fun setAudio(settings: AudioSettings) {
        this.settings = settings
        writes.add(settings)
    }
}
