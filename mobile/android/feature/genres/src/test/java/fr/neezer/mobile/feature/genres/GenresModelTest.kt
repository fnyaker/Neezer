package fr.neezer.mobile.feature.genres

import fr.neezer.mobile.bridge.NzForeground
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.nz_ffi.GenreMeasure

/**
 * Les règles du studio, prouvées sur la JVM (lot MB18).
 *
 * Ce que ces tests comptent, ce sont des NOMBRES : les requêtes d'une ouverture
 * (les DEUX de la page, puis zéro à chaud), une écriture par clic, et le fait
 * qu'un arbre de 1 000 nœuds ne demande que les pages qu'il peint.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class GenresModelTest {
    private fun model(
        service: FakeGenresService,
        scope: TestScope,
        toasts: MutableList<String> = mutableListOf(),
    ) = GenresModel(
        service = service,
        scope = scope,
        io = UnconfinedTestDispatcher(scope.testScheduler),
        toast = { toasts += it },
    )

    /** Ouvrir le studio : les deux requêtes de la SPA, et rien de plus. */
    @Test
    fun openingTheStudioCostsThePagesTwoRequests() = runTest {
        val service = FakeGenresService()
        val model = model(service, this)
        model.open()
        advanceUntilIdle()
        assertEquals(
            listOf("GET /genre/status", "GET /genre/candidates?sort=plays"),
            service.calls,
        )
        val state = model.state
        assertEquals(7, state.tags.size)
        assertEquals(74, state.labelled)
        assertEquals(2, state.candidates.data?.rows?.size)
        assertNotNull(state.current)
        assertEquals("1001", state.current?.reference)
    }

    /**
     * Une réouverture chaude PEINT sans attendre : la copie de l'appareil est là
     * avant que le réseau ait répondu (le rafraîchissement, lui, part derrière).
     */
    @Test
    fun aWarmOpenPaintsFromTheDeviceCopyBeforeTheNetwork() = runTest {
        val service = FakeGenresService()
        val first = model(service, this)
        first.open()
        advanceUntilIdle()
        service.calls.clear()
        // The network is held: whatever the screen shows now came from the copy.
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        service.gateStudio = gate
        val second = model(service, this)
        second.open()
        advanceUntilIdle()
        assertEquals(7, second.state.studio.data?.tags?.size)
        assertTrue("the copy is flagged as one: ${second.state.studio}", second.state.studio.stale)
        assertEquals(2, second.state.candidates.data?.rows?.size)
        assertTrue(service.calls.contains("GET /genre/status"))
        gate.complete(Unit)
        advanceUntilIdle()
        assertTrue("the fresh answer replaced the copy", !second.state.studio.stale)
    }

    /** Neuf gros boutons au plus, dans l'ordre du noyau. */
    @Test
    fun thePicksAreTheNucleusRanking() = runTest {
        val service = FakeGenresService()
        service.seedRanking()
        val model = model(service, this)
        model.open()
        advanceUntilIdle()
        val picks = model.state.picks
        assertTrue(picks.size in 1..9)
        assertEquals("Hardtek", picks.first().name)
        assertEquals(0.52, picks.first().score!!, 1e-9)
    }

    /** Un clic : la ligne part, le compte bouge, une seule requête. */
    @Test
    fun aLabelIsOptimisticAndOneRequest() = runTest {
        val service = FakeGenresService()
        service.seedRanking()
        val model = model(service, this)
        model.open()
        advanceUntilIdle()
        val tag = model.state.picks.first { it.name == "Hardtek" }
        model.label(tag)
        // AVANT la requête : la ligne a quitté la page.
        assertEquals(1, model.state.candidates.data?.rows?.size ?: -1)
        advanceUntilIdle()
        assertEquals(listOf<Pair<String, Long?>>("1001" to 4L), service.labels)
        assertEquals(1, service.calls.count { it.startsWith("POST /genre/label") })
        assertEquals("6 + 1 tags", 7, model.state.countOf("Hardtek"))
        assertEquals(75, model.state.labelled)
    }

    /** Un refus remet la ligne où elle était et dit la cause du serveur. */
    @Test
    fun aRefusalPutsTheRowBack() = runTest {
        val service = FakeGenresService()
        service.seedRanking()
        service.failures["label"] = "Le serveur a refusé cette étiquette."
        val toasts = mutableListOf<String>()
        val model = model(service, this, toasts)
        model.open()
        advanceUntilIdle()
        val before = model.state.candidates.data?.rows?.size ?: 0
        model.label(model.state.picks.first())
        advanceUntilIdle()
        assertEquals(before, model.state.candidates.data?.rows?.size)
        assertEquals(0, model.state.cursor)
        assertEquals("Le serveur a refusé cette étiquette.", model.state.actionError)
        assertTrue(toasts.any { it.contains("refusé") })
        assertNull(model.state.last)
    }

    /** Annuler : une requête, et le compte revient. */
    @Test
    fun undoIsOneWrite() = runTest {
        val service = FakeGenresService()
        service.seedRanking()
        val model = model(service, this)
        model.open()
        advanceUntilIdle()
        model.label(model.state.picks.first())
        advanceUntilIdle()
        service.calls.clear()
        model.undo()
        // The row is back BEFORE the request — undo is as optimistic as tagging.
        assertEquals(2, model.state.candidates.data?.rows?.size ?: -1)
        advanceUntilIdle()
        assertEquals(listOf("POST /genre/label"), service.calls)
        assertEquals("1001" to null, service.labels.last() as Pair<String, Long?>)
        assertEquals(6, model.state.countOf("Hardtek"))
    }

    /** Changer d'ordre REINTERROGE : les titres incertains sont un autre ensemble. */
    @Test
    fun switchingTheOrderAsksAgain() = runTest {
        val service = FakeGenresService()
        val model = model(service, this)
        model.open()
        advanceUntilIdle()
        service.calls.clear()
        model.setSort(GenresModel.SORT_ACTIVE)
        advanceUntilIdle()
        assertEquals(listOf("GET /genre/candidates?sort=active"), service.calls)
    }

    /** L'arbre : une lecture, puis un aplatissement local à chaque branche. */
    @Test
    fun theTreeIsFlattenedLocally() = runTest {
        val service = FakeGenresService()
        val model = model(service, this)
        model.open()
        advanceUntilIdle()
        service.calls.clear()
        model.selectTab(GenresCopy.TAB_TREE)
        advanceUntilIdle()
        assertEquals(listOf("GET /genre/tree"), service.calls)
        assertEquals(5, model.state.treeRows?.len())
        service.calls.clear()
        model.toggleRow("Hardcore")
        advanceUntilIdle()
        assertTrue("toggling a branch must ask nothing: ${service.calls}", service.calls.isEmpty())
        // The fake's rows do not depend on `expanded`; the REAL flattening is the
        // nucleus's, measured in `nz-core`'s `the_tree_rows_are_local`.
        assertNotNull(model.state.treeRows)
    }

    /**
     * « Tout ouvrir » ouvre chaque branche à chaque niveau, « Tout fermer » revient
     * aux racines : ZÉRO requête (`GenreTree.svelte#expandAll`).
     */
    @Test
    fun expandAllOpensEveryBranchAndCollapseAllKeepsTheRoots() = runTest {
        val service = FakeGenresService()
        service.treeEdges = mapOf(
            "Hardcore" to listOf("Frenchcore", "Gabber", "Hardtek"),
            "Gabber" to listOf("Early"),
            "Early" to listOf("Mainstream"),
            "Hardhouse" to listOf("Hard dance"),
        )
        val model = model(service, this)
        model.open()
        model.selectTab(GenresCopy.TAB_TREE)
        advanceUntilIdle()
        // The tree opens with its roots open: 2 roots, 3 under Hardcore, 1 under Hardhouse.
        assertEquals(6, model.state.treeRows?.len())
        service.calls.clear()
        model.expandAllRows()
        advanceUntilIdle()
        assertTrue("« Tout ouvrir » must ask nothing: ${service.calls}", service.calls.isEmpty())
        assertEquals(
            setOf("Hardcore", "Hardhouse", "Hardcore/Gabber", "Hardcore/Gabber/Early"),
            model.state.treeExpanded,
        )
        // Hardcore, Frenchcore, Gabber, Early, Mainstream, Hardtek, Hardhouse, Hard dance.
        assertEquals(8, model.state.treeRows?.len())
        model.collapseAllRows()
        advanceUntilIdle()
        assertTrue(service.calls.isEmpty())
        assertEquals(setOf("Hardcore", "Hardhouse"), model.state.treeExpanded)
        assertEquals(6, model.state.treeRows?.len())
    }

    /** Un cycle (A sous B sous A) ne fait pas tourner « Tout ouvrir » sans fin. */
    @Test
    fun expandAllStopsAtACycle() = runTest {
        val service = FakeGenresService()
        service.tree = service.tree.copy(roots = listOf("A"))
        service.treeEdges = mapOf("A" to listOf("B"), "B" to listOf("A"))
        val model = model(service, this)
        model.open()
        model.selectTab(GenresCopy.TAB_TREE)
        advanceUntilIdle()
        model.expandAllRows()
        advanceUntilIdle()
        assertEquals(setOf("A", "A/B"), model.state.treeExpanded)
        // A, B, then A again under B, shown but closed.
        assertEquals(3, model.state.treeRows?.len())
        assertTrue(service.treeLists < 10)
        assertTrue(GenresModel.onItsOwnPath("A/B/A", "A"))
        assertTrue(GenresModel.onItsOwnPath("X/A/B/A", "A"))
        assertTrue(!GenresModel.onItsOwnPath("A/B", "B"))
        assertTrue(!GenresModel.onItsOwnPath("A", "A"))
    }

    /** Une écriture d'arbre peint la réponse du serveur, jamais une supposition. */
    @Test
    fun aTreeWritePaintsTheServersAnswer() = runTest {
        val service = FakeGenresService()
        val toasts = mutableListOf<String>()
        val model = treeOpen(service, toasts)
        val row = service.treeRows[1]
        model.openTreeSheet(GenresModel.TreeSheet.Under(row))
        assertTrue("never under itself", "Frenchcore" !in model.state.treeParents)
        model.treeSecondParent(row, "Hardhouse")
        advanceUntilIdle()
        assertEquals(listOf("POST /genre/tree/edge"), service.calls)
        assertEquals(6u, model.state.tree.data?.edges)
        assertTrue(model.state.tree.data?.canUndo == true)
        assertNull("the picker closes with the choice", model.state.treeSheet)
        assertEquals(listOf("Hardhouse ajouté comme second parent"), toasts)
    }

    /** Ranger, une racine, le poids, retirer le lien : UNE requête chacun, depuis le parent de la ligne. */
    @Test
    fun everyTreeEditIsOneWriteFromItsOwnRow() = runTest {
        val service = FakeGenresService()
        val toasts = mutableListOf<String>()
        val model = treeOpen(service, toasts)
        val row = service.treeRows[1]
        model.treeMove(row, "Hardhouse")
        advanceUntilIdle()
        model.treeMove(row, null)
        advanceUntilIdle()
        model.treeWeight(row, 0.35)
        advanceUntilIdle()
        model.treeCut(row)
        advanceUntilIdle()
        assertEquals(
            listOf("POST /genre/tree/move", "POST /genre/tree/move", "PATCH /genre/tree/edge", "DELETE /genre/tree/edge"),
            service.calls,
        )
        assertEquals(
            listOf<List<Any?>>(
                listOf("Frenchcore", "Hardhouse", "Hardcore"),
                listOf("Frenchcore", null, "Hardcore"),
                listOf("Frenchcore", "Hardcore", 0.35),
            ),
            service.treeEdits,
        )
        assertEquals(
            listOf("Frenchcore rangé sous Hardhouse", "Frenchcore est une racine", "lien retiré"),
            toasts,
        )
    }

    /** Un genre créé, renommé ou supprimé dans l'arbre : le vocabulaire du studio suit. */
    @Test
    fun aTreeEditOfTheGenresThemselvesRereadsTheVocabulary() = runTest {
        val service = FakeGenresService()
        val model = treeOpen(service, mutableListOf())
        model.openTreeSheet(GenresModel.TreeSheet.Create)
        model.treeCreate(" Speedcore ", "Hardcore")
        advanceUntilIdle()
        assertEquals(
            listOf("POST /genre/tags", "POST /genre/tree/edge", "GET /genre/tree", "GET /genre/status"),
            service.calls,
        )
        assertEquals(listOf<Any?>("Speedcore", "Hardcore"), service.treeEdits.last())
        assertNull(model.state.treeSheet)
        service.calls.clear()
        model.treeRename(service.treeRows[1], "French core")
        advanceUntilIdle()
        model.treeRemove(service.treeRows[1])
        advanceUntilIdle()
        assertEquals(
            listOf(
                "PATCH /genre/tags", "GET /genre/tree", "GET /genre/status",
                "DELETE /genre/tags", "GET /genre/tree", "GET /genre/status",
            ),
            service.calls,
        )
        service.calls.clear()
        model.treeRename(service.treeRows[1], "Frenchcore")
        advanceUntilIdle()
        assertTrue("the same name writes nothing", service.calls.isEmpty())
    }

    /** « Créer » refusé garde la feuille ouverte : la phrase du serveur, et on retente. */
    @Test
    fun aRefusedCreationKeepsTheForm() = runTest {
        val service = FakeGenresService()
        val toasts = mutableListOf<String>()
        val model = treeOpen(service, toasts)
        service.failures["tree"] = "Impossible : ce genre est déjà sous celui-là."
        model.openTreeSheet(GenresModel.TreeSheet.Create)
        model.treeCreate("Speedcore", "Hardcore")
        advanceUntilIdle()
        assertEquals(GenresModel.TreeSheet.Create, model.state.treeSheet)
        assertEquals(listOf("Impossible : ce genre est déjà sous celui-là."), toasts)
        assertNotNull("the tree stays drawn", model.state.tree.data)
    }

    /** The page mounts its tree each time: back on the tab, it is read again behind what is drawn. */
    @Test
    fun backOnTheTreeReadsItAgainWithoutBlanking() = runTest {
        val service = FakeGenresService()
        val model = treeOpen(service, mutableListOf())
        model.selectTab(GenresCopy.TAB_TAG)
        model.selectTab(GenresCopy.TAB_TREE)
        assertNotNull(model.state.tree.data)
        assertTrue(!model.state.tree.loading)
        advanceUntilIdle()
        assertEquals(listOf("GET /genre/tree"), service.calls)
    }

    private fun TestScope.treeOpen(service: FakeGenresService, toasts: MutableList<String>): GenresModel {
        val model = model(service, this, toasts)
        model.open()
        model.selectTab(GenresCopy.TAB_TREE)
        advanceUntilIdle()
        service.calls.clear()
        return model
    }

    /** The probe of the extractor outlives the first status: read again every 2 s, 8 times at most. */
    @Test
    fun aCheckingExtractorIsReadAgainUntilItsVerdict() = runTest {
        val service = FakeGenresService()
        service.checkingReads = 2
        val model = model(service, this)
        model.open()
        advanceTimeBy(1_999)
        assertEquals(1, service.calls.count { it == "GET /genre/status" })
        advanceUntilIdle()
        assertEquals(3, service.calls.count { it == "GET /genre/status" })
        assertEquals("ok", model.state.studio.data?.extractor?.sessionState)
        assertEquals(4_000, testScheduler.currentTime)

        val stuck = FakeGenresService().apply { checkingReads = Int.MAX_VALUE }
        model(stuck, this).open()
        advanceUntilIdle()
        assertEquals(9, stuck.calls.count { it == "GET /genre/status" })
    }

    /** « Désactiver » asks first, then: the relabel and the status, nothing else. */
    @Test
    fun disablingTheModelAsksThenRereadsTheRelabelAndTheStatus() = runTest {
        val service = FakeGenresService()
        val model = model(service, this)
        model.open()
        model.selectTab(GenresCopy.TAB_MODEL)
        advanceUntilIdle()
        service.calls.clear()
        model.askDisableHead()
        advanceUntilIdle()
        assertTrue(service.calls.isEmpty())
        model.confirmAsk()
        advanceUntilIdle()
        assertEquals("DELETE /genre/model", service.calls.first())
        assertEquals(listOf("GET /genre/relabel", "GET /genre/status"), service.calls.drop(1).sorted())
    }

    /** `watchRelabel`: 1.2 s between two reads, and only while it runs. */
    @Test
    fun theRelabelIsPolledAtThePagesCadence() = runTest {
        val service = FakeGenresService()
        val model = model(service, this)
        model.open()
        advanceUntilIdle()
        service.calls.clear()
        model.relabelNow()
        advanceTimeBy(3_601)
        assertEquals(
            listOf("POST /genre/relabel", "GET /genre/relabel", "GET /genre/relabel", "GET /genre/relabel"),
            service.calls,
        )
        service.relabelJob = service.relabelJob.copy(running = false)
        advanceUntilIdle()
        assertEquals(5, service.calls.size)
    }

    /**
     * Le modèle : la copie peint d'abord, puis DEUX lectures (reclassement,
     * couverture) — les deux cartes que l'onglet montre.
     */
    @Test
    fun theModelTabPaintsTheCopyThenReadsTwo() = runTest {
        val service = FakeGenresService()
        val model = model(service, this)
        model.open()
        advanceUntilIdle()
        service.calls.clear()
        model.selectTab(GenresCopy.TAB_MODEL)
        advanceUntilIdle()
        // Plus ONE read of the model file's import (a job started elsewhere is
        // followed, rule 2): three reads, once.
        assertEquals(
            listOf("GET /genre/construction", "GET /genre/relabel", "GET /genre/share/import"),
            service.calls.sorted(),
        )
        model.selectTab(GenresCopy.TAB_TAG)
        model.selectTab(GenresCopy.TAB_MODEL)
        advanceUntilIdle()
        assertEquals("the page asks once, at its opening", 3, service.calls.size)
        val again = model(service, this)
        again.open()
        advanceUntilIdle()
        service.calls.clear()
        // The network is held: whatever the tab shows came from the copy.
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        service.gateModelTab = gate
        again.selectTab(GenresCopy.TAB_MODEL)
        advanceUntilIdle()
        assertNotNull("the model tab paints from the copy", again.state.model.data)
        assertEquals(50u, again.state.model.data?.construction?.measured)
        assertTrue("the copy is flagged as one", again.state.model.stale)
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(3, service.calls.size)
        assertTrue("the fresh answer replaced the copy", !again.state.model.stale)
    }

    /** L'entraînement rend la main, sa progression arrive par le fil, sa tête aussi. */
    @Test
    fun trainingReportsThroughItsListener() = runTest {
        val service = FakeGenresService()
        val model = model(service, this)
        model.open()
        model.selectTab(GenresCopy.TAB_MODEL)
        advanceUntilIdle()
        model.setMode("linear")
        model.setSelfTrain(false)
        model.train()
        advanceUntilIdle()
        assertEquals(listOf("linear" to false), service.trainings)
        service.reportProgress("entraînement", 0.4)
        // A listener's update is applied on the screen's thread (the model's
        // scope), never written from the core's: it lands on the next dispatch.
        advanceUntilIdle()
        assertEquals("entraînement", model.state.training.stage)
        assertEquals(0.4, model.state.training.fraction, 1e-9)
        service.finishTraining(ok = true, head = FakeGenresService.head())
        advanceUntilIdle()
        assertEquals("terminé", model.state.training.stage)
        assertEquals(0.91, model.state.training.head!!.balanced, 1e-9)
        assertEquals("good", model.state.training.head!!.healthLevel)
    }

    /** Un entraînement qui échoue porte sa CAUSE, en français. */
    @Test
    fun aFailedTrainingKeepsItsCause() = runTest {
        val service = FakeGenresService()
        val toasts = mutableListOf<String>()
        val model = model(service, this, toasts)
        model.open()
        model.selectTab(GenresCopy.TAB_MODEL)
        advanceUntilIdle()
        model.train()
        advanceUntilIdle()
        service.finishTraining(ok = false, cause = "aucun titre étiqueté : étiquetez d'abord quelques titres")
        advanceUntilIdle()
        assertEquals(
            "aucun titre étiqueté : étiquetez d'abord quelques titres",
            model.state.training.cause,
        )
        assertTrue(toasts.any { it.contains("étiquetez") })
    }

    /** L'aperçu d'un lot : un désaccord arrive DÉCOCHÉ. */
    @Test
    fun theBulkPreviewArrivesPartiallyTicked() = runTest {
        val service = FakeGenresService()
        val model = model(service, this)
        model.openBulk(tag = "Frenchcore", scopeLabel = "l'album", tracks = listOf("2001", "2002", "2003"))
        advanceUntilIdle()
        // 2001 already wears it (ticked, not sent), 2002 and 2003 disagree.
        assertEquals(emptySet<String>(), model.state.bulkTicked)
        assertEquals(3, model.state.bulk.data?.rows?.size)
        model.toggleBulk("2002")
        model.applyBulk()
        advanceUntilIdle()
        assertEquals(listOf(listOf("2002") to "Frenchcore"), service.applied)
        assertNull(model.state.sheet)
    }

    /**
     * « Tout cocher » coche chaque titre que le lot peut changer, jamais celui qui
     * porte déjà le genre ; « Tout décocher » vide ; zéro requête
     * (`GenreBulkSheet.svelte#setAll`).
     */
    @Test
    fun tickAllSkipsTheTitlesAlreadyWearingTheGenre() = runTest {
        val service = FakeGenresService()
        val model = model(service, this)
        model.openBulk(tag = "Frenchcore", scopeLabel = "l'album", tracks = listOf("2001", "2002", "2003"))
        advanceUntilIdle()
        service.calls.clear()
        model.setAllBulk(true)
        assertEquals(setOf("2002", "2003"), model.state.bulkTicked)
        model.setAllBulk(false)
        assertEquals(emptySet<String>(), model.state.bulkTicked)
        model.setAllBulk(true)
        model.setBulkOnlyDisagree(true)
        assertTrue(model.state.bulkOnlyDisagree)
        // The filter hides rows, it never unticks them: both still go.
        model.applyBulk()
        advanceUntilIdle()
        assertEquals("the ticks cost nothing, the apply one write", 1, service.calls.count { it == "POST /genre/bulk" })
        assertEquals("POST /genre/bulk", service.calls.first())
        assertEquals(listOf(listOf("2002", "2003") to "Frenchcore"), service.applied)
        assertTrue("closing resets the filter", !model.state.bulkOnlyDisagree)
    }

    /** Avant l'aperçu, « Tout cocher » ne coche rien (aucune ligne à cocher). */
    @Test
    fun tickAllBeforeThePreviewDoesNothing() = runTest {
        val service = FakeGenresService()
        val model = model(service, this)
        model.setAllBulk(true)
        assertEquals(emptySet<String>(), model.state.bulkTicked)
        assertTrue(service.calls.isEmpty())
    }

    /** Règle 1 : l'écran transmet le drapeau au noyau, tel quel. */
    @Test
    fun theYieldingFlagReachesTheCore() = runTest {
        val service = FakeGenresService()
        val model = model(service, this)
        model.setYielding(true)
        model.setYielding(false)
        assertEquals(listOf(true, false), service.yielding)
    }

    /** La mesure locale se conduit par le noyau : elle démarre, puis on lit son état. */
    @Test
    fun theLocalMeasureRunsFromTheCore() = runTest {
        val service = FakeGenresService()
        val model = model(service, this)
        model.open()
        model.startMeasure()
        // Let the run start and its first poll happen, then let the CORE finish.
        advanceTimeBy(1)
        assertEquals(1, service.measures)
        service.finishMeasure(done = 3, failed = 1, total = 4, cause = "fichier tronqué")
        advanceUntilIdle()
        assertEquals(3u, model.state.measure?.done)
        assertEquals(1u, model.state.measure?.failed)
        assertEquals("fichier tronqué", model.state.measure?.causes?.first()?.reason)
        assertTrue("the poll stops when the run ends", model.state.measure?.running == false)
    }

    /** Le nom d'un genre vide est refusé sans requête. */
    @Test
    fun anEmptyGenreNameIsRefusedLocally() = runTest {
        val service = FakeGenresService()
        val model = model(service, this)
        model.open()
        advanceUntilIdle()
        service.calls.clear()
        model.createTag("   ")
        advanceUntilIdle()
        assertTrue(service.calls.isEmpty())
        assertEquals(GenresCopy.NO_TAG_NAME, model.state.actionError)
    }

    /** Taper dans la recherche ne coûte aucune requête : le noyau re-range. */
    @Test
    fun searchingRanksLocally() = runTest {
        val service = FakeGenresService()
        service.seedRanking()
        val model = model(service, this)
        model.open()
        advanceUntilIdle()
        service.calls.clear()
        model.setQuery("french")
        assertEquals(1, model.state.ranked.size)
        assertEquals("Frenchcore", model.state.ranked.first().name)
        assertTrue(service.calls.isEmpty())
    }

    /** La feuille d'étiquette d'un titre : une lecture, puis le rang local. */
    @Test
    fun theTrackSheetIsOneRead() = runTest {
        val service = FakeGenresService()
        service.seedRanking()
        val model = model(service, this)
        model.open()
        advanceUntilIdle()
        service.calls.clear()
        model.openSheet("1001", "Premier titre")
        advanceUntilIdle()
        assertEquals(listOf("GET /genre/track/1001"), service.calls)
        assertEquals("Hardtek", model.state.sheetTagId?.let { id ->
            model.state.sheetRanked.firstOrNull { it.id.toLong() == id }?.name
        })
    }

    /**
     * From the track menu (`GenreTagHost`): one read to open, ONE write to
     * label, the toast `GenreTagSheet.svelte` says, and the sheet closes — the
     * studio behind it is not re-read (it is not on screen).
     */
    @Test
    fun theMenusSheetLabelsOnceAndCloses() = runTest {
        val service = FakeGenresService()
        service.seedRanking()
        val toasts = mutableListOf<String>()
        var done = 0
        val model = GenresModel(
            service = service,
            scope = this,
            io = UnconfinedTestDispatcher(testScheduler),
            toast = { toasts += it },
            onSheetDone = { done++ },
        )
        model.openSheet("1001", "Premier titre")
        advanceUntilIdle()
        val other = model.state.sheetRanked.first { it.id.toLong() != model.state.sheetTagId }
        model.sheetLabel(other.id.toLong())
        advanceUntilIdle()
        assertEquals(listOf("GET /genre/track/1001", "POST /genre/label"), service.calls)
        assertEquals("« Premier titre » étiqueté ${other.name}", toasts.last())
        assertEquals(1, done)
        assertEquals(null, model.state.sheet)
    }

    /**
     * [20] A row UUID's chip re-reads its verdict (`GenreTagSheet.svelte#apply`
     * → `refreshVerdict`): the write, then `GET /analysis/<uuid>`, through the
     * sheet's own port. Old: the studio's `label`, no re-read.
     */
    @Test
    fun aRowsChipRereadsItsVerdictLikeTheWeb() = runTest {
        val service = FakeGenresService()
        service.seedRanking()
        val model = GenresModel(
            service = service,
            scope = this,
            io = UnconfinedTestDispatcher(testScheduler),
            toast = {},
            onSheetDone = {},
        )
        val row = "55555555-5555-4555-8555-555555555555"
        model.openSheet(row, "Mon titre")
        advanceUntilIdle()
        val first = model.state.sheetRanked.first()
        model.sheetLabel(first.id.toLong())
        advanceUntilIdle()
        assertEquals(
            listOf("GET /genre/track/$row", "POST /genre/label", "GET /analysis/$row"),
            service.calls,
        )
        assertEquals(listOf(row to first.id.toLong()), service.labels)
    }

    /**
     * From an album page (`GenreBulkHost`): the vocabulary, a genre chosen, the
     * preview of THESE tracks, one write, the web's toast, and the sheet closes.
     */
    @Test
    fun aPagesLotPicksThenReviewsThenWritesOnce() = runTest {
        val service = FakeGenresService()
        val toasts = mutableListOf<String>()
        var done = 0
        val model = GenresModel(
            service = service,
            scope = this,
            io = UnconfinedTestDispatcher(testScheduler),
            toast = { toasts += it },
            onSheetDone = { done++ },
        )
        model.openBulkPick("l'album", "Al", tracks = listOf("2001", "2002", "2003"))
        advanceUntilIdle()
        assertEquals(null, (model.state.sheet as GenresModel.Sheet.Bulk).tag)
        val tag = model.bulkTags().first().name
        model.setBulkQuery(tag.take(3))
        assertTrue(model.bulkTags().any { it.name == tag })
        model.chooseBulkTag(tag)
        advanceUntilIdle()
        assertEquals(listOf("2001", "2002", "2003"), service.previewTracks)
        model.toggleBulk("2003")
        model.applyBulk()
        advanceUntilIdle()
        assertEquals("1 titre étiqueté $tag", toasts.last().substringBefore(" · "))
        assertEquals(1, done)
        assertEquals(
            listOf("GET /genre/status", "POST /genre/bulk/preview", "POST /genre/bulk"),
            service.calls.filterNot { it.startsWith("GET /genre/candidates") },
        )
    }

    private fun ranking(vararg names: String): List<uniffi.nz_ffi.GenreRankedTag> =
        names.mapIndexed { index, name ->
            uniffi.nz_ffi.GenreRankedTag(index + 1L, name, null, 5u, 0.9 - index * 0.1, null, null)
        }

    /**
     * Audit 14 : les suggestions sont celles du titre COURANT d'une nouvelle page.
     * `ranked` était calculé dans `state.copy(...)`, donc sur l'état d'AVANT la
     * copie — après le `Loading` d'un rechargement, sur une page vide.
     * Mesuré sur l'ancien code : `ranked` = 0 genre (attendu 2, ceux de 9001).
     */
    @Test
    fun aNewPageRanksItsOwnCurrentTitle() = runTest {
        val service = FakeGenresService()
        service.ranking["1001"] = ranking("Hardtek", "Frenchcore")
        service.ranking["9001"] = ranking("Gabber", "Zebda")
        val model = model(service, this)
        model.open()
        advanceUntilIdle()
        assertEquals("Hardtek", model.state.ranked.first().name)

        // The other order is another set of titles; no device copy of it.
        service.candidates = listOf(FakeGenresService.candidate("9001", "Autre titre", "Gabber", "Zebda"))
        service.caches = false
        model.setSort(GenresModel.SORT_ACTIVE)
        advanceUntilIdle()
        assertEquals("9001", model.state.current?.reference)
        assertEquals(listOf("Gabber", "Zebda"), model.state.ranked.map { it.name })
        assertEquals("Gabber", model.state.suggestion?.name)
    }

    /**
     * « Passer » et « Retour » rangent pour le titre où le curseur ARRIVE.
     * Mesuré sur l'ancien code : après `skip()`, le rang de 1001 (Hardtek) sous
     * le titre 1002.
     */
    @Test
    fun skippingRanksTheTitleTheCursorLandsOn() = runTest {
        val service = FakeGenresService()
        service.ranking["1001"] = ranking("Hardtek", "Frenchcore")
        service.ranking["1002"] = ranking("Frenchcore", "Gabber")
        val model = model(service, this)
        model.open()
        advanceUntilIdle()
        model.skip()
        assertEquals("1002", model.state.current?.reference)
        assertEquals("Frenchcore", model.state.suggestion?.name)
        model.back()
        assertEquals("1001", model.state.current?.reference)
        assertEquals("Hardtek", model.state.suggestion?.name)
    }

    /**
     * Audit 14 : une mise à jour d'écouteur venue d'un fil du noyau n'est jamais
     * perdue. Le faux la déclenche ENTRE la lecture de l'état par le fil principal
     * et l'écriture de sa copie (pendant `ranked()`), l'entrelacement qu'un fil
     * Rust produit pendant un entraînement. Mesuré sur l'ancien code : l'étape
     * reste « » (la copie du fil principal écrase la progression), 0 mise à jour
     * sur 1 conservée ; ici 1 sur 1.
     */
    @Test
    fun aListenerUpdateDuringAMainThreadWriteIsKept() = runTest {
        val service = FakeGenresService()
        service.seedRanking()
        val model = model(service, this)
        model.open()
        advanceUntilIdle()
        assertEquals("", model.state.training.stage)

        service.duringRanked = {
            service.duringRanked = null
            service.reportProgress("entraînement", 0.5)
        }
        model.setQuery("hard")
        advanceUntilIdle()
        assertEquals("hard", model.state.query)
        assertEquals("entraînement", model.state.training.stage)
        assertEquals(0.5, model.state.training.fraction, 1e-9)
        assertTrue(model.state.training.running)

        // The measure listener follows the same road.
        service.duringRanked = {
            service.duringRanked = null
            service.reportMeasure(
                GenreMeasure(
                    running = true, done = 2u, failed = 0u, total = 9u, current = "x",
                    causes = emptyList(), stopped = null, paused = false,
                ),
            )
        }
        model.skip()
        advanceUntilIdle()
        assertEquals(2u, model.state.measure?.done)
    }

    /** MOBILEKT04-01: « Réessayer » of a failed studio asks again. */
    @Test
    fun retryingAFailedStudioAsksTheServerAgain() = runTest {
        val service = FakeGenresService()
        service.failures["studio"] = "Pas de réseau"
        val model = model(service, this)
        model.open()
        advanceUntilIdle()
        assertNotNull(model.state.studio.failure)
        service.failures.remove("studio")
        service.calls.clear()
        model.retryStudio()
        advanceUntilIdle()
        assertTrue(service.calls.contains("GET /genre/status"))
        assertNotNull(model.state.studio.data)
    }

    /** MOBILEKT04-02: the extractor check is followed to its verdict. */
    @Test
    fun theExtractorCheckIsFollowedToItsVerdict() = runTest {
        val service = FakeGenresService()
        service.extractorStartsRunning = true
        val model = model(service, this)
        model.open()
        advanceUntilIdle()
        model.testExtractor()
        advanceUntilIdle()
        assertEquals(true, model.state.extractorTest?.ok)
        assertEquals(false, model.state.extractorTest?.running)
        assertTrue(service.calls.contains("GET /genre/extractor/test"))
    }

    /** MOBILEKT04-03: the fingerprints' progress shows without the Modèle tab having been read. */
    @Test
    fun theEmbedJobShowsWithoutTheModelTabLoaded() = runTest {
        val service = FakeGenresService()
        val model = model(service, this)
        model.open()
        advanceUntilIdle()
        assertNull(model.state.model.data)
        model.startEmbed(false)
        advanceTimeBy(1)
        assertEquals(true, model.state.embed?.running)
        advanceUntilIdle()
        assertEquals(false, model.state.embed?.running)
    }

    /** MOBILEKT04-07: « Passer » on the last candidate asks for another set. */
    @Test
    fun skippingTheLastCandidateReloadsTheSet() = runTest {
        val service = FakeGenresService()
        val model = model(service, this)
        model.open()
        advanceUntilIdle()
        val size = model.state.candidates.data!!.rows.size
        repeat(size - 1) { model.skip() }
        service.calls.clear()
        model.skip()
        advanceUntilIdle()
        assertTrue(service.calls.any { it.startsWith("GET /genre/candidates") })
    }

    /** MOBILEKT04-05: opening the studio twice registers the core's listeners once. */
    @Test
    fun theCoreListenersAreRegisteredOncePerService() = runTest {
        val service = FakeGenresService()
        model(service, this).open()
        model(service, this).open()
        advanceUntilIdle()
        assertEquals(1, service.trainingListeners.size)
    }

    // --- the model file, the extractor file, the explorer (parity with the page) ---

    private fun filesModel(
        service: FakeGenresService,
        scope: TestScope,
        toasts: MutableList<String>,
    ) = GenresModel(
        service = service,
        scope = scope,
        io = UnconfinedTestDispatcher(scope.testScheduler),
        toast = { toasts += it },
        causeText = { it.message ?: "?" },
    )

    /** « Exporter » : UNE requête, le fichier remis au document choisi, « Modèle exporté ». */
    @Test
    fun exportingTheModelIsOneRequestThenTheDocument() = runTest {
        val service = FakeGenresService()
        val toasts = mutableListOf<String>()
        val files = FakeGenreFiles()
        val model = filesModel(service, this, toasts)
        model.exportShare(files, "content://doc/1")
        advanceUntilIdle()
        assertEquals(listOf("GET /genre/share/export"), service.calls)
        assertEquals(1, files.delivered.size)
        assertEquals("content://doc/1", files.delivered.single().second)
        assertEquals(listOf(GenreFilesCopy.SHARE_EXPORTED), toasts)
        assertEquals(false, model.state.shareBusy)
    }

    /** Un export refusé dit sa CAUSE et ne laisse ni fichier ni document vide. */
    @Test
    fun aRefusedExportSaysWhyAndLeavesNothing() = runTest {
        val service = FakeGenresService()
        service.failures["export"] = "aucune étiquette à exporter"
        val toasts = mutableListOf<String>()
        val files = FakeGenreFiles()
        val model = filesModel(service, this, toasts)
        model.exportShare(files, "content://doc/1")
        advanceUntilIdle()
        assertEquals(listOf("GET /genre/share/export"), service.calls)
        assertEquals(listOf("aucune étiquette à exporter"), toasts)
        assertTrue(files.delivered.isEmpty())
        assertEquals(listOf("content://doc/1"), files.discardedDocuments)
        assertEquals(1, files.discarded.size)
    }

    /** L'aperçu : UNE requête ; les deux cases partent comme sur la page. */
    @Test
    fun pickingAModelFileIsOnePreview() = runTest {
        val service = FakeGenresService()
        val toasts = mutableListOf<String>()
        val files = FakeGenreFiles(names = mutableMapOf("content://f" to "modele.nsgenre.json"))
        val model = filesModel(service, this, toasts)
        model.pickShare(files, "content://f")
        advanceUntilIdle()
        assertEquals(listOf("POST /genre/share/preview"), service.calls)
        assertEquals("modele.nsgenre.json", model.state.sharePreview?.name)
        assertTrue(model.state.shareHead)
        assertTrue(model.state.shareTags)
        assertEquals(files.staged.single(), model.state.shareStaged)
        model.cancelShare(files)
        advanceUntilIdle()
        assertNull(model.state.sharePreview)
        assertEquals(files.staged, files.discarded)
        assertEquals(1, service.calls.size)
    }

    /** Un fichier de plus de 48 Mo est refusé ici, sans une requête. */
    @Test
    fun aTooLargeModelFileSendsNothing() = runTest {
        val service = FakeGenresService()
        val toasts = mutableListOf<String>()
        val files = FakeGenreFiles(tooLarge = mutableSetOf("content://big"))
        val model = filesModel(service, this, toasts)
        model.pickShare(files, "content://big")
        advanceUntilIdle()
        assertTrue(service.calls.isEmpty())
        assertEquals(listOf(GenreFilesCopy.SHARE_TOO_LARGE), toasts)
        assertNull(model.state.sharePreview)
    }

    /**
     * Importer par-dessus un modèle actif se confirme ; puis UNE requête
     * `{file, head, tags}`, le suivi du reclassement, et UN sondage par seconde
     * jusqu'à la fin de l'import des étiquettes.
     */
    @Test
    fun importingConfirmsThenFollowsTheJobToItsEnd() = runTest {
        val service = FakeGenresService()
        service.activeModel = true
        service.shareSteps = 2
        val toasts = mutableListOf<String>()
        val files = FakeGenreFiles(names = mutableMapOf("content://f" to "modele.nsgenre.json"))
        val model = filesModel(service, this, toasts)
        model.open()
        advanceUntilIdle()
        model.pickShare(files, "content://f")
        advanceUntilIdle()
        service.calls.clear()
        model.importShare(files)
        assertTrue("an active model asks first", model.state.shareConfirm)
        assertTrue(service.calls.isEmpty())
        model.confirmShareImport(files)
        advanceUntilIdle()
        assertEquals(listOf(Triple(files.staged.single(), true, true)), service.imports)
        assertEquals(1, service.calls.count { it == "POST /genre/share/import" })
        assertEquals(2, service.calls.count { it == "GET /genre/share/import" })
        assertTrue(service.calls.contains("GET /genre/relabel"))
        assertTrue(toasts.contains(GenreFilesCopy.SHARE_HEAD_IMPORTED))
        val job = model.state.shareJob!!
        assertEquals(false, job.running)
        assertEquals(1u, job.failed)
        assertEquals(" · 1 non récupéré (Deezer injoignable)", GenreFilesCopy.jobFailed(job))
        assertNull(model.state.sharePreview)
        assertEquals(files.staged, files.discarded)
    }

    /** Un import refusé garde l'aperçu et dit la CAUSE. */
    @Test
    fun aRefusedImportSaysWhy() = runTest {
        val service = FakeGenresService()
        service.failures["import"] = "ce fichier ne contient pas de modèle"
        val toasts = mutableListOf<String>()
        val files = FakeGenreFiles(names = mutableMapOf("content://f" to "a.json"))
        val model = filesModel(service, this, toasts)
        model.pickShare(files, "content://f")
        advanceUntilIdle()
        model.importShare(files)
        advanceUntilIdle()
        assertEquals(listOf("POST /genre/share/preview", "POST /genre/share/import"), service.calls)
        assertEquals(listOf("ce fichier ne contient pas de modèle"), toasts)
        assertNotNull(model.state.sharePreview)
    }

    /** Un fichier qui n'est pas `.onnx` est refusé comme sur la page : rien copié, rien envoyé. */
    @Test
    fun aNonOnnxExtractorSendsNothing() = runTest {
        val service = FakeGenresService()
        val toasts = mutableListOf<String>()
        val files = FakeGenreFiles(names = mutableMapOf("content://x" to "photo.jpg"))
        val model = filesModel(service, this, toasts)
        model.uploadExtractor(files, "content://x")
        advanceUntilIdle()
        assertTrue(service.calls.isEmpty())
        assertTrue(files.staged.isEmpty())
        assertEquals(listOf(GenreFilesCopy.EXTRACTOR_NOT_ONNX), toasts)
        assertEquals(false, model.state.extractorUploading)
    }

    /** L'envoi : UNE requête, le studio relu, la vérification lancée ; la copie est jetée. */
    @Test
    fun uploadingTheExtractorIsOneRequestThenTheCheck() = runTest {
        val service = FakeGenresService()
        val toasts = mutableListOf<String>()
        val files = FakeGenreFiles(names = mutableMapOf("content://x" to "discogs-effnet-bsdynamic-1.onnx"))
        val model = filesModel(service, this, toasts)
        model.uploadExtractor(files, "content://x")
        advanceUntilIdle()
        assertEquals("POST /genre/extractor", service.calls.first())
        assertEquals(1, service.calls.count { it == "POST /genre/extractor" })
        assertTrue(service.calls.contains("GET /genre/status"))
        assertTrue(service.calls.contains("POST /genre/extractor/test"))
        assertEquals(listOf(files.staged.single() to "discogs-effnet-bsdynamic-1.onnx"), service.uploads)
        assertEquals(files.staged, files.discarded)
        assertTrue(toasts.contains(GenreFilesCopy.EXTRACTOR_INSTALLED))
    }

    /** Un 413 du serveur dit sa cause (le noyau la met en français), la copie est jetée. */
    @Test
    fun aTooLargeExtractorSaysTheServersLimit() = runTest {
        val service = FakeGenresService()
        service.failures["upload"] = "Fichier trop volumineux (limite du serveur)"
        val toasts = mutableListOf<String>()
        val files = FakeGenreFiles(names = mutableMapOf("content://x" to "m.onnx"))
        val model = filesModel(service, this, toasts)
        model.uploadExtractor(files, "content://x")
        advanceUntilIdle()
        assertEquals(listOf("POST /genre/extractor"), service.calls)
        assertEquals(listOf("Fichier trop volumineux (limite du serveur)"), toasts)
        assertEquals(files.staged, files.discarded)
    }

    /** « Supprimer » se confirme ; puis UNE requête et le studio relu. */
    @Test
    fun removingTheExtractorConfirmsThenSendsOne() = runTest {
        val service = FakeGenresService()
        val toasts = mutableListOf<String>()
        val model = filesModel(service, this, toasts)
        model.removeExtractor()
        advanceUntilIdle()
        assertTrue("nothing without the confirm", service.calls.isEmpty())
        model.askRemoveExtractor()
        assertTrue(model.state.extractorConfirm)
        model.removeExtractor()
        advanceUntilIdle()
        assertEquals(listOf("DELETE /genre/extractor", "GET /genre/status"), service.calls)
        assertEquals(listOf(GenreFilesCopy.EXTRACTOR_REMOVED), toasts)
        assertNull(model.state.studio.data?.extractor?.model)
    }

    /** L'exploration : UNE lecture à l'ouverture de *Bibliothèque*, deux gestes rapides = UNE écriture. */
    @Test
    fun theExplorerReadsOnceAndDebouncesItsWrites() = runTest {
        val service = FakeGenresService()
        val toasts = mutableListOf<String>()
        val model = filesModel(service, this, toasts)
        model.selectTab(GenresCopy.TAB_LIBRARY)
        advanceUntilIdle()
        model.selectTab(GenresCopy.TAB_TAG)
        model.selectTab(GenresCopy.TAB_LIBRARY)
        advanceUntilIdle()
        assertEquals(
            listOf("GET /explorer", "GET /genre/embed", "GET /genre/extractor/test"),
            service.calls.sorted(),
        )
        assertNull("nothing was ever checked: nothing to show", model.state.extractorTest)
        assertEquals(1u, model.state.embed?.failed)
        service.calls.clear()
        model.setExplorerArchive(true)
        assertEquals(true, model.state.explorer?.archive)
        model.setExplorerEnabled(false)
        model.setExplorerArchive(false)
        assertEquals("archive is held while the explorer is off", true, model.state.explorer?.archive)
        advanceUntilIdle()
        assertEquals(listOf("PUT /explorer"), service.calls)
        assertEquals(listOf(Triple(false, true, 200u)), service.explorerWrites)
    }

    /** Une lecture de l'exploration perdue cache la carte, sans toast. */
    @Test
    fun aLostExplorerReadHidesTheCard() = runTest {
        val service = FakeGenresService()
        service.failures["explorer"] = "connexion perdue"
        val toasts = mutableListOf<String>()
        val model = filesModel(service, this, toasts)
        model.selectTab(GenresCopy.TAB_LIBRARY)
        advanceUntilIdle()
        assertNull(model.state.explorer)
        assertTrue(toasts.isEmpty())
    }

    // --- « Recharger » sur une file vide (`Genres.svelte#reloadCandidates`) ----

    private fun FakeGenresService.candidateReads() = calls.count { it.startsWith("GET /genre/candidates") }

    /**
     * Un « Recharger » qui retrouve la même file vide le DIT : la même page
     * repeinte se lisait comme un bouton qui ne fait rien. L'ouverture, elle,
     * ne toaste pas (l'état vide parle déjà).
     */
    @Test
    fun aReloadThatStillFindsNothingSaysSo() = runTest {
        val service = FakeGenresService()
        service.candidates = emptyList()
        val toasts = mutableListOf<String>()
        val model = model(service, this, toasts)
        model.open()
        advanceUntilIdle()
        assertEquals(0, model.state.candidates.data?.rows?.size)
        assertTrue("opening says nothing: $toasts", toasts.isEmpty())
        model.reloadCandidates()
        advanceUntilIdle()
        assertEquals(2, service.candidateReads())
        assertEquals(listOf(GenresCopy.STILL_NOTHING), toasts)
        assertEquals("Toujours rien à étiqueter", GenresCopy.STILL_NOTHING)
    }

    /** Un « Recharger » qui trouve des titres les montre, sans toast. */
    @Test
    fun aReloadThatFindsTitlesShowsThemQuietly() = runTest {
        val service = FakeGenresService()
        val titles = service.candidates
        service.candidates = emptyList()
        val toasts = mutableListOf<String>()
        val model = model(service, this, toasts)
        model.open()
        advanceUntilIdle()
        service.candidates = titles
        model.reloadCandidates()
        advanceUntilIdle()
        assertEquals(2, model.state.candidates.data?.rows?.size)
        assertTrue("a full queue is no « toujours rien »: $toasts", toasts.isEmpty())
    }

    /**
     * Pendant la lecture, l'état vide RESTE (pas de page blanche), son bouton
     * est éteint (`loading`), et un second appui ne relance rien : 1 requête.
     */
    @Test
    fun aReloadInFlightKeepsTheEmptyStateAndIgnoresASecondTap() = runTest {
        val service = FakeGenresService()
        service.candidates = emptyList()
        val toasts = mutableListOf<String>()
        val model = model(service, this, toasts)
        model.open()
        advanceUntilIdle()
        val before = service.candidateReads()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        service.gateCandidates = gate
        model.reloadCandidates()
        advanceUntilIdle()
        assertTrue("the button is off while it reads", model.state.candidates.loading)
        assertEquals("the empty state stays drawn", 0, model.state.candidates.data?.rows?.size)
        model.reloadCandidates()
        advanceUntilIdle()
        assertEquals("a second tap starts nothing", before + 1, service.candidateReads())
        assertTrue("no verdict before the server answered: $toasts", toasts.isEmpty())
        gate.complete(Unit)
        advanceUntilIdle()
        assertTrue(!model.state.candidates.loading)
        assertEquals(listOf(GenresCopy.STILL_NOTHING), toasts)
    }

    /** Une lecture qui échoue n'est pas « toujours rien » : la cause, pas le toast. */
    @Test
    fun aFailedReloadIsNoVerdict() = runTest {
        val service = FakeGenresService()
        service.candidates = emptyList()
        val toasts = mutableListOf<String>()
        val model = model(service, this, toasts)
        model.open()
        advanceUntilIdle()
        service.failures["candidates"] = "Pas de réseau"
        model.reloadCandidates()
        advanceUntilIdle()
        assertTrue("a failure is not « toujours rien »: $toasts", GenresCopy.STILL_NOTHING !in toasts)
    }

    /** Les suivis de travaux n'interrogent rien en arrière-plan, puis lisent une fois au retour. */
    @Test
    fun lesTravauxNeSontPasSondesEnArrierePlan() = runTest {
        val service = FakeGenresService()
        service.extractorStartsRunning = true
        val model = model(service, this)
        model.open()
        advanceUntilIdle()
        service.calls.clear()
        val watched = listOf("GET /genre/relabel", "GET /genre/embed", "GET /genre/extractor/test")
        try {
            NzForeground.report(false)
            model.relabelNow()
            model.startEmbed()
            model.testExtractor()
            advanceTimeBy(10 * 60_000L)
            runCurrent()
            assertEquals("absent dix minutes", emptyList<String>(), service.calls.filter { it in watched })
            service.relabelJob = service.relabelJob.copy(running = false)
            NzForeground.report(true)
            runCurrent()
            assertEquals("une lecture chacun, aussitôt", watched.sorted(), service.calls.filter { it in watched }.sorted())
        } finally {
            service.relabelJob = service.relabelJob.copy(running = false)
            NzForeground.report(true)
        }
        advanceUntilIdle()
    }

    /** L'import des étiquettes attend le retour à l'écran ; la mesure locale n'est jamais sondée. */
    @Test
    fun lImportDesEtiquettesEtLaMesureNeSontPasSondesEnArrierePlan() = runTest {
        val service = FakeGenresService()
        val files = FakeGenreFiles(names = mutableMapOf("content://f" to "modele.nsgenre.json"))
        val model = filesModel(service, this, mutableListOf())
        model.pickShare(files, "content://f")
        advanceUntilIdle()
        try {
            NzForeground.report(false)
            model.importShare(files)
            model.startMeasure()
            runCurrent()
            val shares = { service.calls.count { it == "GET /genre/share/import" } }
            assertTrue(model.state.shareJob!!.running)
            val started = service.measureReads
            advanceTimeBy(10 * 60_000L)
            runCurrent()
            assertEquals("absent dix minutes", 0, shares())
            assertEquals("la mesure n'est pas relue", started, service.measureReads)
            NzForeground.report(true)
            runCurrent()
            assertEquals("une lecture, aussitôt", 1, shares())
            assertEquals("le noyau pousse la mesure : aucune sonde", started, service.measureReads)
        } finally {
            service.measureStop()
            NzForeground.report(true)
        }
        advanceUntilIdle()
    }

    /** F15: a page asked before a tag never offers the tagged title again. */
    @Test
    fun a_page_in_flight_never_offers_a_title_tagged_meanwhile() = runTest {
        val service = FakeGenresService()
        val model = model(service, this)
        model.open()
        advanceUntilIdle()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        service.gateCandidates = gate
        model.loadCandidates()
        advanceUntilIdle()
        val tagged = model.state.current!!.reference
        model.label(model.state.picks.first())
        advanceUntilIdle()
        val left = model.state.candidates.data!!.rows.map { it.reference }
        assertFalse(tagged in left)
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(left, model.state.candidates.data!!.rows.map { it.reference })
    }

    /** G7: a tag's write goes on once the sheet's scope is gone. */
    @Test
    fun a_tag_outlives_the_sheet() = runTest {
        val service = FakeGenresService()
        val io = UnconfinedTestDispatcher(testScheduler)
        val sheet = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Job() + io)
        val model = GenresModel(service, sheet, io = io, toast = {}, writes = this)
        model.open()
        advanceUntilIdle()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        service.gateLabel = gate
        model.label(model.state.picks.first())
        advanceUntilIdle()
        sheet.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(1, service.labels.size)
    }

    /** « Annuler » pressed before the label's answer: sent behind it, so the server ends untagged. */
    @Test
    fun anUndoDuringTheLabelLeavesTheTitleUntagged() = runTest {
        val service = FakeGenresService()
        service.seedRanking()
        val model = model(service, this)
        model.open()
        advanceUntilIdle()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        service.gateLabel = gate
        model.label(model.state.picks.first { it.name == "Hardtek" })
        advanceUntilIdle()
        assertFalse("the next title is tagged without waiting", model.state.busy)
        model.undo()
        advanceUntilIdle()
        assertEquals("the undo waits for its label", 1, service.calls.count { it == "POST /genre/label" })
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf<Pair<String, Long?>>("1001" to 4L, "1001" to null), service.labels)
        assertEquals(6, model.state.countOf("Hardtek"))
        assertEquals(74, model.state.labelled)
        assertEquals(2, model.state.candidates.data?.rows?.size)
    }

    /** The same with a refused label: nothing to undo on the server, the row back once. */
    @Test
    fun anUndoOfARefusedLabelSendsNothing() = runTest {
        val service = FakeGenresService()
        service.seedRanking()
        service.failures["label"] = "Non."
        val model = model(service, this)
        model.open()
        advanceUntilIdle()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        service.gateLabel = gate
        model.label(model.state.picks.first { it.name == "Hardtek" })
        model.undo()
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(1, service.calls.count { it == "POST /genre/label" })
        assertEquals(2, model.state.candidates.data?.rows?.size)
        assertEquals(6, model.state.countOf("Hardtek"))
    }

    /** A refusal gives back its own title and keeps the undo of the one tagged since. */
    @Test
    fun aLateRefusalKeepsTheNewerUndo() = runTest {
        val service = FakeGenresService()
        service.seedRanking()
        service.failOnce["label"] = "Non."
        val model = model(service, this)
        model.open()
        advanceUntilIdle()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        service.gateLabel = gate
        val tag = model.state.picks.first { it.name == "Hardtek" }
        model.label(tag)
        val second = model.state.current!!.reference
        model.label(tag)
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(second, model.state.last?.candidate?.reference)
        assertEquals(listOf("1001"), model.state.candidates.data!!.rows.map { it.reference })
        assertEquals("one of the two counts", 7, model.state.countOf("Hardtek"))
    }

    /** Leaving the studio stops its training run, like the web's. */
    @Test
    fun leavingStopsTheTraining() = runTest {
        val service = FakeGenresService()
        val model = model(service, this)
        model.open()
        advanceUntilIdle()
        service.calls.clear()
        model.leave()
        assertEquals(listOf("train/stop"), service.calls)
    }
}
