package fr.neezer.mobile.feature.party

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import fr.neezer.mobile.designsystem.NzQr

/** The party's link for the phones in the room (`PartySheet.svelte`). */
@Composable
fun PartyQr(link: String, size: Dp, modifier: Modifier = Modifier) =
    NzQr(link = link, size = size, description = PartyCopy.SCAN, modifier = modifier)
