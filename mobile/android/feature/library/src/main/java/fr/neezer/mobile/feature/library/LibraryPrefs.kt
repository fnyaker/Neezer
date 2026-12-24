package fr.neezer.mobile.feature.library

import android.content.Context

/**
 * Ce que l'appareil retient du tri des listes de la bibliothèque (`lib/listsort.js` : une trace d'interface, pas un
 * réglage serveur : aucune route, aucune migration, le même appareil retrouve
 * son ordre au redémarrage).
 *
 * Le patron est celui de `DevicePrompts.kt` et `CarPrefs.kt` ; [SharedLibraryPrefs]
 * lit les clés d'un petit XML quand l'écran Bibliothèque s'ouvre, et écrit en
 * `apply()`. [NoLibraryPrefs] rend la même chose sans disque, pour les tests et
 * un noyau absent.
 */
interface LibraryPrefs {
    val favoriteSort: FavoriteSort
    val favoriteDescending: Boolean
    fun saveFavoriteSort(sort: FavoriteSort, descending: Boolean)

    /** L'ordre des autres listes de titres (« Téléchargés », « Mes fichiers »). */
    fun leafSort(leaf: LibraryLeaf): Pair<FavoriteSort, Boolean> = FavoriteSort.Position to false
    fun saveLeafSort(leaf: LibraryLeaf, sort: FavoriteSort, descending: Boolean) = Unit

    /** L'ordre des artistes suivis. */
    val artistSort: ArtistSort get() = ArtistSort.Plays
    fun saveArtistSort(sort: ArtistSort) = Unit
}

/** L'implémentation réelle : SharedPreferences « library », deux clés par liste. */
class SharedLibraryPrefs(context: Context) : LibraryPrefs {
    private val prefs = context.getSharedPreferences("library", Context.MODE_PRIVATE)
    private val favorites = kept("favorites")
    override val favoriteSort: FavoriteSort = favorites.first
    override val favoriteDescending: Boolean = favorites.second
    override fun saveFavoriteSort(sort: FavoriteSort, descending: Boolean) {
        prefs.edit().putString("favorites.sort", sort.name)
            .putBoolean("favorites.desc", descending).apply()
    }

    override fun leafSort(leaf: LibraryLeaf): Pair<FavoriteSort, Boolean> = kept(leaf.id)

    /** An order this version no longer has is the list's own, its direction with it. */
    private fun kept(list: String): Pair<FavoriteSort, Boolean> {
        val name = prefs.getString("$list.sort", null)
        val sort = FavoriteSort.entries.firstOrNull { it.name == name } ?: return FavoriteSort.Position to false
        return sort to prefs.getBoolean("$list.desc", false)
    }

    override fun saveLeafSort(leaf: LibraryLeaf, sort: FavoriteSort, descending: Boolean) {
        prefs.edit().putString("${leaf.id}.sort", sort.name)
            .putBoolean("${leaf.id}.desc", descending).apply()
    }

    override val artistSort: ArtistSort =
        runCatching { ArtistSort.valueOf(prefs.getString("artists.sort", null) ?: "") }
            .getOrDefault(ArtistSort.Plays)

    override fun saveArtistSort(sort: ArtistSort) {
        prefs.edit().putString("artists.sort", sort.name).apply()
    }
}

/** Une implémentation inerte, pour les tests et un noyau absent. */
object NoLibraryPrefs : LibraryPrefs {
    override val favoriteSort = FavoriteSort.Position
    override val favoriteDescending = false
    override fun saveFavoriteSort(sort: FavoriteSort, descending: Boolean) = Unit
}
