// :playback — MOBILEKT09-12: Next and Previous are decided by the command Media3 used.
package fr.neezer.mobile.playback

import androidx.media3.common.Player
import org.junit.Assert.assertEquals
import org.junit.Test

class SeekPlanTest {
    /**
     * « Répéter tout » on the LAST title: Media3 wraps to window index 0, which in the
     * window `[len-2, len-1]` is `current - 1`. Before: Prev. Now: Next (the engine wraps).
     */
    @Test
    fun nextOnTheLastTitleWithRepeatIsNextNotPrevious() {
        val len = 12
        val current = len - 1
        val target = len - 2 // window index 0 of the window starting at len - 2
        assertEquals(
            SeekPlan.Kind.NEXT,
            SeekPlan.of(current, target, 0L, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM),
        )
        assertEquals(SeekPlan.Kind.NEXT, SeekPlan.of(current, target, 0L, Player.COMMAND_SEEK_TO_NEXT))
    }

    /** « Précédent » on the first title (repeat all) loops: the engine's Prev. */
    @Test
    fun previousOnTheFirstTitleIsPrev() {
        assertEquals(
            SeekPlan.Kind.PREV,
            SeekPlan.of(0, 101, 0L, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM),
        )
        assertEquals(SeekPlan.Kind.PREV, SeekPlan.of(0, 101, 0L, Player.COMMAND_SEEK_TO_PREVIOUS))
    }

    /** Past the first seconds « Précédent » restarts the title: a plain seek. */
    @Test
    fun previousOnTheCurrentTitleRestartsIt() {
        assertEquals(SeekPlan.Kind.SEEK, SeekPlan.of(5, 5, 0L, Player.COMMAND_SEEK_TO_PREVIOUS))
    }

    @Test
    fun otherSeeksKeepTheirIndexRules() {
        val seek = Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM
        assertEquals(SeekPlan.Kind.SEEK, SeekPlan.of(5, 5, 30_000L, seek))
        assertEquals(SeekPlan.Kind.NEXT, SeekPlan.of(5, 6, 0L, Player.COMMAND_SEEK_TO_MEDIA_ITEM))
        assertEquals(SeekPlan.Kind.PREV, SeekPlan.of(5, 4, 0L, Player.COMMAND_SEEK_TO_MEDIA_ITEM))
        assertEquals(SeekPlan.Kind.JUMP, SeekPlan.of(5, 9, 0L, Player.COMMAND_SEEK_TO_MEDIA_ITEM))
    }
}
