package fr.neezer.mobile.feature.playlist

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.nz_ffi.NzException
import uniffi.nz_ffi.PlaylistMember
import uniffi.nz_ffi.PlaylistRole
import uniffi.nz_ffi.PlaylistVersionProbe

/**
 * The live probe of a shared list (`Playlist.svelte#probe`, `probeDecision`),
 * counted in requests on the test's virtual clock — never a sleep.
 */
class PlaylistProbeTest {

    private var scope: CoroutineScope? = null

    @After
    fun tearDown() {
        scope?.cancel()
    }

    /** `runTest` drains the virtual clock at its end: the probe loop must be gone by then. */
    private fun probeTest(body: suspend TestScope.() -> Unit) = runTest {
        try {
            body()
        } finally {
            scope?.cancel()
        }
    }

    private fun TestScope.model(service: FakePlaylistService): PlaylistModel {
        val own = CoroutineScope(StandardTestDispatcher(testScheduler)).also { scope = it }
        return PlaylistModel(
            service = service,
            player = FakePlayer(),
            sharer = FakeSharer(),
            scope = own,
            io = Dispatchers.Unconfined,
            toast = { _, _ -> },
            clock = { testScheduler.currentTime },
            writeScope = own,
            changedElsewhere = { 0L },
        )
    }

    private fun shared(version: UInt = 1u, members: UInt = 1u) = PlaylistFixtures.page(
        rows = FakeRows(PlaylistFixtures.tracks(20)),
        meta = PlaylistFixtures.meta(version = version, membersVersion = members),
        members = listOf(
            PlaylistFixtures.owner(),
            PlaylistMember("u2", "camille", PlaylistRole.EDITOR, null),
        ),
    )

    private fun probe(version: UInt, members: UInt = 1u, by: String? = "camille") =
        PlaylistVersionProbe(version, members, 20u, by, "2026-12-03T10:00:00")

    private fun FakePlaylistService.versions() = calls.count { it == "version" }

    @Test
    fun aSoloListIsNeverProbed() = probeTest {
        val service = FakePlaylistService(page = PlaylistFixtures.page(rows = FakeRows(PlaylistFixtures.tracks(5))))
        val model = model(service)
        model.start("pl-1")
        model.startProbing()
        advanceTimeBy(PlaylistModel.PROBE_EVERY_MS * 4 + 1)
        assertEquals(0, service.versions())
    }

    @Test
    fun aSharedListIsProbedEveryThirtySecondsAndAnUnchangedOneLoadsNothing() = probeTest {
        val service = FakePlaylistService(page = shared()).apply { probe = probe(1u) }
        val model = model(service)
        model.start("pl-1")
        runCurrent()
        val pages = service.calls.count { it == "playlist" }
        model.startProbing()
        advanceTimeBy(PlaylistModel.PROBE_EVERY_MS - 1)
        assertEquals(0, service.versions())
        advanceTimeBy(2)
        assertEquals(1, service.versions())
        advanceTimeBy(PlaylistModel.PROBE_EVERY_MS * 2)
        assertEquals(3, service.versions())
        assertEquals("no reload for an unchanged list", pages, service.calls.count { it == "playlist" })

        // In the background: nothing.
        model.stopProbing()
        advanceTimeBy(PlaylistModel.PROBE_EVERY_MS * 3)
        assertEquals(3, service.versions())
    }

    @Test
    fun aChangeIsTakenAtOnceWhenNobodyIsEditing() = probeTest {
        val service = FakePlaylistService(page = shared())
        val model = model(service)
        model.start("pl-1")
        runCurrent()
        service.probe = probe(2u)
        service.page = shared(version = 2u)
        model.startProbing()
        advanceTimeBy(PlaylistModel.PROBE_EVERY_MS + 1)
        runCurrent()
        assertEquals(2u, model.state.value.page?.meta?.version)
        assertNull(model.state.value.changedBy)
    }

    @Test
    fun aChangeDuringAnEditIsThePillThenOneTapLoadsIt() = probeTest {
        val service = FakePlaylistService(page = shared())
        val model = model(service)
        model.start("pl-1")
        runCurrent()
        model.toggleEdit()
        service.probe = probe(2u)
        service.page = shared(version = 2u)
        model.startProbing()
        advanceTimeBy(PlaylistModel.PROBE_EVERY_MS + 1)
        runCurrent()
        assertEquals("camille", model.state.value.changedBy)
        assertEquals(1u, model.state.value.page?.meta?.version)

        model.refreshChanged()
        runCurrent()
        assertEquals(2u, model.state.value.page?.meta?.version)
        assertNull(model.state.value.changedBy)
    }

    @Test
    fun aMembersChangeRereadsTheMembersOnly() = probeTest {
        val service = FakePlaylistService(page = shared()).apply { probe = probe(1u, members = 2u) }
        val model = model(service)
        model.start("pl-1")
        runCurrent()
        val pages = service.calls.count { it == "playlist" }
        model.startProbing()
        advanceTimeBy(PlaylistModel.PROBE_EVERY_MS + 1)
        runCurrent()
        assertEquals(1, service.calls.count { it == "members" })
        assertEquals(pages, service.calls.count { it == "playlist" })
        assertEquals(2u, model.state.value.page?.meta?.membersVersion)
    }

    @Test
    fun comingBackProbesAtOnceOnlyIfTheLastProbeIsTenSecondsOld() = probeTest {
        val service = FakePlaylistService(page = shared()).apply { probe = probe(1u) }
        val model = model(service)
        model.start("pl-1")
        runCurrent()
        model.startProbing()
        advanceTimeBy(PlaylistModel.PROBE_EVERY_MS + 1)
        assertEquals(1, service.versions())
        model.stopProbing()
        advanceTimeBy(PlaylistModel.PROBE_FOCUS_AGE_MS / 2)
        model.startProbing()
        runCurrent()
        assertEquals("a probe 5 s old is enough", 1, service.versions())
        model.stopProbing()
        advanceTimeBy(PlaylistModel.PROBE_FOCUS_AGE_MS)
        model.startProbing()
        runCurrent()
        assertEquals(2, service.versions())
    }

    @Test
    fun aListThatWentAwayLeavesThePage() = probeTest {
        val service = FakePlaylistService(page = shared()).apply {
            probeFailure = NzException.Server(404u, "introuvable")
        }
        val model = model(service)
        model.start("pl-1")
        runCurrent()
        model.startProbing()
        advanceTimeBy(PlaylistModel.PROBE_EVERY_MS + 1)
        assertTrue(model.state.value.gone)
    }

    @Test
    fun theEditMomentReadsLikeTheWeb() {
        val now = java.time.ZonedDateTime.of(2026, 12, 3, 18, 0, 0, 0, java.time.ZoneId.of("Europe/Paris"))
        assertEquals("aujourd'hui à 14:02", editMoment("2026-12-03T14:02:00", now))
        assertEquals("18 nov. à 10:00", editMoment("2026-11-18T10:00:00", now))
        assertEquals("aujourd'hui à 11:00", editMoment("2026-12-03T10:00:00Z", now))
        assertEquals("", editMoment("hier", now))
        assertEquals("1 titre privé ne sera pas visible par les autres.", privateNote(1))
        assertEquals("3 titres privés ne seront pas visibles par les autres.", privateNote(3))
    }
}
