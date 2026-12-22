package fr.neezer.mobile.bridge

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import uniffi.nz_ffi.PlayerApi
import uniffi.nz_ffi.PlayerCommand

/**
 * A tap that chooses what plays while its titles are still to be read: the core's
 * ticket (`Player::choose`), presented with the answer. Something else chosen
 * since: the answer is dropped. A pause said since: its queue comes paused.
 */
class NzPlayChoice(private val player: PlayerApi, private var choice: ULong) {
    /** What goes with the play (its seek) follows it: the ticket moves with it. */
    fun send(command: PlayerCommand, tapNs: ULong) {
        player.commandChosen(command, tapNs, choice)?.let { choice = it }
    }

    fun stands(again: Boolean = false): Boolean = player.choiceStands(choice, again)
}

/** The tap is this instant. */
fun PlayerApi.chosenNow(): NzPlayChoice = NzPlayChoice(this, choose())

/** Not a choice: an answer that only follows what plays now. */
fun PlayerApi.following(): NzPlayChoice = NzPlayChoice(this, currentChoice())

/** One command, under the tap's ticket when it has one. */
fun PlayerApi.send(choice: NzPlayChoice?, command: PlayerCommand, tapNs: ULong = 0uL) {
    if (choice == null) command(command, tapNs) else choice.send(command, tapNs)
}

/**
 * What every screen's player seam knows about « the last action wins ». A screen
 * whose play waits for a read takes [atTap] FIRST, and plays through what it got.
 */
interface LatePlayer<P : LatePlayer<P>> {
    /** This player, bound to the tap of this instant. */
    @Suppress("UNCHECKED_CAST")
    fun atTap(): P = this as P

    /** This player, for an answer that only follows what plays now (« Plus comme ça »). */
    @Suppress("UNCHECKED_CAST")
    fun following(): P = this as P

    /** Whether nothing else was chosen since that tap: a sentence about it is still of use. */
    fun stillChosen(): Boolean = true

    /** Its button tapped again meanwhile: `false` when the start must be asked anew. */
    fun tappedAgain(): Boolean = true
}

/**
 * A button whose play waits for the network. The same [begin] key tapped again is
 * one request, unless something else was chosen in between; another key gives the
 * first one up. A start given up is silent: the person knows what they chose.
 */
class LateStart<P : LatePlayer<P>>(
    private val scope: CoroutineScope,
    /** The key being asked, `null` once it is over: the button's spinner. */
    private val busy: (String?) -> Unit = {},
) {
    private var job: Job? = null
    private var asked: P? = null
    private var key: String? = null

    fun begin(key: String, player: P, failed: (Exception) -> Unit, start: suspend (P) -> Unit) {
        val waiting = asked
        if (waiting != null && this.key == key && waiting.tappedAgain()) return
        job?.cancel()
        val chosen = player.atTap()
        asked = chosen
        this.key = key
        busy(key)
        val mine = scope.launch {
            try {
                start(chosen)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (chosen.stillChosen()) failed(e)
            } finally {
                if (asked === chosen) {
                    asked = null
                    busy(null)
                }
            }
        }
        // It may have run to its end already.
        if (asked === chosen) job = mine
    }
}
