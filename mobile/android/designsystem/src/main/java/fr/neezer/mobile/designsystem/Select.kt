package fr.neezer.mobile.designsystem

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * The web's `.selwrap .sortsel`: a pill on `--s1` with a hairline, the chosen
 * option at 13 px and a chevron on the right — a native `<select>`. Tapping it
 * opens the options as a menu anchored under the pill; the chosen one is ticked.
 *
 * [label] is the accessible name (`aria-label`, « Trier par »), and the chosen
 * option is its state, so TalkBack reads « Trier par, Titre ».
 */
@Composable
fun <T> NzSelect(
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val colors = Sillon.colors
    var open by remember { mutableStateOf(false) }
    val current = options.firstOrNull { it.first == selected }?.second.orEmpty()
    val pill = RoundedCornerShape(NzRadius.pill)
    Box(modifier) {
        // `.selwrap .sortsel { width: 100% }` under 640 px: the pill fills what
        // its caller gives it, the chevron at its far end.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = NzMinTouchTarget)
                .clip(pill)
                .background(colors.s1, pill)
                .border(1.dp, colors.ln, pill)
                .clickable(enabled = enabled, role = Role.DropdownList) { open = true }
                .semantics {
                    contentDescription = label
                    stateDescription = current
                }
                .padding(start = 14.dp, end = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
        ) {
            Text(
                text = current,
                style = Sillon.type.body.copy(fontSize = 13.sp, lineHeight = 17.sp),
                color = if (enabled) colors.tx else colors.dim,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Icon(glyph = NzGlyph.ChevronDown, size = 15.dp, tint = colors.dim, contentDescription = null)
        }
        DropdownMenu(
            expanded = open,
            onDismissRequest = { open = false },
            containerColor = colors.s1,
            shape = RoundedCornerShape(12.dp),
        ) {
            options.forEach { (value, text) ->
                DropdownMenuItem(
                    text = {
                        Text(text = text, style = Sillon.type.body, color = colors.tx)
                    },
                    trailingIcon = if (value == selected) {
                        { Icon(glyph = NzGlyph.Check, size = 16.dp, tint = colors.acText, contentDescription = null) }
                    } else {
                        null
                    },
                    onClick = {
                        open = false
                        if (value != selected) onSelect(value)
                    },
                )
            }
        }
    }
}
