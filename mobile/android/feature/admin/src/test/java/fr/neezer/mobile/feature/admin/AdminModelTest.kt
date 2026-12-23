package fr.neezer.mobile.feature.admin

import fr.neezer.mobile.bridge.NzForeground
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Les règles des pages d'administration, sur la JVM : les comptes demandés (le
 * nombre que l'acceptation tient), les quatre états d'une carte (règle 3), le
 * clic optimiste et son retour arrière, une décision = une requête, et un
 * travail qui n'est interrogé que tant qu'il tourne (règle 2).
 *
 * Aucun JNA, aucun `.so`, aucun appareil : le faux est [FakeAdminService].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AdminModelTest {
    private val scopes = mutableListOf<CoroutineScope>()

    @After
    fun closeScreens() {
        scopes.forEach { it.cancel() }
        scopes.clear()
    }

    private fun TestScope.model(
        service: FakeAdminService,
        toasts: MutableList<String> = mutableListOf(),
    ): AdminModel {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        // A child of `backgroundScope`: a job poll still running when the test
        // ends is cancelled there, not advanced forever by runTest's final idle.
        val scope = CoroutineScope(Job(backgroundScope.coroutineContext[Job]) + dispatcher)
        scopes += scope
        return AdminModel(
            service = service,
            scope = scope,
            io = dispatcher,
            toast = { toasts.add(it) },
            clock = { 0L },
        )
    }

    /**
     * Le nombre que l'acceptation tient : *Utilisateurs* froid coûte les DEUX
     * lectures de la SPA (`/admin/users`, `/admin/invites`), et une ouverture
     * chaude peint la copie de l'appareil AVANT que le réseau ait répondu.
     */
    @Test
    fun a_cold_users_page_asks_two_routes_and_a_warm_one_paints_the_copy() = runTest {
        val service = FakeAdminService()
        val model = model(service)
        model.open(AdminModel.SECTION_USERS)

        assertEquals(
            "one request per card, exactly the SPA's own two",
            listOf("users", "invites"),
            service.calls,
        )
        assertEquals(2, model.state.rows.users().size)
        assertEquals("the count line says how many exist", 3, model.state.total)
        assertEquals("the cursor continues from the last row", "u-2", model.state.next)
        assertEquals(1, model.state.invites.size)

        // A warm open: the copy paints in the first frame, while the link is
        // still out — held at a gate, an event, never a sleep.
        val warmService = FakeAdminService(
            copy = AdminFixtures.usersPage(),
            copyInvites = listOf(AdminFixtures.invite()),
        )
        val gate = CompletableDeferred<Unit>()
        warmService.usersGate = gate
        val warm = model(warmService)
        warm.open(AdminModel.SECTION_USERS)
        assertNotNull("the copy paints first", warm.state.rows)
        assertTrue("and it is flagged as the device's copy", warm.state.usersStale)
        assertEquals(1, warmService.calls.count { it == "users" })
        gate.complete(Unit)
    }

    /**
     * Un membre n'obtient rien ET ne demande rien : `/api/me`'s `user.admin` est
     * lu de la session (zéro requête), et l'écran dit pourquoi la page est vide.
     */
    @Test
    fun a_member_gets_no_page_and_opens_no_socket() = runTest {
        val service = FakeAdminService(admin = false)
        val model = model(service)
        model.open(AdminModel.SECTION_USERS)
        model.open(AdminModel.SECTION_SERVER)

        assertEquals("not one request: the identity is the session's, in memory", emptyList<String>(), service.calls)
        assertTrue("and it was read once, from memory", service.identityReads >= 1)
        assertEquals(false, model.state.admin)
        assertTrue(model.state.rows.isEmpty())
        assertNull(model.state.server.data)
    }

    /** La recherche attend deux caractères et UN délai : une frappe = une requête. */
    @Test
    fun the_search_waits_for_two_characters_and_one_debounce() = runTest {
        val service = FakeAdminService()
        val model = model(service)
        model.open(AdminModel.SECTION_USERS)
        service.calls.clear()

        model.setQuery("L")
        advanceTimeBy(600)
        assertEquals("one character filters nothing and asks nothing", 0, service.calls.size)

        model.setQuery("Lé")
        advanceTimeBy(310)
        assertEquals("two characters: one search", listOf("users"), service.calls)

        service.calls.clear()
        model.setQuery("Léa")
        advanceTimeBy(100)
        model.setQuery("Léa ")
        advanceTimeBy(310)
        assertEquals("a thumb typing is ONE search", 1, service.calls.size)

        service.calls.clear()
        model.clearQuery()
        assertEquals("clearing the field re-reads the first page", listOf("users"), service.calls)
    }

    /** « Charger plus » continue le curseur au lieu de redemander la première page. */
    @Test
    fun load_more_continues_the_cursor_and_appends() = runTest {
        val service = FakeAdminService()
        val model = model(service)
        model.open(AdminModel.SECTION_USERS)
        service.calls.clear()

        model.loadMore()
        assertEquals(listOf("users"), service.calls)
        assertEquals(3, model.state.rows.users().size)
        assertNull("the last page has no cursor", model.state.next)
        assertFalse(model.state.showMore)
    }

    /**
     * Un rôle change DANS L'IMAGE : la ligne bouge avant que le serveur ait
     * répondu, et un refus la remet avec la phrase du serveur.
     */
    @Test
    fun a_role_moves_before_the_answer_and_comes_back_if_refused() = runTest {
        val service = FakeAdminService()
        val toasts = mutableListOf<String>()
        val gate = CompletableDeferred<Unit>()
        service.writeGate = gate
        val model = model(service, toasts)
        model.open(AdminModel.SECTION_USERS)
        val leo = model.state.rows.users().first { it.id == "u-2" }

        model.setRole(leo, true)
        assertTrue(
            "the row is an administrator before the server answered",
            model.state.rows.users().first { it.id == "u-2" }.admin,
        )
        assertTrue("the write is still in flight", model.state.busy)
        gate.complete(Unit)
        assertTrue(toasts.contains("Droits d'administrateur accordés"))
    }

    /** Un refus remet la ligne et nomme la cause. */
    @Test
    fun a_refused_role_rolls_the_row_back_with_its_cause() = runTest {
        val service = FakeAdminService()
        service.failures["setRole"] = IllegalStateException("Impossible : c'est le dernier administrateur actif.")
        val model = model(service)
        model.open(AdminModel.SECTION_USERS)
        val leo = model.state.rows.users().first { it.id == "u-2" }

        model.setRole(leo, true)
        assertFalse("the tap was rolled back", model.state.rows.users().first { it.id == "u-2" }.admin)
        assertEquals(
            "Impossible : c'est le dernier administrateur actif.",
            model.state.actionError,
        )
        assertFalse(model.state.busy)
    }

    /**
     * La suppression exige le NOM tapé (le serveur refuse autre chose), retire la
     * ligne et son total, et dit ce qui a été réattribué.
     */
    @Test
    fun deleting_an_account_needs_its_typed_name() = runTest {
        val service = FakeAdminService()
        val toasts = mutableListOf<String>()
        val model = model(service, toasts)
        model.open(AdminModel.SECTION_USERS)
        val leo = model.state.rows.users().first { it.id == "u-2" }
        service.calls.clear()

        model.confirmDelete(leo, "Léo ")
        assertEquals("the name matches once trimmed", listOf("deleteUser"), service.calls)
        assertEquals(1, model.state.rows.users().size)
        assertEquals(2, model.state.total)
        assertTrue(
            toasts.toString(),
            toasts.any { it.contains("4 fichiers réattribués") && it.contains("1 émission réattribuée") },
        )
    }

    /** Un nom qui ne correspond pas ne supprime rien — pas même une requête. */
    @Test
    fun a_wrong_typed_name_asks_nothing() = runTest {
        val service = FakeAdminService()
        val model = model(service)
        model.open(AdminModel.SECTION_USERS)
        val leo = model.state.rows.users().first { it.id == "u-2" }
        service.calls.clear()

        model.confirmDelete(leo, "Leo")
        model.confirmDelete(leo, "Léa")
        assertEquals(emptyList<String>(), service.calls)
        assertEquals(2, model.state.rows.users().size)
    }

    /** Révoquer retire la ligne tout de suite et le dit. */
    @Test
    fun revoking_an_invitation_removes_the_row_at_once() = runTest {
        val service = FakeAdminService()
        val toasts = mutableListOf<String>()
        val model = model(service, toasts)
        model.open(AdminModel.SECTION_USERS)
        val invite = model.state.invites.first()

        model.confirmRevoke(invite)
        assertTrue("the invitation left the table", model.state.invites.isEmpty())
        assertEquals(listOf("revokeInvite"), service.calls.filter { it == "revokeInvite" })
        assertTrue(toasts.contains("Invitation révoquée"))
    }

    /**
     * Une invitation touchée ouvre SA fiche (`openDetail`), sans requête ; son
     * « Révoquer » demande d'abord (il révoquait au toucher) ; le lien créé sur
     * cet écran se recopie, puis disparaît avec l'invitation révoquée.
     */
    @Test
    fun an_invitation_opens_its_sheet_and_revoking_asks_first() = runTest {
        val service = FakeAdminService()
        val model = model(service)
        model.open(AdminModel.SECTION_USERS)
        val old = model.state.invites.first()
        service.calls.clear()

        model.openInviteDetail(old)
        assertEquals(AdminModel.Sheet.InviteDetail(old), model.state.sheet)
        assertEquals("no link minted here", null, model.state.links[old.id])
        assertEquals(emptyList<String>(), service.calls)

        model.askRevoke(old)
        val sheet = model.state.sheet
        assertTrue(sheet is AdminModel.Sheet.Confirm && sheet.action == ConfirmAction.Revoke)
        assertEquals("asking sends nothing", emptyList<String>(), service.calls)
        assertEquals(1, model.state.invites.size)

        model.createInvite("Sacha", AdminCopy.INVITE_DEFAULT_TTL)
        assertEquals(AdminFixtures.issued().url, model.state.links["i-new"])
        val fresh = model.state.invites.first { it.id == "i-new" }
        model.confirmRevoke(fresh)
        assertEquals(null, model.state.links["i-new"])
    }

    /**
     * `InviteSheet.svelte#requestClose`: the fresh link is shown ONCE, so
     * « Fermer » before it was copied or shared asks « Fermer sans copier le
     * lien ? » — « Annuler » keeps it on screen, « Fermer quand même » drops it;
     * once copied (or shared) « Fermer » closes at once. No request either way.
     */
    @Test
    fun closing_a_fresh_link_before_it_left_asks_first() = runTest {
        val service = FakeAdminService()
        val model = model(service)
        model.open(AdminModel.SECTION_USERS)
        model.openInvite()
        model.createInvite("Sacha", AdminCopy.INVITE_DEFAULT_TTL)
        val url = model.state.issuedUrl
        assertNotNull(url)
        service.calls.clear()

        model.requestCloseIssued()
        assertTrue("it asks", model.state.confirmCloseIssued)
        assertEquals("the link stays", url, model.state.issuedUrl)

        // The system's back is the same door: the question goes first, then it asks again.
        model.backFromSheet()
        assertFalse(model.state.confirmCloseIssued)
        assertEquals(url, model.state.issuedUrl)
        model.backFromSheet()
        assertTrue("back asks too", model.state.confirmCloseIssued)
        assertEquals(url, model.state.issuedUrl)

        model.cancelCloseIssued()
        assertFalse(model.state.confirmCloseIssued)
        assertEquals(url, model.state.issuedUrl)

        model.markIssuedDelivered()
        model.requestCloseIssued()
        assertNull("copied: « Fermer » closes", model.state.issuedUrl)
        assertNull(model.state.sheet)
        assertFalse(model.state.issuedDelivered)

        // A second link starts undelivered again, and « Fermer quand même » drops it.
        model.openInvite()
        model.createInvite("Lou", AdminCopy.INVITE_DEFAULT_TTL)
        model.requestCloseIssued()
        assertTrue(model.state.confirmCloseIssued)
        model.dismissIssued()
        assertNull(model.state.issuedUrl)
        assertFalse(model.state.confirmCloseIssued)
        // The calls were cleared after the first link: only the second one was sent.
        assertEquals("asking and closing send nothing", 1, service.calls.size)
        assertTrue(service.calls.all { it == "createInvite" })
    }

    @Test
    fun the_share_sheet_carries_the_web_sentence_then_the_link() {
        assertEquals("Invitation Neezer", AdminCopy.INVITE_SHARE_TITLE)
        assertEquals(
            "Crée ton compte Neezer avec ce lien.\nhttps://neezer.example/invite/abc",
            AdminCopy.inviteShareBody("https://neezer.example/invite/abc"),
        )
    }

    /** Sans copie, la cause est nommée et « Réessayer » refait UNE tentative. */
    @Test
    fun without_a_copy_the_cause_is_named_and_retry_asks_again() = runTest {
        val service = FakeAdminService()
        service.failures["users"] = IllegalStateException("réseau indisponible")
        val model = model(service)
        model.open(AdminModel.SECTION_USERS)
        assertEquals("réseau indisponible", model.state.usersFailure)
        assertTrue("no account to draw", model.state.rows.users().isEmpty())

        service.failures.remove("users")
        service.calls.clear()
        model.retryUsers()
        assertEquals(listOf("users"), service.calls)
        assertNull(model.state.usersFailure)
        assertEquals(2, model.state.rows.users().size)
    }

    /**
     * Une panne avec une copie GARDE la copie et la signale : c'est la version
     * mémorisée, pas une erreur à crier (règle 3).
     */
    @Test
    fun a_failure_keeps_the_copy_and_flags_it() = runTest {
        val service = FakeAdminService(
            copy = AdminFixtures.usersPage(),
            copyInvites = listOf(AdminFixtures.invite()),
        )
        service.failures["users"] = IllegalStateException("hors ligne")
        val model = model(service)
        model.open(AdminModel.SECTION_USERS)

        assertEquals(2, model.state.rows.users().size)
        assertTrue("the copy is flagged", model.state.usersStale)
        assertNull("and it is not a failure to shout about", model.state.usersFailure)
    }

    /**
     * *Serveur* froid coûte les lectures de la SPA : ses dix routes plus les deux
     * de la carte d'entretien (`/analysis/plan`, `/analysis/backfill`) — ici 13
     * appels de service, dont l'un (`serverCard`) fait les 2 requêtes `/settings`
     * et `/deezer/status` que le noyau envoie.
     */
    @Test
    fun a_cold_server_page_asks_the_spas_reads() = runTest {
        val service = FakeAdminService()
        val model = model(service)
        model.open(AdminModel.SECTION_SERVER)

        assertEquals(
            setOf(
                "serverCard", "storage", "rules", "cleanup", "archiveStatus", "migrate",
                "plan", "analysis", "enrich", "credits", "similar", "automatch", "transcribe",
            ),
            service.calls.toSet(),
        )
        assertEquals(13, service.calls.size)
        assertNotNull(model.state.server.data)
        assertNotNull(model.state.storage.data)
        assertNotNull(model.state.rules.data)
        assertNotNull(model.state.cleanup.data)
        assertNotNull(model.state.plan.data)
        assertNotNull(model.state.automatch.data)
        assertNotNull(model.state.transcribe.data)
        assertEquals("12.5", model.state.quotaValue)
    }

    /**
     * Un travail lancé est interrogé TANT QU'IL TOURNE, et pas une fois de plus :
     * le faux finit au deuxième sondage, et le troisième n'existe pas.
     */
    @Test
    fun a_job_is_polled_only_while_it_runs() = runTest {
        val service = FakeAdminService()
        val model = model(service)
        model.open(AdminModel.SECTION_SERVER)
        service.calls.clear()

        model.startAnalysis(force = false, workers = 0u)
        assertEquals(listOf("startAnalysis"), service.calls)
        assertTrue(model.state.analysis.data?.running == true)

        advanceTimeBy(1_600)
        assertEquals("one poll", 1, service.calls.count { it == "analysis" })
        assertTrue("still running, so the screen says so", model.state.analysis.data?.running == true)

        advanceTimeBy(1_600)
        assertEquals("the second poll saw it end", 2, service.calls.count { it == "analysis" })
        assertFalse(model.state.analysis.data?.running == true)

        advanceTimeBy(10_000)
        assertEquals("and nothing ticks for a finished job", 2, service.calls.count { it == "analysis" })
    }

    /**
     * La toute première mesure de l'archive : la carte est là tout de suite avec
     * ce qui est compté, elle suit la mesure jusqu'au bout, et pas une fois de plus.
     */
    @Test
    fun the_archives_first_measure_is_followed_to_its_end() = runTest {
        val service = FakeAdminService()
        val whole = service.storage
        service.storage = whole.copy(archiveBytes = 4_096uL, measuredAt = 0uL, measuring = true, measuringFiles = 3uL)
        val model = model(service)
        model.open(AdminModel.SECTION_SERVER)
        assertEquals(4_096uL, model.state.storage.data?.archiveBytes)

        service.storage = whole
        advanceTimeBy(2_100)
        assertEquals(whole.archiveBytes, model.state.storage.data?.archiveBytes)
        advanceTimeBy(20_000)
        assertEquals("the page's read and one more", 2, service.calls.count { it == "storage" })
    }

    /** Une règle = UNE décision = une requête, et le serveur la relit. */
    @Test
    fun one_rule_is_one_decision() = runTest {
        val service = FakeAdminService()
        val model = model(service)
        model.open(AdminModel.SECTION_SERVER)
        service.calls.clear()

        model.saveRule("on_fav_album", "true")
        assertEquals(listOf("saveRule:on_fav_album"), service.calls)
        assertTrue(
            "the card draws the server's own rule set",
            model.state.rules.data?.events?.first { it.id == "on_fav_album" }?.on == true,
        )
    }

    /** Le nettoyage : l'aperçu, puis le seul bouton qui supprime — et ce qu'il libère. */
    @Test
    fun the_cleanup_previews_then_frees_and_says_how_much() = runTest {
        val service = FakeAdminService()
        val toasts = mutableListOf<String>()
        val model = model(service, toasts)
        model.open(AdminModel.SECTION_SERVER)
        assertEquals(2_147_483_648uL, model.state.cleanup.data?.neededBytes)
        service.calls.clear()

        model.runCleanup()
        // The run, then what the preview says now, then the disk — the SPA's own
        // two reads after `runCleanup` (`Promise.all([loadCleanup, loadStorage])`).
        assertEquals(listOf("runCleanup", "cleanup", "storage"), service.calls)
        assertEquals(0uL, model.state.cleanup.data?.neededBytes)
        assertTrue(toasts.toString(), toasts.any { it.contains("2 fichiers supprimés") })
    }

    /** Le quota est un champ, la transcription un champ : une écriture chacun. */
    @Test
    fun the_quota_and_the_transcription_save_one_field_each() = runTest {
        val service = FakeAdminService()
        val model = model(service)
        model.open(AdminModel.SECTION_SERVER)
        service.calls.clear()

        model.setQuotaDraft("25")
        model.saveQuota()
        assertEquals(listOf("saveQuota"), service.calls)
        assertEquals("25", model.state.quotaValue)

        service.calls.clear()
        model.saveTranscribe("max_minutes", "30")
        assertEquals(listOf("saveTranscribe:max_minutes"), service.calls)
        assertEquals(30u.toUInt(), model.state.transcribe.data?.maxMinutes)

        service.calls.clear()
        model.probeTranscribe()
        assertEquals("Tester le moteur runs the engine once", listOf("transcribe:probe"), service.calls)
    }

    /** L'auto-match se règle ET se lance ; l'arrêt est un appel de plus. */
    @Test
    fun the_automatch_switches_runs_and_stops() = runTest {
        val service = FakeAdminService()
        val model = model(service)
        model.open(AdminModel.SECTION_SERVER)
        service.calls.clear()

        model.setAutomatch(false)
        assertEquals(listOf("setAutomatch"), service.calls)
        assertFalse(model.state.automatch.data?.enabled == true)

        model.runAutomatch()
        assertTrue(model.state.automatch.data?.running == true)
        model.cancelAutomatch()
        assertTrue(model.state.automatch.data?.cancel == true)
    }

    /**
     * Finding 10: a job's poll lives through a blip. Before, one failed read
     * ended the loop (`onFailure = { false }`) and the card stayed on « en cours »
     * for good (measured on the old code: 1 read, then none, and no cause
     * shown). Now the card keeps its numbers and says WHY, the reads back off
     * (1.5, 3, 6, 12, 24, 30 s — 5 reads in the first 60 s of a dead link where
     * a fixed cadence sends 40), and the first answer that comes back resumes
     * the cadence until the server says the job ended.
     */
    @Test
    fun a_failed_poll_read_keeps_watching_with_its_cause_and_a_bounded_backoff() = runTest {
        val service = FakeAdminService()
        val toasts = mutableListOf<String>()
        val model = model(service, toasts)
        model.open(AdminModel.SECTION_SERVER)
        model.startAnalysis(force = false, workers = 0u)
        service.calls.clear()
        service.failures["analysis"] = IllegalStateException("Hors ligne")

        advanceTimeBy(1_600)
        assertEquals("the first read failed", 1, service.calls.count { it == "analysis" })
        assertTrue("the card still says the job runs", model.state.analysis.data?.running == true)
        assertEquals(
            "and it says why its numbers stopped moving",
            AdminModel.POLL_LAG_PREFIX + "Hors ligne",
            model.state.analysis.failure,
        )

        advanceTimeBy(2_000) // t = 3.6 s: the second read waits 3 s, not 1.5
        assertEquals("backed off: no second read at the old cadence", 1, service.calls.count { it == "analysis" })
        advanceTimeBy(1_100) // t = 4.7 s
        assertEquals("the second read came (old code: never)", 2, service.calls.count { it == "analysis" })

        advanceTimeBy(60_000 - 4_700) // t = 60 s
        assertEquals("5 reads in 60 s of a dead link, never a storm", 5, service.calls.count { it == "analysis" })
        assertTrue("nothing said the job ended", toasts.none { it.contains("terminé") })

        // The link is back: the next read (t = 76.5 s) answers, the cause goes,
        // and the cadence is 1.5 s again until the server says it is over.
        service.failures.remove("analysis")
        advanceTimeBy(16_600)
        assertEquals(6, service.calls.count { it == "analysis" })
        assertNull("the cause left with the answer", model.state.analysis.failure)
        assertTrue(model.state.analysis.data?.running == true)
        advanceTimeBy(1_600)
        assertEquals(7, service.calls.count { it == "analysis" })
        assertFalse("the server said it ended: a terminal state", model.state.analysis.data?.running == true)
        advanceTimeBy(60_000)
        assertEquals("and nothing ticks once it ended", 7, service.calls.count { it == "analysis" })
    }

    /**
     * A job already running when the page opens is watched, on a dispatcher
     * that queues like the main thread. Before, `pollIfRunning()` ran right
     * after the twelve `launch`es, before any card had read anything — so a cold
     * open never polled and the card froze (measured on the old code: 1 read of
     * `analysis`, the open's own, after 1.6 s; now 2).
     */
    @Test
    fun a_job_running_at_a_cold_open_is_polled() = runTest {
        val service = FakeAdminService()
        val dispatcher = StandardTestDispatcher(testScheduler)
        // A child of `backgroundScope`: a job poll still running when the test
        // ends is cancelled there, not advanced forever by runTest's final idle.
        val scope = CoroutineScope(Job(backgroundScope.coroutineContext[Job]) + dispatcher)
        scopes += scope
        val model = AdminModel(service = service, scope = scope, io = dispatcher, toast = {}, clock = { 0L })
        model.open(AdminModel.SECTION_SERVER)
        runCurrent()
        assertTrue("the fixture's analysis runs", model.state.analysis.data?.running == true)
        assertEquals(1, service.calls.count { it == "analysis" })

        advanceTimeBy(1_600)
        assertEquals("the running job is read again", 2, service.calls.count { it == "analysis" })
    }

    /** The backoff's numbers, pinned: the cadence, doubled per miss, capped. */
    @Test
    fun the_poll_backoff_is_bounded() {
        assertEquals(1_500L, jobPollDelay(1_500, 0))
        assertEquals(3_000L, jobPollDelay(1_500, 1))
        assertEquals(24_000L, jobPollDelay(1_500, 4))
        assertEquals(JOB_POLL_MAX_MS, jobPollDelay(1_500, 5))
        assertEquals("no overflow after a night offline", JOB_POLL_MAX_MS, jobPollDelay(1_500, 10_000))
    }

    /**
     * A closed screen is not a failed read: a [kotlinx.coroutines.CancellationException]
     * thrown by the read leaves the loop, it is never counted as a miss and
     * retried (what a `runCatching` around the read did).
     */
    @Test
    fun a_cancelled_read_ends_the_poll_instead_of_retrying() = runTest {
        var reads = 0
        var misses = 0
        val ended = runCatching {
            pollJob(
                cadenceMs = 1_000,
                read = {
                    reads += 1
                    throw kotlinx.coroutines.CancellationException("écran fermé")
                },
                onAnswer = { true },
                onMiss = { misses += 1 },
            )
        }
        assertTrue(ended.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        assertEquals(1, reads)
        assertEquals(0, misses)
    }

    /**
     * MOBILEKT02-11: the wire value is JSON (`"all"`, quotes included). The
     * optimistic preview must hold the bare word, or no pill matches until the
     * server answers and the « N » field flashes in.
     */
    @Test
    fun the_rule_preview_holds_the_bare_word_not_the_json() {
        val rules = AdminFixtures.rules()
        assertEquals("all", previewRule(rules, "artist_scope", "\"all\"").rules.artistScope)
        assertEquals("largest", previewRule(rules, "clean_order", "\"largest\"").rules.cleanOrder)
    }

    /** MOBILEKT02-13: a failed preview says why and stops « en cours ». */
    @Test
    fun a_failed_cleanup_preview_names_its_cause_and_stops_loading() = runTest {
        val service = FakeAdminService()
        val model = model(service)
        model.open(AdminModel.SECTION_SERVER)
        service.failures["cleanup"] = IllegalStateException("Le serveur ne répond pas")

        model.previewCleanup()

        assertFalse(model.state.cleanup.loading)
        assertNotNull(model.state.cleanup.failure)
    }

    /**
     * MOBILEKT02-10: two searches in flight, the OLD one answering last, must not
     * overwrite the rows of the term the person last asked.
     */
    @Test
    fun a_slow_answer_for_an_old_term_does_not_replace_the_new_one() = runTest {
        val service = FakeAdminService()
        val model = model(service)
        model.open(AdminModel.SECTION_USERS)
        val late = CompletableDeferred<Unit>()
        service.usersGate = late
        service.page = AdminFixtures.usersPage(
            users = listOf(AdminFixtures.user(id = "u-8", name = "Léo")),
            total = 1u,
            next = null,
        )
        model.setQuery("Lé")
        advanceTimeBy(400)
        service.usersGate = null
        service.page = AdminFixtures.usersPage(
            users = listOf(AdminFixtures.user(id = "u-9", name = "Léa")),
            total = 1u,
            next = null,
        )
        model.setQuery("Léa")
        advanceTimeBy(400)
        late.complete(Unit)
        advanceUntilIdle()
        assertEquals("Léa", model.state.term)
        assertEquals(listOf("u-9"), model.state.rows.users().map { it.id })
    }

    /** A job's card polls only while it is seen: nothing in the background, one read on return. */
    @Test
    fun a_job_is_not_polled_in_the_background() = runTest {
        val service = FakeAdminService()
        val model = model(service, mutableListOf())
        model.open(AdminModel.SECTION_SERVER)
        model.startAnalysis(force = false, workers = 0u)
        service.calls.clear()
        try {
            NzForeground.report(false)
            advanceTimeBy(10 * 60_000L)
            assertEquals("away (old: it polled)", 0, service.calls.count { it == "analysis" })
            NzForeground.report(true)
            runCurrent()
            assertEquals("one read at once", 1, service.calls.count { it == "analysis" })
        } finally {
            NzForeground.report(true)
        }
    }

    /** G5: « Supprimer ce compte ? » counts THAT account's files, never the one opened before. */
    @Test
    fun a_late_detail_never_lands_on_another_account() = runTest {
        val service = FakeAdminService()
        val model = model(service)
        model.open(AdminModel.SECTION_USERS)
        runCurrent()
        val (first, second) = service.page.users.take(2)
        val gate = CompletableDeferred<Unit>()
        service.userGates[first.id] = gate
        model.openUser(first)
        model.openUser(second)
        runCurrent()
        assertEquals(second.id, model.state.userDetail.data?.user?.id)
        gate.complete(Unit)
        runCurrent()
        assertEquals(second.id, model.state.userDetail.data?.user?.id)
    }

    /** G7: a refusal that lands after the screen left is still said. */
    @Test
    fun a_write_outlives_the_screen() = runTest {
        val service = FakeAdminService()
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val screen = CoroutineScope(Job(backgroundScope.coroutineContext[Job]) + dispatcher)
        val process = CoroutineScope(Job(backgroundScope.coroutineContext[Job]) + dispatcher)
        val model = AdminModel(service = service, scope = screen, io = dispatcher, toast = {}, clock = { 0L }, writes = process)
        model.open(AdminModel.SECTION_USERS)
        runCurrent()
        val user = service.page.users.first { !it.admin }
        val gate = CompletableDeferred<Unit>()
        service.writeGate = gate
        model.setRole(user, true)
        screen.cancel()
        gate.complete(Unit)
        runCurrent()
        assertEquals("answered", false, model.state.busy)
        assertTrue(model.state.rows.users().first { it.id == user.id }.admin)
    }
}
