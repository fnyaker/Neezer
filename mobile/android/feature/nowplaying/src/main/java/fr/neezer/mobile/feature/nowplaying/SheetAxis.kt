package fr.neezer.mobile.feature.nowplaying

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import kotlin.math.abs

/**
 * How much of a sideways travel a DOWNWARD one must reach to close the player:
 * `lib/gesture.js#DOWN_LEAN`, where the why and the source are.
 */
internal const val DOWN_LEAN = 0.5f

internal enum class SheetAxis { Close, Lift, Sideways }

/**
 * `lib/gesture.js#sheetAxis`: `null` while the finger is inside the slop. ON it,
 * the cover strip already drags (`>=`): a finger that stopped there one move gave
 * the strip a gesture the sheet then claimed too, and the player did not close.
 */
internal fun sheetAxis(travelX: Float, travelY: Float, slop: Float): SheetAxis? {
    val ax = abs(travelX)
    val ay = abs(travelY)
    return when {
        ax < slop && ay < slop -> null
        travelY > 0f && ay > ax * DOWN_LEAN -> SheetAxis.Close
        travelY < 0f && ay > ax -> SheetAxis.Lift
        else -> SheetAxis.Sideways
    }
}

/**
 * Whether this finger landed on the cover strip.
 *
 * The strip takes any finger whose SIDEWAYS travel leaves the slop, whatever it
 * did downwards, and a child answers before its parent: on a quick pull one
 * move carries both, so the title changed instead of the player closing. For
 * those fingers the sheet reads the move first (`Initial`), decides, and lets go.
 * Everywhere else (the seek rail) the child still answers first.
 */
internal class SleeveGrip {
    var held = false
}

internal val LocalSleeveGrip = staticCompositionLocalOf<SleeveGrip?> { null }

/** Marks the strip; the sheet reads the mark on the same `down`, after it. */
internal fun Modifier.sleeveGrip(): Modifier = composed {
    val grip = LocalSleeveGrip.current ?: return@composed Modifier
    pointerInput(grip) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            grip.held = true
            try {
                do {
                    val event = awaitPointerEvent(PointerEventPass.Final)
                } while (event.changes.any { it.pressed })
            } finally {
                grip.held = false
            }
        }
    }
}
