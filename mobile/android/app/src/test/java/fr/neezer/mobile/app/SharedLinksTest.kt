package fr.neezer.mobile.app

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.nz_ffi.TrackRow

/**
 * The share sheet's door, on the JVM: what a shared text becomes, and how many
 * requests it costs. The text reading itself (`nz_shared_youtube_video`,
 * `nz_shared_url`) is Rust's and tested there (`links::share`, 4 tests over 31
 * shared forms); here the two are faked with the same verdicts, so this test
 * proves the ROUTING: a video plays and opens the player with ONE fetch, a
 * known link opens its page, anything else says why, and nothing is fetched
 * when nobody is signed in.
 */
class SharedLinksTest {

    private class Bench(
        var blockedBy: String? = null,
        var failure: Exception? = null,
    ) {
        val fetched = mutableListOf<String>()
        val played = mutableListOf<TrackRow>()
        val links = mutableListOf<String>()
        val toasts = mutableListOf<String>()
        var playerOpened = 0

        val door = SharedLinks(
            // Unconfined: the launched fetch runs to its end inside `handle`.
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            videoId = { text ->
                Regex("youtu\\.be/([A-Za-z0-9_-]{11})").find(text)?.groupValues?.get(1)
            },
            firstUrl = { text -> Regex("https?://\\S+").find(text)?.value },
            opensInApp = { url -> url.contains("deezer.com/playlist/") },
            openLink = { links += it },
            blocked = { blockedBy },
            fetch = { id ->
                fetched += id
                failure?.let { throw it }
                row(id)
            },
            play = { played += it },
            openPlayer = { playerOpened += 1 },
            toast = { toasts += it },
            describe = { it.message ?: "?" },
            io = Dispatchers.Unconfined,
        )
    }

    @Test
    fun aSharedYoutubeVideoPlaysAtOnceWithOneRequest() {
        val bench = Bench()
        val outcome = bench.door.handle("Never Gonna Give You Up https://youtu.be/dQw4w9WgXcQ?si=x")
        assertEquals(SharedLinks.Outcome.Video, outcome)
        assertEquals("ONE request, for the id only", listOf("dQw4w9WgXcQ"), bench.fetched)
        assertEquals(listOf("dQw4w9WgXcQ"), bench.played.map { it.id })
        assertEquals("the full-screen player opens", 1, bench.playerOpened)
        assertEquals("it says it is on its way", listOf(SharedLinks.LOADING), bench.toasts)
        assertTrue(bench.links.isEmpty())
    }

    @Test
    fun anotherLinkTheAppOpensIsARouteNotAToast() {
        val bench = Bench()
        val outcome = bench.door.handle("Écoute https://www.deezer.com/playlist/908622995")
        assertEquals(SharedLinks.Outcome.Link, outcome)
        assertEquals(listOf("https://www.deezer.com/playlist/908622995"), bench.links)
        assertTrue(bench.fetched.isEmpty())
        assertTrue(bench.toasts.isEmpty())
    }

    @Test
    fun aTextThatIsNotAVideoSaysSoAndAsksNothing() {
        for (text in listOf("https://www.youtube.com/@stromae", "bonjour", "https://example.com/x")) {
            val bench = Bench()
            assertEquals(text, SharedLinks.Outcome.NotAVideo, bench.door.handle(text))
            assertEquals(listOf(SharedLinks.NOT_A_VIDEO), bench.toasts)
            assertTrue(bench.fetched.isEmpty())
            assertEquals(0, bench.playerOpened)
        }
    }

    @Test
    fun nobodySignedInIsTheCauseAndNoRequest() {
        val bench = Bench(blockedBy = SharedLinks.SIGN_IN)
        assertEquals(SharedLinks.Outcome.Blocked, bench.door.handle("https://youtu.be/dQw4w9WgXcQ"))
        assertEquals(listOf(SharedLinks.SIGN_IN), bench.toasts)
        assertTrue(bench.fetched.isEmpty())
        assertTrue(bench.played.isEmpty())
    }

    @Test
    fun aRefusedVideoIsTheServersSentenceAndNothingPlays() {
        val bench = Bench(failure = IllegalStateException("Cette vidéo YouTube n'est plus disponible."))
        assertEquals(SharedLinks.Outcome.Video, bench.door.handle("https://youtu.be/dQw4w9WgXcQ"))
        assertEquals(1, bench.fetched.size)
        assertTrue(bench.played.isEmpty())
        assertEquals(0, bench.playerOpened)
        assertEquals(
            listOf(SharedLinks.LOADING, "Cette vidéo YouTube n'est plus disponible."),
            bench.toasts,
        )
    }

    private companion object {
        fun row(id: String): TrackRow = TrackRow(
            key = id,
            id = id,
            title = "Never Gonna Give You Up",
            artists = "Rick Astley",
            album = "Never Gonna Give You Up",
            albumId = null,
            durationS = 213u,
            cover = null,
            explicit = false,
            liked = false,
            disliked = false,
            unavailable = false,
            downloaded = false,
            source = "youtube",
            position = 0u,
        )
    }
}
