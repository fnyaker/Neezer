// :playback — the battery-exemption offer (docs/agents/mobile.md, "MB3c": "the
// battery-exemption offer once (only when a playback was killed by the system —
// a kv flag set at play, cleared at clean pause)"; android.md's
// `offerBatteryExemptionOnce`).
package fr.neezer.mobile.playback

/**
 * The few booleans the offer needs, behind an interface so the whole rule runs
 * on the JVM. [SharedPreferencesFlags] is the device's answer.
 */
interface FlagStore {
    fun getBoolean(key: String): Boolean

    /** Writes synchronously: the process may be killed right after the call. */
    fun putBoolean(key: String, value: Boolean)
}

/**
 * "Android killed us while we were playing, or while our player was lent" — and
 * "the person just lent it": the ONLY moments the app asks for an exemption from
 * battery optimisations.
 *
 * Why lending counts: a player another device drives must answer while it is
 * PAUSED and nobody looks at the phone (the car overlay over the navigation app).
 * No media session holds the process then, and a phone whose maker freezes
 * background apps cuts it: the friend's remote read « Lecteur hors ligne » after
 * about a minute of pause (reported 2026-12-05). The exemption is the platform's
 * own answer to "this app must keep running", and the moment a person lends the
 * player is the one where the system dialog explains itself.
 *
 * Why a flag and not a timer or a crash count: the system kills a background
 * process with no callback, so the evidence left behind is what the app wrote
 * before it started playing. A clean pause clears it, because a person who
 * stopped the music and then closed the app was not killed by anything.
 *
 * Why once ever: the exemption is a system dialog. Asking again after "Non" is
 * the nagging the old app's screen carried for a while; `ASKED` is what makes
 * "once" true, and it survives a reinstall of the same data directory.
 */
class BatteryExemption(private val store: FlagStore) {

    /**
     * The app started playing: if the process dies before the next clean pause,
     * that is a kill. Written with a commit (not an apply) exactly because the
     * death can follow within milliseconds.
     */
    fun notePlaying() {
        if (!store.getBoolean(PLAYING)) store.putBoolean(PLAYING, true)
    }

    /** A pause the person asked for (or the end of the queue): nothing was killed. */
    fun noteCleanPause() {
        if (store.getBoolean(PLAYING)) store.putBoolean(PLAYING, false)
    }

    /**
     * The player started (or stopped) answering a controller. A process that
     * dies while this flag is up was killed while lent. Written on transitions
     * only, with a commit, for the same reason as [notePlaying].
     */
    fun noteLent(lent: Boolean) {
        if (store.getBoolean(LENT) != lent) store.putBoolean(LENT, lent)
    }

    /**
     * At PROCESS start (`Application.onCreate`, once per process): did the last
     * run die while playing or while lent?
     *
     * It ANSWERS the question and clears the evidence. It used to run at the
     * media service's `onCreate`, which Android repeats inside one process: a
     * service recreated while the music played "discovered" a kill that never
     * happened.
     */
    fun processStarted(): Boolean {
        val playing = store.getBoolean(PLAYING)
        val lent = store.getBoolean(LENT)
        if (!playing && !lent) return false
        if (playing) store.putBoolean(PLAYING, false)
        if (lent) store.putBoolean(LENT, false)
        store.putBoolean(KILLED, true)
        return true
    }

    /**
     * The dialog belongs on screen: a kill happened, or the player is lent right
     * now ([lentNow]), and the person was never asked.
     */
    fun shouldOffer(lentNow: Boolean = false): Boolean =
        (store.getBoolean(KILLED) || lentNow) && !store.getBoolean(ASKED)

    /** The dialog was shown: never again, whatever the person answered. */
    fun markOffered() {
        store.putBoolean(ASKED, true)
        store.putBoolean(KILLED, false)
    }

    companion object {
        /** Written at play, cleared at a clean pause. */
        const val PLAYING = "battery.playing"

        /** Written while a controller can drive this player, cleared when none can. */
        const val LENT = "battery.lent"

        /** The last run died while playing or lent. */
        const val KILLED = "battery.killed"

        /** The dialog was already shown once, ever. */
        const val ASKED = "battery.asked"
    }
}
