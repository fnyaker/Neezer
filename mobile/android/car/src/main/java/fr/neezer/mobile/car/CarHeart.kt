package fr.neezer.mobile.car

/**
 * What the card's heart shows: the core's own answer, except between a tap and
 * the end of its request. Kept any longer, the tap hid every later change (a
 * heart taken back on the phone stayed full on the card).
 */
internal class CarHeart {
    @Volatile private var key = ""
    @Volatile private var tapped: Boolean? = null
    private var taps = 0

    /** What to draw for the title [now], the core saying [core]. */
    fun shown(now: String, core: Boolean?): Boolean? = tapped.takeIf { key == now } ?: core

    /** A tap on [now]: the heart flips from what is drawn. Answers the tap's number. */
    fun tap(now: String, core: Boolean?): Int {
        tapped = !(shown(now, core) ?: false)
        key = now
        return ++taps
    }

    /** Tap number [tap] was answered or refused: the core speaks again, unless a later tap waits. */
    fun settled(tap: Int) {
        if (tap == taps) tapped = null
    }

    /** The title changed: the tap belonged to the one before. */
    fun follow(now: String) {
        if (key != now) tapped = null
    }
}
