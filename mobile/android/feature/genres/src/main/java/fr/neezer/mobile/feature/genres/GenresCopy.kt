package fr.neezer.mobile.feature.genres

import fr.neezer.mobile.designsystem.nzCount

/**
 * La copie française du studio (lot MB18) — un seul fichier, pour qu'aucune
 * phrase ne soit écrite deux fois et qu'une relecture de la langue se fasse ici.
 *
 * Rien ici ne décide : ce sont les mots de `routes/Genres.svelte`, de
 * `GenreLibrary.svelte`, de `GenreTree.svelte`, de `GenreTagSheet.svelte`,
 * `GenreBulkSheet.svelte` et `GenreExtractor.svelte`, portés tels quels (pas
 * d'emoji, pas de « OK »).
 */
internal object GenresCopy {
    // -- les onglets ---------------------------------------------------------
    const val TAB_TAG = "Étiquetage"
    const val TAB_LIBRARY = "Bibliothèque"
    const val TAB_TREE = "Arbre"
    const val TAB_MODEL = "Modèle"

    val TABS = listOf(TAB_LIBRARY, TAB_TREE, TAB_TAG, TAB_MODEL)

    // -- l'étiquetage --------------------------------------------------------
    const val TITLE = "Studio de genres"
    const val LOADING = "Chargement du studio…"
    const val NO_CANDIDATES = "Plus rien à étiqueter pour l'instant."
    const val RELOAD = "Recharger"

    /** A manual « Recharger » that finds the same empty queue (`Genres.svelte`). */
    const val STILL_NOTHING = "Toujours rien à étiqueter"
    const val SORT_PLAYS = "Les plus écoutés"
    const val SORT_ACTIVE = "Là où le modèle hésite"
    const val SEARCH_HINT = "Chercher un genre"
    const val UNDO = "Annuler"
    const val SKIP = "Passer"
    const val BACK = "Précédent"
    const val LABEL_SENT = "étiqueté"
    const val TAGGED_COUNT = "titres étiquetés"
    const val PREVIEW = "Écouter un extrait"
    const val PREVIEW_STOP = "Arrêter l'extrait"

    fun labelled(title: String, tag: String) = "« $title » étiqueté $tag"
    fun undone(title: String) = "Annulé : « $title »"
    fun countLabel(count: Int, one: String, many: String) =
        "$count ${if (count > 1) many else one}"

    /** The « × » of a search field (`type="search"` on the web). */
    const val CLEAR_SEARCH = "Effacer la recherche"

    /** A genre's name holds 48 characters, as `GenreTree.svelte`'s `maxlength="48"`. */
    const val TAG_NAME_MAX = 48

    /** What a name field keeps of what was typed or pasted: one line, [TAG_NAME_MAX] characters. */
    fun tagName(typed: String): String = typed.replace('\n', ' ').take(TAG_NAME_MAX)

    /**
     * Whether « Enregistrer » on a rename has anything to send: a name that only
     * gained spaces is the same genre, and asks nothing of the server.
     */
    fun renamed(old: String, typed: String): Boolean {
        val next = typed.trim()
        return next.isNotEmpty() && next != old.trim()
    }

    // -- la bibliothèque -----------------------------------------------------
    const val LIBRARY_TITLE = "Votre vocabulaire"
    const val NEW_TAG = "Nouveau genre"
    const val EDIT_TAG = "Renommer"
    const val DELETE_TAG = "Supprimer"
    const val DEFAULTS = "Genres du moteur"
    const val EMBED = "Calculer les empreintes"
    const val EMBED_FORCE = "Recalculer tout"
    const val EMBED_RUNNING = "Calcul des empreintes"
    const val EMBED_DONE = "Empreintes à jour"
    const val EMBED_FAILURES = "Échecs"
    const val EXTRACTOR = "Extracteur"
    const val EXTRACTOR_TEST = "Vérifier l'extracteur"
    const val EXTRACTOR_CHECKING = "Vérification…"
    const val EXTRACTOR_OK = "L'extracteur lit les titres correctement."
    const val EXTRACTOR_BROKEN = "L'extracteur ne répond pas correctement."
    const val NO_TAG_NAME = "Un genre a besoin d'un nom"

    // -- l'arbre ------------------------------------------------------------
    const val TREE_TITLE = "Arbre des genres"
    const val TREE_SEARCH = "Chercher dans l'arbre"
    const val TREE_EXPAND_ALL = "Tout ouvrir"
    const val TREE_COLLAPSE_ALL = "Tout fermer"
    const val TREE_UNDO = "Annuler"
    const val TREE_RESET = "Arbre d'origine"
    const val TREE_RESET_CONFIRM = "Perdre mes rangements ?"
    const val TREE_NEW = "Nouveau genre"
    const val TREE_NAME = "Nom du genre"
    const val TREE_NEW_UNDER = "Sous quel genre"
    const val TREE_NO_PARENT = "Sans parent (racine)"
    const val TREE_CREATE = "Créer"
    const val TREE_MOVE = "Ranger sous…"
    const val TREE_TO_ROOT = "Aucun parent (racine)"
    const val TREE_SECOND = "+ second parent"
    const val TREE_FIND = "Chercher un genre"
    const val TREE_WEIGHT = "Poids du lien"
    const val TREE_RELATED = "Lié"
    const val TREE_PLAIN = "Sous-genre franc"
    const val TREE_CUT = "Retirer le lien"
    const val TREE_CUT_DONE = "lien retiré"
    const val TREE_REMOVED = "genre supprimé"
    const val TREE_UNDONE = "dernière modification annulée"
    const val TREE_RESET_DONE = "arbre par défaut rétabli"
    const val RENAME_TITLE = "Renommer le genre"
    const val CANCEL = "Annuler"
    fun treeUnder(genre: String) = "Ranger « $genre » sous"
    fun treeLink(genre: String, parent: String) = "Lien « $genre » → « $parent »"
    fun treeMoved(genre: String, parent: String?) =
        if (parent == null) "$genre est une racine" else "$genre rangé sous $parent"
    fun treeSecond(parent: String) = "$parent ajouté comme second parent"
    fun treeCreated(genre: String) = "$genre créé"
    fun treeRemoveTitle(genre: String) = "Supprimer « $genre » ?"
    fun treeRemoveMessage(children: Int) = "Ses étiquettes sur les titres disparaissent" + when {
        children > 1 -> ", ses $children sous-genres remontent d'un cran."
        children == 1 -> ", son sous-genre remonte d'un cran."
        else -> "."
    }
    const val TREE_DEFAULT = "Arbre d'origine, aucune modification"
    const val TREE_VERSION = "version"
    const val TREE_NODES = "genres"
    const val TREE_EDGES = "liens"
    const val ROOT = "racine"
    const val MULTI_PARENT = "aussi sous"

    // -- le modèle ----------------------------------------------------------
    const val MODEL_TITLE = "Le modèle"
    const val MODEL_NONE = "Aucun modèle actif."
    const val MODEL_READY = "en service"
    const val MODEL_UNUSABLE = "illisible par le serveur : il l'ignore"
    const val MODEL_SEND = "Envoyer au serveur"
    const val MODEL_DISABLE = "Désactiver"
    const val MODEL_DISABLE_TITLE = "Désactiver le modèle actif ?"
    const val MODEL_POOR_TITLE = "Envoyer un modèle peu fiable ?"
    const val MODEL_POOR_MESSAGE = "Le serveur s'en servirait pour classer toute la bibliothèque."
    const val MODEL_POOR_SEND = "Envoyer quand même"
    const val MODEL_RELABEL = "Reclasser maintenant"
    const val MODEL_RELABEL_RUNNING = "La bibliothèque se reclasse"
    const val MODEL_RELABEL_DONE = "Dernier reclassement"
    const val TRAIN = "Entraîner"
    const val TRAIN_STOP = "Arrêter"
    const val TRAIN_AGAIN = "Réentraîner"
    const val TRAIN_NEED = "Il faut au moins deux genres de cinq titres étiquetés."
    const val SELF_TRAIN = "Apprendre aussi des titres non étiquetés"
    const val READY_TITLE = "Avant d'entraîner"
    const val HEALTH = "Verdict"
    const val PER_CLASS = "Par genre"
    const val CONFUSIONS = "Confusions"
    const val CLEANUP = "Ce qui a été écarté"
    const val MEASURE = "Mesure sur cet appareil"
    const val MEASURE_START = "Mesurer la bibliothèque"
    const val MEASURE_STOP = "Arrêter la mesure"
    const val MEASURE_PAUSED = "En pause : vous écoutez de la musique."
    fun construction(measured: Int, labelled: Int) = "Construction lue sur $measured / $labelled"
    const val TRAIN_MODES = "Capacité"
    const val MODE_AUTO = "Automatique"
    const val MODE_LINEAR = "Rapide"
    const val MODE_DEEP = "Approfondi"
    const val MODE_DEEP2 = "Maximum"

    fun balanced(percent: Int) = "$percent % sur des titres qu'il n'a pas vus"
    fun examples(count: Int) = countLabel(count, "exemple", "exemples")
    fun classes(count: Int) = countLabel(count, "genre", "genres")
    fun artists(count: Int) = countLabel(count, "artiste", "artistes")
    fun labelledTracks(count: Int) = countLabel(count, "titre étiqueté", "titres étiquetés")
    fun measured(done: Int, total: Int, failed: Int) =
        "$done / $total mesurés" + if (failed > 0) " · ${nzCount(failed, "échec")}" else ""

    fun relabelRunning(scanned: Int, total: Int) = "$scanned / $total titres"
    fun relabelDone(scanned: Int, changed: Int) = "$scanned titres vus, $changed verdicts changés"

    // -- la feuille d'étiquette d'un titre ----------------------------------
    const val SHEET_TITLE = "Donner un genre"
    const val SHEET_LOADING = "Chargement des genres…"
    const val SHEET_EMPTY = "Aucun genre dans le vocabulaire."
    const val SHEET_REMOVED = "Étiquette retirée"
    const val SHEET_SEARCH = "Chercher un genre…"
    const val SHEET_NONE = "Aucun genre"
    const val SHEET_REMOVE = "Retirer le genre"
    const val SHEET_WEARS = "porte"

    // -- la feuille de lot --------------------------------------------------
    const val BULK_FILTER = "Filtrer…"
    const val BULK_NO_MATCH = "Aucun genre ne correspond."
    const val BULK_READING = "Lecture des titres et de l'avis du modèle…"
    fun bulkPickTitle(scope: String) = "Donner un genre à $scope"
    fun bulkReviewTitle(tag: String) = "Étiqueter $tag"
    const val BULK_APPLY = "Étiqueter"
    const val BULK_TICK_ALL = "Tout cocher"
    const val BULK_UNTICK_ALL = "Tout décocher"
    const val BULK_ONLY_DISAGREE = "Seulement les désaccords"
    const val BULK_EMPTY = "Aucun titre à étiqueter ici."
    const val BULK_SAME = "déjà ce genre"
    const val BULK_OTHER = "porte un autre genre"
    const val BULK_MODEL = "le modèle pense autre chose"
    const val BULK_NO_VECTOR = "sans empreinte"
    const val BULK_UNJUDGED = "non jugés"
    const val BULK_MISSING = "hors bibliothèque"

    fun bulkApplied(applied: Int, tag: String) = countLabel(applied, "titre étiqueté", "titres étiquetés") + " $tag"
    fun bulkMissing(missing: Int) =
        countLabel(missing, "titre absent de la bibliothèque", "titres absents de la bibliothèque")

    // -- les états -----------------------------------------------------------
    const val OFFLINE_COPY = "Hors ligne · version mémorisée"
    const val RETRY = "Réessayer"
    const val ADMIN_ONLY = "Réservé aux administrateurs"
    const val ADMIN_ONLY_BODY =
        "Le studio des genres décide comment toute la bibliothèque est classée : " +
            "seul un administrateur peut l'ouvrir."
    const val CORE_MISSING = "Le noyau natif n'a pas pu être chargé."
    const val ACTION_FAILED = "Action impossible"
}
