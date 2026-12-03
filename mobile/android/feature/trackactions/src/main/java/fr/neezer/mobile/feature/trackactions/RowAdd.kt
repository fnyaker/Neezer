package fr.neezer.mobile.feature.trackactions

import androidx.compose.runtime.Composable
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzIconButton
import fr.neezer.mobile.designsystem.Sillon
import uniffi.nz_ffi.TrackRow

/** A row's « + » (`TrackRow.svelte`'s `.add`): one tap to the playlist picker. */
@Composable
fun RowAdd(row: TrackRow, onClick: () -> Unit) {
    NzIconButton(
        glyph = NzGlyph.Plus,
        contentDescription = "Ajouter ${row.title} à une playlist",
        onClick = onClick,
        tint = Sillon.colors.dim,
    )
}
