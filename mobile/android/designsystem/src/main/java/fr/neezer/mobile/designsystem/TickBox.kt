package fr.neezer.mobile.designsystem

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * The web's `.box` of the two add menus (`PlaylistPicker.svelte`,
 * `AddTracksSheet.svelte`): a 2 dp dim outline; the accent once ticked [on];
 * yellow with its tick when the title is there already ([has]) — which still
 * ticks, a list may hold a title twice. Drawing only: the row is the control.
 */
@Composable
fun NzTickBox(on: Boolean, has: Boolean, modifier: Modifier = Modifier, size: Dp = 24.dp) {
    val colors = Sillon.colors
    val motion = Sillon.motion
    val shape = RoundedCornerShape(7.dp)
    val fill by animateColorAsState(
        targetValue = when {
            on -> colors.ac
            has -> colors.have
            else -> Color.Transparent
        },
        animationSpec = motion.tween(NzDur.Fast, NzEase.Standard),
        label = "nz-tick-fill",
    )
    val line by animateColorAsState(
        targetValue = when {
            on -> colors.acText
            has -> colors.haveLn
            else -> colors.dim
        },
        animationSpec = motion.tween(NzDur.Fast, NzEase.Standard),
        label = "nz-tick-line",
    )
    Box(
        modifier = modifier
            .size(size)
            .background(fill, shape)
            .border(2.dp, line, shape),
        contentAlignment = Alignment.Center,
    ) {
        if (on || has) Icon(glyph = NzGlyph.Check, size = 14.dp, tint = colors.onac, contentDescription = null)
    }
}
