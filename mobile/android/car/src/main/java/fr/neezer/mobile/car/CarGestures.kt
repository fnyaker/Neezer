package fr.neezer.mobile.car

import fr.neezer.mobile.bridge.NzSwipe
import kotlin.math.abs

/**
 * The car overlay's pure rules for touch and placement: how a release is read
 * (tap, swipe, nothing), how far from the screen's edges any of the three sizes
 * may sit, and when and where the dot's title bubble appears. No Android type,
 * so `CarGesturesTest` holds every number on the JVM.
 */

/** What one released touch meant. */
enum class CarSwipe { TAP, LEFT, RIGHT, UP, DOWN, NONE }

/**
 * The detector's thresholds. They are the prototype's, kept because the dot
 * already uses them and the owner calls the dot « nickel »:
 *
 * - **long press 550 ms**, longer than Android's own `ViewConfiguration`
 *   long-press timeout (400 ms since Android 12, 500 ms before): a bump on the
 *   road while a thumb rests on the card must not arm a drag;
 * - **swipe 40 dp**, five times the platform's 8 dp touch slop
 *   (`ViewConfiguration.getScaledTouchSlop`), so a tap that slides under a
 *   moving car is not a skip;
 * - **tap under 14 dp** in both axes;
 * - a horizontal swipe must also be more horizontal than vertical.
 */
object CarGesture {
    const val LONG_PRESS_MS = 550L
    const val SWIPE_DP = 40f
    const val TAP_DP = 14f

    /** The content leans with a horizontal finger: 35 % of the travel, 28 dp at most. */
    const val FOLLOW = 0.35f
    const val FOLLOW_MAX_DP = 28f

    /** What a release [dxDp]/[dyDp] (dp, from the down point) means. */
    fun classify(dxDp: Float, dyDp: Float): CarSwipe = when {
        abs(dxDp) >= SWIPE_DP && abs(dxDp) > abs(dyDp) ->
            if (dxDp < 0f) CarSwipe.LEFT else CarSwipe.RIGHT
        dyDp <= -SWIPE_DP -> CarSwipe.UP
        dyDp >= SWIPE_DP -> CarSwipe.DOWN
        abs(dxDp) < TAP_DP && abs(dyDp) < TAP_DP -> CarSwipe.TAP
        else -> CarSwipe.NONE
    }

    /**
     * true = next, false = previous, null = not a skip. The app's one rule
     * ([NzSwipe]): the finger drags the titles, left is the next one, unless
     * the person inverted it for the whole phone.
     */
    fun skipsForward(swipe: CarSwipe, invert: Boolean): Boolean? = when (swipe) {
        CarSwipe.RIGHT -> NzSwipe.forward(left = false, inverted = invert)
        CarSwipe.LEFT -> NzSwipe.forward(left = true, inverted = invert)
        else -> null
    }

    /** How far (dp) the content follows a horizontal drag of [dxDp]. */
    fun follow(dxDp: Float): Float = (dxDp * FOLLOW).coerceIn(-FOLLOW_MAX_DP, FOLLOW_MAX_DP)
}

/**
 * How far from each screen edge the overlay may sit, in dp.
 *
 * Android's gesture navigation takes an inward swipe that STARTS inside its
 * side zones as « back », and a swipe from the bottom zone as home / quick
 * switch, before any window sees it (developer.android.com, *Gesture
 * navigation: handle conflicting app gestures*); the bottom one cannot even be
 * excluded. A dot parked on the edge therefore lost its « suivant » to the back
 * gesture. The margin is what the platform reports for THIS phone — the larger
 * of the system bars, the cutout, `WindowInsets.Type.systemGestures()` and
 * `mandatorySystemGestures()` on each side — plus a [GAP_DP] for the finger's
 * contact patch. That follows the person's own back-sensitivity setting and is
 * zero at the sides on a 3-button phone, so it constrains only where there is
 * a real conflict.
 *
 * When Android reports no gesture zone at all but the navigation bar is the
 * thin gestural handle (under [GESTURAL_BAR_MAX_DP], a 3-button bar is 48 dp),
 * the zones are guessed at [GUESSED_BACK_DP] a side rather than trusted as zero.
 */
object CarEdges {
    const val GAP_DP = 4f
    const val GUESSED_BACK_DP = 24f
    const val GESTURAL_BAR_MAX_DP = 40f

    fun margins(
        bars: CarInsets,
        gestures: CarInsets = CarInsets(),
        mandatory: CarInsets = CarInsets(),
    ): CarInsets {
        val zones = if (isZero(gestures) && isZero(mandatory) &&
            bars.bottomDp > 0f && bars.bottomDp < GESTURAL_BAR_MAX_DP
        ) {
            CarInsets(GUESSED_BACK_DP, 0f, GUESSED_BACK_DP, bars.bottomDp)
        } else {
            gestures
        }
        return CarInsets(
            leftDp = side(bars.leftDp, zones.leftDp, mandatory.leftDp),
            topDp = side(bars.topDp, zones.topDp, mandatory.topDp),
            rightDp = side(bars.rightDp, zones.rightDp, mandatory.rightDp),
            bottomDp = side(bars.bottomDp, zones.bottomDp, mandatory.bottomDp),
        )
    }

    private fun side(a: Float, b: Float, c: Float): Float {
        val widest = maxOf(a, b, c).takeIf { it.isFinite() } ?: 0f
        return if (widest > 0f) widest + GAP_DP else 0f
    }

    private fun isZero(insets: CarInsets): Boolean =
        insets.leftDp <= 0f && insets.topDp <= 0f && insets.rightDp <= 0f && insets.bottomDp <= 0f
}

/**
 * The optional title bubble above the dot.
 *
 * Timing: in over [ENTER_MS] (Material 3's « short » band for a small element
 * entering, emphasized-decelerate), held [HOLD_MS], out over [EXIT_MS]. One
 * title line is read in a single glance well under the 2 s single-glance limit
 * of NHTSA's visual-manual driver-distraction guidelines; four seconds leaves
 * the driver free to choose WHEN to glance instead of having to look now.
 */
object CarBubble {
    const val ENTER_MS = 220L
    const val HOLD_MS = 4_000L
    const val EXIT_MS = 180L
    const val RISE_DP = 6f
    const val GAP_DP = 8f
    const val MAX_WIDTH_DP = 220f

    /** The identity of what plays, for « did the track change ». */
    fun key(title: String?, artist: String?): String? =
        title?.trim()?.takeIf { it.isNotEmpty() }?.let { "$it\u0000${artist.orEmpty().trim()}" }

    /**
     * Show only for a real change seen after the first paint ([primed]): the
     * card opening on a title that was already playing is not news.
     */
    fun shouldShow(
        enabled: Boolean,
        size: CarSize,
        primed: Boolean,
        previousKey: String?,
        nextKey: String?,
    ): Boolean = enabled && size == CarSize.ULTRA && primed &&
        nextKey != null && nextKey != previousKey

    /**
     * The bubble's top-left (px): centred above the dot, kept inside the
     * margins, and BELOW the dot when there is no room above it.
     */
    fun origin(
        dotX: Int,
        dotY: Int,
        dotSize: Int,
        width: Int,
        height: Int,
        screenWidth: Int,
        marginLeft: Int,
        marginRight: Int,
        marginTop: Int,
        gap: Int,
    ): Pair<Int, Int> {
        val minX = marginLeft
        val maxX = (screenWidth - marginRight - width).coerceAtLeast(minX)
        val x = (dotX + dotSize / 2 - width / 2).coerceIn(minX, maxX)
        val above = dotY - gap - height
        val y = if (above >= marginTop) above else dotY + dotSize + gap
        return x to y
    }
}
