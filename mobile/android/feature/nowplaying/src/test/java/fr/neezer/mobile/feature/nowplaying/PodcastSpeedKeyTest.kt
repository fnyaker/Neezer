package fr.neezer.mobile.feature.nowplaying

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** MOBILEKT05-04: an episode started from its show carries a channel id and no album. */
class PodcastSpeedKeyTest {
    @Test
    fun an_episode_without_an_album_is_keyed_by_its_channel() {
        val now = FakePlayerPort.track(episode = true, albumId = null).copy(channelId = "show-1")
        assertEquals("show-1", PodcastSpeed.keyOf(now))
    }

    @Test
    fun an_episode_with_only_an_album_keeps_the_album_key() {
        assertEquals("501", PodcastSpeed.keyOf(FakePlayerPort.track(episode = true)))
    }

    @Test
    fun a_music_track_has_no_key() {
        assertNull(PodcastSpeed.keyOf(FakePlayerPort.track()))
    }
}
