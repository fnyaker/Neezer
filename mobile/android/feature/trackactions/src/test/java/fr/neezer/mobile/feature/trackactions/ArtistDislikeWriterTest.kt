package fr.neezer.mobile.feature.trackactions

import fr.neezer.mobile.bridge.NzHearts
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import uniffi.nz_ffi.ArtistDislikeOutcome
import uniffi.nz_ffi.HeartState

/** « Je n'aime pas cet artiste » as `actions.js#toggleArtistDislike` says it and undoes it. */
class ArtistDislikeWriterTest {

    private data class Toast(val text: String, val action: String?, val run: (() -> Unit)?)

    private val calls = mutableListOf<String>()
    private val toasts = mutableListOf<Toast>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    /** Which of the artist's ids names the title playing. */
    private var playing: String? = null
    private var answer: (Boolean) -> ArtistDislikeOutcome = { on ->
        ArtistDislikeOutcome(HeartState.DONE, on, unfollowed = on, keys = listOf("42", "row"), cause = null)
    }

    private val writer = ArtistDislikeWriter(
        write = { id, on, name, follow ->
            calls += "write $id $on $name $follow"
            answer(on)
        },
        drop = { ids ->
            calls += "drop $ids"
            (playing in ids).also { if (it) playing = null }
        },
        writes = scope,
        io = Dispatchers.Unconfined,
        causeText = { it.message.orEmpty() },
        toast = { text, action, run -> toasts += Toast(text, action, run) },
    )

    @Test
    fun aDislikeIsOneWriteAndItsUndoGivesTheFollowBackInSilence() {
        val hearts = mutableListOf<NzHearts.ArtistDrawn>()
        val listening = scope.launch { NzHearts.artists.collect { hearts += it } }
        writer.set("42", "Ascenseur", on = true)
        assertEquals(listOf("drop [42]", "write 42 true Ascenseur false", "drop [42, row]"), calls)
        assertEquals("Cet artiste ne sera plus proposé", toasts.single().text)
        assertEquals("Annuler", toasts.single().action)

        calls.clear()
        toasts.single().run?.invoke()
        assertEquals(listOf("write 42 false Ascenseur true"), calls)
        assertEquals("an undo says nothing", 1, toasts.size)
        assertEquals(listOf(false, true), hearts.map { it.on })
        assertEquals(listOf("42", "row"), hearts.first().ids)
        listening.cancel()
    }

    /** What is on screen drops them at the tap, by every id; an undo and a refusal give them back. */
    @Test
    fun theScreensHearOfItAtTheTap() {
        NzHearts.mute(NzHearts.muted.value.toList(), on = false)
        var atTap = emptySet<String>()
        val normal = answer
        answer = { on -> atTap = NzHearts.muted.value; normal(on) }
        writer.set("42", "Ascenseur", on = true)
        assertEquals("before the answer", setOf("42"), atTap)
        assertEquals(setOf("42", "row"), NzHearts.muted.value)
        toasts.last().run?.invoke()
        assertEquals(emptySet<String>(), NzHearts.muted.value)
        answer = { on -> ArtistDislikeOutcome(HeartState.REFUSED, !on, false, emptyList(), "hors ligne") }
        writer.set("42", "Ascenseur", on = true)
        assertEquals(emptySet<String>(), NzHearts.muted.value)
    }

    @Test
    fun aTitleOfTheirsPlayingIsSkippedAndSaid() {
        playing = "42"
        writer.set("42", "Ascenseur", on = true)
        assertEquals("Titre passé, cet artiste ne sera plus proposé", toasts.last().text)
        // Named by the row in the queue: known once the server gave every id.
        playing = "row"
        writer.set("42", "Ascenseur", on = true)
        assertEquals("Titre passé, cet artiste ne sera plus proposé", toasts.last().text)
    }

    @Test
    fun theWayBackSaysSoAndTouchesNoQueue() {
        writer.set("42", "Ascenseur", on = false)
        assertEquals(listOf("write 42 false Ascenseur false"), calls)
        assertEquals("Cet artiste peut de nouveau être proposé", toasts.single().text)
        assertNull(toasts.single().action)
    }

    @Test
    fun aRefusalSaysWhyAndARetryIsTheSameWrite() {
        answer = { on -> ArtistDislikeOutcome(HeartState.REFUSED, !on, false, emptyList(), "hors ligne") }
        writer.set("42", "Ascenseur", on = true)
        assertEquals("L'artiste n'a pas pu être écarté : hors ligne.", toasts.single().text)
        answer = { on -> ArtistDislikeOutcome(HeartState.DONE, on, false, listOf("42"), null) }
        toasts.single().run?.invoke()
        assertEquals("Cet artiste ne sera plus proposé", toasts.last().text)

        // A newer tap owns the artist: nothing to say.
        answer = { on -> ArtistDislikeOutcome(HeartState.SUPERSEDED, on, false, emptyList(), null) }
        toasts.clear()
        writer.set("42", "Ascenseur", on = true)
        assertEquals(emptyList<Toast>(), toasts)
    }
}
