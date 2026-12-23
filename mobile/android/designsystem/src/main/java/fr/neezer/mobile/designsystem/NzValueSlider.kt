package fr.neezer.mobile.designsystem

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import kotlin.math.roundToInt

/**
 * A quantity among a few values (« 6 h », « 512 Mo », « 90 jours »): its name, its
 * value, and an [NzSlider] whose stops are [values], evenly spaced whatever they
 * are worth. It replaces every row of numbered buttons.
 *
 * The value follows the finger; [onPick] is called ONCE, when the hand is done and
 * only for another value. A stored value that is none of them (an older app, the
 * web's number field) is shown as it is, between its neighbours, until the person
 * moves it.
 */
@Composable
fun NzValueSlider(
    title: String,
    values: List<Double>,
    value: Double,
    onPick: (Double) -> Unit,
    text: (Double) -> String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val colors = Sillon.colors
    var draft by remember(value) { mutableStateOf<Double?>(null) }
    val shown = draft ?: value
    Column(modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = Sillon.type.label, color = colors.tx, modifier = Modifier.weight(1f))
            // Tabular figures: the value does not wobble as it follows the finger.
            Text(
                text(shown),
                style = Sillon.type.title.copy(fontFeatureSettings = "tnum"),
                color = if (enabled) colors.acText else colors.dim,
                modifier = Modifier.clearAndSetSemantics {},
            )
        }
        NzSlider(
            value = nzValueFraction(shown, values),
            onValueChange = { draft = values[(it * (values.size - 1)).roundToInt()] },
            onValueChangeFinished = {
                val picked = draft
                if (picked != null && picked != value) onPick(picked)
            },
            label = title,
            stateText = text(shown),
            positions = values.size,
            dots = values.size <= MAX_DOTS,
            enabled = enabled,
        )
    }
}

/** Above it the dots are a dotted line, and say nothing. */
private const val MAX_DOTS = 12

/** Where [value] stands among evenly spaced [values], between two when it is none of them. */
internal fun nzValueFraction(value: Double, values: List<Double>): Float {
    val last = values.size - 1
    if (last < 1 || value <= values.first()) return 0f
    if (value >= values.last()) return 1f
    val i = values.indexOfLast { it <= value }
    val inside = (value - values[i]) / (values[i + 1] - values[i])
    return ((i + inside) / last).toFloat()
}
