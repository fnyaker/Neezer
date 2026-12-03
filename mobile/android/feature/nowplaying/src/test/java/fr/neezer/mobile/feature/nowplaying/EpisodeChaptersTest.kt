package fr.neezer.mobile.feature.nowplaying

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithText
import fr.neezer.mobile.bridge.NzNavigator
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.NzThemeKind
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.testkit.ScreenGoldenRule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import uniffi.nz_ffi.ChapterData
import uniffi.nz_ffi.ChaptersData

private fun chapter(index: Int, start: Int, end: Int?, title: String) = ChapterData(
    index = index.toUInt(),
    start = start.toUInt(),
    end = end?.toUInt(),
    title = title,
    label = if (title.isBlank()) "Chapitre ${index + 1}" else "Chapitre ${index + 1} · $title",
)

/** Four chapters of an hour-long episode; a gap between the 3rd and the 4th. */
internal fun episodeChapters(id: String = "ep-1") = ChaptersData(
    episodeId = id,
    chapters = listOf(
        chapter(0, 60, 600, "Ouverture"),
        chapter(1, 600, 1_200, "Le village"),
        chapter(2, 1_200, 2_000, ""),
        chapter(3, 2_400, null, "Retour au port"),
    ),
    source = "id3",
    archived = true,
    scanned = true,
    durationS = 3_600u,
)

/**
 * The episode's header line (`MobileNowPlaying.svelte#ctxLine`): the chapter
 * under the playhead, the next one before or between chapters, the count past
 * the last one, « À propos » with none.
 */
class ChapterLineTest {

    private val chapters = episodeChapters().chapters

    @Test
    fun theLineNamesTheChapterUnderThePlayhead() {
        assertEquals("Prochain chapitre · Ouverture", chapterLine(chapters, 10.0))
        assertEquals("Chapitre 1 · Ouverture", chapterLine(chapters, 60.0))
        assertEquals("Chapitre 2 · Le village", chapterLine(chapters, 900.0))
        assertEquals("an untitled chapter is its number", "Chapitre 3", chapterLine(chapters, 1_500.0))
        assertEquals("Prochain chapitre · Retour au port", chapterLine(chapters, 2_100.0))
        assertEquals("Chapitre 4 · Retour au port", chapterLine(chapters, 3_000.0))
    }

    @Test
    fun pastTheLastChapterItCountsThemAndWithNoneItIsAbout() {
        val closed = chapters.dropLast(1)
        assertEquals("3 chapitres", chapterLine(closed, 2_100.0))
        assertEquals("1 chapitre", chapterLine(listOf(chapters[0]), 700.0))
        assertEquals("À propos", chapterLine(emptyList(), 100.0))
        val bare = chapters[1].copy(label = "")
        assertEquals("no label from the core: rebuilt", "Chapitre 1 · Le village", chapterLine(listOf(bare), 700.0))
    }

    /** The disk's copy at once, ONE request per episode, a failure keeps the copy. */
    @Test
    fun theChaptersAreAskedOncePerEpisode() = runTest {
        var asked = 0
        val service = object : NowPlayingService by FakeService() {
            override suspend fun cachedChapters(episodeId: String) =
                if (episodeId == "ep-2") episodeChapters("ep-2") else null

            override suspend fun chapters(episodeId: String): ChaptersData {
                asked += 1
                if (episodeId == "ep-2") error("hors ligne")
                return episodeChapters(episodeId)
            }
        }
        val model = NowPlayingModel(
            player = FakePlayerPort(),
            service = service,
            scope = this,
            io = StandardTestDispatcher(testScheduler),
            toast = {},
        )
        model.loadChapters("ep-1")
        assertEquals(4, model.state.value.chapters.size)
        assertEquals(1, asked)
        model.loadChapters("ep-1")
        assertEquals("the same episode: no second request", 1, asked)
        model.loadChapters("ep-2")
        assertEquals(2, asked)
        assertEquals("a failure keeps the disk's copy", 4, model.state.value.chapters.size)
        assertEquals("ep-2", model.state.value.chaptersKey)
    }
}

/**
 * An episode in the full player at 360 dp: « Chapitre 2 · Le village » under
 * « EN LECTURE » and the chapter notches on the rail. Rendered and VERIFIED.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class EpisodePlayerGoldenTest {

    @get:Rule
    val rule = ScreenGoldenRule()

    private val navigator = object : NzNavigator {
        override fun go(link: uniffi.nz_ffi.AppLink) = Unit
        override fun back() = Unit
        override fun openPlayer() = Unit
        override fun openQueue() = Unit
    }

    @Test
    fun theHeaderNamesTheChapterAndTheRailMarksThem() {
        val episode = FakePlayerPort.track(key = "ep-1", title = "Les phares de l'Atlantique", episode = true)
            .copy(durationS = 3_600.0, artists = "Les Histoires", album = "Les Histoires")
        val port = FakePlayerPort(
            snapshot = FakePlayerPort.snapshot(current = episode, index = 0u, len = 3u),
            queueRows = FakePlayerPort.queueOf(3),
        )
        port.position = uniffi.nz_ffi.PositionInfo(900.0, 3_600.0, 3_600.0, true)
        val service = object : NowPlayingService by FakeService() {
            override suspend fun chapters(episodeId: String) = episodeChapters(episodeId)
        }
        val model = NowPlayingModel(
            player = port,
            service = service,
            scope = CoroutineScope(Dispatchers.Unconfined),
            io = Dispatchers.Unconfined,
        )
        model.refresh()
        model.seek(900.0)
        rule.setContent {
            val state by model.state.collectAsState()
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Full) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    PlayerSurface(
                        state = state,
                        model = model,
                        nav = navigator,
                        lyrics = null,
                        about = null,
                        onClose = {},
                        liveReads = false,
                    )
                }
            }
        }
        settle()
        rule.composeRule.onNodeWithText("Chapitre 2 · Le village").assertExists()
        rule.capture("nowplaying-episode-chapitres-360dp-f1.0.png")
    }

    private fun settle() {
        rule.composeRule.mainClock.advanceTimeBy(1_200)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        rule.composeRule.waitForIdle()
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            rule.composeRule.waitForIdle()
            if (rule.composeRule.onAllNodesWithTag(PLAYER_BACKDROP_TAG).fetchSemanticsNodes().isNotEmpty()) return
            Thread.sleep(10)
        }
        error("le champ du lecteur n'a jamais été peint en 10 s")
    }
}
