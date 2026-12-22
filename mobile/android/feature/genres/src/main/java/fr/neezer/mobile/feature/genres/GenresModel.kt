package fr.neezer.mobile.feature.genres

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import fr.neezer.mobile.bridge.NzErrors
import fr.neezer.mobile.bridge.ScreenState
import fr.neezer.mobile.bridge.pollBeat
import fr.neezer.mobile.bridge.screenFlow
import fr.neezer.mobile.designsystem.NzToasts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import uniffi.nz_ffi.GenreBulkPreview
import uniffi.nz_ffi.GenreCandidates
import uniffi.nz_ffi.GenreEmbedJob
import uniffi.nz_ffi.GenreExplorer
import uniffi.nz_ffi.GenreExtractorTest
import uniffi.nz_ffi.GenreMeasure
import uniffi.nz_ffi.GenreMeasureListener
import uniffi.nz_ffi.GenreModelTab
import uniffi.nz_ffi.GenreRankedTag
import uniffi.nz_ffi.GenreRelabelJob
import uniffi.nz_ffi.GenreShareJob
import uniffi.nz_ffi.GenreSharePreview
import uniffi.nz_ffi.GenreStudio
import uniffi.nz_ffi.GenreTagRow
import uniffi.nz_ffi.GenreTraining
import uniffi.nz_ffi.GenreTree
import uniffi.nz_ffi.GenreTreeRow

/**
 * L'état du studio des genres (lot MB18).
 *
 * Les règles de la SPA, dans l'ordre où la personne les rencontre, en Kotlin
 * ordinaire au-dessus de [GenresService] — `GenresModelTest` les prouve sur la
 * JVM avec un faux, sans JNA, sans `.so`, sans appareil.
 *
 * - **Ouvrir le studio coûte les DEUX requêtes de la page** (`/genre/status` puis
 *   `/genre/candidates`) et une réouverture chaude n'en coûte AUCUNE : la copie de
 *   l'appareil peint d'abord (`screenFlow`), le réseau la remplace.
 * - **Étiqueter est un rythme, pas un formulaire.** Un clic fait disparaître la
 *   ligne et bouge le compte AVANT la requête ; un refus la remet où elle était et
 *   dit la phrase du serveur. Annuler coûte une clé, jamais une chasse.
 * - **Le classement vit dans le noyau** (`ranked`) : l'ordre décide quel genre
 *   `Entrée` prend, et deux appareils ne peuvent pas en inventer deux.
 * - **Chaque écriture d'arbre renvoie l'arbre ENTIER**, que l'écran peint — jamais
 *   sa supposition. Les lignes viennent d'un handle (règle 4) : un arbre de
 *   1 000 nœuds ne traverse pas la frontière en entier.
 * - **Le travail long dit où il en est** (règle 2) : l'entraînement rend la main,
 *   sa progression arrive par le fil qui l'exécute, et son échec porte sa CAUSE.
 * - **Règle 1** : l'écran lève [setYielding] pendant qu'un titre démarre ; les
 *   deux travaux se garent alors.
 */
class GenresModel(
    private val service: GenresService,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val toast: (String) -> Unit = { NzToasts.show(it) },
    private val causeText: (Throwable) -> String = { NzErrors.text(it) },
    /** Un travail du serveur se sonde au rythme de la page (1,2 s), et seulement tant qu'il travaille. */
    private val pollMs: Long = 1_200,
    /**
     * The tag sheet opened from elsewhere (the track menu's « Étiqueter le
     * genre… », [GenreTagHost]): a label closes it, as `GenreTagSheet.svelte`
     * does, and nothing of the studio is re-read behind it.
     */
    private val onSheetDone: (() -> Unit)? = null,
    /** L'import des étiquettes se sonde au rythme de la page (`watchShare`, 1 s). */
    private val sharePollMs: Long = 1_000,
    /** `saveExplorer` attend 300 ms après le dernier geste. */
    private val explorerDebounceMs: Long = 300,
    /** Where a write runs: it must end even if the screen is gone (the app passes `NzWrites.scope`). */
    private val writes: CoroutineScope = scope,
) {
    /** Un écran, ses quatre états (règle 3). */
    data class Section<T>(
        val data: T? = null,
        val loading: Boolean = false,
        val stale: Boolean = false,
        val failure: String? = null,
    ) {
        val ready: Boolean get() = data != null && failure == null
    }

    /**
     * La dernière étiquette posée, pour l'annulation à une clé : la LIGNE entière,
     * pour qu'annuler la remette à sa place sans une requête (`Genres.svelte#undo`).
     */
    data class LastLabel(
        val candidate: uniffi.nz_ffi.GenreCandidate,
        val tagId: Long,
        val tagName: String,
        val at: Int,
        val rewritten: Boolean,
    )

    /** La feuille ouverte par-dessus l'écran. */
    sealed interface Sheet {
        /** L'étiquette d'UN titre (le menu d'un titre, MB10). */
        data class Tag(val reference: String, val title: String, val cover: String? = null) : Sheet

        /**
         * Un lot (album, playlist, artiste) : `tag == null` tant que le genre
         * n'est pas choisi (`step = "pick"`), puis l'aperçu (`"review"`).
         * [scopeLabel] est « l'album », « la playlist » ou « l'artiste ».
         */
        data class Bulk(
            val tag: String?,
            val scopeLabel: String,
            val title: String = "",
            val cover: String? = null,
        ) : Sheet
    }

    /** What the tree edits, one sheet at a time (`GenreTree.svelte`'s menu and pickers). */
    sealed interface TreeSheet {
        data class Actions(val row: GenreTreeRow) : TreeSheet

        /** « Ranger « X » sous ». */
        data class Under(val row: GenreTreeRow) : TreeSheet

        /** « Poids du lien ». */
        data class Weight(val row: GenreTreeRow) : TreeSheet
        data class Rename(val row: GenreTreeRow) : TreeSheet
        data class Remove(val row: GenreTreeRow) : TreeSheet

        /** « Nouveau genre ». */
        data object Create : TreeSheet
    }

    /** What the *Modèle* tab asks before doing (`confirmDialog` on the page). */
    enum class Ask { DisableModel, SendPoorModel }

    data class State(
        val tab: String = GenresCopy.TAB_TAG,
        val studio: Section<GenreStudio> = Section(),
        val candidates: Section<GenreCandidates> = Section(),
        /** L'ordre demandé au serveur : `plays` ou `active`. */
        val sort: String = SORT_PLAYS,
        val cursor: Int = 0,
        /** Le vocabulaire rangé pour le titre courant (le noyau le range). */
        val ranked: List<GenreRankedTag> = emptyList(),
        val query: String = "",
        val last: LastLabel? = null,
        val busy: Boolean = false,
        val actionError: String? = null,
        // -- l'arbre ---------------------------------------------------------
        val tree: Section<GenreTree> = Section(),
        val treeExpanded: Set<String> = emptySet(),
        val treeQuery: String = "",
        val treeRows: TreeRows? = null,
        /** The tree's open sheet (a row's actions, a picker, the new genre). */
        val treeSheet: TreeSheet? = null,
        val treeParentQuery: String = "",
        /** Where the genre of [treeSheet] may go. */
        val treeParents: List<String> = emptyList(),
        // -- le modèle -------------------------------------------------------
        val model: Section<GenreModelTab> = Section(),
        val training: GenreTraining = GenreTraining(
            running = false,
            stage = "",
            fraction = 0.0,
            cause = null,
            mode = "auto",
            selfTrain = true,
            examples = 0u,
            pool = 0u,
            head = null,
        ),
        val mode: String = "auto",
        val selfTrain: Boolean = true,
        val extractorTest: GenreExtractorTest? = null,
        val ask: Ask? = null,
        /** Le calcul des empreintes, lu ou lancé depuis n'importe quel onglet. */
        val embed: GenreEmbedJob? = null,
        val measure: GenreMeasure? = null,
        val relabelRunning: Boolean = false,
        // -- les feuilles ----------------------------------------------------
        val sheet: Sheet? = null,
        val sheetRanked: List<GenreRankedTag> = emptyList(),
        val sheetQuery: String = "",
        val sheetReference: String? = null,
        val sheetTitle: String = "",
        val sheetTagId: Long? = null,
        val bulk: Section<GenreBulkPreview> = Section(),
        val bulkTicked: Set<String> = emptySet(),
        /** Le filtre de l'étape « choisir un genre ». */
        val bulkQuery: String = "",
        val bulkApplying: Boolean = false,
        /** « Seulement les désaccords » : la liste ne montre que les titres en désaccord. */
        val bulkOnlyDisagree: Boolean = false,
        // -- « Partager le modèle » (le modèle comme fichier) ----------------
        /** L'aperçu du fichier choisi ; `null` = les deux boutons « Exporter » / « Importer un fichier ». */
        val sharePreview: GenreSharePreview? = null,
        /** Le fichier choisi, copié où le noyau le relit à l'import. */
        val shareStaged: String? = null,
        val shareHead: Boolean = false,
        val shareTags: Boolean = true,
        val shareBusy: Boolean = false,
        /** L'import des étiquettes, travail du SERVEUR (sondé toutes les secondes). */
        val shareJob: GenreShareJob? = null,
        /** « Remplacer le modèle actif ? » est ouvert. */
        val shareConfirm: Boolean = false,
        // -- le fichier de l'extracteur --------------------------------------
        val extractorUploading: Boolean = false,
        val extractorRemoving: Boolean = false,
        /** « Supprimer l'extracteur importé ? » est ouvert. */
        val extractorConfirm: Boolean = false,
        // -- « Exploration automatique » -------------------------------------
        /** `null` tant qu'il n'est pas lu, ou si la lecture a échoué : la carte reste cachée. */
        val explorer: GenreExplorer? = null,
    ) {
        /** « Exporter » : un modèle ou des étiquettes à exporter (`status.model || status.labelled`). */
        val canExport: Boolean
            get() = !shareBusy && (studio.data?.model != null || labelled > 0)

        val tags: List<GenreTagRow> get() = studio.data?.tags ?: emptyList()

        val current: uniffi.nz_ffi.GenreCandidate?
            get() = candidates.data?.rows?.getOrNull(cursor)

        /** Les neuf gros boutons : le rang du titre, pas l'alphabet. */
        val picks: List<GenreRankedTag> get() = ranked.take(9)

        val labelled: Int get() = studio.data?.labelled?.toInt() ?: 0

        /** Le genre que le modèle propose pour le titre courant, s'il en a un. */
        val suggestion: GenreRankedTag?
            get() = ranked.firstOrNull()?.takeIf { it.score != null }

        /** Un genre n'est apprenable qu'à partir de cinq titres (`MIN_EXAMPLES`). */
        val eligible: List<GenreTagRow>
            get() = tags.filter { it.count.toInt() >= MIN_EXAMPLES }

        val trainable: Boolean get() = eligible.size >= 2

        /** La courbe d'avant-entraînement : les genres qui ont des exemples, du plus plein. */
        val readiness: List<Pair<String, Int>>
            get() = tags
                .map { it.name to it.count.toInt() }
                .filter { it.second > 0 }
                .sortedWith(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first })

        val sheetTags: List<GenreRankedTag> get() = sheetRanked

        fun countOf(name: String): Int =
            tags.firstOrNull { it.name == name }?.count?.toInt() ?: 0
    }

    var state by mutableStateOf(State())
        private set

    private var opened = false
    private var candidatesJob: Job? = null

    /**
     * What was tagged (`null`) or given back (the row) since the page now being
     * read left: its answer may be older, and would undo the tap. A tag still on
     * its way counts for the next page too.
     */
    private val sinceRead = LinkedHashMap<String, uniffi.nz_ffi.GenreCandidate?>()
    private val tagging = HashMap<String, Int>()
    private var relabelJob: Job? = null
    private var embedJob: Job? = null
    private var extractorJob: Job? = null
    private var sharePoll: Job? = null
    private var shareResumed = false
    private var libraryRead = false
    private var explorerSave: Job? = null

    // --- opening ------------------------------------------------------------

    /** Ouvre le studio : la copie de l'appareil d'abord, le réseau ensuite. */
    fun open() {
        if (opened) return
        opened = true
        subscribe()
        loadStudio()
        loadCandidates()
    }

    /** `probeTries` : au plus huit relectures de deux secondes d'un extracteur « checking ». */
    private var probeTries = 0
    private var studioJob: Job? = null
    private var modelJob: Job? = null

    private fun loadStudio() {
        studioJob?.cancel()
        studioJob = scope.launch {
            screenFlow(
                cached = { withContext(io) { service.cachedStudio() } },
                fresh = { withContext(io) { service.studio() } },
            ).collect {
                applyStudio(it)
                // The first status after the server's boot answers before its probe
                // of the extractor ends: read again until it is a verdict.
                if (it is ScreenState.Ready && !it.stale) probeExtractor(it.data)
            }
        }
    }

    private var probeJob: Job? = null

    private fun probeExtractor(studio: GenreStudio) {
        probeJob?.cancel()
        if (studio.extractor.sessionState != "checking" || probeTries >= PROBE_TRIES) {
            probeTries = 0
            return
        }
        probeTries += 1
        probeJob = scope.launch {
            pollBeat(PROBE_MS)
            loadStudio()
        }
    }

    private fun applyStudio(incoming: ScreenState<GenreStudio>) {
        state = when (incoming) {
            // What is on screen stays while it is read again (no blank frame).
            is ScreenState.Loading -> state.copy(
                studio = state.studio.copy(loading = state.studio.data == null, failure = null),
            )
            is ScreenState.Ready -> state.copy(
                studio = Section(data = incoming.data, stale = incoming.stale),
            ).reranked()
            is ScreenState.Failed -> state.copy(
                studio = Section(failure = incoming.cause),
            )
        }
    }

    /** `listOf(...)` — l'ordre du noyau pour le titre courant, à la frappe près. */
    fun loadCandidates() = loadCandidates(manual = false)

    /**
     * « Recharger » sur une file vide (`Genres.svelte#reloadCandidates`) : la
     * même lecture, mais l'état vide RESTE à l'écran, son bouton éteint pendant
     * qu'elle court, et si le serveur n'a toujours rien, un toast le dit —
     * la même page repeinte se lisait comme un bouton qui ne fait rien.
     * Un second appui pendant la lecture ne relance rien.
     */
    fun reloadCandidates() {
        if (state.candidates.loading) return
        loadCandidates(manual = true)
    }

    private fun loadCandidates(manual: Boolean) {
        candidatesJob?.cancel()
        sinceRead.keys.retainAll(tagging.keys)
        candidatesJob = scope.launch {
            screenFlow(
                cached = { withContext(io) { service.cachedCandidates(state.sort) } },
                // `last` : les voisins, dans l'arbre, du dernier genre choisi remontent.
                fresh = { withContext(io) { service.candidates(state.sort, state.last?.tagName) } },
            ).collect { incoming ->
                state = when (incoming) {
                    // A manual reload keeps what is drawn (the empty state and
                    // its button, now off) instead of a blank frame.
                    is ScreenState.Loading -> state.copy(
                        candidates = if (manual) {
                            state.candidates.copy(loading = true, failure = null)
                        } else {
                            Section(loading = true)
                        },
                    )
                    // Ranked for the title of the NEW page (`reranked` reads the
                    // state after the copy): computed inside `copy(...)`, it
                    // ranked the old page's title — or nothing, after `Loading`.
                    is ScreenState.Ready -> {
                        val page = incoming.data.sinceRead()
                        state.copy(
                            candidates = Section(
                                data = page,
                                stale = incoming.stale,
                                loading = manual && incoming.refreshing,
                            ),
                            cursor = state.cursor.coerceIn(0, (page.rows.size - 1).coerceAtLeast(0)),
                        ).reranked()
                    }
                    is ScreenState.Failed -> state.copy(
                        candidates = Section(failure = incoming.cause),
                    )
                }
                // Only the SERVER's answer is a verdict: the device's copy (stale)
                // may be older than what the server now has.
                if (manual && incoming is ScreenState.Ready && !incoming.stale && incoming.data.rows.isEmpty()) {
                    toast(GenresCopy.STILL_NOTHING)
                }
            }
        }
    }

    /** The page as it stands after what was tapped while it was on its way. */
    private fun GenreCandidates.sinceRead(): GenreCandidates {
        if (sinceRead.isEmpty()) return this
        val back = sinceRead.values.filterNotNull().filter { row -> rows.none { it.reference == row.reference } }
        return copy(rows = back + rows.filterNot { it.reference in sinceRead && sinceRead[it.reference] == null })
    }

    /**
     * `ranked(reference, query)` : une seule implémentation, dans le noyau — pour
     * le titre courant de CET état (celui qu'on s'apprête à publier), jamais
     * celui de l'état d'avant.
     */
    private fun State.reranked(query: String = this.query): State {
        val reference = current?.reference ?: return copy(ranked = emptyList())
        return copy(ranked = runCatching { service.ranked(reference, query) }.getOrDefault(emptyList()))
    }

    // --- the tagging flow ---------------------------------------------------

    /** L'ordre des candidats : `plays` reste le défaut, `active` trie par incertitude. */
    fun setSort(sort: String) {
        if (sort == state.sort) return
        state = state.copy(sort = sort, cursor = 0)
        loadCandidates()
    }

    /** La recherche du genre à appliquer : le noyau re-range, le champ ne filtre pas. */
    fun setQuery(query: String) {
        state = state.copy(query = query).reranked()
    }

    /** The labels leave one after the other: « Annuler » is sent behind the one it undoes. */
    private val labelling = Mutex()

    /** The labels « Annuler » took back before their answer, and those of them the server refused: nothing to send. */
    private val undone = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<LastLabel, Boolean>())
    private val refused = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<LastLabel, Boolean>())

    /**
     * Un clic, une requête : la ligne part AVANT la requête (optimiste), et le
     * titre suivant s'étiquette sans attendre la réponse (`Genres.svelte#label`).
     */
    fun label(tag: GenreRankedTag) {
        val candidate = state.current ?: return
        val at = state.cursor
        // Ré-étiqueter le MÊME titre ne compte pas un titre de plus.
        val rewritten = state.last?.candidate?.reference == candidate.reference
        val mine = LastLabel(
            candidate = candidate,
            tagId = tag.id,
            tagName = tag.name,
            at = at,
            rewritten = rewritten,
        )
        leave(candidate.reference)
        state = state.copy(query = "", last = mine).reranked("")
        bump(tag.name, +1, !rewritten)
        sinceRead[candidate.reference] = null
        writeLabel(candidate.reference) {
            try {
                withContext(io) { service.label(candidate.reference, tag.id) }
                state = state.copy(actionError = null)
                if (state.candidates.data?.rows.isNullOrEmpty()) loadCandidates()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Le refus remet la ligne où elle était, et dit pourquoi ; « Annuler »
                // l'a peut-être déjà fait, et une étiquette plus récente garde le sien.
                if (mine in undone) {
                    refused += mine
                } else {
                    sinceRead[candidate.reference] = candidate
                    bump(tag.name, -1, !rewritten)
                    restore(candidate, at, front = state.last === mine)
                }
                state = state.copy(actionError = causeText(e), last = state.last.takeIf { it !== mine })
                toast(causeText(e))
            }
        }
    }

    /**
     * Annuler la dernière étiquette : une clé, UNE requête, et la ligne revient à
     * sa place — la page ne redemande pas la liste (`Genres.svelte#undo`).
     */
    fun undo() {
        val last = state.last ?: return
        val reference = last.candidate.reference
        undone += last
        state = state.copy(last = null)
        bump(last.tagName, -1, !last.rewritten)
        restore(last.candidate, last.at)
        sinceRead[reference] = last.candidate
        writeLabel(reference) {
            undone -= last
            if (refused.remove(last)) return@writeLabel
            try {
                withContext(io) { service.label(reference, null) }
                state = state.copy(actionError = null)
                toast(GenresCopy.undone(last.candidate.title))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Le refus remet la ligne DEHORS, et le compte avec — sauf si elle
                // a été étiquetée de nouveau entre-temps.
                if (holds(reference)) {
                    leave(reference)
                    sinceRead[reference] = null
                    bump(last.tagName, +1, !last.rewritten)
                    state = state.copy(last = state.last ?: last).reranked()
                }
                state = state.copy(actionError = causeText(e))
                toast(causeText(e))
            }
        }
    }

    /** One title's write, behind the ones already on their way. */
    private fun writeLabel(reference: String, block: suspend () -> Unit) {
        tagging[reference] = (tagging[reference] ?: 0) + 1
        writes.launch {
            try {
                labelling.withLock { block() }
            } finally {
                val left = (tagging[reference] ?: 1) - 1
                if (left > 0) tagging[reference] = left else tagging.remove(reference)
            }
        }
    }

    private fun holds(reference: String): Boolean =
        state.candidates.data?.rows.orEmpty().any { it.reference == reference }

    /** The row leaves the list; the cursor stays on the title it was on, or on the next one. */
    private fun leave(reference: String) {
        val page = state.candidates.data ?: return
        val at = page.rows.indexOfFirst { it.reference == reference }
        if (at < 0) return
        val rows = page.rows.filter { it.reference != reference }
        val cursor = if (at < state.cursor) state.cursor - 1 else state.cursor
        state = state.copy(
            candidates = state.candidates.copy(data = page.copy(rows = rows)),
            cursor = cursor.coerceIn(0, (rows.size - 1).coerceAtLeast(0)),
        )
    }

    fun skip() {
        val size = state.candidates.data?.rows?.size ?: 0
        if (size == 0) return
        // The last candidate: the page asks for another set (`Genres.svelte`), no dead button.
        if (state.cursor >= size - 1) {
            state = state.copy(cursor = 0)
            loadCandidates()
            return
        }
        state = state.copy(
            cursor = (state.cursor + 1).coerceAtMost(size - 1),
            query = "",
        ).reranked()
    }

    fun back() {
        if (state.cursor == 0) return
        state = state.copy(
            cursor = state.cursor - 1,
            query = "",
        ).reranked()
    }

    /** The row is back at [at]; in [front], else the title being tagged stays the current one. */
    private fun restore(candidate: uniffi.nz_ffi.GenreCandidate, at: Int, front: Boolean = true) {
        val page = state.candidates.data ?: return
        val rows = page.rows.toMutableList()
        val where = at.coerceIn(0, rows.size)
        rows.add(where, candidate)
        // The restored title is current again: its own ranking, not the one of
        // the title it displaced.
        val cursor = if (front || page.rows.isEmpty()) where else state.cursor + if (where <= state.cursor) 1 else 0
        state = state.copy(
            candidates = state.candidates.copy(data = page.copy(rows = rows)),
            cursor = cursor,
        ).reranked()
    }

    private fun bump(name: String, by: Int, labelledToo: Boolean) {
        val studio = state.studio.data ?: return
        val tags = studio.tags.map { tag ->
            if (tag.name == name) tag.copy(count = (tag.count.toInt() + by).coerceAtLeast(0).toUInt()) else tag
        }
        state = state.copy(
            studio = state.studio.copy(
                data = studio.copy(
                    tags = tags,
                    labelled = (studio.labelled.toInt() + if (labelledToo) by else 0)
                        .coerceAtLeast(0).toUInt(),
                ),
            ),
        )
    }

    // --- the vocabulary editor ----------------------------------------------

    /** `POST /genre/tags` puis le vocabulaire du serveur (jamais une supposition). */
    fun createTag(name: String, color: String? = null, archetype: String? = null) {
        if (name.isBlank()) {
            state = state.copy(actionError = GenresCopy.NO_TAG_NAME)
            return
        }
        write { service.createTag(name.trim(), color, archetype) }
    }

    fun editTag(id: Long, name: String? = null, color: String? = null, archetype: String? = null) {
        write { service.editTag(id, name, color, archetype) }
    }

    fun deleteTag(id: Long) = write { service.deleteTag(id) }

    fun restoreDefaults() = write { service.defaults() }

    private fun write(action: suspend () -> GenreStudio) {
        if (state.busy) return
        state = state.copy(busy = true)
        writes.launch {
            try {
                val studio = withContext(io) { action() }
                state = state.copy(
                    studio = Section(data = studio),
                    busy = false,
                    actionError = null,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                state = state.copy(busy = false, actionError = causeText(e))
                toast(causeText(e))
            }
        }
    }

    // --- the tree ------------------------------------------------------------

    private var treeJob: Job? = null

    fun loadTree() {
        if (state.tree.loading) return
        state = state.copy(tree = state.tree.copy(loading = state.tree.data == null, failure = null))
        treeJob?.cancel()
        treeJob = scope.launch {
            screenFlow(
                cached = { withContext(io) { service.cachedTree() } },
                fresh = { withContext(io) { service.tree() } },
            ).collect { incoming ->
                state = when (incoming) {
                    // What is drawn stays while it is read again.
                    is ScreenState.Loading -> state.copy(tree = state.tree.copy(loading = state.tree.data == null))
                    is ScreenState.Ready -> {
                        val roots = if (state.treeExpanded.isEmpty()) incoming.data.roots.toSet() else state.treeExpanded
                        state.copy(
                            tree = Section(data = incoming.data, stale = incoming.stale),
                            treeExpanded = roots,
                        )
                    }
                    is ScreenState.Failed -> state.copy(tree = Section(failure = incoming.cause))
                }
                rebuildTree()
            }
        }
    }

    /** Ouvre ou ferme une branche : ZÉRO requête, le noyau re-aplatit. */
    fun toggleRow(key: String) {
        expanding?.cancel()
        val expanded = state.treeExpanded.toMutableSet()
        if (!expanded.add(key)) expanded.remove(key)
        state = state.copy(treeExpanded = expanded)
        rebuildTree()
    }

    /**
     * « Tout ouvrir » (`GenreTree.svelte#expandAll`) : chaque branche ouverte, à
     * chaque place où elle se trouve. ZÉRO requête : le noyau aplatit, on ouvre
     * les branches qu'il vient de montrer, et on recommence jusqu'à ce que rien
     * de nouveau n'apparaisse (une passe par niveau). Une branche déjà sur son
     * propre chemin (un cycle) reste fermée, comme le `seen` du web.
     */
    fun expandAllRows() {
        if (state.tree.data == null || expanding?.isActive == true) return
        val start = state.treeExpanded
        expanding = scope.launch {
            // Off the main thread: a 1 000-node tree is a few passes of 1 000 rows
            // across the FFI, and the tap must answer at once (rule 4).
            val expanded = withContext(io) { allBranches(start) }
            state = state.copy(treeExpanded = expanded)
            rebuildTree()
        }
    }

    private var expanding: Job? = null

    private fun allBranches(start: Set<String>): Set<String> {
        val expanded = start.toMutableSet()
        var passes = 0
        var grew = true
        while (grew && passes < MAX_TREE_DEPTH) {
            passes += 1
            grew = false
            val flat = runCatching { service.treeList(expanded.toList(), "") }.getOrNull() ?: break
            for (row in flat.window(0, flat.len())) {
                if (row.children == 0u || row.key in expanded) continue
                if (onItsOwnPath(row.key, row.name)) continue
                expanded += row.key
                grew = true
            }
        }
        return expanded
    }

    /** « Tout fermer » : les racines seules, comme l'arbre s'ouvre (zéro requête). */
    fun collapseAllRows() {
        val roots = state.tree.data?.roots ?: return
        expanding?.cancel()
        state = state.copy(treeExpanded = roots.toSet())
        rebuildTree()
    }

    fun setTreeQuery(query: String) {
        state = state.copy(treeQuery = query)
        rebuildTree()
    }

    private fun rebuildTree() {
        val rows = runCatching {
            service.treeList(state.treeExpanded.toList(), state.treeQuery)
        }.getOrNull()
        state = state.copy(treeRows = rows)
    }

    // --- editing the tree (`GenreTree.svelte`) --------------------------------

    fun openTreeSheet(sheet: TreeSheet) {
        state = state.copy(treeSheet = sheet).withParents("")
    }

    fun closeTreeSheet() {
        state = state.copy(treeSheet = null)
    }

    fun setTreeParentQuery(query: String) {
        state = state.withParents(query)
    }

    private fun State.withParents(query: String): State {
        val child = when (val sheet = treeSheet) {
            is TreeSheet.Under -> sheet.row.name
            TreeSheet.Create -> null
            else -> return copy(treeParentQuery = "", treeParents = emptyList())
        }
        return copy(
            treeParentQuery = query,
            treeParents = runCatching { service.treeParents(child, query) }.getOrDefault(emptyList()),
        )
    }

    /** « Ranger sous… » : hors du parent de cette ligne, sous [parent] (`null` = une racine). */
    fun treeMove(row: GenreTreeRow, parent: String?) {
        closeTreeSheet()
        treeWrite(GenresCopy.treeMoved(row.name, parent)) { service.treeMove(row.name, parent, row.parent) }
    }

    /** « + second parent » : le lien de cette ligne reste, un autre s'ajoute à 50 %. */
    fun treeSecondParent(row: GenreTreeRow, parent: String) {
        closeTreeSheet()
        treeWrite(GenresCopy.treeSecond(parent)) { service.treeAdd(row.name, parent, SECOND_PARENT) }
    }

    fun treeWeight(row: GenreTreeRow, weight: Double) {
        val parent = row.parent ?: return
        treeWrite { service.treeWeight(row.name, parent, weight) }
    }

    fun treeCut(row: GenreTreeRow) {
        val parent = row.parent ?: return
        closeTreeSheet()
        treeWrite(GenresCopy.TREE_CUT_DONE) { service.treeCut(row.name, parent) }
    }

    fun treeRename(row: GenreTreeRow, name: String) {
        closeTreeSheet()
        if (name.isBlank() || name.trim() == row.name) return
        treeWrite(vocabulary = true) { service.treeRename(row.name, name.trim()) }
    }

    fun treeRemove(row: GenreTreeRow) {
        closeTreeSheet()
        treeWrite(GenresCopy.TREE_REMOVED, vocabulary = true) { service.treeRemove(row.name) }
    }

    /** Un refus garde la feuille et ce qu'on y a tapé : « Créer » se retente. */
    fun treeCreate(name: String, parent: String?) {
        val wanted = name.trim()
        if (wanted.isEmpty()) return
        treeWrite(GenresCopy.treeCreated(wanted), vocabulary = true, done = ::closeTreeSheet) {
            service.treeCreate(wanted, parent)
        }
    }

    fun treeUndo() = treeWrite(GenresCopy.TREE_UNDONE) { service.treeUndo() }

    fun treeReset() = treeWrite(GenresCopy.TREE_RESET_DONE) { service.treeReset() }

    /** @param vocabulary the write changed the genres themselves: the studio's list is read again. */
    private fun treeWrite(
        said: String? = null,
        vocabulary: Boolean = false,
        done: () -> Unit = {},
        action: suspend () -> GenreTree,
    ) {
        if (state.busy) return
        state = state.copy(busy = true)
        // A re-read in flight would paint the tree from before this write.
        treeJob?.cancel()
        writes.launch {
            try {
                val tree = withContext(io) { action() }
                state = state.copy(tree = Section(data = tree), busy = false, actionError = null)
                rebuildTree()
                done()
                if (said != null) toast(said)
                if (vocabulary) loadStudio()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                state = state.copy(busy = false, actionError = causeText(e))
                // The core may have adopted a newer tree before refusing (a genre
                // created whose link alone failed): paint what it now holds.
                runCatching { service.cachedTree() }.getOrNull()?.let {
                    state = state.copy(tree = Section(data = it))
                    rebuildTree()
                }
                toast(causeText(e))
            }
        }
    }

    // --- the model tab -------------------------------------------------------

    /** Une fois par studio ouvert, comme la page ; `Réessayer` la relit. */
    fun loadModel() {
        resumeShare()
        if (state.model.loading) return
        state = state.copy(
            model = state.model.copy(loading = state.model.data == null),
            training = runCatching { service.training() }.getOrDefault(state.training),
        )
        modelJob?.cancel()
        modelJob = scope.launch {
            screenFlow(
                cached = { withContext(io) { service.cachedModelTab() } },
                fresh = { withContext(io) { service.modelTab() } },
            ).collect { incoming ->
                state = when (incoming) {
                    is ScreenState.Loading -> state.copy(
                        model = state.model.copy(loading = state.model.data == null, failure = null),
                    )
                    is ScreenState.Ready -> state.copy(
                        model = Section(data = incoming.data, stale = incoming.stale),
                        relabelRunning = incoming.data.relabel?.running == true,
                    )
                    is ScreenState.Failed -> state.copy(model = Section(failure = incoming.cause))
                }
                // A pass started elsewhere is followed to its end (rule 2).
                if (incoming is ScreenState.Ready && !incoming.stale) {
                    incoming.data.relabel?.takeIf { it.running }?.let { job -> followRelabel { job } }
                }
            }
        }
    }

    fun setMode(mode: String) {
        state = state.copy(mode = mode)
    }

    fun setSelfTrain(on: Boolean) {
        state = state.copy(selfTrain = on)
    }

    /** Le lancement rend la main : la progression arrive par le fil d'entraînement. */
    fun train() {
        if (state.training.running) return
        // Not a write that outlives the page: leaving it stops the run ([leave]).
        scope.launch {
            try {
                withContext(io) { service.trainStart(state.mode, state.selfTrain) }
                state = state.copy(training = runCatching { service.training() }.getOrDefault(state.training))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                state = state.copy(actionError = causeText(e))
                toast(causeText(e))
            }
        }
    }

    fun stopTraining() {
        runCatching { service.trainStop() }
    }

    /**
     * The studio leaves the screen: its run stops, the vectors' download too
     * (`Genres.svelte#onDestroy` → `trainer.js#release`). The head would have
     * nobody left to judge it, and the download is about 1 MB per batch.
     */
    fun leave() = stopTraining()

    /**
     * Les deux abonnements du noyau : la progression, et la mesure locale.
     *
     * Le noyau appelle ces écouteurs depuis SES fils. `state = state.copy(...)`
     * y est une lecture-écriture qui croise celles du fil principal : l'une des
     * deux se perdait (une section restée sur « chargement » pendant un
     * entraînement). Chaque mise à jour repasse donc par [scope] — le fil
     * principal de l'écran —, dans l'ordre d'arrivée ; seul ce qui lit le noyau
     * (`training()`) reste sur le fil de l'écouteur.
     */
    private fun subscribe() {
        // The core keeps every listener for the life of the process and has no way to drop
        // one: it is registered ONCE per service, and relays to the model on screen now.
        Relay.model = this
        if (Relay.service !== service) {
            runCatching {
                service.subscribeTraining(object : uniffi.nz_ffi.GenreListener {
                    override fun progress(stage: String, fraction: Double) {
                        Relay.model?.onTrainProgress(stage, fraction)
                    }

                    override fun finished(ok: Boolean, cause: String?) {
                        Relay.model?.onTrainFinished(ok, cause)
                    }
                })
                service.subscribeMeasure(object : GenreMeasureListener {
                    override fun changed(state: GenreMeasure) {
                        Relay.model?.onMeasure(state)
                    }
                })
                Relay.service = service
            }
        }
        state = state.copy(
            training = runCatching { service.training() }.getOrDefault(state.training),
            // A pass still running since the last visit shows at once.
            measure = runCatching { service.measure() }.getOrNull()?.takeIf { it.running },
        )
    }

    internal fun onTrainProgress(stage: String, fraction: Double) {
        onMain {
            state = state.copy(
                training = state.training.copy(
                    running = true,
                    stage = stage,
                    fraction = fraction.coerceIn(0.0, 1.0),
                ),
            )
        }
    }

    internal fun onTrainFinished(ok: Boolean, cause: String?) {
        val head = runCatching { service.training() }.getOrNull()
        onMain {
            state = state.copy(
                training = head ?: state.training.copy(running = false, cause = cause),
                actionError = cause,
            )
            if (!ok && cause != null) toast(cause)
        }
    }

    internal fun onMeasure(measure: GenreMeasure) {
        onMain { state = state.copy(measure = measure) }
    }

    /** The process's one registration, and the model it currently serves. */
    private object Relay {
        @Volatile
        var model: GenresModel? = null

        @Volatile
        var service: GenresService? = null
    }

    /** A listener's update, applied on the screen's own thread, in arrival order. */
    private fun onMain(update: () -> Unit) {
        scope.launch { update() }
    }

    /** `sendModel` : un modèle jugé peu fiable se confirme avant de partir. */
    fun sendHead() {
        if (state.training.head?.healthLevel == "poor") {
            state = state.copy(ask = Ask.SendPoorModel)
        } else {
            sendHeadNow()
        }
    }

    fun askDisableHead() {
        state = state.copy(ask = Ask.DisableModel)
    }

    fun dismissAsk() {
        state = state.copy(ask = null)
    }

    fun confirmAsk() {
        val ask = state.ask ?: return
        state = state.copy(ask = null)
        when (ask) {
            Ask.DisableModel -> disableHead()
            Ask.SendPoorModel -> sendHeadNow()
        }
    }

    private fun sendHeadNow() {
        writes.launch {
            try {
                val sent = withContext(io) { service.sendHead() }
                state = state.copy(
                    actionError = null,
                    relabelRunning = sent.relabel?.running == true,
                )
                toast(
                    GenresCopy.countLabel(sent.labels.toInt(), "genre envoyé", "genres envoyés") +
                        " — il s'applique à toute la bibliothèque",
                )
                watchRelabel()
                loadStudio()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                state = state.copy(actionError = causeText(e))
                toast(causeText(e))
            }
        }
    }

    private fun disableHead() {
        writes.launch {
            try {
                withContext(io) { service.disableHead() }
                watchRelabel()
                loadStudio()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                state = state.copy(actionError = causeText(e))
                toast(causeText(e))
            }
        }
    }

    private fun showRelabel(job: GenreRelabelJob) {
        state = state.copy(
            relabelRunning = job.running,
            model = state.model.copy(data = state.model.data?.copy(relabel = job)),
        )
    }

    fun relabelNow() = followRelabel(say = true) { service.relabelStart() }

    /** Un reclassement qu'on ne peut pas lire n'est pas une erreur d'écran. */
    private fun watchRelabel() = followRelabel { service.relabel() }

    /** Le reclassement se sonde SEULEMENT tant qu'il dit `running`. */
    private fun followRelabel(say: Boolean = false, first: suspend () -> GenreRelabelJob) {
        relabelJob?.cancel()
        relabelJob = scope.launch {
            try {
                var job = withContext(io) { first() }
                showRelabel(job)
                while (job.running) {
                    pollBeat(pollMs)
                    job = withContext(io) { service.relabel() }
                    showRelabel(job)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (say) {
                    state = state.copy(actionError = causeText(e))
                    toast(causeText(e))
                }
            }
        }
    }


    fun startEmbed(force: Boolean = false) {
        if (state.embed?.running == true && embedJob?.isActive == true) return
        followEmbed(say = true) { service.embedStart(force) }
    }

    private fun followEmbed(say: Boolean = false, first: suspend () -> GenreEmbedJob) {
        embedJob?.cancel()
        embedJob = scope.launch {
            try {
                var job = withContext(io) { first() }
                state = state.copy(embed = job)
                while (job.running) {
                    pollBeat(pollMs)
                    job = withContext(io) { service.embed() }
                    state = state.copy(embed = job)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (say) {
                    state = state.copy(actionError = causeText(e))
                    toast(causeText(e))
                }
            }
        }
    }

    fun testExtractor() {
        if (extractorJob?.isActive == true) return
        extractorJob = scope.launch {
            try {
                followExtractor(withContext(io) { service.extractorTestStart() })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                state = state.copy(actionError = causeText(e))
                toast(causeText(e))
            }
        }
    }

    /**
     * Le serveur vérifie sur un fil et répond tout de suite : on le suit jusqu'à
     * son verdict. Une lecture perdue se refait, de plus en plus lentement
     * (`jobpoll.js`) ; elle n'est pas la fin de la vérification.
     */
    private suspend fun followExtractor(first: GenreExtractorTest) {
        var test = first
        var wait = EXTRACTOR_FIRST_MS
        var failures = 0
        state = state.copy(extractorTest = test)
        while (test.running) {
            pollBeat(wait)
            try {
                test = withContext(io) { service.extractorTest() }
                failures = 0
                wait = pollMs
                state = state.copy(extractorTest = test)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failures += 1
                wait = (pollMs shl failures.coerceAtMost(8)).coerceAtMost(POLL_MAX_MS)
            }
        }
        if (test.ok == true) toast(GenreFilesCopy.EXTRACTOR_VERIFIED)
    }

    /** Une vérification lancée avant (`GenreExtractor.svelte#onMount`) : UNE lecture, puis le suivi. */
    private fun resumeExtractor() {
        if (extractorJob?.isActive == true) return
        extractorJob = scope.launch {
            val test = runCatching { withContext(io) { service.extractorTest() } }.getOrNull() ?: return@launch
            if (test.running) {
                followExtractor(test)
            } else if (test.ok != null || test.error != null) {
                state = state.copy(extractorTest = test)
            }
        }
    }

    /** La mesure locale : le noyau la conduit et dit chaque pas ([onMeasure]). */
    fun startMeasure() {
        writes.launch {
            try {
                withContext(io) { service.measureStart() }
                state = state.copy(measure = service.measure())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                state = state.copy(actionError = causeText(e))
                toast(causeText(e))
            }
        }
    }

    fun stopMeasure() {
        runCatching { service.measureStop() }
    }

    // --- the tag sheet of one track -----------------------------------------

    fun openSheet(reference: String, title: String, cover: String? = null) {
        state = state.copy(sheet = Sheet.Tag(reference, title, cover))
        scope.launch {
            try {
                val sheet = withContext(io) { service.trackSheet(reference) }
                val ranked = runCatching {
                    service.ranked(reference, state.sheetQuery)
                }.getOrDefault(emptyList())
                state = state.copy(
                    sheetReference = reference,
                    sheetTitle = title,
                    sheetTagId = sheet.tag?.id,
                    sheetRanked = ranked,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                state = state.copy(actionError = causeText(e))
                closeSheet()
                toast(causeText(e))
            }
        }
    }

    fun setSheetQuery(query: String) {
        val reference = state.sheetReference ?: return
        state = state.copy(
            sheetQuery = query,
            sheetRanked = runCatching { service.ranked(reference, query) }.getOrDefault(emptyList()),
        )
    }

    /** La feuille d'étiquette d'un titre : `null` retire le genre. */
    fun sheetLabel(tagId: Long?) {
        val reference = state.sheetReference ?: return
        val title = state.sheetTitle
        val previous = state.sheetTagId
        if (sheetWriting) return
        sheetWriting = true
        state = state.copy(sheetTagId = tagId)
        writes.launch {
            try {
                withContext(io) { service.sheetLabel(reference, tagId) }
                state = state.copy(
                    sheetTagId = tagId,
                    sheetRanked = runCatching { service.ranked(reference, state.sheetQuery) }
                        .getOrDefault(state.sheetRanked),
                    actionError = null,
                )
                val name = tagId?.let { id -> state.sheetRanked.firstOrNull { it.id == id }?.name }
                toast(
                    if (name != null) GenresCopy.labelled(title, name) else GenresCopy.SHEET_REMOVED,
                )
                if (onSheetDone != null) closeSheet() else loadStudio()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                state = state.copy(sheetTagId = previous, actionError = causeText(e))
                toast(causeText(e))
            } finally {
                sheetWriting = false
            }
        }
    }

    /** One label write at a time: a second tap while one flies would race it. */
    private var sheetWriting = false

    fun closeSheet() {
        state = state.copy(
            sheet = null,
            sheetRanked = emptyList(),
            sheetQuery = "",
            sheetReference = null,
            sheetTitle = "",
            sheetTagId = null,
        )
        onSheetDone?.invoke()
    }

    // --- the bulk sheet ------------------------------------------------------

    /** Le lot que la feuille désigne : les titres de la page, OU un artiste. */
    private var bulkTracks: List<String> = emptyList()
    private var bulkArtist: String? = null

    /**
     * `GenreBulkSheet.svelte#open` : la feuille s'ouvre sur le vocabulaire
     * (étape « choisir »), lu du studio (la copie d'abord).
     */
    fun openBulkPick(
        scopeLabel: String,
        title: String,
        cover: String? = null,
        tracks: List<String> = emptyList(),
        artist: String? = null,
    ) {
        bulkTracks = tracks
        bulkArtist = artist
        state = state.copy(
            sheet = Sheet.Bulk(null, scopeLabel, title, cover),
            bulk = Section(),
            bulkTicked = emptySet(),
            bulkQuery = "",
        )
        if (state.studio.data == null) loadStudio()
    }

    fun setBulkQuery(query: String) {
        state = state.copy(bulkQuery = query)
    }

    /** Les genres que le filtre garde, dans l'ordre du vocabulaire. */
    fun bulkTags(): List<GenreTagRow> {
        val needle = state.bulkQuery.trim().lowercase()
        return if (needle.isEmpty()) state.tags else state.tags.filter { it.name.lowercase().contains(needle) }
    }

    /** `choose(t)` : le genre choisi, l'aperçu de CE lot. */
    fun chooseBulkTag(tag: String) {
        val sheet = state.sheet as? Sheet.Bulk ?: return
        openBulk(tag, sheet.scopeLabel, bulkTracks, bulkArtist, sheet.title, sheet.cover)
    }

    /** Une erreur de lecture du vocabulaire : « Réessayer ». */
    fun retryStudio() = loadStudio()

    /**
     * L'aperçu d'un lot. Un désaccord arrive DÉCOCHÉ (la règle de la page), et
     * un titre qui porte déjà ce genre est coché d'office mais n'est pas renvoyé
     * (`picked[key] = !r.disagree && !r.same`).
     */
    fun openBulk(
        tag: String,
        scopeLabel: String,
        tracks: List<String> = emptyList(),
        artist: String? = null,
        title: String = "",
        cover: String? = null,
    ) {
        bulkTracks = tracks
        bulkArtist = artist
        state = state.copy(sheet = Sheet.Bulk(tag, scopeLabel, title, cover), bulk = Section(loading = true))
        scope.launch {
            try {
                val preview = withContext(io) {
                    service.bulkPreview(tracks = tracks, artist = artist, tag = tag)
                }
                state = state.copy(
                    bulk = Section(data = preview),
                    bulkTicked = preview.rows.filter { it.disagree.isEmpty() && !it.same }.map { it.reference }.toSet(),
                    bulkOnlyDisagree = false,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // `step = "pick"` : la cause, et le choix du genre de nouveau.
                state = state.copy(
                    sheet = Sheet.Bulk(null, scopeLabel, title, cover),
                    bulk = Section(),
                    actionError = causeText(e),
                )
                toast(causeText(e))
            }
        }
    }

    fun toggleBulk(reference: String) {
        val ticked = state.bulkTicked.toMutableSet()
        if (!ticked.add(reference)) ticked.remove(reference)
        state = state.copy(bulkTicked = ticked)
    }

    /**
     * « Tout cocher » / « Tout décocher » (`GenreBulkSheet.svelte#setAll`) : chaque
     * titre de l'aperçu, sauf ceux qui portent déjà le genre. ZÉRO requête.
     */
    fun setAllBulk(on: Boolean) {
        val preview = state.bulk.data ?: return
        if (state.bulkApplying) return
        state = state.copy(
            bulkTicked = if (on) preview.rows.filter { !it.same }.map { it.reference }.toSet() else emptySet(),
        )
    }

    /** « Seulement les désaccords » : un filtre de la liste, les cases restent cochées. */
    fun setBulkOnlyDisagree(on: Boolean) {
        state = state.copy(bulkOnlyDisagree = on)
    }

    /** Un clic, une écriture : les titres cochés, et rien d'autre. */
    fun applyBulk() {
        val sheet = state.sheet as? Sheet.Bulk ?: return
        val tag = sheet.tag ?: return
        if (state.bulkApplying || state.bulkTicked.isEmpty()) return
        val tracks = state.bulkTicked.toList()
        state = state.copy(bulkApplying = true)
        writes.launch {
            try {
                val applied = withContext(io) { service.bulkApply(tracks, tag) }
                state = state.copy(
                    bulkApplying = false,
                    sheet = null,
                    bulkOnlyDisagree = false,
                    actionError = null,
                )
                toast(
                    GenresCopy.bulkApplied(applied.applied.toInt(), tag) +
                        if (applied.missing > 0u) " · " + GenresCopy.bulkMissing(applied.missing.toInt()) else "",
                )
                if (onSheetDone != null) {
                    closeBulk()
                } else {
                    loadStudio()
                    loadCandidates()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                state = state.copy(bulkApplying = false, actionError = causeText(e))
                toast(causeText(e))
            }
        }
    }

    fun closeBulk() {
        state = state.copy(
            sheet = null,
            bulk = Section(),
            bulkTicked = emptySet(),
            bulkQuery = "",
            bulkOnlyDisagree = false,
        )
        onSheetDone?.invoke()
    }

    // --- « Partager le modèle » (`Genres.svelte`, genreshare.py) ---------------

    /**
     * « Exporter » : la personne a créé le document [document] (SAF) ; UNE
     * requête écrit le fichier chez l'app, puis il est copié dedans. Un échec
     * retire le document vide et dit sa CAUSE.
     */
    fun exportShare(files: GenreFiles, document: String) {
        if (state.shareBusy) return
        state = state.copy(shareBusy = true)
        scope.launch {
            var written: String? = null
            try {
                val path = withContext(io) { files.exportPath() }
                written = path
                withContext(io) { service.shareExport(path) }
                withContext(io) { files.deliver(path, document) }
                toast(GenreFilesCopy.SHARE_EXPORTED)
            } catch (e: CancellationException) {
                val leftover = written
                if (leftover != null) withContext(NonCancellable + io) { runCatching { files.discard(leftover) } }
                throw e
            } catch (e: Exception) {
                val leftover = written
                withContext(io) {
                    if (leftover != null) runCatching { files.discard(leftover) }
                    runCatching { files.discardDocument(document) }
                }
                toast(causeText(e))
            } finally {
                state = state.copy(shareBusy = false)
            }
        }
    }

    /**
     * « Importer un fichier » : le fichier choisi est copié (au plus 48 Mo, la
     * limite de la page), puis UNE requête d'aperçu. Les deux cases partent
     * comme sur la page : le modèle s'il est lisible ici, les étiquettes s'il y
     * en a.
     */
    fun pickShare(files: GenreFiles, ref: String) {
        if (state.shareBusy || state.shareJob?.running == true) return
        state = state.copy(shareBusy = true)
        scope.launch {
            var picked: String? = null
            try {
                val staged = withContext(io) { files.stage(ref, "share", GenreFilesCopy.SHARE_MAX_BYTES) }
                picked = staged.path
                val preview = withContext(io) { service.sharePreview(staged.path, staged.name) }
                val previous = state.shareStaged
                if (previous != null && previous != staged.path) withContext(io) { runCatching { files.discard(previous) } }
                state = state.copy(
                    sharePreview = preview,
                    shareStaged = staged.path,
                    shareHead = preview.head?.compatible == true,
                    shareTags = preview.tagsTotal > 0u,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val leftover = picked
                if (leftover != null) withContext(io) { runCatching { files.discard(leftover) } }
                toast(if (e is FileTooLargeException) GenreFilesCopy.SHARE_TOO_LARGE else causeText(e))
            } finally {
                state = state.copy(shareBusy = false)
            }
        }
    }

    fun setShareHead(on: Boolean) {
        if (state.sharePreview?.head?.compatible != true) return
        state = state.copy(shareHead = on)
    }

    fun setShareTags(on: Boolean) {
        if ((state.sharePreview?.tagsTotal ?: 0u) == 0u) return
        state = state.copy(shareTags = on)
    }

    /** « Annuler » : l'aperçu part, la copie du fichier aussi. */
    fun cancelShare(files: GenreFiles) {
        val staged = state.shareStaged
        state = state.copy(sharePreview = null, shareStaged = null, shareConfirm = false)
        if (staged != null) scope.launch { withContext(io) { runCatching { files.discard(staged) } } }
    }

    /**
     * « Importer » : remplacer un modèle actif se confirme d'abord (la question
     * de la page), puis UNE requête `{file, head, tags}` ; les étiquettes sont
     * suivies jusqu'à la fin de leur travail (règle 2).
     */
    fun importShare(files: GenreFiles) {
        val s = state
        if (s.sharePreview == null || s.shareStaged == null || s.shareBusy || !(s.shareHead || s.shareTags)) return
        if (s.shareHead && s.studio.data?.model != null) {
            state = s.copy(shareConfirm = true)
            return
        }
        runImport(files)
    }

    fun confirmShareImport(files: GenreFiles) {
        if (!state.shareConfirm) return
        state = state.copy(shareConfirm = false)
        runImport(files)
    }

    fun dismissShareConfirm() {
        state = state.copy(shareConfirm = false)
    }

    private fun runImport(files: GenreFiles) {
        val path = state.shareStaged ?: return
        val head = state.shareHead
        val tags = state.shareTags
        state = state.copy(shareBusy = true)
        writes.launch {
            try {
                val res = withContext(io) { service.shareImport(path, head, tags) }
                if (res.head) {
                    toast(GenreFilesCopy.SHARE_HEAD_IMPORTED)
                    watchRelabel()
                }
                state = state.copy(shareJob = if (tags) res.job else null)
                cancelShare(files)
                watchShare()
                loadStudio()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast(causeText(e))
            } finally {
                state = state.copy(shareBusy = false)
            }
        }
    }

    /**
     * L'import des étiquettes, sondé toutes les secondes tant qu'il travaille
     * (`watchShare`) ; une lecture perdue n'arrête pas le suivi. À la fin, le
     * studio se relit (les comptes ont bougé).
     */
    private fun watchShare() {
        sharePoll?.cancel()
        if (state.shareJob?.running != true) return
        sharePoll = scope.launch {
            while (state.shareJob?.running == true) {
                pollBeat(sharePollMs)
                try {
                    val job = withContext(io) { service.shareStatus() }
                    state = state.copy(shareJob = job)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Not knowing is not « done »: the import goes on at the server.
                }
            }
            loadStudio()
        }
    }

    /** Un import lancé avant (un autre écran, un autre appareil) : UNE lecture, puis le suivi. */
    private fun resumeShare() {
        if (shareResumed) return
        shareResumed = true
        scope.launch {
            val job = runCatching { withContext(io) { service.shareStatus() } }.getOrNull() ?: return@launch
            if (state.shareJob != null || !job.running) return@launch
            state = state.copy(shareJob = job)
            watchShare()
        }
    }

    // --- the extractor file (`GenreExtractor.svelte`) -------------------------

    /**
     * « Importer le modèle .onnx » / « Remplacer » : un nom qui n'est pas
     * `.onnx` est refusé sans rien copier ni envoyer ; sinon UNE requête
     * multipart (voie Bulk, dans le noyau), puis le studio se relit et, si le
     * serveur peut l'exécuter, la vérification part, comme sur la page.
     */
    fun uploadExtractor(files: GenreFiles, ref: String) {
        if (state.extractorUploading) return
        state = state.copy(extractorUploading = true)
        writes.launch {
            var picked: String? = null
            try {
                val name = withContext(io) { files.name(ref) }
                if (name == null || !name.lowercase().endsWith(".onnx")) {
                    toast(GenreFilesCopy.EXTRACTOR_NOT_ONNX)
                    return@launch
                }
                extractorJob?.cancel()
                state = state.copy(extractorTest = null)
                val staged = withContext(io) { files.stage(ref, "extractor", Long.MAX_VALUE) }
                picked = staged.path
                val extractor = withContext(io) { service.extractorUpload(staged.path, name) }
                toast(GenreFilesCopy.EXTRACTOR_INSTALLED)
                loadStudio()
                if (extractor.runtime) testExtractor()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast(causeText(e))
            } finally {
                val leftover = picked
                if (leftover != null) withContext(NonCancellable + io) { runCatching { files.discard(leftover) } }
                state = state.copy(extractorUploading = false)
            }
        }
    }

    fun askRemoveExtractor() {
        state = state.copy(extractorConfirm = true)
    }

    fun dismissRemoveExtractor() {
        state = state.copy(extractorConfirm = false)
    }

    /** « Supprimer » confirmé : UNE requête, puis le studio se relit. */
    fun removeExtractor() {
        if (!state.extractorConfirm || state.extractorRemoving) return
        extractorJob?.cancel()
        state = state.copy(extractorConfirm = false, extractorRemoving = true, extractorTest = null)
        writes.launch {
            try {
                withContext(io) { service.extractorDelete() }
                toast(GenreFilesCopy.EXTRACTOR_REMOVED)
                loadStudio()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast(causeText(e))
            } finally {
                state = state.copy(extractorRemoving = false)
            }
        }
    }

    // --- « Exploration automatique » (`GenreLibrary.svelte`) -------------------

    /**
     * La première ouverture de *Bibliothèque* : trois lectures, une par carte
     * (l'exploration, les empreintes, la vérification de l'extracteur) ; un échec
     * cache la carte, un travail en cours est suivi.
     */
    fun loadLibrary() {
        if (libraryRead) return
        libraryRead = true
        if (embedJob?.isActive != true) followEmbed { service.embed() }
        resumeExtractor()
        scope.launch {
            val explorer = runCatching { withContext(io) { service.explorer() } }.getOrNull()
            if (explorer != null) state = state.copy(explorer = explorer)
        }
    }

    fun setExplorerEnabled(on: Boolean) {
        val explorer = state.explorer ?: return
        state = state.copy(explorer = explorer.copy(enabled = on))
        saveExplorer()
    }

    fun setExplorerArchive(on: Boolean) {
        val explorer = state.explorer ?: return
        if (!explorer.enabled) return
        state = state.copy(explorer = explorer.copy(archive = on))
        saveExplorer()
    }

    /** `saveExplorer` : l'interrupteur bouge tout de suite, UNE écriture 300 ms après le dernier geste. */
    private fun saveExplorer() {
        explorerSave?.cancel()
        explorerSave = writes.launch {
            delay(explorerDebounceMs)
            val wanted = state.explorer ?: return@launch
            try {
                val saved = withContext(io) { service.explorerSave(wanted.enabled, wanted.archive, wanted.pool) }
                state = state.copy(explorer = saved)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast(causeText(e))
            }
        }
    }

    // --- the tabs and the shell ----------------------------------------------

    fun selectTab(tab: String) {
        if (state.tab == tab) return
        state = state.copy(tab = tab)
        when (tab) {
            // The page mounts the tree each time: read again, behind what is drawn.
            GenresCopy.TAB_TREE -> loadTree()
            GenresCopy.TAB_MODEL -> if (state.model.data == null || state.model.stale) loadModel()
            GenresCopy.TAB_LIBRARY -> loadLibrary()
        }
    }

    /** Règle 1 : dit au noyau de garer ses deux travaux. */
    fun setYielding(yielding: Boolean) {
        runCatching { service.setYielding(yielding) }
    }

    fun dismissError() {
        state = state.copy(actionError = null)
    }

    companion object {
        const val SORT_PLAYS = "plays"
        const val SORT_ACTIVE = "active"

        /** `health.js#MIN_EXAMPLES` : sous cinq titres un genre n'est pas apprenable. */
        const val MIN_EXAMPLES = 5

        private const val PROBE_MS = 2_000L
        private const val PROBE_TRIES = 8

        /** `poll.later(800)` : la vérification de l'extracteur est souvent courte. */
        private const val EXTRACTOR_FIRST_MS = 800L

        /** `jobpoll.js#maxDelay`. */
        private const val POLL_MAX_MS = 15_000L

        /** « + second parent » : un lien partiel. */
        private const val SECOND_PARENT = 0.5

        /** Au plus autant de passes de « Tout ouvrir » que de niveaux (une borne, pas un réglage). */
        const val MAX_TREE_DEPTH = 64

        /**
         * `true` quand le genre [name] est déjà plus haut sur le chemin [key]
         * (`A/B/A`) : l'ouvrir referait la même branche sans fin.
         */
        internal fun onItsOwnPath(key: String, name: String): Boolean {
            val above = key.removeSuffix("/$name")
            if (above == key) return false
            return above == name || above.startsWith("$name/") || above.endsWith("/$name") ||
                above.contains("/$name/")
        }
    }
}
