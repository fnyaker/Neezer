package fr.neezer.mobile.feature.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzRowSource
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.NzThemeKind
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.testkit.ScreenGoldenRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import uniffi.nz_ffi.ArtistTileData
import uniffi.nz_ffi.TrackRow

/**
 * « Je n'aime pas » as `DislikedTracks.svelte` draws it: 30 rows,
 * each with « Retirer » spelled out, then « Afficher N de plus ».
 *
 * The rows read are the rows shown — counted on a fake 75-row source: one
 * `window()` of 30 at open, one per « de plus », 75 rows in all (the old card
 * read 64-row pages behind a ⋯ glyph that removed the dislike with no word).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h900dp-xhdpi")
class DislikesListTest {

    @get:Rule
    val rule = ScreenGoldenRule()

    private class CountingSource(private val size: Int) : NzRowSource {
        val calls = mutableListOf<Pair<Int, Int>>()

        override fun len(): Int = size

        override fun window(start: Int, count: Int): List<TrackRow> {
            calls += start to count
            return (start until minOf(size, start + count)).map(::row)
        }
    }

    private val removed = mutableListOf<String>()
    private val hidden = mutableStateListOf<String>()
    private val hiddenArtists = mutableStateListOf<String>()

    private fun render(source: NzRowSource, artists: List<ArtistTileData> = emptyList()) {
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, accent = null, motion = NzMotionLevel.Full) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    Box(Modifier.verticalScroll(rememberScrollState()).padding(16.dp)) {
                        SettingsCard(title = "Je n'aime pas") {
                            DislikedArtists(artists, hiddenArtists, onRemove = { hiddenArtists += it.id })
                            DislikesList(source, hidden, onRemove = { removed += it.key; hidden += it.key })
                        }
                    }
                }
            }
        }
        rule.composeRule.waitForIdle()
    }

    @Test
    fun aPageOfThirtyThenThirtyMoreOnDemand() {
        val source = CountingSource(75)
        render(source)
        rule.composeRule.onAllNodesWithText("Retirer").assertCountEquals(30)
        assertEquals(listOf(0 to 30), source.calls)

        rule.composeRule.onNodeWithText("Afficher 30 de plus").performScrollTo().performClick()
        rule.composeRule.waitForIdle()
        rule.composeRule.onAllNodesWithText("Retirer").assertCountEquals(60)

        rule.composeRule.onNodeWithText("Afficher 15 de plus").performScrollTo().performClick()
        rule.composeRule.waitForIdle()
        rule.composeRule.onAllNodesWithText("Retirer").assertCountEquals(75)
        rule.composeRule.onAllNodesWithText("de plus", substring = true).assertCountEquals(0)
        // Measured: 3 window() calls, 75 rows — each row read once.
        assertEquals(listOf(0 to 30, 30 to 30, 60 to 15), source.calls)
    }

    @Test
    fun retirerRemovesThatRowInTheSameFrame() {
        render(CountingSource(3))
        rule.composeRule.onNodeWithContentDescription("Retirer Titre 1 de « Je n'aime pas »").performClick()
        rule.composeRule.waitForIdle()
        assertEquals(listOf("row-1"), removed)
        rule.composeRule.onNodeWithText("Titre 1").assertDoesNotExist()
        rule.composeRule.onAllNodesWithText("Retirer").assertCountEquals(2)
    }

    @Test
    fun anEmptyListSaysSo() {
        render(CountingSource(0))
        rule.composeRule.onNodeWithText("Aucun pour l'instant").assertExists()
    }

    @Test
    fun golden() {
        render(CountingSource(40))
        rule.capture("settings-titres-que-vous-naimez-pas-360dp.png")
    }

    /** The artists above the titles, each with its « Retirer »; the last one takes the label with it. */
    @Test
    fun theArtistsAreTheirOwnShortList() {
        render(CountingSource(2), listOf(artist("a", "Ascenseur"), artist("b", "June")))
        rule.composeRule.onNodeWithText("ARTISTES").assertExists()
        rule.capture("settings-je-naime-pas-artistes-360dp.png")
        rule.composeRule.onNodeWithContentDescription("Retirer Ascenseur de « Je n'aime pas »").performClick()
        rule.composeRule.waitForIdle()
        assertEquals(listOf("a"), hiddenArtists.toList())
        rule.composeRule.onNodeWithContentDescription("Retirer Ascenseur de « Je n'aime pas »").assertDoesNotExist()
        rule.composeRule.onNodeWithContentDescription("Retirer June de « Je n'aime pas »").performClick()
        rule.composeRule.waitForIdle()
        rule.composeRule.onNodeWithText("ARTISTES").assertDoesNotExist()
    }

    internal companion object {
        fun artist(id: String, name: String) = ArtistTileData(id = id, name = name, picture = null)

        fun row(index: Int): TrackRow = TrackRow(
            key = "row-$index",
            id = "id-$index",
            title = "Titre $index",
            artists = if (index % 2 == 0) "Ascenseur" else "Les Voisins du dessus",
            album = "Le matin",
            albumId = "501",
            durationS = 200u,
            cover = null,
            explicit = false,
            liked = false,
            disliked = true,
            unavailable = false,
            downloaded = false,
            source = "deezer",
            position = index.toUInt(),
        )
    }
}
