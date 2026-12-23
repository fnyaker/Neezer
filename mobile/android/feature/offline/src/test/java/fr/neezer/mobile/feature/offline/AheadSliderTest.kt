package fr.neezer.mobile.feature.offline

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.NzThemeKind
import fr.neezer.mobile.designsystem.Sillon
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * « Titres préchargés d'avance » is ONE horizontal slider, 1…10 (reported
 * 2026-12-17: « revois le format de ce paramètre, peut-être un slider »), and a
 * gesture writes the setting ONCE, at its end — counted on the port.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h2400dp-xhdpi")
class AheadSliderTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val port = FakeOfflinePort()

    @After
    fun forget() {
        OfflineHost.reset()
    }

    private fun show() {
        port.stateFlow.value = offlineState()
        OfflineHost.install(
            DownloadsModel(
                port = port,
                scope = CoroutineScope(Dispatchers.Unconfined),
                io = Dispatchers.Unconfined,
                freeSpace = { 8L * 1024 * 1024 * 1024 },
                toast = { _, _, _ -> },
                causeText = { it.message ?: "erreur" },
            ),
        )
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                // Scrolls like Réglages, so every card is placed at its own height.
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(Sillon.colors.bg)
                        .verticalScroll(rememberScrollState()),
                ) { OfflineSettingsSection(onOpenDownloads = {}) }
            }
        }
        rule.waitForIdle()
    }

    private fun writes() = port.calls.filter { it.startsWith("setPrefetch") }

    @Test
    fun aDragAcrossTheWholeRailWritesTheCountOnce() {
        show()
        val slider = rule.onNodeWithContentDescription(AHEAD_LABEL)
        val bounds = slider.fetchSemanticsNode().boundsInRoot
        assertTrue("le curseur est horizontal : ${bounds.width} × ${bounds.height}", bounds.width > 3 * bounds.height)

        slider.performTouchInput { swipe(start = centerLeft, end = centerRight, durationMillis = 600) }
        rule.waitForIdle()
        // A drag over ten stops used to be ten taps on ten buttons, each a write:
        // the slider previews locally and writes one value, the last.
        assertEquals(listOf("setPrefetch:true:10"), writes())
    }

    @Test
    fun aScreenReaderSetsACountAndTheSameCountWritesNothing() {
        show()
        val slider = rule.onNodeWithContentDescription(AHEAD_LABEL)
        slider.performSemanticsAction(SemanticsActions.SetProgress) { it(AheadScale.fraction(4)) }
        rule.waitForIdle()
        assertEquals(listOf("setPrefetch:true:4"), writes())

        // Landing back on the stored count is no write at all.
        slider.performSemanticsAction(SemanticsActions.SetProgress) { it(AheadScale.fraction(4) + 0.01f) }
        rule.waitForIdle()
        assertEquals(listOf("setPrefetch:true:4"), writes())
    }

    @Test
    fun everyCountHasItsOwnStop() {
        assertEquals((1..DownloadsModel.PREFETCH_MAX).toList(), (1..DownloadsModel.PREFETCH_MAX).map { AheadScale.count(AheadScale.fraction(it)) })
        assertEquals(1, AheadScale.count(0f))
        assertEquals(DownloadsModel.PREFETCH_MAX, AheadScale.count(1f))
        assertEquals(0f, AheadScale.fraction(0), 0f)
        assertEquals(1f, AheadScale.fraction(42), 0f)
    }
}
