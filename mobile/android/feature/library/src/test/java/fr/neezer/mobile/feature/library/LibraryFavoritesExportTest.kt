package fr.neezer.mobile.feature.library

import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import fr.neezer.mobile.bridge.ScreenState
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.feature.playlist.ExportModel
import fr.neezer.mobile.feature.playlist.ExportService
import fr.neezer.mobile.feature.playlist.ExportTab
import fr.neezer.mobile.feature.playlist.ExportTarget
import fr.neezer.mobile.feature.playlist.PlaylistSharer
import fr.neezer.mobile.feature.playlist.exportTabs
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
import org.robolectric.annotation.GraphicsMode
import uniffi.nz_ffi.PlaylistExportFormat
import uniffi.nz_ffi.PlaylistExportFormats
import uniffi.nz_ffi.PlaylistExportJob
import uniffi.nz_ffi.PlaylistService as PlaylistServiceRow
import uniffi.nz_ffi.PlaylistServices
import uniffi.nz_ffi.PlaylistShareLink

/**
 * Lot D2b — the favourites' two web actions on the phone (`Library.svelte` ~695–735):
 * « Exporter » opens the playlist's ONE export sheet on `favorites:me`, with
 * Audio / Service / Liste and NO « Lien » tab (the SPA's `linkable` is
 * playlist-only), and the download is MB15's `DownloadButton("favorites:me")`.
 *
 * The sheet runs the REAL flow (`ExportModel` → `ExportController`) over a fake
 * port, so what is asserted is the target the server receives — `favorites`,
 * `me`, « Favoris » — not a picture. Fails on the old toolbar (no « Exporter »,
 * no download).
 */
@RunWith(RobolectricTestRunner::class)
// Real text metrics: the legacy backend measures a label at ~0 px, which would
// make the no-truncation check pass on anything.
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi")
class LibraryFavoritesExportTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val service = FakeExportService()
    private val sharer = FakeSharer()

    // Unconfined: the fake answers at once, so the sheet is filled in the frame
    // the tap lands in — no clock, no sleep.
    private val model = ExportModel(
        service = service,
        sharer = sharer,
        scope = CoroutineScope(Dispatchers.Unconfined),
        io = Dispatchers.Unconfined,
        toast = { _, _ -> },
    )

    private fun favoritesState() = LibraryModel.State(
        leaf = LibraryLeaf.Favorites,
        favorites = ScreenState.Ready(FakeRows(LibraryFixtures.rows(40))),
    )

    /** `LibraryEntry`'s own wiring, on the fake port. */
    @Composable
    private fun Host() {
        val export by model.state.collectAsState()
        val exportActions = remember { model.flow.actions() }
        NzTheme {
            LibraryScreen(
                state = favoritesState(),
                actions = LibraryActions(openExport = { model.open(ExportTarget.Favorites) }),
                export = export,
                exportActions = exportActions,
            )
        }
    }

    @Test
    fun theToolbarHasExportAndTheDownload() {
        rule.setContent { Host() }
        rule.onNode(hasText("Tout lire") and hasClickAction()).assertIsDisplayed()
        rule.onNodeWithContentDescription("Télécharger les favoris").assertIsDisplayed()
        rule.onNodeWithContentDescription(MORE).performClick()
        listOf("Exporter", "Archiver sur le serveur").forEach { label ->
            rule.onNode(hasText(label) and hasClickAction()).assertIsDisplayed()
        }
    }

    @Test
    fun exportOpensTheSheetWithoutTheLinkTab() {
        rule.setContent { Host() }
        rule.onNodeWithContentDescription(MORE).performClick()
        rule.onNode(hasText("Exporter") and hasClickAction()).performClick()
        rule.waitForIdle()

        // The sheet, on the favourites.
        rule.onNodeWithText("Tes favoris — « Favoris »").assertIsDisplayed()
        listOf("Service", "Audio", "Liste").forEach { tab ->
            rule.onNodeWithText(tab).assertIsDisplayed()
        }
        rule.onNodeWithText("Lien").assertDoesNotExist()
        val export = model.state.value!!
        assertEquals(listOf("Service", "Audio", "Liste"), exportTabs(export))
        assertEquals(ExportTab.Audio, export.tab)
        assertEquals("the export's name is the SPA's title", "Favoris", export.name)
        // Audio first: the server's formats, the default chosen.
        rule.onNodeWithText("Opus 320").assertIsDisplayed()
        assertEquals("opus320", export.fmt)
        // A favourites target never asks for a public link (one request fewer).
        assertFalse(service.calls.contains("shareLink"))

        // « Liste » → « Partager la liste »: the list file of `favorites:me`.
        rule.onNodeWithText("Liste").performClick()
        rule.waitForIdle()
        rule.onNode(hasText("Partager la liste") and hasClickAction()).performClick()
        rule.waitForIdle()
        assertEquals(listOf(Triple("favorites", "me", "csv")), service.listFiles)
        assertEquals(listOf("Favoris.csv"), sharer.shared)

        // « Service » → the export job names the favourites, never a playlist id.
        rule.onNodeWithText("Service").performClick()
        rule.waitForIdle()
        model.flow.send()
        model.flow.stop()
        assertEquals(listOf("spotify|favorites|me|Favoris"), service.exports)
    }

    /**
     * One line at 360 dp, at 1.0, 1.3 and 2.0: every action inside the page, every
     * word whole (« Mélanger » becomes its glyph when it does not fit). Four pills
     * on two rows, then a third row for the sort, before.
     */
    @Test
    fun oneLineAt360() = oneLine(1)

    @Test
    @Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi", fontScale = 1.3f)
    fun oneLineAt360At130Percent() = oneLine(1)

    @Test
    @Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi", fontScale = 2f)
    fun atMostTwoLinesAt200Percent() = oneLine(2)

    private fun oneLine(lines: Int) {
        rule.setContent { Host() }
        rule.waitForIdle()
        val row = rule.onNodeWithTag(FAVORITES_ACTIONS_TAG).getUnclippedBoundsInRoot()
        println("MEASURE n21 favoris: ligne de ${(row.bottom - row.top).value} dp à ${rule.density.fontScale}")
        val text = rule.onNode(hasText("Tout lire"), useUnmergedTree = true)
        val needed = text.layout().multiParagraph.intrinsics.maxIntrinsicWidth
        val got = text.getUnclippedBoundsInRoot().let { (it.right - it.left).value * rule.density.density }
        assertTrue("« Tout lire » is cut ($got px for $needed px)", got + 1f >= needed)
        val acts = listOf(
            rule.onNode(hasText("Tout lire") and hasClickAction()),
            rule.onNode((hasText("Mélanger") or hasContentDescription("Mélanger")) and hasClickAction()),
            rule.onNodeWithContentDescription("Télécharger les favoris"),
            rule.onNodeWithContentDescription(MORE),
        ).map { it.getUnclippedBoundsInRoot() }
        acts.forEach {
            assertTrue("$it leaves $row", it.right <= row.right + 0.5.dp && it.left >= row.left - 0.5.dp)
        }
        val rows = acts.map { ((it.top + it.bottom).value / 2).toInt() }.distinct().size
        assertTrue("$rows lines", rows <= lines)
    }

    private fun SemanticsNodeInteraction.layout(): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        val action = fetchSemanticsNode().config.getOrNull(SemanticsActions.GetTextLayoutResult)
        action?.action?.invoke(results)
        return results.single()
    }
}

private const val MORE = "Plus d'actions : Flow, exporter, archiver"

/** The export port, answering at once and recording what the sheet asked. */
internal class FakeExportService : ExportService {
    val calls = mutableListOf<String>()
    val listFiles = mutableListOf<Triple<String, String, String>>()
    val exports = mutableListOf<String>()

    override suspend fun exportFormats(): PlaylistExportFormats {
        calls += "exportFormats"
        return PlaylistExportFormats(
            default = "opus320",
            formats = listOf(
                PlaylistExportFormat("opus320", "Opus 320", "opus"),
                PlaylistExportFormat("flac", "FLAC", "flac"),
            ),
        )
    }

    override suspend fun services(): PlaylistServices {
        calls += "services"
        return PlaylistServices(
            services = listOf(
                PlaylistServiceRow(
                    id = "spotify",
                    name = "Spotify",
                    ready = true,
                    linked = true,
                    account = "bench",
                    fileOnly = false,
                ),
            ),
            formats = listOf(PlaylistExportFormat("csv", "CSV", "csv")),
        )
    }

    override suspend fun export(service: String, kind: String, id: String, name: String, isPublic: Boolean): String {
        exports += "$service|$kind|$id|$name"
        return "job-1"
    }

    override suspend fun exportJob(job: String): PlaylistExportJob = PlaylistExportJob(
        service = "spotify",
        stage = "done",
        running = false,
        total = 4u,
        done = 4u,
        matched = 4u,
        missingCount = 0u,
        missing = emptyList(),
        url = null,
        error = null,
        relink = false,
        percent = 100u,
    )

    override suspend fun exportListFile(kind: String, id: String, fmt: String): String {
        listFiles += Triple(kind, id, fmt)
        return "artist,title\n"
    }

    override suspend fun exportArchive(kind: String, id: String, fmt: String, path: String): ULong = 0uL

    override suspend fun shareLink(id: String): PlaylistShareLink? {
        calls += "shareLink"
        return null
    }

    override suspend fun createShare(id: String): PlaylistShareLink = error("no link for the favourites")

    override suspend fun revokeShare(id: String) = error("no link for the favourites")
}

internal class FakeSharer : PlaylistSharer {
    val shared = mutableListOf<String>()

    override fun share(text: String, title: String) {
        shared += title
    }

    override fun copy(text: String, label: String) = Unit
}
