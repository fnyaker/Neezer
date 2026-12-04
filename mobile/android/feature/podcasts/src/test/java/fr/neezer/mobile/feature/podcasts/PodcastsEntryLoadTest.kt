package fr.neezer.mobile.feature.podcasts

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.assertIsDisplayed
import fr.neezer.mobile.bridge.NzNavigator
import fr.neezer.mobile.designsystem.NzTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import uniffi.nz_ffi.AppLink

/**
 * « La page des podcasts ne charge pas » (2026-12-01): the entry built its model
 * with `remember(service)`, and the app's service was a NEW wrapper on every
 * recomposition (`AppPodcasts.service()` as a default argument). The pager
 * settling flips `visible`, the entry recomposes, a fresh model starts on
 * `loading = true` — and `LoadWhenShown(visible, Unit)` had already fired, so
 * nothing ever started it: an endless skeleton.
 *
 * This test recomposes the entry with a different service instance AND a
 * `visible` flip, then requires the show on screen. Run against the old code,
 * it stays on the skeleton.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class PodcastsEntryLoadTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val nav = object : NzNavigator {
        override fun go(link: AppLink) {}
        override fun back() {}
        override fun openPlayer() {}
        override fun openQueue() {}
    }

    @Test
    fun a_new_service_on_recomposition_still_loads_the_shows() {
        var generation by mutableIntStateOf(0)
        var visible by mutableStateOf(false)
        rule.setContent {
            NzTheme {
                // A new instance per generation, as the app's factory returned.
                val service = FakePodcastService().also { generation }
                PodcastsEntry(nav = nav, visible = visible, service = service, isAdmin = false)
            }
        }
        rule.runOnIdle { visible = true }
        rule.waitForIdle()
        rule.runOnIdle { generation += 1 }
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(2_000)
        // The model reads the core on `Dispatchers.IO` (audit 2026-12-03,
        // finding 5): wait for the answer instead of assuming the main looper
        // alone carries it.
        rule.waitUntil(5_000) {
            runCatching { rule.onNodeWithText("Les Histoires").assertExists() }.isSuccess
        }
        rule.onNodeWithText("Les Histoires").assertIsDisplayed()
    }
}
