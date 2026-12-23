package fr.neezer.mobile.feature.settings

import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.nzCount
import uniffi.nz_ffi.AccountData
import uniffi.nz_ffi.CountData
import uniffi.nz_ffi.SourceData
import java.time.Instant

/**
 * Réglages' two levels, in words (`routes/Settings.svelte`).
 *
 * A category is a page of its own, and the list is grouped exactly as the SPA
 * groups it — Écoute, Bibliothèque, Comptes & serveur — so a person who knows the
 * web app finds the same names in the same order. Adding a category here is what
 * a later lot does (LN14's « Appareils et amis », MB17's two admin pages): the
 * list is built FROM this table, so nothing else is rewritten.
 */
data class SettingCategory(
    /** The SPA's own id (`/settings/<id>`), kept so a link lands on the same page. */
    val id: String,
    val label: String,
    val glyph: NzGlyph,
    /** The group it is drawn under. */
    val group: SettingGroup,
    /** Only an administrator sees it (the server enforces it again). */
    val adminOnly: Boolean = false,
    /** A row that opens a screen of its own instead of a page of cards. */
    val door: Boolean = false,
)

enum class SettingGroup(val label: String) {
    Listen("Écoute"),
    Library("Bibliothèque"),
    Accounts("Comptes & serveur"),
}

/** Every category, in the SPA's order. */
val SETTING_CATEGORIES: List<SettingCategory> = listOf(
    SettingCategory("playback", "Lecture & son", NzGlyph.Speaker, SettingGroup.Listen),
    SettingCategory("appearance", "Apparence", NzGlyph.Moon, SettingGroup.Listen),
    SettingCategory("viz", "Animations", NzGlyph.Sparkles, SettingGroup.Listen),
    // Neither a look nor an animation: listed where one looks for them.
    SettingCategory("car", "Mode voiture", NzGlyph.Car, SettingGroup.Listen, door = true),
    SettingCategory("downloads", "Téléchargements", NzGlyph.Download, SettingGroup.Library),
    SettingCategory("discovery", "Découverte", NzGlyph.Compass, SettingGroup.Library),
    SettingCategory("genres", "Genres", NzGlyph.Sliders, SettingGroup.Library, adminOnly = true, door = true),
    SettingCategory("sources", "Sources", NzGlyph.Link, SettingGroup.Accounts),
    SettingCategory("lan", "Appareils et amis", NzGlyph.Monitor, SettingGroup.Accounts),
    SettingCategory("account", "Compte", NzGlyph.User, SettingGroup.Accounts),
    SettingCategory("help", "Assistance", NzGlyph.Info, SettingGroup.Accounts),
)

/** The two pages MB17 adds, behind [adminsOnly]; drawn by `AdminSections()`. */
val ADMIN_CATEGORIES: List<SettingCategory> = listOf(
    SettingCategory("users", "Utilisateurs", NzGlyph.Users, SettingGroup.Accounts, adminOnly = true),
    SettingCategory("server", "Serveur", NzGlyph.Archive, SettingGroup.Accounts, adminOnly = true),
)

/**
 * `Settings.svelte#SECTIONS`' order: the admin pages sit between « Compte » and
 * « Assistance » (Sources → Appareils et amis → Compte → Utilisateurs →
 * Serveur → Assistance), not appended after « Assistance ».
 */
private val ORDERED_CATEGORIES: List<SettingCategory> =
    SETTING_CATEGORIES.filter { it.id != "help" } + ADMIN_CATEGORIES + SETTING_CATEGORIES.filter { it.id == "help" }

/** The groups, with the categories an administrator may see, in order. */
fun categoriesFor(isAdmin: Boolean): List<Pair<SettingGroup, List<SettingCategory>>> =
    SettingGroup.entries.mapNotNull { group ->
        val items = ORDERED_CATEGORIES
            .filter { it.group == group && (isAdmin || !it.adminOnly) }
        items.takeIf { it.isNotEmpty() }?.let { group to it }
    }

/** `Settings.svelte#fold`: accent- and case-blind, which is what a thumb types. */
fun foldSearch(text: String): String = java.text.Normalizer
    .normalize(text, java.text.Normalizer.Form.NFD)
    .replace(Regex("\\p{Mn}+"), "")
    .lowercase()
    .trim()

/** The categories whose name matches [query] (the menu is filtered, not the page). */
fun filterCategories(
    categories: List<Pair<SettingGroup, List<SettingCategory>>>,
    query: String,
): List<Pair<SettingGroup, List<SettingCategory>>> {
    val needle = foldSearch(query)
    if (needle.isEmpty()) return categories
    return categories.mapNotNull { (group, items) ->
        items.filter { foldSearch(it.label).contains(needle) }.takeIf { it.isNotEmpty() }?.let { group to it }
    }
}

/** A category by its id, or `null` for a link to a page this build does not have. */
fun categoryOf(id: String?): SettingCategory? =
    (SETTING_CATEGORIES + ADMIN_CATEGORIES).firstOrNull { it.id == id }

/**
 * « Titres téléchargés », a page UNDER « Téléchargements » (`Settings.svelte`'s
 * `sub`). It is a route of its own because it is a lazy list: the pane of a
 * category scrolls its whole content, which gives a lazy list no height.
 */
const val DOWNLOADED_PAGE = "downloaded"

/** The category the menu highlights for [section]: a page under it is still in it. */
internal fun menuSection(section: String?): String? = if (section == DOWNLOADED_PAGE) "downloads" else section

/** The heading of [section]'s page. */
internal fun sectionTitle(section: String?): String =
    if (section == DOWNLOADED_PAGE) "Titres téléchargés" else categoryOf(section)?.label ?: "Réglages"

// -- the sources ---------------------------------------------------------------

/** The SPA's `placeLabel`: what a source's place is called. */
fun placeLabel(source: SourceData): String = when (source.place) {
    "main" -> "Principale"
    "fallback" -> "Secours ${source.rank ?: 1}"
    else -> if (source.configured) "Coupée" else "Indisponible"
}

/**
 * `SourceOrder.svelte#statusLine`: only what needs the admin — how to set it up,
 * or how long it rests. A source that works says nothing (rule 5).
 */
fun sourceStatus(source: SourceData): String {
    if (!source.configured) return source.setup.ifBlank { "Pas encore configurée sur ce serveur." }
    if (source.restingS > 0u) {
        val minutes = ((source.restingS + 59u) / 60u).coerceAtLeast(1u)
        return "En pause encore $minutes min."
    }
    return ""
}

/** `sources.js#iconOf`: a source's own glyph, else the generic one. */
fun sourceGlyph(id: String): NzGlyph = when (id) {
    "youtube" -> NzGlyph.Youtube
    "local" -> NzGlyph.CloudOff
    else -> NzGlyph.Music
}

// -- my accounts ---------------------------------------------------------------

/** `MyAccounts.svelte#KIND_LABEL`. */
val KIND_LABELS: Map<String, String> = mapOf(
    "artists" to "Artistes suivis",
    "tracks" to "Titres aimés",
    "albums" to "Albums",
    "playlists" to "Playlists",
)

private val COUNT_LABELS = mapOf(
    "artists" to "artiste",
    "tracks" to "titre",
    "albums" to "album",
    "playlists" to "playlist",
)

/** "12 titres, 1 playlist ajoutés" — the SPA's `counts()`. */
fun countsText(counts: List<CountData>): String {
    val parts = counts.map { "${it.count} ${COUNT_LABELS[it.kind] ?: it.kind}${if (it.count > 1u) "s" else ""}" }
    return if (parts.isEmpty()) "rien de nouveau" else parts.joinToString(", ") + " ajoutés"
}

/**
 * `MyAccounts.svelte#ago`, from an ISO time and a reference clock (testable).
 *
 * The server writes `last.at` as a NAIVE local time (`db.now().isoformat()`,
 * `2026-12-08T10:00:00`), which `Instant.parse` refuses; the browser reads it as
 * local, so does this (audit mobilekt08-07). An offset or a `Z` is honoured.
 */
fun ago(
    iso: String?,
    nowMillis: Long = System.currentTimeMillis(),
    zone: java.time.ZoneId = java.time.ZoneId.systemDefault(),
): String {
    if (iso.isNullOrBlank()) return ""
    val then = runCatching { Instant.parse(iso).toEpochMilli() }.getOrNull()
        ?: runCatching { java.time.OffsetDateTime.parse(iso).toInstant().toEpochMilli() }.getOrNull()
        ?: runCatching {
            java.time.LocalDateTime.parse(iso).atZone(zone).toInstant().toEpochMilli()
        }.getOrNull()
        ?: return ""
    val seconds = ((nowMillis - then) / 1000.0).coerceAtLeast(0.0)
    return when {
        seconds < 90 -> "à l'instant"
        seconds < 3600 -> "il y a ${Math.round(seconds / 60)} min"
        seconds < 86_400 * 1.5 -> "il y a ${Math.round(seconds / 3600)} h"
        else -> "il y a ${Math.round(seconds / 86_400)} j"
    }
}

/** `MyAccounts.svelte#progress`: what the import is doing, and how far. */
data class ImportProgress(val text: String, val share: Double?)

fun importProgress(account: AccountData): ImportProgress? {
    val phase = account.runningPhase ?: return null
    val what = account.runningKind?.let { KIND_LABELS[it] } ?: ""
    return when {
        phase == "import" && account.runningTotal > 0u -> ImportProgress(
            "$what : ${account.runningDone} sur ${account.runningTotal}",
            account.runningDone.toDouble() / account.runningTotal.toDouble(),
        )
        phase == "list" -> ImportProgress("$what : lecture de la liste du compte…", null)
        phase == "import" -> ImportProgress("$what : rien de nouveau", 1.0)
        else -> ImportProgress("Connexion au compte…", null)
    }
}

/** `MyAccounts.svelte#statusLine`: what the last import did, or why it cannot. */
fun accountStatus(account: AccountData, nowMillis: Long = System.currentTimeMillis()): String {
    if (account.runningPhase != null) return ""
    when (account.status) {
        "auth" -> return "Le compte refuse la connexion : relie-le à nouveau."
        "broken" -> return "Compte illisible sur le serveur (${account.error ?: "cause inconnue"}, détail dans le journal) : délie-le puis relie-le."
    }
    if (account.lastAt == null) return "Pas encore importé"
    val when_ = ago(account.lastAt, nowMillis)
    account.lastReason?.let { reason ->
        if (reason == "network") return "Service injoignable $when_ : nouvel essai dans l'heure"
    }
    account.lastError?.let { return "Dernier import $when_ : échec ($it)" }
    val kept = account.lastKept.sumOf { it.count.toLong() }
    val added = countsText(account.lastAdded)
    return if (kept > 0) {
        "Dernier import $when_ : $added · $kept déjà traités ici, laissés tels quels"
    } else {
        "Dernier import $when_ : $added"
    }
}

/** `MyAccounts.svelte#announce`: what an import that just ended says; `null` when it left no result. */
fun importEnded(account: AccountData): String? {
    if (account.lastAt == null) return null
    return when {
        account.lastReason == "auth" -> "${account.name} refuse la connexion : relie le compte à nouveau"
        account.lastReason == "network" -> "${account.name} ne répond pas : l'import reprendra dans l'heure"
        account.lastError != null -> "Import ${account.name} interrompu : ${account.lastError}"
        else -> "Import ${account.name} terminé : ${countsText(account.lastAdded)}"
    }
}

// -- the local settings --------------------------------------------------------

/**
 * The quality card's five rungs, id and label, in the sheet's order.
 *
 * Five, not six: `AUTO` stays a choice (the ladder by measured rate, a native
 * extra; the default is `FLAC` as on the web, and the card and the player read
 * the same stored value), and `OPUS_256`/`OPUS_192` have no rung
 * in `nz_audio::Quality` — offering a rate the engine cannot load is the bug,
 * not the simplification (D14a already removed them from the player's menu).
 */
val QUALITY_CHOICES: List<Pair<String, String>> = listOf(
    "AUTO" to "Auto",
    "FLAC" to "FLAC",
    "OPUS_320" to "Opus 320",
    "OPUS_128" to "Opus 128",
    "OPUS_64" to "Opus 64",
)

/**
 * The card's id → the engine's rung. `AUTO` included: a device that stored it
 * keeps it, and a card that could not name it would draw nothing selected.
 */
val QUALITY_RUNGS: Map<String, uniffi.nz_ffi.Quality> = mapOf(
    "AUTO" to uniffi.nz_ffi.Quality.AUTO,
    "FLAC" to uniffi.nz_ffi.Quality.FLAC,
    "OPUS_320" to uniffi.nz_ffi.Quality.OPUS320,
    "OPUS_128" to uniffi.nz_ffi.Quality.OPUS128,
    "OPUS_64" to uniffi.nz_ffi.Quality.OPUS64,
)

/** `format.js#bytes`: 1,2 Go / 340 Mo / 12 Ko, in French. */
fun formatBytes(bytes: Long): String {
    val units = listOf("o", "Ko", "Mo", "Go", "To")
    var value = bytes.toDouble()
    var unit = 0
    while (value >= 1024 && unit < units.lastIndex) {
        value /= 1024
        unit++
    }
    val rounded = if (unit == 0) value.toLong().toString() else String.format(java.util.Locale.FRANCE, "%.1f", value).removeSuffix(",0")
    return "$rounded ${units[unit]}"
}

/** A quality id as the badge says it ("OPUS_320" → "Opus 320"). */
fun qualityLabel(id: String): String =
    QUALITY_CHOICES.firstOrNull { it.first == id }?.second ?: id

/** `lib/theme.js#THEME_INFO`, the three cards of *Apparence*. */
val THEME_CHOICES: List<Pair<String, String>> = listOf(
    "encre" to "Encre",
    "papier" to "Papier",
    "pochette" to "Pochette",
)

/** The discovery steps, `lib/discovery.js#STEPS`. */
data class DiscoveryStep(val name: String, val from: Double) {
    /** Where the slider rests for it: the middle of its quarter, 0 for the first. */
    val rest: Double get() = if (from == 0.0) 0.0 else from + 0.125
}

val DISCOVERY_STEPS: List<DiscoveryStep> = listOf(
    DiscoveryStep("Proche", 0.0),
    DiscoveryStep("Voisin", 0.25),
    DiscoveryStep("Exploration", 0.5),
    DiscoveryStep("Aventure", 0.75),
)

/** `discovery.js#stepOf`. */
fun discoveryStepOf(level: Double): DiscoveryStep =
    DISCOVERY_STEPS.lastOrNull { level >= it.from } ?: DISCOVERY_STEPS.first()

/** « Nouveautés »'s count line, word for word the web's. */
fun releasesStats(rel: uniffi.nz_ffi.ReleaseSettingsData): String =
    nzCount(rel.watched, "artiste suivi", "artistes suivis") +
        (if (rel.favourites > 0u && rel.favourites <= rel.watched) ", dont ${nzCount(rel.favourites, "favori")}" else "") +
        " · " + nzCount(rel.releases, "sortie connue", "sorties connues")

/**
 * `new Date(last_run).toLocaleString("fr-FR", { dateStyle: "short", timeStyle: "short" })`:
 * « 18/11/2026 06:00 » in the phone's zone; `null` before the first check or
 * for a date that does not read.
 */
fun releasesLastRun(iso: String, zone: java.time.ZoneId = java.time.ZoneId.systemDefault()): String? {
    if (iso.isBlank()) return null
    val format = java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm")
    // A timestamp with its offset is moved to the phone's zone; a naive one is
    // already the server's local time, as the browser reads it.
    runCatching { return java.time.OffsetDateTime.parse(iso).atZoneSameInstant(zone).format(format) }
    return runCatching { java.time.LocalDateTime.parse(iso).format(format) }.getOrNull()
}

/** « 12 artistes trouvés via ListenBrainz · 5 via Last.fm », or nothing found. */
fun releasesFound(listenbrainz: UInt, lastfm: UInt): String? {
    val parts = buildList {
        if (listenbrainz > 0u) {
            val s = if (listenbrainz > 1u) "s" else ""
            add("$listenbrainz artiste$s trouvé$s via ListenBrainz")
        }
        if (lastfm > 0u) add("$lastfm via Last.fm")
    }
    return parts.joinToString(" · ").ifEmpty { null }
}
