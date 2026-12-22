package fr.neezer.mobile.feature.discovery

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import fr.neezer.mobile.designsystem.NzSearchField

/**
 * The search box the SPA draws (`ReleaseShelf.svelte`'s `.searchbox`,
 * `ExplorerStyles.svelte`'s `.allsearch`): a token surface with a glyph, no
 * Material field — a default-looking control is what rule 5 forbids, and a
 * text field's own underline would be the only one on the screen.
 */
@Composable
fun SearchField(
    query: String,
    onQuery: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "Rechercher…",
    label: String = placeholder,
) {
    NzSearchField(query, onQuery, placeholder, label, modifier.fillMaxWidth())
}
