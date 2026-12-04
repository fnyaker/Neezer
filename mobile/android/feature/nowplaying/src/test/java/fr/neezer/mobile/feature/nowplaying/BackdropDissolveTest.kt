package fr.neezer.mobile.feature.nowplaying

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MonotonicFrameClock
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.unit.dp
import fr.neezer.mobile.designsystem.LocalNzCoverLoader
import fr.neezer.mobile.designsystem.NzCoverLoader
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.NzThemeKind
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Le fond adaptatif passe de l'avant à l'après en UN fondu (reported 2026-12-04:
 * « une transition fluide entre l'avant et l'après, pas un rechargement même
 * fluide »), et il reste dans sa boîte (« pas normal ce bloc coloré qui
 * dépasse », capture du lecteur qui monte sur l'accueil).
 *
 * The fade is driven by a frame clock on the test's virtual time, and the
 * fields by a test dispatcher: counts and orders, never wall-clock sleeps.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w412dp-h915dp-xhdpi")
class BackdropDissolveTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    // -- the fields the player shows for one title --------------------------

    @Test
    fun aSleeveAlreadyAtHandIsTheOnlyField() = runTest {
        val fields = fieldsFor(loader(delayMs = 20))
        assertEquals("the sleeve dissolves straight in, no groove between two covers", listOf(true), fields.map { it.sleeve })
    }

    @Test
    fun aSlowSleeveBringsTheGrooveFirst() = runTest {
        val fields = fieldsFor(loader(delayMs = 2_000))
        assertEquals("groove after the grace, then the sleeve", listOf(false, true), fields.map { it.sleeve })
    }

    @Test
    fun anUnreadableSleeveLeavesTheGroove() = runTest {
        val fields = fieldsFor(loader(delayMs = 20, fails = true))
        assertEquals(listOf(false), fields.map { it.sleeve })
    }

    // -- the dissolve ----------------------------------------------------------

    /** Before → after: the old field stays painted under the one rising over it. */
    @Test
    fun aChangeIsOneDissolveOverTheOldField() = runTest {
        val a = layer()
        val b = layer()
        val ground = GroundFade()
        ground.dissolveTo(a, moves = true, ms = 600)
        val clock = StepClock(this)
        val job = launch(clock) { ground.dissolveTo(b, moves = true, ms = 600) }
        val fades = mutableListOf<Float>()
        repeat(20) {
            advanceTimeBy(16)
            runCurrent()
            if (ground.top != null) {
                assertSame("the old field is painted under the new one, every frame", a, ground.base)
                assertSame(b, ground.top)
                fades += ground.fade.value
            }
        }
        advanceTimeBy(1_000)
        runCurrent()
        job.join()
        assertTrue("the new field rose over several frames: $fades", fades.size >= 10)
        assertTrue("its alpha only rises: $fades", fades.zipWithNext().all { (x, y) -> y >= x })
        assertSame(b, ground.base)
        assertNull("one layer at rest", ground.top)
    }

    /**
     * A title that lands while a dissolve runs waits for it (`backdrop.js`'s
     * `pending`): the rising field finishes from where it is — it never jumps to
     * full, never drops — and the next one rises over it.
     */
    @Test
    fun aChangeDuringADissolveWaitsForIt() = runTest {
        val a = layer()
        val b = layer()
        val c = layer()
        val ground = GroundFade()
        ground.dissolveTo(a, moves = true, ms = 600)
        val clock = StepClock(this)
        val first = launch(clock) { ground.dissolveTo(b, moves = true, ms = 600) }
        repeat(12) {
            advanceTimeBy(16)
            runCurrent()
        }
        val halfway = ground.fade.value
        assertTrue("b is mid-dissolve: $halfway", halfway in 0.05f..0.95f)
        first.cancel() // what LaunchedEffect does when the field changes
        val second = launch(clock) { ground.dissolveTo(c, moves = true, ms = 600) }
        advanceTimeBy(16)
        runCurrent()
        assertSame("b is still the one rising", b, ground.top)
        assertTrue("b goes on from where it was: ${ground.fade.value} after $halfway", ground.fade.value >= halfway)
        assertTrue("b did not jump to full in one frame", ground.fade.value < 1f)
        var sawC = false
        repeat(80) {
            advanceTimeBy(16)
            runCurrent()
            if (ground.top === c) {
                sawC = true
                assertSame("c rises over b, once b is opaque", b, ground.base)
            }
        }
        second.join()
        assertTrue(sawC)
        assertSame(c, ground.base)
        assertNull(ground.top)
    }

    @Test
    fun withoutMotionTheFieldIsSwappedAtOnce() = runTest {
        val a = layer()
        val b = layer()
        val ground = GroundFade()
        ground.dissolveTo(a, moves = false, ms = 600)
        ground.dissolveTo(b, moves = false, ms = 600)
        assertSame(b, ground.base)
        assertNull(ground.top)
    }

    // -- the field stays in its box ---------------------------------------------

    /**
     * The player's field is scaled 1.3× past its box (`scale(1.3)`); the web's
     * `.m { overflow: hidden }` keeps the overscan inside. Here the player is a
     * 300 dp box at the bottom of a white window, as when it slides up over the
     * home: not one pixel above it may be painted.
     */
    @Test
    fun theFieldNeverPaintsOutsideItsBox() {
        val green = solid(android.graphics.Color.rgb(20, 200, 90))
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                CompositionLocalProvider(LocalNzCoverLoader provides green) {
                    Box(Modifier.fillMaxSize().background(Color.White)) {
                        Box(Modifier.fillMaxWidth().height(300.dp).align(Alignment.BottomCenter)) {
                            PlayerBackdrop(cover = "c", seed = "t")
                        }
                    }
                }
            }
        }
        val deadline = System.currentTimeMillis() + 10_000
        while (rule.onAllNodesWithTag(PLAYER_BACKDROP_COVER_TAG).fetchSemanticsNodes().isEmpty()) {
            check(System.currentTimeMillis() < deadline) { "the sleeve was never painted" }
            rule.waitForIdle()
            Thread.sleep(10)
        }
        val view = rule.activity.window.decorView
        val bitmap = android.graphics.Bitmap.createBitmap(view.width, view.height, android.graphics.Bitmap.Config.ARGB_8888)
        view.draw(android.graphics.Canvas(bitmap))
        val density = rule.activity.resources.displayMetrics.density
        val boxTop = view.height - (300 * density).toInt()
        // The rows just above the box: where the overscan drew 15 % of sleeve.
        val painted = (boxTop - (60 * density).toInt() until boxTop - 1).sumOf { y ->
            (0 until view.width step 8).count { x -> bitmap.getPixel(x, y) != android.graphics.Color.WHITE }
        }
        assertEquals("pixels painted above the player's box", 0, painted)
    }

    // -- helpers ----------------------------------------------------------------

    private suspend fun TestScope.fieldsFor(loader: NzCoverLoader): List<BackdropLayer> {
        val work = StandardTestDispatcher(testScheduler)
        val out = mutableListOf<BackdropLayer>()
        playerFields(cover = "c", seed = "t", loader = loader, work = work) { out += it }
        return out
    }

    private fun loader(delayMs: Long, fails: Boolean = false): NzCoverLoader {
        val bitmap = solid(android.graphics.Color.rgb(200, 60, 40)).let { runCatchingBitmap(it) }
        return object : NzCoverLoader {
            @Composable
            override fun Image(url: String, sizePx: Int) = Unit

            override suspend fun bitmap(url: String, sizePx: Int): ImageBitmap? {
                delay(delayMs)
                return if (fails) null else bitmap
            }
        }
    }

    private fun runCatchingBitmap(loader: NzCoverLoader): ImageBitmap =
        kotlinx.coroutines.runBlocking { loader.bitmap("c", 96)!! }

    private fun solid(argb: Int): NzCoverLoader {
        val bitmap = android.graphics.Bitmap.createBitmap(96, 96, android.graphics.Bitmap.Config.ARGB_8888)
            .apply { eraseColor(argb) }
            .asImageBitmap()
        return object : NzCoverLoader {
            @Composable
            override fun Image(url: String, sizePx: Int) = Unit

            override suspend fun bitmap(url: String, sizePx: Int): ImageBitmap = bitmap
        }
    }

    private fun layer() = BackdropLayer(ImageBitmap(4, 4), sleeve = true)

    /** One frame every 16 ms of the test's virtual time. */
    private class StepClock(private val scope: TestScope) : MonotonicFrameClock {
        override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R {
            delay(16)
            return onFrame(scope.testScheduler.currentTime * 1_000_000)
        }
    }
}
