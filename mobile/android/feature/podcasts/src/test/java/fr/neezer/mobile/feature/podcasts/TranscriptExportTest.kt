package fr.neezer.mobile.feature.podcasts

import androidx.activity.ComponentActivity
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.feature.trackactions.LastChoices
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import uniffi.nz_ffi.TranscriptSeasonData
import uniffi.nz_ffi.TranscriptSeasonsData

/**
 * « Exporter les transcriptions » (`TranscriptExportSheet.svelte`): the seasons
 * read ONCE on open, a season with nothing ready can be neither chosen nor
 * kept, a failed read says its cause and retries on a tap (one request), and
 * « Télécharger le ZIP » asks for the season and the format chosen.
 * Failed before: the native show had no such export at all.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi")
class TranscriptExportTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private class FakeService(var answer: TranscriptSeasonsData) : TranscriptExportService {
        var reads = 0
        var failure: Exception? = null

        override suspend fun seasons(showId: String): TranscriptSeasonsData {
            reads += 1
            failure?.let { throw it }
            return answer
        }

        override suspend fun export(showId: String, season: String, fmt: String, path: String): ULong = 0u
    }

    private fun seasons(all: Int) = TranscriptSeasonsData(
        episodes = 18u,
        transcribed = all.toUInt(),
        seasons = listOf(
            TranscriptSeasonData("s1", "Saison 1", 10u, 4u),
            TranscriptSeasonData("s2", "Saison 2", 6u, 0u),
        ),
    )

    private fun model(service: FakeService) =
        TranscriptExportModel(service, CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined)

    /** Subtitles once, subtitles again: the format is kept, the season is not. */
    @Test
    fun theLastFormatComesBack() {
        val kept = mutableMapOf<String, String>()
        val choices = object : LastChoices {
            override fun read(name: String) = kept[name]
            override fun keep(name: String, value: String) {
                kept[name] = value
            }
        }
        fun open() = TranscriptExportModel(
            FakeService(seasons(all = 5)),
            CoroutineScope(Dispatchers.Unconfined),
            Dispatchers.Unconfined,
            choices,
        ).apply { open("7", "Les Histoires") }
        val first = open()
        assertEquals("txt", first.state.value!!.fmt)
        first.chooseFormat("srt")
        first.chooseSeason("s1")
        assertEquals("srt" to WHOLE_SHOW, open().state.value!!.let { it.fmt to it.season })
        kept[LastChoices.EXPORT_TRANSCRIPT] = "gone"
        assertEquals("txt", open().state.value!!.fmt)
    }

    @Test
    fun theSeasonsAreReadOnceAndAnEmptySeasonCannotBeChosen() {
        val service = FakeService(seasons(all = 5))
        val model = model(service)
        model.open("7", "Les Histoires")
        val ui = model.state.value!!
        assertEquals(1, service.reads)
        assertFalse(ui.loading)
        assertEquals(WHOLE_SHOW, ui.season)
        assertTrue(ui.canDownload)
        model.chooseSeason("s2")
        assertEquals("a season with nothing ready is refused", WHOLE_SHOW, model.state.value!!.season)
        model.chooseSeason("s1")
        assertEquals("s1", model.state.value!!.season)
        assertEquals("Les Histoires — Saison 1", transcriptTarget(model.state.value!!).title)
        assertEquals(1, service.reads)
    }

    @Test
    fun noWholeShowTextFallsOnTheFirstReadySeason() {
        val model = model(FakeService(seasons(all = 0)))
        model.open("7", "Les Histoires")
        assertEquals("s1", model.state.value!!.season)
    }

    @Test
    fun aFailedReadSaysWhyAndRetriesOnceOnATap() {
        val service = FakeService(seasons(all = 5)).apply { failure = IllegalStateException("serveur injoignable") }
        val model = model(service)
        model.open("7", "Les Histoires")
        assertEquals("serveur injoignable", model.state.value!!.failure)
        assertFalse(model.state.value!!.canDownload)
        assertEquals(1, service.reads)
        service.failure = null
        model.retry()
        assertEquals(2, service.reads)
        assertNull(model.state.value!!.failure)
        assertTrue(model.state.value!!.canDownload)
    }

    @Test
    fun theSheetOffersTheSeasonsAndTheFormatsThenAsksForTheZip() {
        val model = model(FakeService(seasons(all = 5)))
        model.open("7", "Les Histoires")
        var downloads = 0
        rule.setContent {
            val ui by model.state.collectAsState()
            NzTheme {
                ui?.let {
                    TranscriptExportSheet(
                        it,
                        TranscriptExportActions(
                            chooseSeason = model::chooseSeason,
                            chooseFormat = model::chooseFormat,
                            download = { downloads += 1 },
                        ),
                    )
                }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("Exporter les transcriptions").assertIsDisplayed()
        rule.onNodeWithText("5/18 transcrits").assertIsDisplayed()
        rule.onNode(hasText("Saison 2") and hasClickAction()).assertIsNotEnabled()
        rule.onNode(hasText("Saison 1") and hasClickAction()).assertIsEnabled().performClick()
        rule.onNode(hasText("WebVTT") and hasClickAction()).performClick()
        rule.waitForIdle()
        assertEquals("s1", model.state.value!!.season)
        assertEquals("vtt", model.state.value!!.fmt)
        rule.onNode(hasText("Télécharger le ZIP") and hasClickAction()).assertIsEnabled().performClick()
        assertEquals(1, downloads)
    }
}
