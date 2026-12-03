package fr.neezer.mobile.feature.search

import fr.neezer.mobile.bridge.EpisodePanelRequests
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import uniffi.nz_ffi.AppLink

/**
 * `Search.svelte#pickPassage`: a passage plays its episode at that moment and
 * opens the show on the episode's transcript. It used to toast « La lecture
 * d'un passage arrive avec le lot MB13. » and do nothing else.
 */
class PickPassageTest {

    @Test
    fun aPassagePlaysAtItsMomentAndOpensItsShowOnTheTranscript() {
        val player = FakeSearchPlayer()
        val visited = mutableListOf<AppLink>()
        val hit = SearchFixtures.transcript().copy(episodeId = "ep-9", channelId = "show-3", startS = 754u)

        pickPassage(hit, player) { visited += it }

        assertEquals(listOf("ep-9" to 754.0), player.passages)
        assertEquals(listOf<AppLink>(AppLink.Podcast("show-3")), visited)
        // Taken once, by the show it names.
        assertNull(EpisodePanelRequests.take("show-other"))
        assertEquals(EpisodePanelRequests.Request("show-3", "ep-9", 754.0), EpisodePanelRequests.take("show-3"))
        assertNull(EpisodePanelRequests.take("show-3"))
    }

    /** A hit whose show the answer did not name still plays, and opens nothing. */
    @Test
    fun aPassageWithNoShowOnlyPlays() {
        val player = FakeSearchPlayer()
        val visited = mutableListOf<AppLink>()
        pickPassage(SearchFixtures.transcript().copy(channelId = ""), player) { visited += it }
        assertEquals(1, player.passages.size)
        assertEquals(emptyList<AppLink>(), visited)
    }
}
