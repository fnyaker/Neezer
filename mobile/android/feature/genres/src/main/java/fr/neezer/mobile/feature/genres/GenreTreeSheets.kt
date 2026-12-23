package fr.neezer.mobile.feature.genres

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import fr.neezer.mobile.designsystem.Icon
import fr.neezer.mobile.designsystem.NzButton
import fr.neezer.mobile.designsystem.NzButtonKind
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzMinTouchTarget
import fr.neezer.mobile.designsystem.NzSheet
import fr.neezer.mobile.designsystem.NzSlider
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.NzSwap
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.designsystem.nzItems
import fr.neezer.mobile.feature.genres.GenresModel.TreeSheet
import kotlin.math.roundToInt
import uniffi.nz_ffi.GenreTreeRow

/** What a tree row can do, and the pickers behind it (`GenreTree.svelte`'s « … » menu). */
@Composable
internal fun TreeSheets(model: GenresModel, state: GenresModel.State) {
    // The last sheet stays drawn while the pane slides away.
    var shown by remember { mutableStateOf(state.treeSheet) }
    state.treeSheet?.let { shown = it }
    NzSheet(visible = state.treeSheet != null, onDismiss = model::closeTreeSheet) {
        shown?.let { current ->
            NzSwap(targetState = current, label = "genre-tree-sheet") { sheet ->
                Column(
                    modifier = Modifier.fillMaxWidth().testTag("genre-tree-sheet"),
                    verticalArrangement = Arrangement.spacedBy(NzSpacing.m),
                ) {
                    when (val open = sheet as TreeSheet) {
                        is TreeSheet.Actions -> ActionsBody(open.row, model, state)
                        is TreeSheet.Under -> UnderBody(open.row, model, state)
                        is TreeSheet.Weight -> WeightBody(open.row, model)
                        is TreeSheet.Rename -> RenameBody(open.row, model, state)
                        is TreeSheet.Remove -> RemoveBody(open.row, model, state)
                        TreeSheet.Create -> CreateBody(model, state)
                    }
                }
            }
        }
    }
}

@Composable
private fun SheetTitle(text: String) {
    Text(text, style = Sillon.type.titleSmall, color = Sillon.colors.tx)
}

@Composable
private fun ActionsBody(row: GenreTreeRow, model: GenresModel, state: GenresModel.State) {
    SheetTitle(row.name)
    Column {
        ActionLine(GenresCopy.TREE_MOVE, NzGlyph.Sort) { model.openTreeSheet(TreeSheet.Under(row)) }
        if (row.parent != null) {
            ActionLine(GenresCopy.TREE_WEIGHT, NzGlyph.Sliders) { model.openTreeSheet(TreeSheet.Weight(row)) }
            ActionLine(GenresCopy.TREE_CUT, NzGlyph.Close, enabled = !state.busy) { model.treeCut(row) }
        }
        ActionLine(GenresCopy.EDIT_TAG, NzGlyph.Edit) { model.openTreeSheet(TreeSheet.Rename(row)) }
        ActionLine(GenresCopy.DELETE_TAG, NzGlyph.Trash) { model.openTreeSheet(TreeSheet.Remove(row)) }
    }
}

@Composable
private fun ActionLine(text: String, glyph: NzGlyph, enabled: Boolean = true, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = NzMinTouchTarget)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.m),
    ) {
        Icon(glyph, size = 20.dp, tint = Sillon.colors.dim)
        Text(text, style = Sillon.type.body, color = Sillon.colors.tx)
    }
}

@Composable
private fun UnderBody(row: GenreTreeRow, model: GenresModel, state: GenresModel.State) {
    SheetTitle(GenresCopy.treeUnder(row.name))
    GenreSearchField(state.treeParentQuery, model::setTreeParentQuery, GenresCopy.TREE_FIND)
    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 360.dp)) {
        if (row.parent != null) {
            item(key = "root") {
                ParentLine(GenresCopy.TREE_TO_ROOT, enabled = !state.busy) { model.treeMove(row, null) }
            }
        }
        nzItems(state.treeParents, key = { "under-$it" }) { name ->
            ParentLine(name, enabled = !state.busy, onSecond = { model.treeSecondParent(row, name) }) {
                model.treeMove(row, name)
            }
        }
    }
}

@Composable
private fun ParentLine(
    name: String,
    enabled: Boolean,
    chosen: Boolean? = null,
    onSecond: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Row(
            modifier = Modifier
                .weight(1f)
                .heightIn(min = NzMinTouchTarget)
                .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
                .semantics { if (chosen != null) selected = chosen },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
        ) {
            Text(
                text = name,
                style = Sillon.type.body,
                color = if (chosen == true) Sillon.colors.acText else Sillon.colors.tx,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (chosen == true) Icon(NzGlyph.Check, size = 18.dp, tint = Sillon.colors.acText)
        }
        if (onSecond != null) {
            NzButton(GenresCopy.TREE_SECOND, onClick = onSecond, kind = NzButtonKind.Ghost, enabled = enabled)
        }
    }
}

/** 0.1 to 1 by 0.05, written when the finger lifts (the page's `on:change`). */
@Composable
private fun WeightBody(row: GenreTreeRow, model: GenresModel) {
    var position by remember(row.key) {
        mutableFloatStateOf(((row.weight.toFloat() / 100f - WEIGHT_MIN) / WEIGHT_SPAN).coerceIn(0f, 1f))
    }
    val percent = ((WEIGHT_MIN + position * WEIGHT_SPAN) * 100).roundToInt()
    SheetTitle(GenresCopy.treeLink(row.name, row.parent.orEmpty()))
    NzSlider(
        value = position,
        onValueChange = { position = it },
        label = GenresCopy.TREE_WEIGHT,
        positions = WEIGHT_POSITIONS,
        onValueChangeFinished = {
            model.treeWeight(row, ((WEIGHT_MIN + position * WEIGHT_SPAN) * 100).roundToInt() / 100.0)
        },
        stateText = "$percent %",
    )
    Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
        listOf(GenresCopy.TREE_RELATED, "$percent %", GenresCopy.TREE_PLAIN).forEach {
            Text(it, style = Sillon.type.labelSmall, color = Sillon.colors.dim)
        }
    }
}

private const val WEIGHT_MIN = 0.1f
private const val WEIGHT_SPAN = 0.9f
private const val WEIGHT_POSITIONS = 19

@Composable
private fun RenameBody(row: GenreTreeRow, model: GenresModel, state: GenresModel.State) {
    var name by remember(row.name) { mutableStateOf(row.name) }
    val ready = !state.busy && name.isNotBlank()
    SheetTitle(GenresCopy.RENAME_TITLE)
    NameField(name, { name = it }, onDone = { if (ready) model.treeRename(row, name) })
    Row(horizontalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
        NzButton(GenresCopy.CANCEL, onClick = model::closeTreeSheet, kind = NzButtonKind.Secondary)
        NzButton(
            GenresCopy.EDIT_TAG,
            onClick = { model.treeRename(row, name) },
            kind = NzButtonKind.Primary,
            enabled = ready,
        )
    }
}

@Composable
private fun RemoveBody(row: GenreTreeRow, model: GenresModel, state: GenresModel.State) {
    SheetTitle(GenresCopy.treeRemoveTitle(row.name))
    Text(
        GenresCopy.treeRemoveMessage(row.children.toInt()),
        style = Sillon.type.bodySmall,
        color = Sillon.colors.dim,
    )
    Row(horizontalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
        NzButton(GenresCopy.CANCEL, onClick = model::closeTreeSheet, kind = NzButtonKind.Secondary)
        NzButton(
            GenresCopy.DELETE_TAG,
            onClick = { model.treeRemove(row) },
            kind = NzButtonKind.Danger,
            glyph = NzGlyph.Trash,
            enabled = !state.busy,
        )
    }
}

@Composable
private fun CreateBody(model: GenresModel, state: GenresModel.State) {
    var name by remember { mutableStateOf("") }
    var parent by remember { mutableStateOf<String?>(null) }
    val ready = !state.busy && name.isNotBlank()
    SheetTitle(GenresCopy.TREE_NEW)
    NameField(name, { name = it }, onDone = { if (ready) model.treeCreate(name, parent) })
    GenreSearchField(state.treeParentQuery, model::setTreeParentQuery, GenresCopy.TREE_NEW_UNDER)
    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 220.dp)) {
        item(key = "root") {
            ParentLine(GenresCopy.TREE_NO_PARENT, enabled = true, chosen = parent == null) { parent = null }
        }
        nzItems(state.treeParents, key = { "new-$it" }) { genre ->
            ParentLine(genre, enabled = true, chosen = parent == genre) { parent = genre }
        }
    }
    NzButton(
        GenresCopy.TREE_CREATE,
        onClick = { model.treeCreate(name, parent) },
        kind = NzButtonKind.Primary,
        glyph = NzGlyph.Plus,
        enabled = ready,
    )
}

@Composable
private fun NameField(name: String, onName: (String) -> Unit, onDone: () -> Unit) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    OutlinedTextField(
        value = name,
        onValueChange = { onName(GenresCopy.tagName(it)) },
        singleLine = true,
        label = { Text(GenresCopy.TREE_NAME, style = Sillon.type.labelSmall) },
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { onDone() }),
        modifier = Modifier.fillMaxWidth().focusRequester(focus).testTag("genre-tree-name"),
    )
}

/** « Désactiver le modèle actif ? », « Envoyer un modèle peu fiable ? » (`confirmDialog`). */
@Composable
internal fun ModelAskSheet(model: GenresModel, state: GenresModel.State) {
    var shown by remember { mutableStateOf(state.ask) }
    state.ask?.let { shown = it }
    NzSheet(visible = state.ask != null, onDismiss = model::dismissAsk) {
        val poor = shown == GenresModel.Ask.SendPoorModel
        SheetTitle(if (poor) GenresCopy.MODEL_POOR_TITLE else GenresCopy.MODEL_DISABLE_TITLE)
        if (poor) {
            Text(GenresCopy.MODEL_POOR_MESSAGE, style = Sillon.type.bodySmall, color = Sillon.colors.dim)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
            NzButton(GenresCopy.CANCEL, onClick = model::dismissAsk, kind = NzButtonKind.Secondary)
            NzButton(
                if (poor) GenresCopy.MODEL_POOR_SEND else GenresCopy.MODEL_DISABLE,
                onClick = model::confirmAsk,
                kind = NzButtonKind.Primary,
            )
        }
    }
}
