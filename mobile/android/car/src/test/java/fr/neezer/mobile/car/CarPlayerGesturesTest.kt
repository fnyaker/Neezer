package fr.neezer.mobile.car

import android.app.Activity
import android.graphics.Rect
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Duration
import uniffi.nz_ffi.TrackRow

/**
 * The three sizes, gesture-first (2026-12-13), driven with real MotionEvents
 * through the view tree:
 *
 * - the big card has NO previous/next button any more, a shuffle toggle, and a
 *   horizontal swipe ANYWHERE on it skips (its buttons keep their taps);
 * - a downward swipe on the card reduces it to the bar;
 * - the bar has no expand arrow: a swipe skips, up opens the card, a tap
 *   plays/pauses.
 *
 * The view is attached to a real (Robolectric) window, so a button's click and
 * the 550 ms long press run on the main looper exactly as on a phone; the
 * looper's clock only moves when a test says so.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h866dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CarPlayerGesturesTest {

    @Test
    fun theCardHasShuffleAndNoSkipButtons() {
        val (root, _) = laidOut()
        val names = clickableNames(root)
        assertTrue("pas de bouton Aléatoire : $names", "Aléatoire" in names)
        assertTrue("« Titre précédent » est encore un bouton : $names", "Titre précédent" !in names)
        assertTrue("« Titre suivant » est encore un bouton : $names", "Titre suivant" !in names)
        assertTrue("la poignée de déplacement est revenue : $names", names.none { it.startsWith("Déplacer") })
    }

    @Test
    fun aHorizontalSwipeOnTheCardSkipsAndATapStillPlays() {
        val (root, host) = laidOut()
        val d = root.resources.displayMetrics.density
        // Across the header (no button there), 60 dp to the right: next.
        swipe(root, 60f * d, 40f * d, 60f * d + 60f * d, 44f * d)
        assertEquals(1, host.next)
        assertEquals(0, host.previous)
        // 60 dp to the left: previous.
        swipe(root, 300f * d, 40f * d, 240f * d, 40f * d)
        assertEquals(1, host.previous)
        // 30 dp is not a skip.
        swipe(root, 60f * d, 40f * d, 90f * d, 40f * d)
        assertEquals(1, host.next)

        // A swipe that STARTS on the play button still skips…
        val play = center(root, find(root) { it.contentDescription == "Lire" }!!)
        swipe(root, play.first, play.second, play.first + 70f * d, play.second)
        assertEquals(2, host.next)
        assertEquals(0, host.toggles)
        // …and a tap on it is still a tap.
        swipe(root, play.first, play.second, play.first, play.second)
        assertEquals(1, host.toggles)

        val shuffle = center(root, find(root) { it.contentDescription == "Aléatoire" }!!)
        swipe(root, shuffle.first, shuffle.second, shuffle.first, shuffle.second)
        assertEquals(1, host.shuffles)
    }

    @Test
    fun aDownwardSwipeOnTheCardReducesToTheBar() {
        val (root, host) = laidOut()
        val d = root.resources.displayMetrics.density
        swipe(root, 150f * d, 40f * d, 152f * d, 100f * d)
        assertEquals(listOf(CarSize.MINI), host.sizes)
        assertEquals(CarSize.MINI, root.currentSize())
    }

    @Test
    fun theBarIsGesturesOnly() {
        val (root, host) = laidOut(CarSize.MINI)
        val d = root.resources.displayMetrics.density
        val names = clickableNames(root)
        assertTrue("la barre a encore des boutons : $names", names.size == 1)
        val bar = find(root) { it.isClickable && it.visibility == View.VISIBLE }!!
        assertTrue("la barre fait moins de 48 dp : ${bar.height / d}", bar.height >= (48 * d).roundToInt())

        val c = center(root, bar)
        swipe(root, c.first, c.second, c.first + 60f * d, c.second)
        assertEquals(1, host.next)
        swipe(root, c.first, c.second, c.first, c.second)
        assertEquals(1, host.toggles)
        swipe(root, c.first, c.second, c.first, c.second - 50f * d)
        assertEquals(CarSize.FULL, host.sizes.last())
    }

    @Test
    fun aLongPressThenAMoveDragsTheCardAndAHeldButtonDoesNotFire() {
        val (root, host) = laidOut()
        val d = root.resources.displayMetrics.density
        val t = SystemClock.uptimeMillis()
        event(root, MotionEvent.ACTION_DOWN, 150f * d, 40f * d, t)
        // Under the long press: a small move is not yet a drag.
        idle(500)
        event(root, MotionEvent.ACTION_MOVE, 151f * d, 40f * d, t + 500)
        assertEquals(0, host.moves)
        idle(100) // 600 ms: armed
        event(root, MotionEvent.ACTION_MOVE, 150f * d, 80f * d, t + 650)
        event(root, MotionEvent.ACTION_MOVE, 150f * d, 120f * d, t + 700)
        event(root, MotionEvent.ACTION_UP, 150f * d, 120f * d, t + 720)
        assertTrue("la carte n'a pas suivi le doigt", host.moves >= 1)
        assertEquals(1, host.endMoves)
        assertEquals(0, host.next + host.previous)

        // Held on « Lire » for 600 ms and released without moving: the person
        // asked for the drag, so the button does not toggle.
        val play = center(root, find(root) { it.contentDescription == "Lire" }!!)
        val t2 = SystemClock.uptimeMillis()
        event(root, MotionEvent.ACTION_DOWN, play.first, play.second, t2)
        idle(600)
        event(root, MotionEvent.ACTION_UP, play.first, play.second, t2 + 600)
        idle(0)
        assertEquals(0, host.toggles)
    }

    @Test
    fun theBarIsDraggedByALongPressThenAMove() {
        val (root, host) = laidOut(CarSize.MINI)
        val d = root.resources.displayMetrics.density
        val bar = find(root) { it.isClickable && it.visibility == View.VISIBLE }!!
        val c = center(root, bar)
        val t = SystemClock.uptimeMillis()
        event(root, MotionEvent.ACTION_DOWN, c.first, c.second, t)
        idle(600)
        event(root, MotionEvent.ACTION_MOVE, c.first + 30f * d, c.second - 80f * d, t + 650)
        event(root, MotionEvent.ACTION_UP, c.first + 30f * d, c.second - 80f * d, t + 700)
        assertTrue(host.moves >= 1)
        assertEquals(1, host.endMoves)
        // A drag is not a size change and not a skip.
        assertTrue(host.sizes.isEmpty())
        assertEquals(0, host.next + host.previous)
    }

    // -- helpers ----------------------------------------------------------------

    private fun laidOut(size: CarSize = CarSize.FULL): Pair<CarPlayerView, RecordingHost> {
        val host = RecordingHost()
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val root = CarPlayerView(activity, host)
        if (size != CarSize.FULL) root.setSize(size)
        activity.setContentView(
            root,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        idle(0)
        host.sizes.clear()
        return root to host
    }

    private fun idle(ms: Long) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    }

    private fun event(root: View, action: Int, x: Float, y: Float, at: Long) {
        val down = if (action == MotionEvent.ACTION_DOWN) at else downAt
        if (action == MotionEvent.ACTION_DOWN) downAt = at
        val e = MotionEvent.obtain(down, at, action, x, y, 0)
        root.dispatchTouchEvent(e)
        e.recycle()
    }

    private var downAt = 0L

    private fun swipe(root: View, x0: Float, y0: Float, x1: Float, y1: Float) {
        val t = SystemClock.uptimeMillis()
        event(root, MotionEvent.ACTION_DOWN, x0, y0, t)
        event(root, MotionEvent.ACTION_MOVE, (x0 + x1) / 2f, (y0 + y1) / 2f, t + 30)
        event(root, MotionEvent.ACTION_MOVE, x1, y1, t + 60)
        event(root, MotionEvent.ACTION_UP, x1, y1, t + 80)
        // A button's click is posted to the main looper by View itself.
        idle(0)
    }

    private fun center(root: ViewGroup, view: View): Pair<Float, Float> {
        val r = Rect(0, 0, view.width, view.height)
        root.offsetDescendantRectToMyCoords(view, r)
        return r.exactCenterX() to r.exactCenterY()
    }

    private fun find(root: View, predicate: (View) -> Boolean): View? {
        if (root.visibility != View.VISIBLE) return null
        if (predicate(root)) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) find(root.getChildAt(i), predicate)?.let { return it }
        }
        return null
    }

    private fun clickableNames(root: View): List<String> {
        val out = mutableListOf<String>()
        fun walk(v: View) {
            if (v.visibility != View.VISIBLE) return
            if (v !== root && v.isClickable &&
                v.importantForAccessibility != View.IMPORTANT_FOR_ACCESSIBILITY_NO
            ) out += v.contentDescription?.toString().orEmpty()
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(root)
        return out
    }

    private class RecordingHost : CarHost {
        override val prefs: CarPrefs = CarPrefs(RuntimeEnvironment.getApplication())
        var next = 0
        var previous = 0
        var toggles = 0
        var shuffles = 0
        var moves = 0
        var endMoves = 0
        val sizes = mutableListOf<CarSize>()

        override fun now(): CarNow? = null
        override fun isDriving(): Boolean = false
        override fun speedKmh(): Double = 0.0
        override fun isPassenger(): Boolean = false
        override fun setPassenger(value: Boolean) = Unit
        override fun togglePlay() {
            toggles++
        }
        override fun next() {
            next++
        }
        override fun previous() {
            previous++
        }
        override fun seekTo(seconds: Double) = Unit
        override fun toggleFavorite() = Unit
        override fun toggleShuffle() {
            shuffles++
        }
        override fun setSize(size: CarSize) {
            sizes += size
        }
        override fun setScreen(screen: CarScreen) = Unit
        override fun closeOverlay() = Unit
        override fun moveOverlayBy(dxPx: Int, dyPx: Int) {
            moves++
        }
        override fun endOverlayMove() {
            endMoves++
        }
        override fun launch(kind: String, id: String, title: String, track: TrackRow?) = Unit
        override fun openSettings() = Unit
        override fun toast(message: String) = Unit
    }
}
