package fr.neezer.mobile.feature.settings

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import fr.neezer.mobile.bridge.NzNavigator
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.feature.offline.DownloadsModel
import fr.neezer.mobile.feature.offline.OfflineHost
import fr.neezer.mobile.feature.offline.OfflinePort
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import uniffi.nz_ffi.AppLink
import uniffi.nz_ffi.DownloadEntry
import uniffi.nz_ffi.ListHandle
import uniffi.nz_ffi.NoHandle
import uniffi.nz_ffi.OfflineListener
import uniffi.nz_ffi.OfflineSettings
import uniffi.nz_ffi.OfflineState
import uniffi.nz_ffi.StorageReport
import uniffi.nz_ffi.TrackRow
import java.lang.reflect.Proxy

/**
 * Réglages → Téléchargements → « Titres téléchargés », through the REAL screen
 * (v1.6.31: the app died there with 85 titles).
 *
 * The page's own tests drew it alone, or empty: its lazy list never met the
 * scrolling column of Réglages, which measures it with an infinite height
 * (`IllegalStateException`, the app gone). The tap is done here from the category's
 * page, on a phone and beside the menu of a wide window, with 85 titles and 4 000,
 * and with the titles a real store holds: no cover, no artist, a name in any script.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class DownloadedTracksDoorTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    @After
    fun forget() = OfflineHost.reset()

    /** The core's list: what it is asked for is counted, never the whole of it. */
    private class Rows(private val size: Int) : ListHandle(NoHandle) {
        var served = 0
        override fun len(): UInt = size.toUInt()
        override fun window(start: UInt, count: UInt): List<TrackRow> {
            val rows = (start.toInt() until minOf(size, (start + count).toInt())).map(::row)
            served += rows.size
            return rows
        }

        private fun row(index: Int) = TrackRow(
            key = SOURCES[index % SOURCES.size].format(index),
            id = "$index",
            title = if (index % 7 == 3) "夜のドライブ $index" else "Titre $index",
            artists = if (index % 5 == 2) "" else "Artiste",
            album = "",
            albumId = null,
            durationS = 0u,
            cover = if (index % 3 == 1) null else "/api/cover/$index",
            explicit = index % 2 == 0,
            liked = false,
            disliked = false,
            unavailable = false,
            downloaded = true,
            source = "deezer",
            position = index.toUInt(),
        )
    }

    /** The shell's stack of sections, as `NavGraph` keeps it. */
    private class Stack : NzNavigator {
        var sections by mutableStateOf(listOf<String?>("downloads"))
        override fun go(link: AppLink) {
            sections = sections + (link as AppLink.Settings).section
        }
        override fun back() {
            sections = sections.dropLast(1)
        }
        override fun openPlayer() {}
        override fun openQueue() {}
    }

    private fun settle() {
        rule.waitForIdle()
        shadowOf(Looper.getMainLooper()).idle()
        rule.waitForIdle()
    }

    private fun opens(titles: Int) {
        val rows = Rows(titles)
        val state = OfflineState(
            version = 3uL,
            state = "À jour",
            paused = false,
            sets = emptyList(),
            settings = OfflineSettings("OPUS_320", true, 1024L * 1024 * 1024),
            storage = StorageReport(titles.toULong() * 9_000_000uL, 0uL, 0uL, titles.toUInt(), 0uL),
            note = null,
            downloadedVersion = 1uL,
        )
        // Only what the page reads: any other call is an error the test shows.
        val port = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(OfflinePort::class.java)) { _, call, args ->
            when (call.name) {
                "state" -> state
                "playCacheBytes" -> 0L
                "downloads" -> rows
                "subscribe" -> (args[0] as OfflineListener).onProgress(state)
                "facts" -> (args[0] as List<*>).map {
                    DownloadEntry(it as String, "", "", null, 0u, false, "FLAC", 9_000_000uL, 0L)
                }
                else -> error("appel inattendu : ${call.name}")
            }
        } as OfflinePort
        OfflineHost.install(
            DownloadsModel(
                port = port,
                scope = CoroutineScope(Dispatchers.Unconfined),
                io = Dispatchers.Unconfined,
                toast = { text, _, _ -> error(text) },
                causeText = { it.message ?: "erreur" },
            ),
        )
        val nav = Stack()
        val service = FakeSettingsService()
        rule.setContent {
            NzTheme {
                Box(Modifier.fillMaxSize()) {
                    SettingsEntry(section = nav.sections.last(), nav = nav, service = service)
                }
            }
        }
        settle()

        rule.onNodeWithText("Titres téléchargés").performScrollTo().performClick()
        settle()
        rule.onNodeWithText("Titre 0").assertIsDisplayed()

        // The last title is reached, and the list read what it showed only.
        rule.onNode(hasScrollAction() and androidx.compose.ui.test.hasAnyDescendant(hasText("Titre 0")))
            .performScrollToIndex(titles - 1)
        settle()
        rule.onNode(hasText("${titles - 1}", substring = true) and !hasScrollAction()).assertIsDisplayed()
        assertTrue("${rows.served} rows read for $titles titles", rows.served <= 64 * 6)

        rule.onNodeWithContentDescription("Retour aux réglages").performClick()
        settle()
        assertTrue(
            "back on « Téléchargements »",
            rule.onAllNodesWithText("Qualité de téléchargement par défaut").fetchSemanticsNodes().isNotEmpty(),
        )
    }

    @Test
    fun eightyFiveTitlesOpenOnAPhone() = opens(85)

    @Test
    fun fourThousandTitlesOpenOnAPhone() = opens(4_000)

    @Test
    @Config(sdk = [34], qualifiers = "w1280dp-h800dp-xhdpi")
    fun theyOpenBesideTheMenuOfAWideWindow() = opens(4_000)

    private companion object {
        /** The ids of every source a title can come from. */
        val SOURCES = listOf("dz-tr-%d", "yt-%d", "00000000-0000-4000-8000-%012d", "pod-%d")
    }
}
