package fr.neezer.mobile.bridge

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Which title a sideways swipe asks for, the same on every surface: the
 * full-screen player's sleeves, the collapsed card, the car mode's three sizes.
 *
 * **Natural by default**: the finger drags the titles (left brings the next one
 * in from the right). One option, « Inverser le glissement des titres », turns
 * it over everywhere on this phone; what is drawn still follows the finger,
 * because the next title then lies on the left. `webapp/src/lib/swipe.js` is the
 * same rule, and `webapp/test/data/swipe-direction.json` holds both to one table.
 *
 * In `SharedPreferences` and not the core's `kv`: the car overlay answers a
 * swipe in a process that may not have opened the core yet.
 *
 * # The upgrade
 *
 * The car mode used to be the other way round (right = next) and had its own
 * switch, « Inverser gauche et droite » (`invertSwipe` in the `car` file). A
 * person who turned it ON did so to get left = next, which is today's default:
 * carrying their `true` over would hand them exactly what they had refused. A
 * `false` is the old default, not a choice. So the old key decides nothing: it
 * is dropped, and everyone starts natural.
 */
object NzSwipe {
    private const val FILE = "gestures"
    private const val KEY = "swipeInverted"

    /** The car's retired switch, and its file. */
    internal const val CAR_FILE = "car"
    internal const val CAR_KEY = "invertSwipe"

    private val state = MutableStateFlow<Boolean?>(null)
    private val shown = MutableStateFlow(false)

    /** true = the next title, false = the previous one. */
    fun forward(left: Boolean, inverted: Boolean): Boolean = left != inverted

    /** The option, live. [inverted] reads it first. */
    val changes: StateFlow<Boolean> = shown.asStateFlow()

    /** The option as this phone holds it (one small file, read once). */
    fun inverted(context: Context): Boolean {
        state.value?.let { return it }
        val app = context.applicationContext
        val car = app.getSharedPreferences(CAR_FILE, Context.MODE_PRIVATE)
        if (car.contains(CAR_KEY)) car.edit().remove(CAR_KEY).apply()
        val read = app.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(KEY, false)
        state.value = read
        shown.value = read
        return read
    }

    fun setInverted(context: Context, value: Boolean) {
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY, value).apply()
        state.value = value
        shown.value = value
    }

    /** For a test that plays a fresh process. */
    internal fun forget() {
        state.value = null
        shown.value = false
    }
}
