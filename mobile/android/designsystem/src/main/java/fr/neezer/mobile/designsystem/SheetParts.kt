package fr.neezer.mobile.designsystem

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/**
 * The foot of a sheet that decides something: « Annuler » first and quiet, the act
 * last, at the end of the line, in every sheet. A sheet that only lists choices has
 * no foot: the veil, the gesture and Back close it.
 */
@Composable
fun NzSheetActions(
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    action: @Composable () -> Unit,
) {
    FlowRow(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s, Alignment.End),
        verticalArrangement = Arrangement.spacedBy(NzSpacing.xs),
    ) {
        NzButton(text = "Annuler", onClick = onCancel, kind = NzButtonKind.Ghost, enabled = enabled)
        action()
    }
}

/** The name of something being created. Not a search: no magnifier. */
@Composable
fun NzNameField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    keyboardOptions: KeyboardOptions = NzNameKeyboard,
    onDone: () -> Unit = {},
) {
    val colors = Sillon.colors
    val shape = RoundedCornerShape(NzRadius.field)
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        singleLine = true,
        textStyle = Sillon.type.body.copy(color = colors.tx),
        cursorBrush = SolidColor(colors.acText),
        keyboardOptions = keyboardOptions,
        keyboardActions = nzKeyboardActions(onDone),
        modifier = modifier
            .fillMaxWidth()
            .semantics { contentDescription = label },
        decorationBox = { inner ->
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = NzMinTouchTarget)
                    .clip(shape)
                    .background(colors.bg)
                    .border(1.dp, colors.ln, shape)
                    .padding(horizontal = NzSpacing.m, vertical = NzSpacing.s),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (value.isEmpty()) Text(label, style = Sillon.type.body, color = colors.dim)
                inner()
            }
        },
    )
}
