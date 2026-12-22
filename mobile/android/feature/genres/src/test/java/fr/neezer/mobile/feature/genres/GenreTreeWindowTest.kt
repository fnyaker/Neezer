package fr.neezer.mobile.feature.genres

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.Sillon
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import uniffi.nz_ffi.GenreTreeRow

/**
 * A branch opened or closed answers a new tree: its rows are there in the first
 * frame, never a screen of placeholders.
 *
 * On a device the first layout comes BEFORE the effects run (here they run
 * before it, so frames alone prove nothing): the host notes which pages the new
 * list had been read for when the composition was applied. Old: none, so every
 * row was a skeleton under another key for one frame and the page blinked.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class GenreTreeWindowTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private fun tree(count: Int) = FakeTreeRows(
        (0 until count).map { at ->
            GenreTreeRow(
                key = "n$at", name = "Genre $at", parent = null, weight = 1u, depth = 0u, children = 0u, open = false,
            )
        },
    )

    @Test
    fun anOpenedBranchIsReadBeforeTheLayout() {
        val model = GenresModel(prepared(), CoroutineScope(Dispatchers.Main), io = Dispatchers.Main, toast = {})
        var shown by mutableStateOf(tree(30))
        var atApply = -1
        rule.setContent {
            val rows = shown
            SideEffect { atApply = rows.windows }
            NzTheme(motion = NzMotionLevel.Off) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    TreeList(model, GenresModel.State(treeRows = rows))
                }
            }
        }
        rule.waitForIdle()
        assertEquals("the tree opens on its rows", 1, atApply)
        shown = tree(36)
        rule.waitForIdle()
        assertEquals(1, atApply)
        rule.onNodeWithText("Genre 3").assertExists()
    }
}
