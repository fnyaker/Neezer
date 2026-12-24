package fr.neezer.mobile.feature.library

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** What a device of an older version kept still opens, in an order that exists. */
@RunWith(RobolectricTestRunner::class)
class LibraryPrefsTest {
    @Test
    fun anOrderThatNoLongerExistsIsTheListsOwn() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit()
            .putString("favorites.sort", "Added").putBoolean("favorites.desc", true)
            .putString("downloaded.sort", "Title").putBoolean("downloaded.desc", true)
            .commit()

        val prefs = SharedLibraryPrefs(context)

        // « Added » reversed was the latest first: what the list's own order is.
        assertEquals(FavoriteSort.Position to false, prefs.favoriteSort to prefs.favoriteDescending)
        val kept = LibraryLeaf.entries.first { it.id == "downloaded" }
        assertEquals(FavoriteSort.Title to true, prefs.leafSort(kept))
    }
}
