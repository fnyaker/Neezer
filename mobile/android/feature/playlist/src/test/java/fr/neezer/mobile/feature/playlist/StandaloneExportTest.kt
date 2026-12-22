package fr.neezer.mobile.feature.playlist

import androidx.activity.ComponentActivity
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.feature.trackactions.LastChoices
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * « Exporter » on an album and on a show (`Album.svelte`, `Show.svelte`): the
 * real flow over the fake port. The album gets the three tabs; the podcast the
 * ZIP alone — the server's service and list routes take no podcast, so the
 * sheet neither draws those tabs nor asks for the services (one request fewer).
 * The line under « Exporter » says what is exported, as the SPA's does.
 *
 * Failed before: no `podcast` target, a strip of three tabs whose « Service »
 * would have been refused, and `services` read for nothing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi")
class StandaloneExportTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val service = FakePlaylistService()

    private val model = ExportModel(
        service = service,
        sharer = FakeSharer(),
        scope = CoroutineScope(Dispatchers.Unconfined),
        io = Dispatchers.Unconfined,
        toast = { _, _ -> },
    )

    private fun show(target: ExportTarget) {
        model.open(target)
        rule.setContent {
            val export by model.state.collectAsState()
            val actions = remember { model.flow.actions() }
            NzTheme { export?.let { ExportSheet(export = it, actions = actions) } }
        }
        rule.waitForIdle()
    }

    @Test
    fun aPodcastSheetIsTheZipAloneAndAsksForNoService() {
        show(ExportTarget.podcast("7", "Le Code a changé"))
        rule.onNodeWithText("Ce podcast — « Le Code a changé »").assertIsDisplayed()
        listOf("Service", "Liste", "Lien").forEach { tab -> rule.onNodeWithText(tab).assertDoesNotExist() }
        rule.onNode(hasText("Télécharger le ZIP") and hasClickAction()).assertIsDisplayed()
        assertTrue(service.calls.contains("formats"))
        assertFalse("a podcast never reads the services", service.calls.contains("services"))
        assertEquals(emptyList<String>(), exportTabs(model.state.value!!))
    }

    @Test
    fun anAlbumSheetHasTheThreeTabsAndSaysWhatItExports() {
        show(ExportTarget.album("12", "Discovery"))
        rule.onNodeWithText("Cet album — « Discovery »").assertIsDisplayed()
        listOf("Service", "Audio", "Liste").forEach { tab -> rule.onNodeWithText(tab).assertIsDisplayed() }
        rule.onNodeWithText("Lien").assertDoesNotExist()
        assertTrue(service.calls.contains("services"))
        assertFalse("an album has no public link", service.calls.contains("shareLink"))
        val export = model.state.value!!
        assertEquals("album", export.target.kind)
        assertEquals("Discovery", export.name)
    }

    /** The formats and the service of the last export come back, while the server still has them. */
    @Test
    fun theLastChoicesComeBackWhileTheyAreOffered() {
        val kept = mutableMapOf<String, String>()
        val choices = object : LastChoices {
            override fun read(name: String) = kept[name]
            override fun keep(name: String, value: String) {
                kept[name] = value
            }
        }
        fun open() = ExportModel(service, FakeSharer(), CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined, choices)
            .apply { open(ExportTarget.album("12", "Discovery")) }
        val first = open()
        val plain = first.state.value!!
        val other = plain.formats.first { it.id != plain.fmt }.id
        first.flow.chooseFormat(other)
        first.flow.chooseListFormat("txt")
        val again = open().state.value!!
        assertEquals(other to "txt", again.fmt to again.listFmt)

        kept[LastChoices.EXPORT_AUDIO] = "gone"
        kept[LastChoices.EXPORT_LIST] = "gone"
        kept[LastChoices.EXPORT_SERVICE] = "gone"
        val stale = open().state.value!!
        assertEquals(plain.fmt to plain.listFmt, stale.fmt to stale.listFmt)
        assertEquals(plain.service, stale.service)
    }
}
