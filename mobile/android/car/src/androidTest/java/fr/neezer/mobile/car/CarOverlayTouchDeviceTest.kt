package fr.neezer.mobile.car

import android.graphics.Rect
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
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
            assertTrue("sans la carte, des appuis se perdent déjà : $controlMissed", controlMissed.isEmpty())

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
        val screen = screenSize()
        // Off the grid, and above any card (their tops sit below 50 %).
        warmUp(scenario, screen.x / 2 to (screen.y * 0.38f).toInt())
        scenario.onActivity { it.landed.clear() }
        for ((x, y) in points) tap(x, y)
        instrumentation.waitForIdleSync()
        var landed = emptyList<Pair<Int, Int>>()
        scenario.onActivity { landed = it.landed.toList() }
        return points.filter { (x, y) -> landed.none { (lx, ly) -> abs(lx - x) <= 2 && abs(ly - y) <= 2 } }
    }

    /**
     * The FIRST injected tap of a fresh screen is dropped on this emulator,
     * card or no card (runs 49361295542 and 49363924625: the control lost
     * exactly its first point each time; run 49368512356 lost the next one
     * after a single landed warm-up). Tap one point off the grid until two
     * land in a row, then count.
     */
    private fun warmUp(scenario: ActivityScenario<TouchProbeActivity>, point: Pair<Int, Int>) {
        // Two spots 120 px apart, in turn: a tap repeated on the SAME spot is
        // dropped every other time on this emulator (run 49370950636: one
        // spot, landed/lost alternating, never two in a row).
        var inARow = 0
        var turn = 0
        waitUntil("l'écran sous la carte reçoit deux appuis de suite") {
            var before = 0
            scenario.onActivity { before = it.downs.get() }
            val dx = if (turn++ % 2 == 0) 0 else 120
            tap(point.first + dx, point.second)
            instrumentation.waitForIdleSync()
            var after = 0
            scenario.onActivity { after = it.downs.get() }
            inARow = if (after > before) inARow + 1 else 0
            inARow >= 2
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

    private fun tap(x: Int, y: Int) {
        // Both events carry the time they are injected at: an UP stamped in the
        // future made the NEXT tap's DOWN older than it, and the dispatcher
        // dropped that DOWN as out of order (run 49366262657, the bar's first
        // point right after the warm-up tap on the same spot).
        val down = SystemClock.uptimeMillis()
        val ui = instrumentation.uiAutomation
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x.toFloat(), y.toFloat(), 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            ui.injectInputEvent(event, true)
            event.recycle()
        }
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
