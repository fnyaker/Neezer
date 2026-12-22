package fr.neezer.mobile.feature.podcasts

import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import fr.neezer.mobile.bridge.NzForeground
import fr.neezer.mobile.feature.trackactions.PlayingList
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import uniffi.nz_ffi.PlayState
import uniffi.nz_ffi.PlayerSnapshot

/**
 * MOBILEKT07-07: the show page's rows draw Play/Pause from the player snapshot, which
 * the page used to read once (the poll ran only while a sheet was open). With the
 * page-wide poll a change of the player shows within one 500 ms beat.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlayerStateFollowTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private fun snapshot(state: PlayState) = PlayerSnapshot(
        state = state,
        current = null,
        index = 0u,
        len = 0u,
        shuffle = false,
        repeat = uniffi.nz_ffi.Repeat.OFF,
        volume = 1.0f,
        muted = false,
        streaming = false,
        sleep = null,
        error = null,
        fault = null,
        version = 1uL,
    )

    @Test
    fun aPlayerChangeReachesThePageWithoutASheet() {
        val player = FakePodcastsPlayer()
        player.snapshotAnswer = snapshot(PlayState.PAUSED)
        rule.mainClock.autoAdvance = false
        rule.setContent {
            val s by rememberPlayerState(player, active = true)
            Text(if (s?.state == PlayState.PLAYING) "lecture" else "pause")
        }
        rule.mainClock.advanceTimeByFrame()
        rule.onNodeWithText("pause").assertExists()
        player.snapshotAnswer = snapshot(PlayState.PLAYING)
        rule.mainClock.advanceTimeBy(600)
        rule.onNodeWithText("lecture").assertExists()
    }

    /** In the background the page stops reading the player, and catches up at once on return. */
    @Test
    fun thePageReadsNoPlayerInTheBackground() {
        val player = FakePodcastsPlayer()
        player.snapshotAnswer = snapshot(PlayState.PAUSED)
        rule.mainClock.autoAdvance = false
        rule.setContent {
            val s by rememberPlayerState(player, active = true)
            Text(if (s?.state == PlayState.PLAYING) "lecture" else "pause")
        }
        rule.mainClock.advanceTimeByFrame()
        try {
            NzForeground.report(false)
            player.snapshotAnswer = snapshot(PlayState.PLAYING)
            rule.mainClock.advanceTimeBy(60_000)
            rule.onNodeWithText("pause").assertExists()
            NzForeground.report(true)
            rule.mainClock.advanceTimeBy(100)
            rule.onNodeWithText("lecture").assertExists()
        } finally {
            NzForeground.report(true)
        }
    }

    /** N25: with the player's own feed running, the page never reads it on a beat (20 reads in 10 s before). */
    @Test
    fun aFedPageNeverPollsThePlayer() {
        var reads = 0
        val inner = FakePodcastsPlayer().apply { snapshotAnswer = snapshot(PlayState.PLAYING) }
        val player = object : PodcastsPlayer by inner {
            override fun snapshot(): PlayerSnapshot? {
                reads += 1
                return inner.snapshot()
            }
        }
        try {
            PlayingList.publish(snapshot(PlayState.PLAYING))
            rule.mainClock.autoAdvance = false
            rule.setContent { rememberPlayerState(player, active = true) }
            rule.mainClock.advanceTimeBy(500)
            val before = reads
            rule.mainClock.advanceTimeBy(10_000)
            println("MEASURE n25: ${reads - before} lecture en 10 s")
            assertEquals(0, reads - before)
        } finally {
            PlayingList.publish(null)
        }
    }
}
