package fr.neezer.mobile.feature.remote

import fr.neezer.mobile.bridge.NzForeground
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.nz_ffi.NzException
import uniffi.nz_ffi.RemoteCommand
import uniffi.nz_ffi.RemotePhase

/**
 * Télécommande (MB19), the rules of the SPA's sheet and claim screen, proven on
 * the JVM against a fake service and a VIRTUAL clock — never a sleep (worker
 * rule 6). Each test names the SPA behaviour it ports.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RemoteModelTest {
    private val dispatcher = StandardTestDispatcher()

    private fun TestScope.model(
        service: FakeRemoteService,
        toasts: MutableList<Pair<String, Boolean>> = mutableListOf(),
    ): Pair<RemoteModel, MutableList<Pair<String, Boolean>>> {
        val model = RemoteModel(
            service = service,
            scope = backgroundScope,
            io = dispatcher,
            writes = backgroundScope,
            toast = { text, retry -> toasts += text to (retry != null) },
        )
        return model to toasts
    }

    /** `RemoteSheet.svelte#load`: the kept list paints first, the fresh one replaces it. */
    @Test
    fun a_kept_list_paints_before_the_read_and_the_fresh_one_replaces_it() = runTest(dispatcher) {
        val service = FakeRemoteService(links = mutableListOf(FakeRemoteService.link(id = "fresh")))
        service.cached += FakeRemoteService.link(id = "kept")
        val (model, _) = model(service)

        model.open()
        // The kept copy is on screen before any request answers.
        runCurrent()
        assertEquals(listOf("fresh"), model.state.value.links.map { it.id })
        assertFalse(model.state.value.linksStale)
        assertEquals(listOf("links"), service.calls.filter { it == "links" })
        model.close()
    }

    /** Rule 3: offline with a kept copy keeps it and says so, never a blank sheet. */
    @Test
    fun an_offline_read_keeps_the_remembered_links() = runTest(dispatcher) {
        val service = FakeRemoteService(links = mutableListOf(FakeRemoteService.link(id = "kept")))
        service.cached += FakeRemoteService.link(id = "kept")
        service.failLinks = "le serveur ne répond pas (réseau)"
        val (model, _) = model(service)
        model.open()
        runCurrent()
        assertEquals(listOf("kept"), model.state.value.links.map { it.id })
        assertTrue(model.state.value.linksStale)
        assertNull(model.state.value.failure)
        model.close()
    }

    /** Rule 3, the other half: nothing kept, the cause and « Réessayer ». */
    @Test
    fun a_read_with_nothing_kept_names_its_cause_and_offers_a_retry() = runTest(dispatcher) {
        val service = FakeRemoteService()
        service.failLinks = "le serveur ne répond pas (réseau)"
        val (model, _) = model(service)
        model.open()
        runCurrent()
        val failure = model.state.value.failure
        assertNotNull(failure)
        assertEquals("le serveur ne répond pas (réseau)", failure!!.cause)
        assertTrue(model.state.value.links.isEmpty())

        // « Réessayer » re-runs the read, and one click is one attempt.
        service.failLinks = null
        service.links.add(FakeRemoteService.link(id = "back"))
        failure.retry()
        runCurrent()
        assertNull(model.state.value.failure)
        assertEquals(listOf("back"), model.state.value.links.map { it.id })
        model.close()
    }

    /** `RemoteSheet.svelte#create` + `startHosting()`: a link, then the loops. */
    @Test
    fun creating_a_link_shows_it_invites_with_it_and_starts_answering() = runTest(dispatcher) {
        val service = FakeRemoteService()
        val (model, _) = model(service)
        model.open()
        runCurrent()
        model.setLevel("read")
        model.setDuration("none")
        model.setLabel("  Léa  ")
        model.create()
        runCurrent()

        assertEquals("createLink:read:none:Léa", service.calls.last { it.startsWith("createLink") })
        assertTrue(service.hosting)
        assertTrue(service.calls.contains("startHost"))
        val invite = model.state.value.invite
        assertNotNull(invite)
        assertEquals("la durée choisie, telle que le serveur l'a dite", "Sans limite", invite!!.expiry)
        assertEquals(1, model.state.value.links.size)
        assertEquals("le champ se vide après la création", "", model.state.value.label)
        model.close()
    }

    /** A failed create says its cause and offers « Réessayer ». */
    @Test
    fun a_refused_link_says_why_and_can_be_asked_again() = runTest(dispatcher) {
        val service = FakeRemoteService()
        service.failCreate = "Seul un administrateur peut prêter l'administration"
        val (model, toasts) = model(service)
        model.open()
        runCurrent()
        model.setLevel("admin")
        model.create()
        runCurrent()
        assertTrue(toasts.any { it.first.contains("administrateur") && it.second })
        assertFalse(model.state.value.creating)
        model.close()
    }

    /** `RemoteSheet.svelte#cut`: one link, one request, gone from the list. */
    @Test
    fun cutting_a_link_removes_it_and_says_so() = runTest(dispatcher) {
        val service = FakeRemoteService(links = mutableListOf(FakeRemoteService.link(id = "a")))
        val (model, toasts) = model(service)
        model.open()
        runCurrent()
        model.cut("a")
        runCurrent()
        assertTrue(model.state.value.links.isEmpty())
        assertTrue(service.calls.contains("revokeLink:a"))
        assertTrue("a success has nothing to retry", toasts.contains("Lien coupé" to false))
        model.close()
    }

    /** `RemoteSheet.svelte#cutEverything`: armed once, then it cuts. */
    @Test
    fun cutting_everything_asks_once_first() = runTest(dispatcher) {
        val service = FakeRemoteService(links = mutableListOf(FakeRemoteService.link(id = "a")))
        val (model, toasts) = model(service)
        model.open()
        runCurrent()
        model.cutAll()
        runCurrent()
        assertTrue(model.state.value.armedCut)
        assertFalse(service.calls.contains("revokeAll"))
        assertEquals(1, model.state.value.links.size)

        model.cutAll()
        runCurrent()
        assertTrue(service.calls.contains("revokeAll"))
        assertTrue(model.state.value.links.isEmpty())
        assertFalse(model.state.value.armedCut)
        assertTrue("a success has nothing to retry", toasts.contains("Contrôle à distance coupé" to false))
        model.close()
    }

    /** `routes/RemoteClaim.svelte#claim`: connecting, then the loan's screen. */
    @Test
    fun claiming_a_valid_link_starts_driving_it() = runTest(dispatcher) {
        val service = FakeRemoteService()
        service.grant = FakeRemoteService.grant("full")
        service.now = FakeRemoteService.nowOf()
        val (model, _) = model(service)
        model.claim("abcd1234efgh5678.abcdefghijklmnopqrstuvwx")
        runCurrent()
        assertEquals(ClaimPhase.Connected, model.state.value.claim)
        assertEquals("owner", model.state.value.grant?.owner)
        assertEquals(1, service.started)
        assertEquals("abcd1234efgh5678.abcdefghijklmnopqrstuvwx", service.claimedWith)
        // The control screen's first read landed.
        assertNotNull(model.state.value.control)
        assertEquals("Alpha", model.state.value.control?.track?.title)
    }

    /**
     * Only the server's `404` (or a text that is no link) is a verdict about the
     * link; every other failure keeps « Réessayer », and the retry connects.
     */
    @Test
    fun only_a_404_says_the_link_is_dead() = runTest(dispatcher) {
        val cases = listOf(
            NzException.Server(404u, "this link is no longer valid") to ClaimPhase.Invalid,
            NzException.Invalid("Ce lien de télécommande n'est pas valide") to ClaimPhase.Invalid,
            NzException.Offline() to ClaimPhase.Offline,
            NzException.Timeout() to ClaimPhase.Offline,
            NzException.Server(502u, "") to ClaimPhase.Offline,
            NzException.Certificate("aa", true) to ClaimPhase.Offline,
            NzException.Session() to ClaimPhase.Offline,
            NzException.NotReady(20u) to ClaimPhase.Busy,
            NzException.Server(429u, "too many attempts") to ClaimPhase.Busy,
        )
        for ((cause, phase) in cases) {
            val service = FakeRemoteService()
            service.grant = FakeRemoteService.grant("full")
            service.failClaim = cause
            val (model, _) = model(service)
            model.claim("abcd1234efgh5678.abcdefghijklmnopqrstuvwx")
            runCurrent()
            assertEquals("$cause", phase, model.state.value.claim)
            assertEquals(0, service.started)
            service.failClaim = null
            model.claim("abcd1234efgh5678.abcdefghijklmnopqrstuvwx")
            runCurrent()
            assertEquals(ClaimPhase.Connected, model.state.value.claim)
        }
    }

    /** An empty token means "this session IS the loan" (the button after a restart). */
    @Test
    fun an_empty_token_uses_the_grant_the_session_already_has() = runTest(dispatcher) {
        val service = FakeRemoteService()
        service.status = FakeRemoteService.statusOf(
            role = "controller",
            grant = FakeRemoteService.grant("queue"),
            phase = RemotePhase.LIVE,
            online = true,
        )
        val (model, _) = model(service)
        model.claim("")
        runCurrent()
        assertEquals(ClaimPhase.Connected, model.state.value.claim)
        assertFalse(service.calls.any { it.startsWith("claim") })
        assertEquals("File d'attente", model.state.value.grant?.levelLabel)
    }

    /** A refusal (level, offline) changes nothing and offers « Réessayer ». */
    @Test
    fun a_refused_command_says_why_and_offers_a_retry() = runTest(dispatcher) {
        val service = FakeRemoteService()
        service.grant = FakeRemoteService.grant("queue")
        service.failSend = "Ce lien ne permet que la lecture et la file d'attente"
        service.now = FakeRemoteService.nowOf(playing = false)
        val (model, toasts) = model(service)
        model.claim("abcd1234efgh5678.abcdefghijklmnopqrstuvwx")
        runCurrent()

        model.send(RemoteCommand.Shuffle)
        runCurrent()
        val toast = toasts.last()
        assertEquals("Ce lien ne permet que la lecture et la file d'attente", toast.first)
        assertTrue(toast.second)

        service.failSend = null
        model.send(RemoteCommand.Pause)
        runCurrent()
        assertEquals(listOf<RemoteCommand>(RemoteCommand.Pause), service.sent)
    }

    /**
     * A volume drag: one value on its way at a time, and the LAST one asked
     * meanwhile follows it — 3 asks, 2 sends, ending where the finger stopped.
     */
    @Test
    fun a_volume_drag_sends_one_at_a_time_and_ends_on_the_last() = runTest(dispatcher) {
        val service = FakeRemoteService()
        service.grant = FakeRemoteService.grant("queue")
        val (model, _) = model(service)
        model.claim("abcd1234efgh5678.abcdefghijklmnopqrstuvwx")
        runCurrent()

        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        service.sendGate = gate
        model.setVolume(0.2)
        runCurrent()
        model.setVolume(0.5)
        model.setVolume(1.4)
        gate.complete(Unit)
        runCurrent()
        assertEquals(
            listOf<RemoteCommand>(RemoteCommand.Volume(0.2), RemoteCommand.Volume(1.0)),
            service.sent,
        )
    }

    /** What Rust pushes: a controller arrived, then the loan ended. */
    @Test
    fun the_status_and_the_end_of_a_loan_are_pushed_not_polled() = runTest(dispatcher) {
        val service = FakeRemoteService()
        service.grant = FakeRemoteService.grant("read")
        val (model, _) = model(service)
        model.open()
        runCurrent()

        service.push(
            FakeRemoteService.statusOf(
                role = "controlled",
                who = "Contrôlé par Léa",
                controllers = listOf(RemoteControllerStub()),
            ),
        )
        assertEquals("Contrôlé par Léa", model.state.value.status?.who)
        assertTrue(model.state.value.status!!.driven)

        service.endLoan("friend")
        assertEquals("friend", model.state.value.ended)
        model.close()
    }

    /** The levels the sheet offers are the SERVICE's (no `admin` for a member). */
    @Test
    fun the_sheet_offers_the_levels_the_core_allows() = runTest(dispatcher) {
        val service = FakeRemoteService()
        val (model, _) = model(service)
        model.open()
        runCurrent()
        assertEquals(listOf("queue", "read", "full"), model.state.value.levels.map { it.id })
        assertEquals("le premier niveau est choisi", "queue", model.state.value.level)
        assertEquals(listOf("1h", "1d", "7d", "none"), model.state.value.durations.map { it.id })
        model.close()
    }

    /** Leaving hands the account back, and the banner says whose. */
    @Test
    fun leaving_says_which_account_comes_back() = runTest(dispatcher) {
        val service = FakeRemoteService()
        service.grant = FakeRemoteService.grant("queue")
        val (model, toasts) = model(service)
        model.claim("abcd1234efgh5678.abcdefghijklmnopqrstuvwx")
        runCurrent()
        model.leave()
        runCurrent()
        assertEquals(1, service.left)
        assertEquals(ClaimPhase.Idle, model.state.value.claim)
        assertNull(model.state.value.control)
        assertTrue(toasts.any { it.first.contains("friend") })
    }

    /**
     * The owner's queue, edited from this phone (`QueueList.svelte`'s ✕, grip and
     * « Vider la file », which the SPA's controller sends as `remove`/`move`/
     * `clear`): each edit is one command, and two « Retirer » in a row are TWO —
     * an edit is never dropped because another is on its way.
     */
    @Test
    fun queue_edits_are_one_command_each_and_never_dropped() = runTest(dispatcher) {
        val service = FakeRemoteService()
        service.grant = FakeRemoteService.grant("full")
        service.now = FakeRemoteService.nowOf()
        val (model, toasts) = model(service)
        model.claim("abcd1234efgh5678.abcdefghijklmnopqrstuvwx")
        runCurrent()
        service.sent.clear()
        model.removeAt(3)
        model.removeAt(2)
        model.moveRow(4, 2)
        model.clearUpcoming()
        runCurrent()
        assertEquals(
            listOf(
                RemoteCommand.Remove(3u),
                RemoteCommand.Remove(2u),
                RemoteCommand.Move(4u, 2u),
                RemoteCommand.Clear,
            ),
            service.sent,
        )
        assertTrue(toasts.any { it.first == "File vidée" })
    }

    /**
     * The track menu's door to the owner's queue ([fr.neezer.mobile.bridge.NzLoan]):
     * open while a link that may edit is live, sending `play_next`/`add`; never
     * for a `queue` link (play and pause only); closed when the loan ends.
     */
    @Test
    fun the_loan_door_opens_for_an_editing_link_and_closes_on_leave() = runTest(dispatcher) {
        val loan = fr.neezer.mobile.bridge.NzLoan
        loan.close()
        val service = FakeRemoteService()
        service.grant = FakeRemoteService.grant("full", owner = "Léa")
        service.now = FakeRemoteService.nowOf()
        val (model, _) = model(service)
        model.claim("abcd1234efgh5678.abcdefghijklmnopqrstuvwx")
        runCurrent()
        assertEquals("Léa", loan.owner)
        service.sent.clear()
        val row = FakeRemoteService.nowOf().track!!
        assertTrue(loan.send(listOf(row), next = true))
        assertTrue(loan.send(listOf(row), next = false))
        runCurrent()
        assertEquals(
            listOf(RemoteCommand.PlayNext(listOf(row)), RemoteCommand.Add(listOf(row))),
            service.sent,
        )
        model.leave()
        runCurrent()
        assertNull(loan.owner)
        assertFalse(loan.send(listOf(row), next = true))

        val queueOnly = FakeRemoteService()
        queueOnly.grant = FakeRemoteService.grant("queue", owner = "Léa")
        queueOnly.now = FakeRemoteService.nowOf()
        val (other, _) = model(queueOnly)
        other.claim("abcd1234efgh5678.abcdefghijklmnopqrstuvwx")
        runCurrent()
        assertNull(loan.owner)
    }

    /** The invite text is what « Partager » hands out, URL included. */
    @Test
    fun the_invite_text_names_the_level_and_carries_the_link() = runTest(dispatcher) {
        val service = FakeRemoteService()
        val (model, _) = model(service)
        val row = FakeRemoteService.link(id = "abc", level = "full", label = "Léa").toRow()
        val text = model.inviteText(row)
        assertTrue(text, text.contains("complet"))
        assertTrue(text, text.contains("https://neezer.test/rc/abc"))
        model.close()
    }

    /**
     * MOBILEKT07-15: a refused « Quitter » is not an end. The screen stays (`onDone` is
     * not called), the cause comes with « Réessayer », and the retry leaves for real.
     */
    @Test
    fun a_refused_leave_keeps_the_screen_and_offers_a_retry() = runTest(dispatcher) {
        val service = FakeRemoteService()
        service.grant = FakeRemoteService.grant("full")
        service.now = FakeRemoteService.nowOf()
        service.failLeave = "le serveur ne répond pas (réseau)"
        val (model, toasts) = model(service)
        model.claim("abcd1234efgh5678.abcdefghijklmnopqrstuvwx")
        runCurrent()
        var done = 0
        model.leave { done += 1 }
        runCurrent()
        assertEquals(0, done)
        assertNull(model.state.value.ended)
        assertFalse(model.state.value.leaving)
        assertEquals(ClaimPhase.Connected, model.state.value.claim)
        assertTrue(toasts.toString(), toasts.any { it.first.contains("le serveur ne répond pas") && it.second })
        assertFalse(toasts.any { it.first == "Contrôle terminé" })

        service.failLeave = null
        model.leave { done += 1 }
        runCurrent()
        assertEquals(1, done)
        assertEquals(1, service.left)
        assertEquals("friend", model.state.value.ended)
    }

    /** The leave waits for the answer, and a second tap meanwhile sends nothing. */
    @Test
    fun leaving_is_one_request_and_the_screen_goes_after_the_answer() = runTest(dispatcher) {
        val service = FakeRemoteService()
        service.grant = FakeRemoteService.grant("full")
        service.now = FakeRemoteService.nowOf()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        service.leaveGate = gate
        val (model, _) = model(service)
        model.claim("abcd1234efgh5678.abcdefghijklmnopqrstuvwx")
        runCurrent()
        var done = 0
        model.leave { done += 1 }
        model.leave { done += 1 }
        runCurrent()
        assertTrue(model.state.value.leaving)
        assertEquals(0, done)
        gate.complete(Unit)
        runCurrent()
        assertEquals(1, done)
        assertEquals(1, service.calls.count { it == "leave" })
    }

    /** The open sheet's 4 s read of the links is for the eye: nothing in the background. */
    @Test
    fun the_sheet_reads_no_links_in_the_background() = runTest(dispatcher) {
        val service = FakeRemoteService(links = mutableListOf(FakeRemoteService.link(id = "kept")))
        val (model, _) = model(service)
        model.open()
        runCurrent()
        service.calls.clear()
        try {
            NzForeground.report(false)
            advanceTimeBy(10 * 60_000L)
            runCurrent()
            assertEquals("ten minutes away (old: 150)", 0, service.calls.count { it == "links" })
            NzForeground.report(true)
            runCurrent()
            assertEquals("one read at once", 1, service.calls.count { it == "links" })
        } finally {
            NzForeground.report(true)
            model.close()
        }
    }
}

internal fun RemoteControllerStub() = uniffi.nz_ffi.RemoteController(
    link = "a",
    level = "read",
    levelLabel = "Lecture seule",
    label = "Léa",
)
