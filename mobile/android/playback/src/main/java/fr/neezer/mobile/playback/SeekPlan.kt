// :playback — what a Media3 seek means for the engine (docs/agents/mobile.md, MB3c:
// "commands go to Rust", "the facade holds no logic").
package fr.neezer.mobile.playback

import androidx.media3.common.Player

/**
 * Next, previous, a plain seek or a jump, decided from the COMMAND Media3 used first
 * and the indices second.
 *
 * Deciding from the index alone was wrong at the ends of a window: Media3 computes
 * « next » on the window it was handed, and with « Répéter tout » on the last title the
 * wrap lands on window index 0, which for a window `[len-2, len-1]` is `current - 1`:
 * a headset's Next played the PREVIOUS title (audit MOBILEKT09-12). Next and previous
 * are the engine's, which applies repeat and shuffle itself.
 */
internal object SeekPlan {
    enum class Kind { SEEK, NEXT, PREV, JUMP }

    fun of(current: Int, target: Int, positionMs: Long, seekCommand: Int): Kind = when {
        seekCommand == Player.COMMAND_SEEK_TO_NEXT ||
            seekCommand == Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> Kind.NEXT

        seekCommand == Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> Kind.PREV

        // « Précédent » past the first seconds restarts the current title.
        seekCommand == Player.COMMAND_SEEK_TO_PREVIOUS && target == current -> Kind.SEEK
        seekCommand == Player.COMMAND_SEEK_TO_PREVIOUS -> Kind.PREV

        target == current && positionMs >= 0 -> Kind.SEEK
        target == current + 1 && positionMs == 0L -> Kind.NEXT
        target == current - 1 && positionMs == 0L -> Kind.PREV
        else -> Kind.JUMP
    }
}
