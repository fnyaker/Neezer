package fr.neezer.mobile.car

import android.os.Build
import android.view.WindowInsets
import android.view.WindowManager

/**
 * Reads the display's edges for [CarEdges.margins]: the system bars and the
 * cutout, plus the two gesture zones Android reserves — `systemGestures()`
 * (back on the sides, which the person's « sensibilité du geste retour »
 * widens or narrows) and `mandatorySystemGestures()` (home at the bottom,
 * which no app may exclude). Read from the WINDOW MANAGER's current metrics,
 * not from the overlay's own window: a window's insets are only what overlaps
 * it, and a 76 dp dot in the middle of the screen would read zero everywhere.
 *
 * Below Android 11 there is no such API: the margins are then the guess
 * [CarEdges] applies to a thin navigation bar, or nothing.
 */
internal object CarWindowEdges {

    fun margins(windowManager: WindowManager, density: Float): CarInsets {
        if (Build.VERSION.SDK_INT < 30) return CarEdges.margins(CarInsets())
        return try {
            val insets = windowManager.currentWindowMetrics.windowInsets
            val d = density.takeIf { it > 0f } ?: 1f
            fun read(types: Int): CarInsets {
                val i = insets.getInsets(types)
                return CarInsets(i.left / d, i.top / d, i.right / d, i.bottom / d)
            }
            CarEdges.margins(
                bars = read(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()),
                gestures = read(WindowInsets.Type.systemGestures()),
                mandatory = read(WindowInsets.Type.mandatorySystemGestures()),
            )
        } catch (_: Exception) {
            CarEdges.margins(CarInsets())
        }
    }
}
