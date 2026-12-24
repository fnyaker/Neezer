package fr.neezer.mobile.feature.settings

import fr.neezer.mobile.bridge.NzForeground
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.nz_ffi.ReleaseSettingsChange
import uniffi.nz_ffi.ReleaseSettingsData
import uniffi.nz_ffi.SharedLinkData

/**
 * Réglages' rules, on the JVM: the counts (what a section asks), the four states
 * of a card (rule 3), the optimistic click and its rollback, and one request per
 * drag. No JNA, no `.so`, no device — the fake is [FakeSettingsService].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SettingsModelTest {
    /** Every scope a test built, cancelled when it ends (a screen's lifetime). */
    private val scopes = mutableListOf<CoroutineScope>()

    @After
    fun closeScreens() {
        scopes.forEach { it.cancel() }
        scopes.clear()
    }

    /**
     * The model over a scope of the TEST's own, on an unconfined dispatcher: a
     * tap runs to its first suspension in the same call, which is exactly what
     * the acceptance asks of an optimistic screen ("it answers at once"). The
     * scope is not the test's child — a section waiting on « Réessayer » is a
     * live flow, and `runTest` must not wait for it — so [closeScreens] ends it.
     */
    private fun TestScope.model(
        service: FakeSettingsService,
        toasts: MutableList<String> = mutableListOf(),
        playback: PlaybackAudio? = null,
        discovery: DiscoveryPrefs? = null,
        releases: ReleasesAdmin? = null,
        links: SharedLinks? = null,
        role: Boolean? = null,
    ): SettingsModel {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        // A child of `backgroundScope`: a job poll still running when the test
        // ends is cancelled there, not advanced forever by runTest's final idle.
        val scope = CoroutineScope(Job(backgroundScope.coroutineContext[Job]) + dispatcher)
        scopes += scope
        return SettingsModel(
            service = service,
            scope = scope,
            io = dispatcher,
            toast = { toasts.add(it) },
            // Explicitly the test's own port (or none): the default would reach
            // `AppSettings.playback()`, i.e. the core this JVM test does not have.
            playback = playback,
            discovery = discovery,
            releasesAdmin = releases,
            sharedLinks = links,
            role = role,
        )
    }

    /** `/api/track-shares`: the rows, each request, and a refusal on demand. */
    private class FakeLinks(var rows: List<SharedLinkData> = listOf(sharedLink("a"), sharedLink("b"))) : SharedLinks {
        val calls = mutableListOf<String>()
        var failList = false
        var refuseRevoke = false
        override suspend fun list(): List<SharedLinkData> {
            calls += "list"
            if (failList) error("hors ligne")
            return rows
        }
        override suspend fun revoke(id: String) {
            calls += "revoke $id"
            if (refuseRevoke) error("404 not found")
            rows = rows.filterNot { it.id == id }
        }
    }

    /** `/api/releases/settings`: the kept copy, each request, and the server's clamp. */
    private class FakeReleases(
        var kept: ReleaseSettingsData? = releasesData(),
        var server: ReleaseSettingsData = releasesData(),
    ) : ReleasesAdmin {
        val calls = mutableListOf<String>()
        val changes = mutableListOf<ReleaseSettingsChange>()
        var refuse = false
        /** How many reads still answer `running` after a check. */
        var runningReads = 0
        /** How many reads fail first (a blip on the link), before answering again. */
        var failReads = 0

        override fun cached(): ReleaseSettingsData? = kept

        override suspend fun read(): ReleaseSettingsData {
            calls += "read"
            if (failReads > 0) {
                failReads -= 1
                error("Hors ligne")
            }
            if (runningReads > 0) {
                runningReads -= 1
                return server.copy(running = true)
            }
            return server
        }

        override suspend fun save(change: ReleaseSettingsChange): ReleaseSettingsData {
            calls += "save"
            changes += change
            if (refuse) error("400 invalid settings")
            // The server's own clamp (`releases.BOUNDS`): `every` within 1..168.
            server = applyReleases(server, change).let { it.copy(every = it.every.coerceIn(1u, 168u)) }
            return server
        }

        override suspend fun check(): ReleaseSettingsData {
            calls += "check"
            return server.copy(running = true)
        }
    }

    /** Accueil's store: what the device holds, and each request it sends. */
    private class FakeDiscovery(var stored: Double, val kept: (Double) -> Double = { it }) : DiscoveryPrefs {
        val writes = mutableListOf<Double>()
        override fun level(): Double = stored
        override suspend fun setLevel(level: Double): Double {
            writes += level
            stored = kept(level)
            return stored
        }
    }

    /**
     * The number the acceptance is held to: opening *Sources* asks the SPA's own
     * three routes — one each — and paints the device's copy BEFORE any of them
     * answers (so the frame is never blocked by the link).
     */
    @Test
    fun a_cold_sources_section_asks_three_routes_and_a_warm_one_paints_from_the_copy() = runTest {
        val service = FakeSettingsService()
        val model = model(service)
        model.open("sources")

        // The administrator's cards are the SPA's two more (`/settings` + the
        // provider's verdict): five in all, asked only once `/access` said this
        // person is an administrator. A member's three are the next test.
        assertEquals(
            setOf("sources", "accounts", "access", "serverSettings", "deezerStatus"),
            service.calls.toSet(),
        )
        assertEquals(5, service.calls.size)
        assertTrue(model.state.sources.data != null)
        assertTrue(model.state.accounts.data != null)
        assertTrue(model.state.access.data != null)

        // The second visit: the copy is there BEFORE the network answers, so the
        // card has something to draw in the first frame. The read is held at the
        // gate — an event, not a duration — so what is observed is the frame the
        // person sees while the link is still working.
        service.keepCopies()
        service.calls.clear()
        val readGate = CompletableDeferred<Unit>()
        service.readGate = readGate
        val second = model(service)
        second.open("sources")
        assertNotNull("the copy paints first", second.state.sources.data)
        assertTrue("and it is flagged as the device's copy", second.state.sources.stale)
        assertEquals("with the link still working", 1, service.calls.count { it == "sources" })
        readGate.complete(Unit)
    }

    /** « Retirer » on an artist: gone with the tap, back when the server refuses. */
    @Test
    fun a_disliked_artist_leaves_the_list_at_once_and_returns_on_a_refusal() = runTest {
        val service = FakeSettingsService()
        val gate = CompletableDeferred<Unit>()
        service.restoreGate = gate
        val model = model(service)
        model.restoreArtist("42")
        assertEquals("before the answer", listOf("42"), model.hiddenArtists.toList())
        gate.complete(Unit)
        assertEquals(listOf("restoreArtist:42"), service.calls)
        assertEquals("accepted: it stays out", listOf("42"), model.hiddenArtists.toList())

        service.artistAnswer = uniffi.nz_ffi.ArtistDislikeOutcome(
            uniffi.nz_ffi.HeartState.REFUSED, true, false, emptyList(), "hors ligne",
        )
        model.restoreArtist("43")
        assertEquals("the refused one is back", listOf("42"), model.hiddenArtists.toList())
    }

    /** A card that cannot reach the server keeps the copy and says why (rule 3). */
    @Test
    fun a_failure_keeps_the_copy_with_its_cause() = runTest {
        val service = FakeSettingsService()
        service.keepCopies()
        service.failures["sources"] = IllegalStateException("hors ligne")
        val model = model(service)
        model.open("sources")

        val card = model.state.sources
        assertNotNull("the copy is kept", card.data)
        assertTrue("and the card says it is the kept one", card.stale)
        assertNull("a kept copy is not a failure to shout about", card.failure)
    }

    /** With no copy at all, the card names its cause and offers « Réessayer ». */
    @Test
    fun without_a_copy_the_cause_is_named() = runTest {
        val service = FakeSettingsService()
        service.failures["sources"] = IllegalStateException("réseau indisponible")
        val model = model(service)
        model.open("sources")

        val card = model.state.sources
        assertNull(card.data)
        assertEquals("réseau indisponible", card.failure)
    }

    /**
     * The theme applies BEFORE the store answers: the switch, the card and the
     * whole app (through [NzAppearance]) move in the same frame, and the write
     * only follows.
     */
    @Test
    fun a_theme_applies_before_the_store_answers() = runTest {
        val service = FakeSettingsService()
        val gate = CompletableDeferred<Unit>()
        service.writeGate = gate
        val model = model(service)
        model.start()
        NzAppearance.load(service)
        assertEquals("encre", model.state.settings?.theme)

        model.setTheme("papier")
        assertEquals("the card already says Papier", "papier", model.state.settings?.theme)
        assertEquals(
            "and the shell paints Papier in the same frame",
            fr.neezer.mobile.designsystem.NzThemeKind.Papier,
            NzAppearance.current.value.theme,
        )
        assertTrue("the write is still in flight", service.writes.isEmpty())

        gate.complete(Unit)
        assertEquals(listOf("ui.theme" to "\"papier\""), service.writes)
    }

    /**
     * Pochette's sleeve colour (reported 2026-12-04: « une sorte d'orange, et
     * c'est tout »): the watcher's colour reaches the shell, is KEPT as
     * `ui.coverAc` (the web's `localStorage` copy, so the next launch's first
     * frame wears it), and a Réglages write made afterwards does not put the
     * stored, older colour back.
     */
    @Test
    fun the_sleeve_colour_is_kept_and_survives_a_settings_write() = runTest {
        val service = FakeSettingsService()
        NzAppearance.load(service)
        NzAppearance.applyCoverAccent("#386FFF")
        val blue = androidx.compose.ui.graphics.Color(0xFF386FFF)
        assertEquals(blue, NzAppearance.current.value.coverAccent)

        NzAppearance.apply(SettingsFixtures.settings(theme = "pochette"))
        assertEquals("a settings write keeps the live sleeve", blue, NzAppearance.current.value.coverAccent)

        // The write runs off the main thread: wait on the EVENT, bounded.
        val deadline = System.currentTimeMillis() + 5_000
        while (("ui.coverAc" to "\"#386FFF\"") !in service.writes && System.currentTimeMillis() < deadline) {
            Thread.sleep(5)
        }
        assertTrue("ui.coverAc is kept: ${service.writes}", ("ui.coverAc" to "\"#386FFF\"") in service.writes)
        NzAppearance.applyCoverAccent(null)
    }

    /** A refused write puts the setting back and says why — never a silent change. */
    @Test
    fun a_refused_write_rolls_back_with_its_cause() = runTest {
        val service = FakeSettingsService()
        // A plain throwable: a generated `NzException` subclass would load JNA,
        // and this test runs with no `.so` at all.
        service.failures["set"] = IllegalArgumentException("couleur invalide")
        val gate = CompletableDeferred<Unit>()
        service.writeGate = gate
        val toasts = mutableListOf<String>()
        val model = model(service, toasts)
        model.start()
        NzAppearance.load(service)

        model.setAccent("#7C5CFF")
        assertEquals("the accent applies at once", "#7C5CFF", model.state.settings?.accent)

        gate.complete(Unit)
        assertNull("the accent is back to none", model.state.settings?.accent)
        assertNull("and the shell forgot it too", NzAppearance.current.value.accent)
        assertTrue(toasts.isNotEmpty())
    }

    /** The eco switch is `viz.eco`, and it reaches the shell as « no animation ». */
    @Test
    fun the_eco_switch_reaches_the_shell() = runTest {
        val service = FakeSettingsService()
        val model = model(service)
        model.start()
        model.setEco(true)
        assertEquals(true, model.state.settings?.eco)
        assertEquals(
            fr.neezer.mobile.designsystem.NzMotionLevel.Off,
            NzAppearance.current.value.motion,
        )
        assertEquals(listOf("viz.eco" to "true"), service.writes)
    }

    /**
     * « Animations de l'interface » off stops the transitions and keeps eco's
     * look off: the glass, the sleeve's backdrop and the visualiser stay
     * (reported 2026-12-03: « une option anim off sans le mode éco »).
     */
    @Test
    fun animations_off_stops_the_motion_and_keeps_the_glass() = runTest {
        val service = FakeSettingsService()
        val model = model(service)
        model.start()
        model.setAnimations(false)
        assertEquals(true, model.state.settings?.motionOff)
        assertEquals(false, model.state.settings?.eco)
        val appearance = NzAppearance.current.value
        assertEquals(fr.neezer.mobile.designsystem.NzMotionLevel.Off, appearance.motion)
        assertEquals("eco's look stays off", false, appearance.eco)
        assertEquals(listOf("ui.motionOff" to "true"), service.writes)
        model.setAnimations(true)
        assertNull("back to the device's own level", NzAppearance.current.value.motion)
    }

    /**
     * The quality card writes the PLAYER (`player.audio`) — the same call the
     * player's own badge makes — and no `player.quality` at all.
     *
     * Today the card writes only the SPA's key, which the player never reads
     * (`nz-core/src/player/quality.rs:195`): the tap looked saved and the next
     * title was still asked at the old rung.
     */
    @Test
    fun the_quality_tap_moves_the_player_and_writes_no_spa_key() = runTest {
        val service = FakeSettingsService(settings = SettingsFixtures.settings(quality = "AUTO"))
        val playback = FakePlaybackAudio()
        val toasts = mutableListOf<String>()
        val model = model(service, toasts, playback)
        model.start()
        assertEquals("AUTO", model.state.settings?.quality)

        model.setPlaybackQuality("OPUS_64")

        assertEquals(
            "the engine's own value moved",
            uniffi.nz_ffi.Quality.OPUS64,
            playback.settings.quality,
        )
        assertEquals("one write, not a storm", 1, playback.writes.size)
        assertEquals("the card shows what the player got", "OPUS_64", model.state.settings?.quality)
        assertTrue(
            "no `player.quality` write: the player is the one truth",
            service.writes.isEmpty(),
        )
        assertEquals(listOf("Qualité : Opus 64 · au prochain titre"), toasts)

        // The others travel the same way, and a word no rung has is a no-op.
        model.setPlaybackQuality("AUTO")
        assertEquals(uniffi.nz_ffi.Quality.AUTO, playback.settings.quality)
        model.setPlaybackQuality("OPUS_256")
        assertEquals(uniffi.nz_ffi.Quality.OPUS256, playback.settings.quality)
        model.setPlaybackQuality("OPUS_192")
        assertEquals(uniffi.nz_ffi.Quality.OPUS192, playback.settings.quality)
        model.setPlaybackQuality("OPUS_999")
        assertEquals("a rung nobody has is ignored", 4, playback.writes.size)
    }

    /** No player (the core did not start): the card says so and changes nothing. */
    @Test
    fun a_quality_tap_without_a_player_says_so_and_changes_nothing() = runTest {
        val service = FakeSettingsService()
        val toasts = mutableListOf<String>()
        val model = model(service, toasts, playback = null)
        model.start()

        model.setPlaybackQuality("OPUS_128")

        assertEquals("nothing is pretended", "FLAC", model.state.settings?.quality)
        assertTrue(service.writes.isEmpty())
        assertTrue(
            "the cause is named, not swallowed: ${toasts.single()}",
            toasts.single().contains("Le lecteur n'a pas démarré"),
        )
    }

    /** A source's order is drawn at once, and the server's answer replaces it. */
    @Test
    fun an_order_previews_then_takes_the_servers_answer() = runTest {
        val service = FakeSettingsService()
        val model = model(service)
        model.open("sources")

        model.saveSourceOrder(listOf("youtube", "deezer", "qobuz"))
        // The optimistic card: YouTube leads before the request returned.
        assertEquals("youtube", model.state.sources.data?.main)
        assertEquals("main", model.state.sources.data?.sources?.first { it.id == "youtube" }?.place)

        assertTrue("the order travelled", "saveSourcesOrder" in service.calls)
        assertEquals("the server's own answer", "youtube", model.state.sources.data?.main)
    }

    /**
     * « Source principale » (`SourceOrder.svelte#lead`): the chosen source leads
     * and the old main becomes the FIRST fallback — it keeps its catalogue — in
     * the same frame, then the server's answer.
     */
    @Test
    fun choosing_the_main_source_makes_the_old_one_the_first_fallback() = runTest {
        val service = FakeSettingsService()
        service.sources = service.sources.copy(
            sources = listOf(
                SettingsFixtures.source("deezer", "Deezer", "main", canLead = true),
                SettingsFixtures.source("youtube", "YouTube", "fallback", rank = 1),
                SettingsFixtures.source("qobuz", "Qobuz", "fallback", rank = 2, canLead = true),
            ),
        )
        val model = model(service)
        model.open("sources")

        model.leadSource("qobuz")

        val placed = model.state.sources.data!!.sources.associate { it.id to (it.place to it.rank) }
        assertEquals("main" to 0L, placed["qobuz"])
        assertEquals("fallback" to 1L, placed["deezer"])
        assertEquals("fallback" to 2L, placed["youtube"])
        assertEquals(1, service.calls.count { it == "saveSourcesOrder" })
    }

    /**
     * A member chip turns in the same frame (`AccessSettings.svelte#toggleMember`,
     * rule 4), the server's list replaces it, and a refusal puts the old members
     * back with its cause.
     */
    @Test
    fun a_member_chip_turns_at_once_and_a_refusal_puts_it_back() = runTest {
        val service = FakeSettingsService()
        val gate = CompletableDeferred<Unit>()
        service.writeGate = gate
        service.failures["setGroupMembers"] = IllegalStateException("groupe introuvable")
        val toasts = mutableListOf<String>()
        val model = model(service, toasts)
        model.open("sources")
        fun members() = model.state.access.data!!.groups.single().members.map { it.id }
        assertEquals(listOf("u2"), members())

        model.toggleGroupMember("g1", uniffi.nz_ffi.PersonData("u2", "Léo"))
        assertEquals("out in the same frame", emptyList<String>(), members())

        gate.complete(Unit)
        assertEquals("the refusal puts Léo back", listOf("u2"), members())
        assertTrue(toasts.single().contains("groupe introuvable"))
    }

    @Test
    fun a_new_group_opens_on_its_members() = runTest {
        val service = FakeSettingsService()
        val model = model(service)
        model.open("sources")
        var opened: String? = null
        model.createGroup("  Bureau ") { opened = it }
        assertEquals("g2", opened)
        assertTrue("createGroup" in service.calls)
    }

    /**
     * « Classer les secours par qualité » sorts on Deezer's class then the bit
     * rate (`SourceOrder.svelte#better`). The old sort read the label: « FLAC »
     * first, then the labels backwards — « Opus 160 » above « MP3 320 ».
     */
    @Test
    fun the_quality_sort_reads_the_class_and_the_rate_not_the_label() {
        val data = SettingsFixtures.sources().copy(
            sources = listOf(
                SettingsFixtures.source("deezer", "Deezer", "main", qualityClass = 40, kbps = 1411),
                SettingsFixtures.source("youtube", "YouTube", "fallback", rank = 1, quality = "Opus 160", qualityClass = 10, kbps = 160),
                SettingsFixtures.source("soundcloud", "SoundCloud", "fallback", rank = 2, quality = "MP3 320", qualityClass = 30, kbps = 320),
                SettingsFixtures.source("qobuz", "Qobuz", "fallback", rank = 3, quality = "FLAC 24", qualityClass = 40, kbps = 4608),
            ),
        )
        assertEquals(listOf("qobuz", "soundcloud", "youtube"), fallbacksByQuality(data).map { it.id })
        assertTrue(!fallbacksInQualityOrder(data))
        val sorted = data.copy(
            sources = data.sources.map {
                when (it.id) { "qobuz" -> it.copy(rank = 1L); "soundcloud" -> it.copy(rank = 2L); "youtube" -> it.copy(rank = 3L); else -> it }
            },
        )
        assertTrue("« Classer » hides once there is nothing to do", fallbacksInQualityOrder(sorted))
    }

    /**
     * One drag of the discovery level is ONE write: the value moves at once, and
     * the save waits for the hand to settle (450 ms, `lib/discovery.js`). It goes
     * to Accueil's store (`PUT /api/discover/prefs`), never to a device key: the
     * old code wrote `discover.level`, which the core refuses, so nothing saved.
     */
    @Test
    fun one_discovery_drag_saves_once() = runTest {
        val service = FakeSettingsService()
        val discovery = FakeDiscovery(stored = 0.35)
        val model = model(service, discovery = discovery)
        model.start()

        model.setDiscoveryLevel(0.2)
        model.setDiscoveryLevel(0.3)
        model.setDiscoveryLevel(0.55)
        assertEquals(0.55, model.state.discoveryLevel, 0.0001)
        assertTrue("nothing saved yet", discovery.writes.isEmpty())

        advanceTimeBy(SettingsModel.SETTLE_MS + 1)
        assertEquals("one write for the whole drag", listOf(0.55), discovery.writes)
        assertTrue("no device key written", service.writes.none { it.first == "discover.level" })
        assertEquals(null, model.state.discoveryPending)
    }

    /** Opening Découverte shows the level the person set (on Accueil or here), not 0.35. */
    @Test
    fun opening_discovery_reads_the_stored_level() = runTest {
        val discovery = FakeDiscovery(stored = 0.8)
        val model = model(FakeSettingsService(), discovery = discovery)
        model.open("discovery")
        assertEquals(0.8, model.state.discoveryLevel, 0.0001)
    }

    /** The server's answer wins (it clamps); a refusal says why and keeps the hand's value. */
    @Test
    fun the_kept_level_is_adopted_and_a_failure_says_so() = runTest {
        val toasts = mutableListOf<String>()
        val discovery = FakeDiscovery(stored = 0.35, kept = { 0.9 })
        val model = model(FakeSettingsService(), toasts = toasts, discovery = discovery)
        model.setDiscoveryLevel(0.95)
        advanceTimeBy(SettingsModel.SETTLE_MS + 1)
        assertEquals(0.9, model.state.discoveryLevel, 0.0001)

        val none = model(FakeSettingsService(), toasts = toasts, discovery = null)
        none.setDiscoveryLevel(0.4)
        advanceTimeBy(SettingsModel.SETTLE_MS + 1)
        assertEquals(1, toasts.size)
        assertEquals(0.4, none.state.discoveryLevel, 0.0001)
    }

    /** The prefetch count is 1…10, as the SPA's `setPrefetchCount` clamps it. */
    @Test
    fun the_prefetch_count_is_clamped() = runTest {
        val service = FakeSettingsService()
        val model = model(service)
        model.start()
        model.setPrefetchCount(0)
        assertEquals(1u, model.state.settings?.prefetchCount)
        model.setPrefetchCount(99)
        assertEquals(10u, model.state.settings?.prefetchCount)
    }

    /**
     * Opening « Assistance » builds the report — the screen DRAWS it, and the
     * share sheet reuses it. Before: only the share button built it, so the
     * counted memory and requests were never on screen (MQ2's journey could not
     * read them).
     */
    @Test
    fun opening_help_builds_the_report() = runTest {
        val service = FakeSettingsService()
        val model = model(service)
        model.open("help")
        val report = model.state.report
        assertNotNull("the report must exist without a tap on « Partager »", report)
        assertTrue(report!!.contains("diagnostic"))
        assertTrue("the report carries the counted memory", report.contains("mémoire comptée"))
        assertEquals("one build at open", 1, service.calls.count { it == "diagnosticReport" })
        // The share button keeps it: no second build, the same text.
        assertEquals(report, model.buildReport())
        assertEquals("the share did not rebuild", 1, service.calls.count { it == "diagnosticReport" })
        // Coming back to the screen reads the counters AGAIN: a stale report from
        // the first visit would be worse than none.
        model.open(null)
        model.open("help")
        assertEquals("a re-open rebuilds", 2, service.calls.count { it == "diagnosticReport" })
    }

    /**
     * The build is OFF the opening frame: `open` schedules it, and the report
     * lands when the frame's work is done (rule 2/rule 4 — a screen never waits
     * on work it does not need to paint). A `StandardTestDispatcher` is the
     * point: with an unconfined one the build would run inline and the first
     * assertion would already see the text.
     */
    @Test
    fun opening_help_does_not_block_on_the_report() = runTest {
        val service = FakeSettingsService()
        val dispatcher = StandardTestDispatcher(testScheduler)
        // A child of `backgroundScope`: a job poll still running when the test
        // ends is cancelled there, not advanced forever by runTest's final idle.
        val scope = CoroutineScope(Job(backgroundScope.coroutineContext[Job]) + dispatcher)
        scopes += scope
        val model = SettingsModel(service = service, scope = scope, io = dispatcher, toast = {})
        model.open("help")
        assertNull("the open returned before the build ran", model.state.report)
        advanceUntilIdle()
        assertNotNull("the report arrived once the build ran", model.state.report)
    }

    /** A member's 403 is not an error: the administrator's card simply is not drawn. */
    @Test
    fun a_member_sees_no_admin_card() = runTest {
        val service = FakeSettingsService()
        service.failures["serverSettings"] = IllegalStateException("403")
        val model = model(service)
        model.open("sources")
        assertNull(model.state.server)
        assertTrue("the cause is kept for the log, not shown as a card", model.state.serverFailure != null)
    }

    /** A member's *Sources* is the SPA's three requests: no admin card at all. */
    @Test
    fun a_member_asks_three_routes_and_sees_no_admin_card() = runTest {
        val service = FakeSettingsService(server = null, deezer = null, access = SettingsFixtures.access(admin = false))
        val model = model(service)
        model.open("sources")
        assertEquals(listOf("sources", "accounts", "access"), service.calls)
        assertNull(model.state.server)
    }

    /** The categories a person sees, and the filter that narrows them. */
    @Test
    fun the_menu_filters_without_a_route_or_a_request() = runTest {
        val service = FakeSettingsService()
        val model = model(service)
        model.start()
        val all = model.state.categories.flatMap { it.second }
        assertTrue(all.any { it.id == "appearance" })
        assertTrue("no admin page for a member", all.none { it.id == "users" })

        model.setQuery("decouverte")
        val found = model.state.categories.flatMap { it.second }
        assertEquals(listOf("discovery"), found.map { it.id })
    }

    // --- Nouveautés, Sources de découverte (admin) ------------------------

    /** An administrator's model with « Découverte » open: `/access` said admin. */
    private fun TestScope.adminOnDiscovery(
        releases: FakeReleases,
        toasts: MutableList<String> = mutableListOf(),
    ): SettingsModel {
        val model = model(FakeSettingsService(), toasts, releases = releases)
        model.open("sources")
        assertTrue("the fake's /access says admin", model.state.admin)
        model.open("discovery")
        return model
    }

    /** The kept answer paints at once, then ONE read replaces it. */
    @Test
    fun the_releases_cards_paint_from_the_copy_then_read_once() = runTest {
        val releases = FakeReleases(kept = releasesData(every = 6u), server = releasesData(every = 12u))
        val model = adminOnDiscovery(releases)
        assertEquals(listOf("read"), releases.calls)
        assertEquals(12u, model.state.releases?.every)
    }

    /** A member asks nothing: the routes are the administrator's. */
    @Test
    fun a_member_never_asks_for_the_releases_settings() = runTest {
        val releases = FakeReleases()
        val model = model(FakeSettingsService(), releases = releases)
        model.open("discovery")
        assertEquals(emptyList<String>(), releases.calls)
        assertNull(model.state.releases)
    }

    /** One control, one key; the server's clamp is what the card then shows. */
    @Test
    fun a_releases_field_sends_its_one_key_and_shows_the_servers_clamp() = runTest {
        val releases = FakeReleases()
        val model = adminOnDiscovery(releases)
        model.saveReleases(ReleaseSettingsChange(every = 500u))
        assertEquals(listOf(ReleaseSettingsChange(every = 500u)), releases.changes)
        assertEquals("the server clamps 500 h to 168 h", 168u, model.state.releases?.every)
        assertEquals(false, model.state.releasesSaving)
    }

    /** The switch moves in the same call; a refusal puts the server's back. */
    @Test
    fun a_refused_releases_switch_rolls_back_with_reglage_refuse() = runTest {
        val releases = FakeReleases().apply { refuse = true }
        val toasts = mutableListOf<String>()
        val model = adminOnDiscovery(releases, toasts)
        releases.calls.clear()
        model.saveReleases(ReleaseSettingsChange(ext = false))
        assertEquals(listOf("Réglage refusé"), toasts)
        assertEquals("save, then the server's own values", listOf("save", "read"), releases.calls)
        assertEquals(true, model.state.releases?.ext)
    }

    /** A key that is not 32 hexadecimal characters is not sent. */
    @Test
    fun a_malformed_lastfm_key_is_refused_before_any_request() = runTest {
        val releases = FakeReleases()
        val toasts = mutableListOf<String>()
        val model = adminOnDiscovery(releases, toasts)
        assertEquals(false, model.saveLastfmKey("abc"))
        assertEquals(listOf("Une clé API Last.fm compte 32 caractères hexadécimaux"), toasts)
        assertTrue(releases.changes.isEmpty())
        assertEquals(true, model.saveLastfmKey(" 0123456789abcdef0123456789ABCDEF "))
        assertEquals("0123456789abcdef0123456789ABCDEF", releases.changes.single().lastfmKey)
    }

    /**
     * « Vérifier maintenant » says « Vérification… » at once, then reads every
     * 2 s while the server's worker runs, and stops when it ends. Counted: one
     * check, then 3 reads for a pass that answers `running` twice.
     */
    @Test
    fun checking_now_polls_every_two_seconds_until_the_pass_ends() = runTest {
        val releases = FakeReleases()
        val model = adminOnDiscovery(releases)
        releases.calls.clear()
        releases.runningReads = 2
        model.checkReleases()
        assertEquals(true, model.state.releases?.running)
        assertEquals(listOf("check"), releases.calls)
        advanceTimeBy(SettingsModel.RELEASES_POLL_MS + 1)
        assertEquals(listOf("check", "read"), releases.calls)
        advanceTimeBy(2 * SettingsModel.RELEASES_POLL_MS + 1)
        assertEquals(listOf("check", "read", "read", "read"), releases.calls)
        assertEquals(false, model.state.releases?.running)
        advanceTimeBy(10 * SettingsModel.RELEASES_POLL_MS)
        assertEquals("no read once the pass ended", 4, releases.calls.size)
    }

    /** Leaving the page stops the reads (the web clears its interval on destroy). */
    @Test
    fun leaving_the_page_stops_the_releases_poll() = runTest {
        val releases = FakeReleases()
        val model = adminOnDiscovery(releases)
        releases.calls.clear()
        releases.runningReads = 100
        model.checkReleases()
        model.open(null)
        advanceTimeBy(10 * SettingsModel.RELEASES_POLL_MS)
        assertEquals(listOf("check"), releases.calls)
    }

    // --- Application Spotify du serveur ---------------------------------------

    /** « Serveur » reads the services for its administrator, and says why it could not. */
    @Test
    fun the_server_page_loads_the_spotify_app_for_an_administrator_only() = runTest {
        val service = FakeSettingsService().apply { failures["services"] = IllegalStateException("coupé") }
        val toasts = mutableListOf<String>()
        val model = model(service, toasts, role = true)
        model.start()
        model.open("server")
        assertNotNull(model.state.services.failure)
        service.failures.clear()
        model.retry("server")
        assertNull(model.state.services.failure)
        assertEquals(2, service.calls.count { it == "services" })

        service.failures["setSpotifyApp"] = IllegalStateException("coupé")
        model.saveSpotifyApp("0123456789abcdef0123456789abcdef")
        assertTrue("$toasts", toasts.single().startsWith("Application Spotify non enregistrée : "))

        val member = FakeSettingsService()
        model(member, role = false).run {
            start()
            open("server")
        }
        assertTrue("services" !in member.calls)
    }

    // --- Liens partagés -------------------------------------------------------

    /** Opening « Compte » lists the links in ONE request. */
    @Test
    fun the_account_page_lists_the_shared_links_in_one_request() = runTest {
        val links = FakeLinks()
        val model = model(FakeSettingsService(), links = links)
        model.open("account")
        assertEquals(listOf("list"), links.calls)
        assertEquals(listOf("a", "b"), model.state.links.data?.map { it.id })
    }

    /** A list that cannot load names its cause, and « Réessayer » asks again. */
    @Test
    fun a_shared_links_failure_names_its_cause_and_retries() = runTest {
        val links = FakeLinks().apply { failList = true }
        val model = model(FakeSettingsService(), links = links)
        model.open("account")
        assertNotNull(model.state.links.failure)
        links.failList = false
        model.loadSharedLinks()
        assertNull(model.state.links.failure)
        assertEquals(2, model.state.links.data?.size)
    }

    /** The row goes once the server cut the link; a refusal keeps it, with its cause. */
    @Test
    fun revoking_removes_the_row_only_once_the_server_cut_it() = runTest {
        val links = FakeLinks()
        val toasts = mutableListOf<String>()
        val model = model(FakeSettingsService(), toasts, links = links)
        model.open("account")
        model.revokeSharedLink("a")
        assertEquals(listOf("b"), model.state.links.data?.map { it.id })
        assertEquals("Lien révoqué", toasts.last())
        assertNull(model.state.revoking)

        links.refuseRevoke = true
        model.revokeSharedLink("b")
        assertEquals(listOf("b"), model.state.links.data?.map { it.id })
        assertTrue(toasts.last().startsWith("Révocation impossible"))
    }

    /**
     * Back from Spotify's consent page (`services.js`'s `visibilitychange`): ONE
     * read of the services, and only when a consent page was opened from here; a
     * plain resume costs 0 requests. The server's « linked » is what says relié.
     */
    @Test
    fun aResumeReadsTheServicesOnceAndOnlyAfterAConsentPage() = runTest {
        val service = FakeSettingsService()
        val toasts = mutableListOf<String>()
        val model = model(service, toasts)
        model.onResumed()
        assertEquals("a resume without a consent page asks nothing", 0, service.calls.count { it == "services" })

        model.linkService("spotify")
        assertEquals(listOf("https://accounts.spotify.com/authorize?x=1"), model.pendingLink.map { it.url })
        service.services = service.services.copy(
            services = service.services.services.map { if (it.id == "spotify") it.copy(linked = true, account = "léa") else it },
        )
        model.onResumed()
        model.onResumed()
        assertEquals(1, service.calls.count { it == "services" })
        assertEquals(listOf("Compte Spotify relié"), toasts)
        assertTrue(model.state.services.data!!.services.first { it.id == "spotify" }.linked)
    }

    /** `MyAccounts.svelte#link`: the toast says what the link starts, default or not. */
    @Test
    fun aDeezerLinkSaysWhetherItImports() = runTest {
        val service = FakeSettingsService(accounts = SettingsFixtures.accounts(listOf(SettingsFixtures.account(isDefault = true))))
        val toasts = mutableListOf<String>()
        val model = model(service, toasts)
        model.linkDeezer("arl-from-the-login", mode = "browser")
        service.accounts = SettingsFixtures.accounts(listOf(SettingsFixtures.account(isDefault = false)))
        model.linkDeezer("arl-2")
        assertEquals(
            listOf(
                "Compte Deezer relié : import de tes artistes et titres aimés",
                "Compte Deezer relié. Tes favoris restent synchronisés avec ta plateforme par défaut",
            ),
            toasts,
        )
        assertEquals(listOf("linkDeezer", "linkDeezer"), service.calls.filter { it == "linkDeezer" })
    }

    /**
     * Any other source's account (`MyAccounts.svelte#linkOther`): the credential
     * goes to the server, trimmed, and stays out of the state, refused or not;
     * the form closes on a link only.
     */
    @Test
    fun aSourceIsLinkedWithACredentialTheStateNeverHolds() = runTest {
        val service = FakeSettingsService()
        val toasts = mutableListOf<String>()
        val model = model(service, toasts)
        var linked = 0
        service.failLinkSource = IllegalStateException("Ma discothèque refuse cet identifiant.")
        model.linkSource(SettingsFixtures.shelf, " s3cret ") { linked++ }
        assertEquals(0, linked)
        assertEquals(1, toasts.size)
        service.failLinkSource = null
        model.linkSource(SettingsFixtures.shelf, " s3cret ") { linked++ }
        assertEquals(1, linked)
        assertEquals("Compte Ma discothèque relié", toasts.last())
        assertEquals(List(2) { "shelf" to "s3cret" }, service.secrets)
        model.linkSource(SettingsFixtures.shelf, "  ")
        assertEquals("a blank one sends nothing", 2, service.secrets.size)
        assertTrue("s3cret" !in model.state.toString() && toasts.none { "s3cret" in it })
    }

    /** « Se connecter avec mon compte Deezer » on the admin card: the server's ARL, then a forced check. */
    @Test
    fun theAdminLoginBecomesTheServersArl() = runTest {
        val service = FakeSettingsService()
        val toasts = mutableListOf<String>()
        val model = model(service, toasts)
        model.saveDeezerLogin("arl-from-the-login")
        assertEquals(listOf("saveDeezerArl", "deezerStatus"), service.calls.filter { it == "saveDeezerArl" || it == "deezerStatus" })
        assertEquals(listOf("Compte Deezer connecté"), toasts)
    }

    /**
     * « Relier YouTube Music »: an empty paste says so with 0 requests; a refusal
     * stays under the field with the server's reason and the form open; a link is
     * ONE call that brings both cards' lists back, then closes the form.
     */
    @Test
    fun youtubeHeadersAreOneCallAndARefusalStaysUnderTheField() = runTest {
        val service = FakeSettingsService()
        service.services = service.services.copy(
            services = service.services.services.map { if (it.id == "youtube") it.copy(linked = false, account = null) else it },
        )
        val toasts = mutableListOf<String>()
        val model = model(service, toasts)
        model.linkService("youtube")
        assertTrue(model.state.youtubeOpen)
        model.connectYoutube("   ")
        assertEquals("Colle les en-têtes de la requête.", model.state.youtubeError)
        assertEquals(0, service.calls.count { it == "connectYoutube" })

        service.failures["connectYoutube"] = IllegalArgumentException("Ces en-têtes ne donnent pas accès à YouTube Music.")
        model.connectYoutube("cookie: x")
        assertTrue(model.state.youtubeOpen)
        assertTrue(model.state.youtubeError!!.contains("Ces en-têtes ne donnent pas accès"))

        service.failures.clear()
        model.connectYoutube("cookie: SAPISID=x\nx-goog-authuser: 0")
        assertEquals(2, service.calls.count { it == "connectYoutube" })
        assertEquals(false, model.state.youtubeOpen)
        assertEquals(null, model.state.youtubeError)
        assertTrue(model.state.services.data!!.services.first { it.id == "youtube" }.linked)
        assertTrue(model.state.accounts.data!!.accounts.any { it.provider == "youtube" })
        assertEquals(listOf("YouTube Music relié"), toasts)
    }

    /** The picker's bounded reads are not spent in the background. */
    @Test
    fun thePickerReadsNothingInTheBackground() = runTest {
        val service = FakeSettingsService()
        val model = model(service, mutableListOf())
        model.openPicker(SettingsFixtures.account())
        val picker = model.state.picker!!
        service.refreshingReads = 100
        picker.start()
        try {
            NzForeground.report(false)
            advanceTimeBy(AccountPickerModel.POLL_MS * 30)
            assertEquals("away (old: 21)", 1, service.calls.count { it == "accountItems:artists" })
            NzForeground.report(true)
            advanceTimeBy(1)
            assertEquals("one read at once", 2, service.calls.count { it == "accountItems:artists" })
            advanceTimeBy(AccountPickerModel.POLL_MS * 30)
            assertEquals(1 + AccountPickerModel.MAX_POLLS, service.calls.count { it == "accountItems:artists" })
        } finally {
            NzForeground.report(true)
            picker.close()
        }
    }

    /**
     * « Choisir ce qui est importé »: the listing is read while the server
     * lists again, every 1.5 s and 20 times at most, never after the sheet
     * closed; a tick is ONE write that shows at once; « Tout cocher » sends
     * only the filtered items that change, in one request; a refusal puts the
     * box back and says why. Measured: 21 reads for a listing that never ends
     * (1 + 20), 0 after close.
     */
    @Test
    fun thePickerPollsBoundedTicksOptimisticallyAndPutsARefusalBack() = runTest {
        val service = FakeSettingsService()
        val toasts = mutableListOf<String>()
        val model = model(service, toasts)
        val account = SettingsFixtures.account()
        model.openPicker(account)
        val picker = model.state.picker!!
        assertEquals(listOf("artists", "albums"), picker.state.kinds)

        service.refreshingReads = 100
        picker.start()
        assertEquals(1, service.calls.count { it == "accountItems:artists" })
        advanceTimeBy(AccountPickerModel.POLL_MS * 30)
        assertEquals(1 + AccountPickerModel.MAX_POLLS, service.calls.count { it == "accountItems:artists" })
        assertEquals("2 / 3", "${picker.state.onCount} / ${picker.state.all.size}")

        // A tick: on at once, one write naming that item.
        val justice = picker.state.all.first { it.reference == "75" }
        service.writeGate = CompletableDeferred()
        picker.toggle(justice)
        assertTrue(picker.state.all.first { it.reference == "75" }.on)
        assertTrue("75" in picker.state.pending)
        picker.toggle(picker.state.all.first { it.reference == "75" })
        assertEquals("a tap during the write is not a second write", 1, service.calls.count { it == "setAccountItems" })
        service.writeGate!!.complete(Unit)
        assertTrue(picker.state.pending.isEmpty())
        assertTrue("an import started: it is in the library", picker.state.all.first { it.reference == "75" }.inLibrary)

        // « Filtrer » folds accents; « Tout décocher » sends the shown ones only.
        picker.filter("emilie")
        assertEquals(listOf("80"), picker.state.shown.map { it.reference })
        picker.setAll(false)
        assertEquals("items:artists:false" to "80", service.writes.last())
        picker.filter("")

        // A refusal: the box comes back, with the cause.
        service.failures["setAccountItems"] = IllegalStateException("Ce compte ne répond plus.")
        picker.toggle(picker.state.all.first { it.reference == "27" })
        val daft = picker.state.all.first { it.reference == "27" }
        assertTrue(daft.on && daft.inLibrary)
        assertTrue(toasts.last().contains("Ce compte ne répond plus."))

        // An artist one dislikes: « Tout cocher » leaves it, its own row follows it.
        service.failures.clear()
        service.listings["artists"] = listOf(
            SettingsFixtures.item("75", "Justice", on = false),
            SettingsFixtures.item("90", "Muse", on = false, disliked = true),
        )
        service.refreshingReads = 0
        picker.retry()
        picker.setAll(true)
        assertEquals("items:artists:true" to "75", service.writes.last())
        picker.toggle(picker.state.all.first { it.reference == "90" })
        assertEquals("items:artists:true" to "90", service.writes.last())
        assertTrue(picker.state.all.first { it.reference == "90" }.let { it.on && !it.disliked })

        // Another tab reads its own kind once; closing stops every read.
        picker.pick("albums")
        assertEquals(1, service.calls.count { it == "accountItems:albums" })
        model.closePicker()
        assertNull(model.state.picker)
        val reads = service.calls.count { it.startsWith("accountItems") }
        advanceTimeBy(AccountPickerModel.POLL_MS * 5)
        assertEquals(reads, service.calls.count { it.startsWith("accountItems") })
    }

    /** A broken account opens no sheet; a failed read says why and « Réessayer » asks for a fresh listing. */
    @Test
    fun aFailedListingSaysWhyAndRetriesFresh() = runTest {
        val service = FakeSettingsService()
        val model = model(service)
        model.openPicker(SettingsFixtures.account(status = "broken"))
        assertNull(model.state.picker)
        model.openPicker(SettingsFixtures.account())
        val picker = model.state.picker!!
        service.failures["accountItems:artists"] = IllegalStateException("Deezer n'a pas répondu.")
        picker.start()
        assertTrue(picker.state.listing.error!!.contains("Deezer n'a pas répondu."))
        service.failures.clear()
        picker.retry()
        assertEquals(1, service.calls.count { it == "accountItems:artists:fresh" })
        assertNull(picker.state.listing.error)
        assertEquals(3, picker.state.all.size)
    }

    // -- finding 12: the server card, cached THEN fresh ----------------------

    /**
     * The administrator's server card paints the device's copy, then the
     * server's answer REPLACES it. Before, `cachedServerSettings() ?:
     * serverSettings()` never asked the server again once a copy existed
     * (measured on the old code: 0 `serverSettings` calls, quota 12.5 — the
     * copy; now 1 call and 50 — the server's).
     */
    @Test
    fun the_server_card_paints_the_copy_then_the_fresh_answer_replaces_it() = runTest {
        val service = FakeSettingsService()
        service.keepCopies() // the copy says 12.5 GB
        service.server = SettingsFixtures.serverSettings(quota = 50.0) // the web changed it since
        val model = model(service)
        model.open("sources")

        assertEquals("the server was asked even with a copy", 1, service.calls.count { it == "serverSettings" })
        assertEquals("the fresh answer won", 50.0, model.state.server?.uploadQuotaGb ?: -1.0, 0.0)
        assertTrue("and it is not flagged as the copy", !model.state.serverStale)
        assertEquals("the provider's verdict is asked once the card is known", 1, service.calls.count { it == "deezerStatus" })
    }

    /** A dead link keeps the copy and flags it, instead of emptying the card. */
    @Test
    fun a_failed_server_read_keeps_the_copy_and_flags_it() = runTest {
        val service = FakeSettingsService()
        service.keepCopies()
        service.failures["serverSettings"] = IllegalStateException("Hors ligne")
        val model = model(service)
        model.open("sources")

        assertEquals(12.5, model.state.server?.uploadQuotaGb ?: -1.0, 0.0)
        assertTrue("« Hors ligne · version mémorisée »", model.state.serverStale)
        assertNull(model.state.serverFailure)
    }

    // -- finding 10: the polls survive a blip ---------------------------------

    /**
     * An import's progress keeps being read through a failed read. Before, the
     * loop did `return@launch` on the first failure and « Import en cours… »
     * froze until the page was reopened (measured on the old code: 1 read of
     * `accounts` in 4.7 s, then none, and no cause). Now the cause is shown, the
     * next read comes 3 s later (backoff, not a storm), and the loop ends only
     * when no account runs.
     */
    @Test
    fun an_import_poll_survives_a_failed_read_and_says_why() = runTest {
        val service = FakeSettingsService()
        val model = model(service)
        model.open("sources")
        model.importNow(model.state.accounts.data!!.accounts.first())
        assertTrue(model.state.accounts.data!!.accounts.first().runningPhase != null)
        service.calls.clear()
        service.failures["accounts"] = IllegalStateException("Hors ligne")

        advanceTimeBy(SettingsModel.IMPORT_POLL_MS + 100) // t = 1.6 s
        assertEquals(1, service.calls.count { it == "accounts" })
        assertEquals(SettingsModel.POLL_LAG_PREFIX + "Hors ligne", model.state.importsLag)
        assertTrue("the last numbers stay", model.state.accounts.data!!.accounts.first().runningPhase != null)

        advanceTimeBy(2_000) // t = 3.6 s: backed off to 3 s
        assertEquals(1, service.calls.count { it == "accounts" })
        advanceTimeBy(1_100) // t = 4.7 s
        assertEquals("the read came back (old code: never)", 2, service.calls.count { it == "accounts" })

        // The link is back and the import has ended on the server.
        service.failures.remove("accounts")
        service.accounts = SettingsFixtures.accounts()
        advanceTimeBy(6_000) // t = 10.7 s: the third read was due at 10.5 s
        assertEquals(3, service.calls.count { it == "accounts" })
        assertNull("the cause left with the answer", model.state.importsLag)
        assertNull(model.state.accounts.data!!.accounts.first().runningPhase)
        advanceTimeBy(60_000)
        assertEquals("a finished import is not read again", 3, service.calls.count { it == "accounts" })
    }

    /**
     * « Importer maintenant » is the SPA's `importNow`: `{}` (no `kinds`), then
     * `schedule(true)` — ONE read 1.5 s later even when the answer already says
     * the import is over (an import refused at once, the real bench's case: no
     * ARL). The old code sent the account's whole `kinds` list and never read
     * again (contract `settings/accounts-import`: 2 requests).
     */
    @Test
    fun an_import_is_followed_once_even_when_it_ended_at_once() = runTest {
        val service = FakeSettingsService()
        service.importRuns = false
        val model = model(service)
        model.open("sources")
        service.calls.clear()
        model.importNow(model.state.accounts.data!!.accounts.first())
        assertEquals(listOf(emptyList<String>()), service.importKinds)
        assertEquals(0, service.calls.count { it == "accounts" })

        advanceTimeBy(SettingsModel.IMPORT_POLL_MS + 100)
        assertEquals("the one follow-up read", 1, service.calls.count { it == "accounts" })
        advanceTimeBy(60_000)
        assertEquals("nothing runs: no more reads", 1, service.calls.count { it == "accounts" })
    }

    /**
     * `MyAccounts.svelte#announce`: an import that ends with something new says
     * so once and the library follows; one that brought nothing only says so.
     */
    @Test
    fun an_import_that_ends_is_announced_and_the_library_follows() = runTest {
        val service = FakeSettingsService()
        val toasts = mutableListOf<String>()
        val model = model(service, toasts)
        model.open("sources")
        model.importNow(model.state.accounts.data!!.accounts.first())
        advanceTimeBy(SettingsModel.IMPORT_POLL_MS + 100)
        assertTrue("still running: nothing said", toasts.isEmpty())

        val ended = SettingsFixtures.account().copy(lastAdded = listOf(uniffi.nz_ffi.CountData("tracks", 3u)))
        service.accounts = SettingsFixtures.accounts(listOf(ended))
        advanceTimeBy(60_000)
        assertEquals(listOf("Import Deezer terminé : 3 titres ajoutés"), toasts)
        assertEquals("the hearts and the playlists, once", 1, service.calls.count { it == "importLanded" })

        // An import over inside its own answer, with nothing new.
        service.importRuns = false
        service.accounts = SettingsFixtures.accounts()
        model.importNow(model.state.accounts.data!!.accounts.first())
        advanceTimeBy(60_000)
        assertEquals("Import Deezer terminé : rien de nouveau", toasts.last())
        assertEquals(1, service.calls.count { it == "importLanded" })
    }

    /**
     * ONE loop for the imports: a second start joins the running one. Before,
     * each `pollImports()` launched its own loop (measured on the old code: 2
     * reads per tick after two starts; now 1).
     */
    @Test
    fun two_import_starts_are_one_poll() = runTest {
        val service = FakeSettingsService()
        val model = model(service)
        model.open("sources")
        val account = model.state.accounts.data!!.accounts.first()
        model.importNow(account)
        model.importNow(account)
        service.calls.clear()

        advanceTimeBy(SettingsModel.IMPORT_POLL_MS + 100)
        assertEquals(1, service.calls.count { it == "accounts" })
    }

    /**
     * « Vérification… » survives a failed status read. Before, the loop did
     * `?: break` and the button stayed on « Vérification… » for good (measured
     * on the old code: `[check, read]`, `running = true` forever). Now: the cause,
     * the next read 4 s later (2 s doubled), and the end when the server says so.
     */
    @Test
    fun a_releases_check_survives_a_failed_read() = runTest {
        val releases = FakeReleases()
        val model = adminOnDiscovery(releases)
        releases.calls.clear()
        releases.runningReads = 1
        releases.failReads = 1
        model.checkReleases()

        advanceTimeBy(SettingsModel.RELEASES_POLL_MS + 100) // t = 2.1 s
        assertEquals(listOf("check", "read"), releases.calls)
        assertEquals(true, model.state.releases?.running)
        assertEquals(SettingsModel.POLL_LAG_PREFIX + "Hors ligne", model.state.releasesLag)

        advanceTimeBy(3_000) // t = 5.1 s: backed off to 4 s
        assertEquals(2, releases.calls.size)
        advanceTimeBy(1_000) // t = 6.1 s
        assertEquals(listOf("check", "read", "read"), releases.calls)
        assertNull(model.state.releasesLag)
        assertEquals("still running for one more read", true, model.state.releases?.running)

        advanceTimeBy(SettingsModel.RELEASES_POLL_MS) // t = 8.1 s
        assertEquals(4, releases.calls.size)
        assertEquals(false, model.state.releases?.running)
        advanceTimeBy(60_000)
        assertEquals("no read once the pass ended", 4, releases.calls.size)
    }

    /** G8: the order painted last is the one the server ends with, whatever the taps. */
    @Test
    fun a_second_order_during_the_first_is_sent_too() = runTest {
        val service = FakeSettingsService()
        val model = model(service)
        model.open("sources")
        val gate = CompletableDeferred<Unit>()
        service.orderGate = gate

        model.saveSourceOrder(listOf("youtube", "deezer", "qobuz"))
        model.saveSourceOrder(listOf("youtube", "qobuz", "deezer"))
        model.saveSourceOrder(listOf("qobuz", "youtube", "deezer"))
        assertEquals("qobuz", model.state.sources.data?.main)
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(
            "the first, already on its way, then the last",
            listOf(listOf("youtube", "deezer", "qobuz"), listOf("qobuz", "youtube", "deezer")),
            service.orders,
        )
        assertEquals("qobuz", model.state.sources.data?.main)
        assertEquals(false, model.state.busy)
    }

    /** G8: refused, the card goes back to what the server holds, not to the tap before. */
    @Test
    fun refused_orders_put_the_servers_order_back() = runTest {
        val service = FakeSettingsService()
        val toasts = mutableListOf<String>()
        val model = model(service, toasts)
        model.open("sources")
        val before = model.state.sources.data
        val gate = CompletableDeferred<Unit>()
        service.orderGate = gate
        service.orderFailures += listOf(IllegalStateException("non"), IllegalStateException("non"))
        model.saveSourceOrder(listOf("youtube", "deezer", "qobuz"))
        model.saveSourceOrder(listOf("qobuz", "youtube", "deezer"))
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(before, model.state.sources.data)
        assertEquals(2, toasts.size)
    }

    /** G7: closing the sheet, or the screen, never takes a tick's request back. */
    @Test
    fun a_write_outlives_the_sheet_and_the_screen() = runTest {
        val service = FakeSettingsService()
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val screen = CoroutineScope(Job(backgroundScope.coroutineContext[Job]) + dispatcher)
        val process = CoroutineScope(Job(backgroundScope.coroutineContext[Job]) + dispatcher)
        val toasts = mutableListOf<String>()
        val model = SettingsModel(
            service = service,
            scope = screen,
            io = dispatcher,
            toast = { toasts += it },
            writes = process,
        )
        model.openPicker(SettingsFixtures.account())
        val picker = model.state.picker!!
        picker.start()
        service.writeGate = CompletableDeferred()
        picker.toggle(picker.state.all.first { it.reference == "75" })
        val order = CompletableDeferred<Unit>()
        service.orderGate = order
        service.orderFailures += IllegalStateException("disque plein")
        model.saveSourceOrder(listOf("youtube", "deezer", "qobuz"))
        model.closePicker()
        screen.cancel()
        service.writeGate!!.complete(Unit)
        order.complete(Unit)
        advanceUntilIdle()
        assertTrue("the tick was answered", picker.state.pending.isEmpty())
        assertEquals("a refusal is still said", 1, toasts.size)
    }

    /**
     * « Retirer » tapped down a list: every row leaves at its tap and every write
     * is sent, one after the other. The second was ignored while the first was on
     * its way. A refused one comes back, alone.
     */
    @Test
    fun removingSeveralDislikesInARowDropsNone() = runTest {
        val service = FakeSettingsService()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        service.dislikeGate = gate
        service.failures["setDisliked id-2"] = IllegalStateException("refus")
        val toasts = mutableListOf<String>()
        val model = model(service, toasts)
        val rows = (0..2).map { DislikesListTest.row(it) }
        rows.forEach(model::undislike)
        assertEquals("each at its tap", rows.map { it.key }, model.hiddenDislikes.toList())
        assertEquals("one write at a time", listOf(rows[0].id), service.dislikeWrites)
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(rows.map { it.id }, service.dislikeWrites)
        assertEquals(rows.take(2).map { it.key }, model.hiddenDislikes.toList())
        assertEquals(1, toasts.size)
    }

    /** A chip whose write is on its way does not turn back when `/access` lands meanwhile. */
    @Test
    fun a_read_landing_during_a_member_write_keeps_the_chip() = runTest {
        val service = FakeSettingsService()
        service.keepCopies()
        val read = CompletableDeferred<Unit>()
        val write = CompletableDeferred<Unit>()
        service.accessGate = read
        service.writeGate = write
        val model = model(service)
        model.open("sources")
        fun members() = model.state.access.data!!.groups.single().members.map { it.id }
        assertEquals(listOf("u2"), members())
        model.toggleGroupMember("g1", uniffi.nz_ffi.PersonData("u2", "Léo"))
        read.complete(Unit)
        assertFalse("the server answered", model.state.access.stale)
        assertEquals("still out", emptyList<String>(), members())
        write.complete(Unit)
        assertEquals(emptyList<String>(), members())
    }

    /** A refresh that fails after a grant was given keeps the grant, not the copy it started from. */
    @Test
    fun a_failed_refresh_keeps_a_grant_given_meanwhile() = runTest {
        val service = FakeSettingsService()
        service.keepCopies()
        val read = CompletableDeferred<Unit>()
        service.accessGate = read
        service.accessFailure = IllegalStateException("hors ligne")
        val model = model(service)
        model.open("sources")
        val account = model.state.access.data!!.providers.first { it.accounts.isNotEmpty() }
        fun grants() = model.state.access.data!!.providers.first { it.id == account.id }.accounts.first().grants
        val before = grants()
        model.setGrants(account.id, account.accounts.first().id, "stream", listOf("u:u9"))
        val given = grants()
        assertTrue("the grant shows", given != before)
        read.complete(Unit)
        assertTrue("the refresh failed", model.state.access.stale)
        assertEquals(given, grants())
    }

    /** The verdict asked at the opening never lands over the test of a newer ARL. */
    @Test
    fun the_openings_verdict_never_covers_a_newer_test() = runTest {
        val service = FakeSettingsService()
        service.deezer = SettingsFixtures.deezerStatus(ok = false)
        val gate = CompletableDeferred<Unit>()
        service.statusGate = gate
        val model = model(service)
        model.open("sources")
        service.deezer = SettingsFixtures.deezerStatus(ok = true)
        model.saveDeezerArl("a".repeat(64))
        assertEquals(true, model.state.deezer?.ok)
        gate.complete(Unit)
        assertEquals("the new credential's verdict stays", true, model.state.deezer?.ok)
        assertFalse(model.state.deezerChecking)
    }
}

/** A releases status as `neezer/releases.py#status` answers it. */
internal fun releasesData(
    every: UInt = 6u,
    on: Boolean = true,
    running: Boolean = false,
    lastError: String = "",
    extError: String = "",
): ReleaseSettingsData = ReleaseSettingsData(
    on = on,
    every = every,
    window = 14u,
    close = 3u,
    listened = 30u,
    watched = 120u,
    favourites = 4u,
    links = 8u,
    asked = 120u,
    releases = 64u,
    running = running,
    lastRun = "2026-11-18T06:00:00",
    lastError = lastError,
    ext = true,
    lastfm = false,
    foundListenbrainz = 12u,
    foundLastfm = 5u,
    extError = extError,
)

/** One row of « Liens partagés ». */
internal fun sharedLink(id: String, title: String = "Titre $id", artist: String = "Les Voisins du dessus"): SharedLinkData =
    SharedLinkData(
        id = id,
        url = "https://neezer.example/t/$id",
        title = title,
        artist = artist,
        cover = null,
        trackId = "track-$id",
        expiry = "Expire le 3 janvier 2027",
        listened = "Écouté le 1 déc.",
    )
