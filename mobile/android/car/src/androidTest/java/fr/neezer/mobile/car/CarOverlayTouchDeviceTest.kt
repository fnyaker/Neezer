package fr.neezer.mobile.car

import android.graphics.Rect
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs

/**
 * The car card over a navigation app: a finger anywhere BESIDE the card goes
 * to the map, never to the card.
 *
 * The person's report (2026-12-14, Waze): with the bar or the full card up,
 * « peu importe où je mets mon doigt », Waze got no touch at all and the card
 * had to be closed to use the map. The round button had worked.
 *
 * A full-screen [TouchProbeActivity] stands in for the map. For the bar and the
 * card, the test reads the card window's real bounds on screen, taps a grid of
 * points outside them, and counts what the probe received: every tap must
 * land. Then the same taps go to another app (the system Settings, another
 * UID, as Waze is) and InputDispatcher's log must not name this package as an
 * untrusted occluder (Android 12's rule on touches passing through an
 * overlay).
 */
@RunWith(AndroidJUnit4::class)
class CarOverlayTouchDeviceTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Before
    fun grantAndQuiet() {
        shell("appops set ${context.packageName} SYSTEM_ALERT_WINDOW allow")
        shell("pm grant ${context.packageName} android.permission.POST_NOTIFICATIONS")
        // A manual start, no trigger: nothing else may take the card away
        // while the test taps (the trigger would hide it over a non-GPS app).
        CarPrefs(context).apply {
            gpsTrigger = false
            bluetoothTrigger = false
            titleBubble = false
        }
    }

    @After
    fun stop() {
        CarModeService.stop(context)
        waitUntil("le service s'arrête") { CarModeService.live == null }
    }

    @Test
    fun theBarLetsTheMapBesideItTakeEveryTouch() = besideTheCardTheMapGetsTheTouch(CarSize.MINI)

    @Test
    fun theFullCardLetsTheMapBesideItTakeEveryTouch() = besideTheCardTheMapGetsTheTouch(CarSize.FULL)

    private fun besideTheCardTheMapGetsTheTouch(size: CarSize) {
        ActivityScenario.launch(TouchProbeActivity::class.java).use { scenario ->
            instrumentation.waitForIdleSync()
            // The control: the same grid with no card up must all land, or the
            // harness (not the card) loses taps.
            val screen0 = screenSize()
            val control = besideTheCard(Rect(), screen0.x, screen0.y)
            val controlMissed = missed(scenario, control)
            assertTrue(
                "sans la carte, des appuis se perdent déjà : $controlMissed ; au premier raté : $missDiag",
                controlMissed.isEmpty(),
            )

            assertTrue("le mode voiture n'a pas démarré", CarModeService.start(context))
            waitUntil("la carte s'affiche") { cardOnScreen() != null }
            val service = CarModeService.live
            assertNotNull(service)
            service!!.setSize(size)
            // The window follows the new size after one layout pass.
            var card = Rect()
            waitUntil("la carte ($size) est posée") {
                card = cardOnScreen() ?: return@waitUntil false
                !card.isEmpty
            }
            instrumentation.waitForIdleSync()
            card = cardOnScreen()!!

            val screen = screenSize()
            val room = "carte $size à $card sur un écran ${screen.x}×${screen.y}, ${windowFacts()}"
            // The window is the painted card, not a screen-tall strip: the
            // round button's fixed 76 dp is why it never had the problem.
            assertTrue("la fenêtre de la carte couvre l'écran : $room", card.height() < screen.y / 2)
            // Nothing acts BEHIND the window: blur-behind blurs « the whole
            // screen behind the window » (WindowManager.LayoutParams), the one
            // setting the bar and the card had that the round button, which let
            // Waze be used on the person's Pixel, never had.
            assertTrue("la fenêtre de la carte agit derrière elle : $room", !actsBehind())

            val points = besideTheCard(card, screen.x, screen.y)
            assertTrue("aucun point libre à côté de la carte : $room", points.size >= 6)

            shell("logcat -c")
            val lost = missed(scenario, points)
            assertTrue(
                "la carte a pris des appuis destinés à l'app sous elle ($room) : perdus $lost " +
                    "sur ${points.size} ; InputDispatcher : ${dispatcherLog()} ; fenêtres : ${inputWindows()}",
                lost.isEmpty(),
            )

            // Another UID under the card, as Waze is: Android 12 drops a touch
            // that passes through an untrusted overlay, and says so in the log.
            shell("logcat -c")
            shell("am start -W -a android.settings.SETTINGS")
            instrumentation.waitForIdleSync()
            for ((x, y) in points.take(3)) tap(x, y)
            instrumentation.waitForIdleSync()
            val blocked = shell("logcat -d -s InputDispatcher:*").lines()
                .filter { it.contains("Untrusted touch") && it.contains(context.packageName) }
            assertFalse("Android a bloqué des appuis à cause de la carte ($room) : $blocked", blocked.isNotEmpty())
            android.util.Log.i("CarOverlayTouch", "autre UID : 0 appui bloqué, $room")
            shell("input keyevent KEYCODE_HOME")
        }
    }

    /** Whether this device blurs across windows, and what the card's window asks for. */
    private fun windowFacts(): String {
        var flags = 0
        var blurRadius = -1
        instrumentation.runOnMainSync {
            val lp = CarModeService.live?.overlayRootForTest()?.layoutParams as? android.view.WindowManager.LayoutParams
            flags = lp?.flags ?: 0
            if (android.os.Build.VERSION.SDK_INT >= 31) blurRadius = lp?.blurBehindRadius ?: -1
        }
        val wm = context.getSystemService(android.content.Context.WINDOW_SERVICE) as android.view.WindowManager
        val blur = if (android.os.Build.VERSION.SDK_INT >= 31) wm.isCrossWindowBlurEnabled else false
        val behind = (flags and android.view.WindowManager.LayoutParams.FLAG_BLUR_BEHIND) != 0
        val dim = (flags and android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND) != 0
        return "flou inter-fenêtres=$blur, BLUR_BEHIND=$behind (rayon $blurRadius), DIM_BEHIND=$dim"
            .also { android.util.Log.i("CarOverlayTouch", it) }
    }

    private fun actsBehind(): Boolean {
        var behind = true
        instrumentation.runOnMainSync {
            val lp = CarModeService.live?.overlayRootForTest()?.layoutParams as? android.view.WindowManager.LayoutParams
                ?: return@runOnMainSync
            val flags = lp.flags
            behind = (flags and android.view.WindowManager.LayoutParams.FLAG_BLUR_BEHIND) != 0 ||
                (flags and android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND) != 0 ||
                (android.os.Build.VERSION.SDK_INT >= 31 && lp.blurBehindRadius != 0)
        }
        return behind
    }

    /** Tap each point once; the ones the probe did not receive. */
    private fun missed(
        scenario: ActivityScenario<TouchProbeActivity>,
        points: List<Pair<Int, Int>>,
    ): List<Pair<Int, Int>> {
        // Each point gets up to five taps. A window that takes the touch takes
        // it EVERY time; the emulator also loses a short run of taps now and
        // then with no card at all (run 49376433989: four in a row on the
        // control), and a retry tells the two apart.
        //
        // `input tap` returns once the event is dispatched, not once the app
        // has read it, and waitForIdleSync does not wait for an event still in
        // the input channel: on a loaded emulator the DOWN arrives late. The
        // list is cleared ONCE per point (a late landing from an earlier try
        // still counts) and each try waits for the landing itself, up to
        // 1.5 s. A window that takes the touch never lets it land, so the
        // longer wait costs time only on a real failure. (The control's lost
        // centre points of runs 49384242595 to 49468638558 were Android's
        // « built for an older version » dialog: the module's targetSdk.)
        missDiag = ""
        shell("logcat -c")
        return points.filter { (x, y) ->
            scenario.onActivity { a -> a.landed.clear() }
            val lost = (1..5).none {
                tap(x, y)
                landedNear(scenario, x, y, 1_500)
            }
            // The first lost point says WHERE the tap went: the windows the
            // dispatcher could route it to, the focus, and its own log.
            if (lost && missDiag.isEmpty()) missDiag = touchDiagnosis(scenario)
            lost
        }
    }

    /** What the probe saw, and what the system had on screen, when a tap was lost. */
    private var missDiag = ""

    private fun touchDiagnosis(scenario: ActivityScenario<TouchProbeActivity>): String {
        var landed = emptyList<Pair<Int, Int>>()
        var focus = false
        scenario.onActivity { a ->
            landed = a.landed.toList()
            focus = a.hasWindowFocus()
        }
        val windows = shell("dumpsys input").lines()
            .map { it.trim() }
            .filter { it.contains("frame=[") && !it.contains("NOT_VISIBLE") }
            .map { line ->
                val name = Regex("name='([^']*)'").find(line)?.groupValues?.get(1) ?: line.take(80)
                val frame = Regex("frame=\\[[^ ]*").find(line)?.value ?: ""
                val touchable = Regex("touchableRegion=\\[[^\\]]*]").find(line)?.value ?: ""
                "$name $frame $touchable"
            }
            .take(12)
        val focused = shell("dumpsys window").lines()
            .filter { it.contains("mCurrentFocus") || it.contains("mFocusedApp") }
            .map { it.trim() }
        val dispatcher = shell("logcat -d -s InputDispatcher:* InputReader:* WindowManager:W").lines()
            .filter { it.isNotBlank() }.takeLast(12)
        return "probe reçu=$landed, focus probe=$focus, focus système=$focused, " +
            "fenêtres visibles=$windows, journal=$dispatcher"
    }

    /** Whether the probe received a finger at ([x], [y]) within [timeoutMs]. */
    private fun landedNear(
        scenario: ActivityScenario<TouchProbeActivity>,
        x: Int,
        y: Int,
        timeoutMs: Long,
    ): Boolean {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (true) {
            var landed = emptyList<Pair<Int, Int>>()
            scenario.onActivity { a -> landed = a.landed.toList() }
            if (landed.any { (lx, ly) -> abs(lx - x) <= 2 && abs(ly - y) <= 2 }) return true
            if (SystemClock.uptimeMillis() >= deadline) return false
            SystemClock.sleep(25)
        }
    }

    private fun dispatcherLog(): List<String> =
        shell("logcat -d -s InputDispatcher:*").lines().filter { it.isNotBlank() }.takeLast(20)

    /** The input windows that name this package, as the dispatcher sees them. */
    private fun inputWindows(): List<String> =
        shell("dumpsys input").lines()
            .filter { it.contains(context.packageName) || it.contains("touchableRegion") }
            .map { it.trim().take(400) }
            .take(16)

    /** The card window's bounds on screen, read from its root view. */
    private fun cardOnScreen(): Rect? {
        var out: Rect? = null
        instrumentation.runOnMainSync {
            val root = CarModeService.live?.overlayRootForTest() ?: return@runOnMainSync
            if (!root.isAttachedToWindow || root.width <= 0 || root.height <= 0) return@runOnMainSync
            val at = IntArray(2)
            root.getLocationOnScreen(at)
            out = Rect(at[0], at[1], at[0] + root.width, at[1] + root.height)
        }
        return out
    }

    private fun screenSize(): android.graphics.Point {
        val wm = context.getSystemService(android.content.Context.WINDOW_SERVICE) as android.view.WindowManager
        val point = android.graphics.Point()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealSize(point)
        return point
    }

    /**
     * A grid over the screen, minus the card (with a 24 px margin) and the
     * system bars' bands at the top and bottom. Nothing above 30 %: on the
     * emulator a tap at 15 % is lost with NO card up (the control, run
     * 49361295542: 1 then 2 of the 3 points at y = 360 of 2 400), the band
     * heads-up notifications use.
     */
    private fun besideTheCard(card: Rect, width: Int, height: Int): List<Pair<Int, Int>> {
        val keepOut = Rect(card).apply { inset(-24, -24) }
        val out = mutableListOf<Pair<Int, Int>>()
        for (fy in listOf(0.3f, 0.45f, 0.6f, 0.75f, 0.88f)) {
            for (fx in listOf(0.12f, 0.5f, 0.88f)) {
                val x = (width * fx).toInt()
                val y = (height * fy).toInt()
                if (!keepOut.contains(x, y)) out += x to y
            }
        }
        return out
    }

    /**
     * One tap through the platform's own `input tap`, which builds, stamps and
     * injects the pair and waits for it to be dispatched. Events hand-built
     * with UiAutomation.injectInputEvent lost one tap in two on this emulator
     * (runs 49361295542 to 49374324676), card or no card.
     */
    private fun tap(x: Int, y: Int) {
        shell("input touchscreen tap $x $y")
    }

    private fun shell(command: String): String {
        val pfd: ParcelFileDescriptor = instrumentation.uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.readBytes().decodeToString() }
    }

    private fun waitUntil(what: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 15_000
        while (SystemClock.uptimeMillis() < deadline) {
            // The condition runs on the test thread: one that reads views
            // posts to the main thread itself (cardOnScreen).
            if (condition()) return
            instrumentation.waitForIdleSync()
            SystemClock.sleep(50)
        }
        throw AssertionError("délai dépassé : $what")
    }
}
