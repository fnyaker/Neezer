package fr.neezer.mobile.designsystem

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp

/**
 * A row scrolled sideways on a page with margins: it starts at the margin and
 * leaves by the edge of the screen, instead of being cut at the margin. The room
 * it takes in its parent does not change ([nzBleed]).
 */
fun Modifier.nzSideScroll(state: ScrollState, inset: Dp = NzSpacing.pageX): Modifier = this
    .nzBleed(inset)
    .fillMaxWidth()
    .horizontalScroll(state)
    .padding(horizontal = inset)
