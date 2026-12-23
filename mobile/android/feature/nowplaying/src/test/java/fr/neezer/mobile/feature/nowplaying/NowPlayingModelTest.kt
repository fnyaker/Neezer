package fr.neezer.mobile.feature.nowplaying

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.nz_ffi.PlayState
import uniffi.nz_ffi.PositionInfo
import uniffi.nz_ffi.PlayerCommand
import uniffi.nz_ffi.Quality
import uniffi.nz_ffi.Repeat
import uniffi.nz_ffi.SleepTimer

/**
 * The full-screen player's rules, proved on the JVM: no JNA, no `.so`, no device.
 *
 * Every assertion is a COUNT or a COMMAND (`output_stats`-free): "one tap sends
 * one command", "a drag that lands where it started sends nothing", "the rail
 * reads the position 0 times when nothing draws it". Times never appear — the
 * plan's rule is counts, not clocks.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NowPlayingModelTest {
    private val undos = mutableListOf<() -> Unit>()

    private fun model(
        player: FakePlayerPort = FakePlayerPort(),
        service: FakeService = FakeService(),
        scope: TestScope,
        toasts: MutableList<String> = mutableListOf(),
    ): Pair<NowPlayingModel, MutableList<String>> {
        val model = NowPlayingModel(
            player = player,
            service = service,
            scope = scope,
            io = StandardTestDispatcher(scope.testScheduler),
            toast = { toasts += it },
            undoable = { text, undo -> toasts += text; undos += undo },
        )
        return model to toasts
    }

    /**
     * « Enregistrer en playlist »: the WHOLE queue, in order, read in pages of
     * 500 — a 4 000-title queue is 8 window calls, played rows included.
     */
    @Test
    fun the_whole_queue_is_read_in_pages_for_the_save() = runTest {
        val player = FakePlayerPort(
            snapshot = FakePlayerPort.snapshot(index = 1u, len = 4_000u),
            queueRows = FakePlayerPort.queueOf(4_000),
        )
        val (model, _) = model(player, scope = this)
        model.refresh()
        val source = model.state.value.queue as RowSource
        val before = source.windows
        val rows = model.queueRows()
        assertEquals(4_000, rows.size)
        assertEquals("9001", rows.first().key)
        assertEquals("13000", rows.last().key)
        assertEquals("eight pages of 500", 8, source.windows - before)
    }

    /**
     * « Marquer cette position » from the player's ⋯ (`markers.js#addMarkerAt`):
     * where the playhead is AT THE TAP, whole seconds, one request, the web's
     * toast. A music title marks nothing.
     */
    @Test
    fun an_episode_is_marked_where_the_playhead_is_at_the_tap() = runTest {
        val player = FakePlayerPort(
            snapshot = FakePlayerPort.snapshot(current = FakePlayerPort.track(key = "ep-1", episode = true)),
        )
        val service = FakeService()
        val (model, toasts) = model(player, service, scope = this)
        model.refresh()
        player.position = PositionInfo(754.6, 3600.0, 3600.0, true)
        model.markPosition()
        advanceUntilIdle()
        assertEquals(listOf("ep-1" to 754_000), service.markers)
        assertEquals(listOf("Marqueur ajouté à 12:34"), toasts)
        player.position = PositionInfo(5535.2, 7200.0, 7200.0, true)
        model.markPosition()
        advanceUntilIdle()
        assertEquals("past an hour, h:mm:ss", "Marqueur ajouté à 1:32:15", toasts.last())

        player.snapshot = FakePlayerPort.snapshot()
        model.refresh()
        model.markPosition()
        advanceUntilIdle()
        assertEquals("a music title marks nothing", 2, service.markers.size)
    }

    /** A tap answers in the same frame: the glyph flips BEFORE the command. */
    @Test
    fun a_tap_flips_the_glyph_and_sends_one_command() = runTest {
        val player = FakePlayerPort(snapshot = FakePlayerPort.snapshot(state = PlayState.PAUSED))
        val (model, _) = model(player, scope = this)
        model.refresh()
        model.toggle()
        assertEquals(PlayState.PLAYING, model.state.value.snapshot?.state)
        assertEquals(listOf(PlayerCommand.Play), player.commands)

        model.toggle()
        assertEquals(PlayState.PAUSED, model.state.value.snapshot?.state)
        assertEquals(listOf(PlayerCommand.Play, PlayerCommand.Pause), player.commands)
    }

    /**
     * **While a title buffers, the button pauses** (the web's `$playing` is the
     * intent): it read « Lecture » at every track start and every « Suivant »,
     * and a tap meant to pause sent « Play ». Fails on the old code: `Play`.
     */
    @Test
    fun a_tap_while_buffering_pauses() = runTest {
        val player = FakePlayerPort(snapshot = FakePlayerPort.snapshot(state = PlayState.BUFFERING))
        val (model, _) = model(player, scope = this)
        model.refresh()
        assertTrue("the button shows Pause while buffering", model.state.value.wantsPlay)
        model.toggle()
        assertEquals(listOf(PlayerCommand.Pause), player.commands)
        assertEquals(PlayState.PAUSED, model.state.value.snapshot?.state)
    }

    /** The repeat cycle is the SPA's: off → all → one → off, one command each. */
    @Test
    fun the_repeat_cycle_is_the_spas() = runTest {
        val player = FakePlayerPort()
        val (model, _) = model(player, scope = this)
        model.refresh()
        assertEquals(Repeat.OFF, model.state.value.repeat)
        model.cycleRepeat()
        assertEquals(Repeat.ALL, model.state.value.repeat)
        model.cycleRepeat()
        assertEquals(Repeat.ONE, model.state.value.repeat)
        model.cycleRepeat()
        assertEquals(Repeat.OFF, model.state.value.repeat)
        assertEquals(3, player.commands.count { it == PlayerCommand.CycleRepeat })
    }

    /** Shuffle moves NOW, and sends the flag it drew. */
    @Test
    fun shuffle_is_optimistic() = runTest {
        val player = FakePlayerPort()
        val (model, _) = model(player, scope = this)
        model.refresh()
        model.setShuffle(true)
        assertTrue(model.state.value.shuffle)
        assertEquals(listOf(PlayerCommand.SetShuffle(true)), player.commands)
    }

    /** A seek moves the rail at once and sends the seconds it shows. */
    @Test
    fun a_seek_moves_the_rail_then_the_engine() = runTest {
        val player = FakePlayerPort()
        val (model, _) = model(player, scope = this)
        model.refresh()
        model.seek(-4.0)
        assertEquals(0.0, model.state.value.position.positionS, 0.0)
        model.seek(42.5)
        assertEquals(42.5, model.state.value.position.positionS, 0.0)
        assertEquals(PlayerCommand.Seek(0.0), player.commands[0])
        assertEquals(PlayerCommand.Seek(42.5), player.commands[1])
    }

    /**
     * **Only what is AFTER the playhead can move or go.** The gesture's own rule
     * (`QueueList.svelte`): a drop on the playing row, or on a played one, sends
     * NOTHING — and a drag that lands where it started is not an edit either.
     */
    @Test
    fun the_queue_refuses_what_is_not_upcoming() = runTest {
        val player = FakePlayerPort()
        val (model, _) = model(player, scope = this)
        model.refresh() // index 1 of 4

        model.move(1, 3)
        model.move(0, 2)
        model.move(2, 2)
        assertTrue("nothing was sent: ${player.commands}", player.commands.isEmpty())

        model.move(2, 3)
        model.remove(0, "9001")
        model.remove(1, "9001")
        assertEquals(listOf(PlayerCommand.Move(2u, 3u)), player.commands)
    }

    /** « Vider la file » says what it did (rule 2: a silent button is a bug). */
    @Test
    fun clearing_the_queue_says_so() = runTest {
        val player = FakePlayerPort()
        val (model, toasts) = model(player, scope = this)
        model.refresh()
        model.clearUpcoming()
        assertEquals(listOf(PlayerCommand.ClearUpcoming), player.commands)
        assertEquals(listOf("File vidée"), toasts)

        // Nothing left to clear: no command, no toast.
        player.snapshot = FakePlayerPort.snapshot(index = 3u, len = 4u)
        model.refresh()
        model.clearUpcoming()
        assertEquals(1, player.commands.size)
        assertEquals(1, toasts.size)

        // « Annuler »: one command, the rows never left the core.
        undos.single()()
        assertEquals(listOf(PlayerCommand.ClearUpcoming, PlayerCommand.UndoClear), player.commands)
    }

    /**
     * **The quality applies at the NEXT track, and says so** (desktop D14a's
     * rule): the setting is saved once, nothing is re-opened, and the toast names
     * the wait. Choosing the rung that is already set is not an edit.
     */
    @Test
    fun the_quality_applies_at_the_next_track() = runTest {
        val player = FakePlayerPort()
        val (model, toasts) = model(player, scope = this)
        model.refresh()
        model.setQuality(Quality.FLAC)
        assertEquals(Quality.FLAC, player.currentAudio.quality)
        assertEquals(1, player.settings.size)
        assertEquals(listOf("Qualité : FLAC · au prochain titre"), toasts)
        assertTrue(player.commands.isEmpty())

        model.setQuality(Quality.FLAC)
        assertEquals(1, player.settings.size)
    }

    /** The sleep timer is the PLAYER's deadline; the menu only sends it. */
    @Test
    fun the_sleep_timer_is_the_players() = runTest {
        val player = FakePlayerPort()
        val (model, toasts) = model(player, scope = this)
        model.refresh()
        model.setSleep(SleepTimer.Minutes(30u))
        model.setSleep(SleepTimer.EndOfTrack)
        model.setSleep(null)
        assertEquals(
            listOf(SleepTimer.Minutes(30u), SleepTimer.EndOfTrack, null),
            player.sleeps,
        )
        assertEquals("Le lecteur s'arrêtera dans 30 minutes", toasts[0])
        assertEquals("Le lecteur s'arrêtera à la fin de ce titre", toasts[1])
        assertEquals("Minuteur désactivé", toasts[2])
    }

    /**
     * A timer the person did not set from the moon's menu is the player's
     * re-arm (play pressed right after the timer stopped the music): it is
     * said, once. A timer the menu set is not said twice, and a timer that
     * goes on running is not news.
     */
    @Test
    fun a_timer_set_again_by_the_player_is_said_once() = runTest {
        val player = FakePlayerPort()
        val (model, toasts) = model(player, scope = this)
        model.refresh()
        model.setSleep(SleepTimer.Minutes(30u))
        model.onSnapshot(player.snapshot)
        assertEquals(listOf("Le lecteur s'arrêtera dans 30 minutes"), toasts)

        model.onSnapshot(player.snapshot.copy(sleep = null, state = PlayState.PAUSED))
        val again = player.snapshot.copy(sleep = uniffi.nz_ffi.SleepState(30u, false))
        model.onSnapshot(again)
        model.onSnapshot(again.copy(sleep = uniffi.nz_ffi.SleepState(29u, false)))
        assertEquals("Minuteur relancé : 30 minutes", toasts.last())
        assertEquals(2, toasts.size)

        model.onSnapshot(again.copy(sleep = null))
        model.onSnapshot(again.copy(sleep = uniffi.nz_ffi.SleepState(0u, true)))
        assertEquals("Minuteur relancé : fin du titre", toasts.last())
    }

    /**
     * A podcast's rate is remembered for its SHOW and applied through the player;
     * music never keeps one (the snapshot's episode flag is the rule).
     */
    @Test
    fun a_podcast_rate_belongs_to_its_show() = runTest {
        val player = FakePlayerPort(
            snapshot = FakePlayerPort.snapshot(
                current = FakePlayerPort.track(key = "ep1", episode = true, albumId = "show-7"),
            ),
        )
        val service = FakeService()
        val (model, _) = model(player, service = service, scope = this)
        model.refresh()
        assertEquals(1f, model.speedRate())

        model.chooseSpeed(1.5f)
        assertEquals(1.5f, service.speed("show-7"))
        assertEquals(1.5f, player.currentAudio.speed)
        assertEquals(1.5f, model.speedRate())
    }

    /** Music has no rate chip and cannot be sped up. */
    @Test
    fun music_never_keeps_a_rate() = runTest {
        val player = FakePlayerPort()
        val service = FakeService()
        val (model, _) = model(player, service = service, scope = this)
        model.refresh()
        assertNull(model.speedRate())
        model.chooseSpeed(2f)
        assertEquals(1f, player.currentAudio.speed)
        assertTrue(service.speeds.isEmpty())
    }

    /**
     * **The acceptance's "0 FFI calls with the screen off"**: the rail's read is
     * counted, and a frame that draws nothing touches no binding.
     */
    @Test
    fun a_frame_that_draws_nothing_reads_no_position() = runTest {
        val player = FakePlayerPort()
        val (model, _) = model(player, scope = this)
        model.refresh()

        repeat(10) { model.framePosition(drawn = false) }
        assertEquals(0, player.positionReads)
        assertEquals(0, model.ticker.reads)

        model.framePosition(drawn = true)
        assertEquals(1, player.positionReads)
        assertEquals(1, model.ticker.reads)
    }

    /**
     * **The playhead moving does not move the player's state** (« animations
     * hyper lentes », 2026-12-01): 60 frames of a playing title change the
     * position flow 60 times and [NowPlayingModel.state] not once — the sheet
     * and the mini bar are composed from that state, so each change re-composed
     * all of them. Fails on the old code: 60 state changes.
     */
    @Test
    fun sixty_frames_move_the_playhead_and_not_the_state() = runTest {
        val player = FakePlayerPort()
        val (model, _) = model(player, scope = this)
        model.refresh()
        model.framePosition(drawn = true)
        val before = model.state.value
        var positions = 0
        repeat(60) { frame ->
            player.position = PositionInfo(1.0 + frame / 60.0, 180.0, 180.0, true)
            model.framePosition(drawn = true)
            if (model.position.value.positionS == 1.0 + frame / 60.0) positions += 1
        }
        assertEquals("the rail saw every frame", 60, positions)
        assertTrue("the state did not change identity", model.state.value === before)
        // A real change of what the whole player shows still lands.
        player.position = PositionInfo(2.0, 180.0, 180.0, false)
        model.framePosition(drawn = true)
        assertTrue(model.state.value !== before)
    }

    /** The words are asked for when the AUDIO is under way, never before it. */
    @Test
    fun the_words_wait_for_the_audio() = runTest {
        val player = FakePlayerPort(snapshot = FakePlayerPort.snapshot(state = PlayState.BUFFERING))
        val (model, _) = model(player, scope = this)
        model.refresh()
        assertNull(model.lyricsKeyWhenPlayable())

        player.snapshot = FakePlayerPort.snapshot(state = PlayState.PLAYING)
        model.onSnapshot(player.snapshot)
        assertEquals("9001", model.lyricsKeyWhenPlayable())
    }

    /** A queue change asks the player for a FRESH handle, and bumps the version. */
    @Test
    fun a_queue_change_rewindows_the_list() = runTest {
        val player = FakePlayerPort()
        val (model, _) = model(player, scope = this)
        model.refresh()
        assertEquals(0L, model.state.value.queueVersion)
        model.onQueueChanged(7L)
        assertEquals(7L, model.state.value.queueVersion)
    }

    /**
     * The mini card's swipe back is the title BEFORE, whatever the position (the
     * cover strip's rule), never « Précédent »'s restart past 3 s; on the first
     * title it falls back to that rule.
     */
    @Test
    fun a_swipe_back_plays_the_title_before() = runTest {
        val player = FakePlayerPort()
        player.position = PositionInfo(42.0, 180.0, 180.0, true)
        val (model, _) = model(player, scope = this)
        model.refresh()
        model.previousTitle()
        assertEquals(listOf<PlayerCommand>(PlayerCommand.Jump(0u, "9001")), player.commands)

        player.commands.clear()
        player.snapshot = FakePlayerPort.snapshot(index = 0u)
        model.refresh()
        model.previousTitle()
        assertEquals(listOf<PlayerCommand>(PlayerCommand.Prev), player.commands)
    }

    /**
     * A push older than what [NowPlayingModel.refresh] read is about the title
     * before: drawn, two quick swipes back both left from it and played the same row.
     */
    @Test
    fun an_older_push_never_brings_a_title_back() = runTest {
        val player = FakePlayerPort()
        val (model, _) = model(player, scope = this)
        val before = FakePlayerPort.snapshot(index = 3u).copy(version = 10uL)
        player.snapshot = FakePlayerPort.snapshot(index = 2u).copy(version = 11uL)
        model.refresh()
        model.onSnapshot(before)
        assertEquals(2, model.state.value.index)
        model.previousTitle()
        assertEquals(listOf<PlayerCommand>(PlayerCommand.Jump(1u, "9002")), player.commands)
        player.snapshot = before
        model.refresh()
        assertEquals("a late read either", 2, model.state.value.index)
    }

    /** A jump names the row it plays (the key is the queue's own identity). */
    @Test
    fun a_jump_names_its_row() = runTest {
        val player = FakePlayerPort()
        val (model, _) = model(player, scope = this)
        model.refresh()
        model.jump(3, "9004")
        model.jump(-1, "x")
        assertEquals(listOf(PlayerCommand.Jump(3u, "9004")), player.commands)
    }

    /** The counters the acceptance quotes come from the ports, not from a clock. */
    @Test
    fun the_state_draws_the_queue_counts() = runTest {
        val player = FakePlayerPort(snapshot = FakePlayerPort.snapshot(index = 1u, len = 4000u))
        val (model, _) = model(player, scope = this)
        model.refresh()
        assertEquals(3998, model.state.value.upcoming)
        assertEquals(215.0, model.state.value.durationS, 0.0)
    }

    /**
     * The header's genre (`.ctx-s`): the disk copy paints first with 0 requests,
     * the server is asked ONCE and only while the audio plays (the lyrics' ladder
     * rule), and a title still being measured leaves the line empty.
     */
    @Test
    fun the_genre_line_reads_the_copy_then_asks_once_while_playing() = runTest {
        var asked = 0
        val service = object : NowPlayingService by FakeService() {
            override suspend fun cachedStyle(key: String) =
                if (key == "a") null else uniffi.nz_ffi.TrackStyleData("Jazz", 0u)

            override suspend fun trackStyle(key: String): uniffi.nz_ffi.TrackStyleData {
                asked += 1
                return if (key == "a") uniffi.nz_ffi.TrackStyleData("Ambient", 120u) else uniffi.nz_ffi.TrackStyleData("", 0u)
            }
        }
        val model = NowPlayingModel(
            player = FakePlayerPort(),
            service = service,
            scope = this,
            io = StandardTestDispatcher(testScheduler),
            toast = {},
        )
        model.loadStyle("a", playing = false)
        assertNull(model.state.value.style)
        assertEquals("paused: no request", 0, asked)
        model.loadStyle("a", playing = true)
        assertEquals("Ambient · 120 BPM", model.state.value.style)
        assertEquals(1, asked)
        model.loadStyle("a", playing = true)
        assertEquals("known: no second request", 1, asked)
        model.loadStyle("b", playing = false)
        assertEquals("the copy, no request", "Jazz", model.state.value.style)
        assertEquals(1, asked)
        assertEquals("b", model.state.value.styleKey)
        model.loadStyle("b", playing = true)
        assertNull("its genre was taken away elsewhere", model.state.value.style)
        assertEquals(2, asked)
        assertNull(styleLine(uniffi.nz_ffi.TrackStyleData(" ", 90u)))
    }

    /** The genre lands on the title that plays, and a tag given over the player at once. */
    @Test
    fun the_genre_line_follows_the_title_while_it_plays() = runTest {
        val measured = CompletableDeferred<uniffi.nz_ffi.TrackStyleData>()
        val tags = Channel<uniffi.nz_ffi.TrackStyleData>()
        val service = object : NowPlayingService by FakeService() {
            override suspend fun cachedStyle(key: String): uniffi.nz_ffi.TrackStyleData? = null

            override suspend fun trackStyle(key: String) = measured.await()

            override suspend fun styleChanged(key: String) = tags.receive()
        }
        val model = NowPlayingModel(
            player = FakePlayerPort(),
            service = service,
            scope = this,
            io = StandardTestDispatcher(testScheduler),
            toast = {},
        )
        val header = launch { model.loadStyle("a", playing = true) }
        advanceUntilIdle()
        assertNull(model.state.value.style)
        measured.complete(uniffi.nz_ffi.TrackStyleData("Ambient", 120u))
        advanceUntilIdle()
        assertEquals("Ambient · 120 BPM", model.state.value.style)
        tags.send(uniffi.nz_ffi.TrackStyleData("Hardtek", 120u))
        advanceUntilIdle()
        assertEquals("Hardtek · 120 BPM", model.state.value.style)
        tags.send(uniffi.nz_ffi.TrackStyleData("", 0u))
        advanceUntilIdle()
        assertNull("removed", model.state.value.style)
        header.cancel()
    }
}
