package fr.neezer.mobile.feature.genres

import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.animation.fadeOut
import androidx.compose.animation.fadeIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import fr.neezer.mobile.designsystem.NzMinTouchTarget
import fr.neezer.mobile.designsystem.NzRadius
import fr.neezer.mobile.bridge.NzNavigator
import fr.neezer.mobile.designsystem.EmptyState
import fr.neezer.mobile.designsystem.Icon
import fr.neezer.mobile.designsystem.ListWindow
import fr.neezer.mobile.designsystem.LoadFailed
import fr.neezer.mobile.designsystem.NzButton
import fr.neezer.mobile.designsystem.NzButtonKind
import fr.neezer.mobile.designsystem.NzCard
import fr.neezer.mobile.designsystem.NzChip
import fr.neezer.mobile.designsystem.NzDur
import fr.neezer.mobile.designsystem.NzEase
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzMotion
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.NzSwap
import fr.neezer.mobile.designsystem.NzTopBar
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.designsystem.rememberListWindow
import kotlinx.coroutines.flow.collect
import uniffi.nz_ffi.GenreCandidate
import uniffi.nz_ffi.TrackRow
import uniffi.nz_ffi.GenreRankedTag
import uniffi.nz_ffi.GenreTagRow

/**
 * Le studio des genres (lot MB18) : quatre onglets, la même page que la SPA.
 *
 * L'écran ne décide rien : il peint [GenresModel.State] et lui passe les gestes.
 * La copie est celle de [GenresCopy] ; les icônes passent par [Icon] (aucun
 * emoji) ; les listes longues passent par le fenêtrage du design system.
 */
@Composable
fun GenresEntry(nav: NzNavigator, modifier: Modifier = Modifier) {
    val service = remember { AppGenres.service() }
    if (service == null) {
        EmptyState(
            title = GenresCopy.TITLE,
            body = GenresCopy.CORE_MISSING,
            modifier = modifier.fillMaxSize(),
            glyph = NzGlyph.Tag,
        )
        return
    }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val model = remember(service) { GenresModel(service, scope) }
    LaunchedEffect(service) {
        GenreYielding.install(service)
        model.open()
    }
    val actions = rememberGenreFileActions(model)
    GenresPage(nav = nav, model = model, modifier = modifier, actions = actions)
}

/**
 * Le studio lui-même, sans la coque : c'est aussi ce que les captures rendent
 * (une capture d'une maquette n'aurait pas attrapé une mise en page cassée).
 */
@Composable
fun GenresPage(
    nav: NzNavigator?,
    model: GenresModel,
    modifier: Modifier = Modifier,
    actions: GenreFileActions = GenreFileActions(),
) {
    val state = model.state
    Column(modifier = modifier.fillMaxSize().background(fr.neezer.mobile.designsystem.nzPageGround())) {
        NzTopBar(title = GenresCopy.TITLE, onBack = nav?.let { back -> { back.back() } })
        StudioTabs(selected = state.tab, labelled = state.labelled, onSelect = model::selectTab)
        Box(modifier = Modifier.fillMaxSize()) {
            // The tab's body, swapped in place: a fade and 4 dp, never a pop (M7),
            // and nothing at eco (X0's preset).
            NzSwap(targetState = state.tab, label = "genres-tab") { tab ->
                when (tab) {
                    GenresCopy.TAB_LIBRARY -> LibraryTab(model, state, actions)
                    GenresCopy.TAB_TREE -> TreeTab(model, state)
                    GenresCopy.TAB_MODEL -> ModelTab(model, state, actions)
                    else -> TagTab(model, state)
                }
            }
        }
    }
    // The sheets live above the page, whatever the tab.
    when (val sheet = state.sheet) {
        is GenresModel.Sheet.Tag -> GenreTagSheetPage(model = model, state = state, sheet = sheet)
        is GenresModel.Sheet.Bulk -> GenreBulkSheetPage(model = model, state = state, sheet = sheet)
        null -> Unit
    }
    ShareReplaceSheet(model, state, actions)
    ExtractorRemoveSheet(model, state)
}

// --- *Étiquetage* ---------------------------------------------------------------

@Composable
private fun TagTab(model: GenresModel, state: GenresModel.State) {
    val page = state.candidates
    val studio = state.studio
    when {
        // A failure with nothing to draw says why, and offers « Réessayer ».
        page.failure != null && page.data == null -> LoadFailed(
            cause = page.failure,
            onRetry = { model.loadCandidates() },
            modifier = Modifier.padding(NzSpacing.pageX),
        )
        studio.failure != null && studio.data == null -> LoadFailed(
            cause = studio.failure,
            onRetry = { model.retryStudio() },
            modifier = Modifier.padding(NzSpacing.pageX),
        )
        page.data != null && page.data.rows.isEmpty() -> EmptyState(
            title = GenresCopy.NO_CANDIDATES,
            glyph = NzGlyph.Check,
            // `Genres.svelte`'s « Recharger » (refresh glyph): off while it
            // reads, and a queue still empty says so (`reloadCandidates`).
            actionLabel = GenresCopy.RELOAD,
            onAction = { model.reloadCandidates() },
            actionGlyph = NzGlyph.Refresh,
            actionEnabled = !page.loading,
            modifier = Modifier.padding(NzSpacing.pageX),
        )
        else -> Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = NzSpacing.pageX, vertical = NzSpacing.s),
            verticalArrangement = Arrangement.spacedBy(NzSpacing.m),
        ) {
            SortRow(model, state)
            val candidate = state.current
            if (candidate != null) {
                CandidateCard(candidate, state)
                PicksCard(model, state)
                Row(horizontalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
                    NzButton(
                        text = GenresCopy.BACK,
                        onClick = { model.back() },
                        kind = NzButtonKind.Secondary,
                        glyph = NzGlyph.ChevronLeft,
                        enabled = state.cursor > 0 && !state.busy,
                    )
                    NzButton(
                        text = GenresCopy.SKIP,
                        onClick = { model.skip() },
                        kind = NzButtonKind.Ghost,
                        glyph = NzGlyph.ChevronRight,
                        enabled = !state.busy,
                    )
                    if (state.last != null) {
                        NzButton(
                            text = GenresCopy.UNDO,
                            onClick = { model.undo() },
                            kind = NzButtonKind.Secondary,
                            glyph = NzGlyph.Refresh,
                            enabled = !state.busy,
                        )
                    }
                }
                if (page.stale) StaleNote()
                Text(
                    text = GenresCopy.labelledTracks(state.labelled) + " · " +
                        GenresCopy.countLabel(page.data?.rows?.size ?: 0, "candidat", "candidats"),
                    style = Sillon.type.labelSmall,
                    color = Sillon.colors.dim,
                )
            }
        }
    }
}

/**
 * `.sortbar`: two small outlined pills (12.5 px, 0.72 opacity), the chosen one in
 * the accent — an order switch, quieter than the tabs above it.
 */
@Composable
private fun SortRow(model: GenresModel, state: GenresModel.State) {
    Row(
        modifier = Modifier.selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SortPill(GenresCopy.SORT_PLAYS, state.sort == GenresModel.SORT_PLAYS) { model.setSort(GenresModel.SORT_PLAYS) }
        SortPill(GenresCopy.SORT_ACTIVE, state.sort == GenresModel.SORT_ACTIVE) { model.setSort(GenresModel.SORT_ACTIVE) }
    }
}

@Composable
private fun SortPill(text: String, on: Boolean, onClick: () -> Unit) {
    val colors = Sillon.colors
    val pill = RoundedCornerShape(NzRadius.pill)
    // The 48 dp target around a pill drawn at the SPA's 28 dp.
    Box(
        modifier = Modifier
            .heightIn(min = NzMinTouchTarget)
            .selectable(selected = on, role = Role.Tab, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = Sillon.type.bodySmall.copy(fontSize = 12.5.sp, lineHeight = 16.sp),
            color = if (on) colors.acText else colors.tx.copy(alpha = 0.72f),
            maxLines = 1,
            modifier = Modifier
                .border(1.dp, if (on) colors.acText else colors.ln, pill)
                .padding(horizontal = 12.dp, vertical = 6.dp),
        )
    }
}

/**
 * `.tabs`: underlined words on a hairline, not chips — the colour and the 2 dp
 * accent bar ARE the indicator. The order is the SPA's (Bibliothèque, Arbre,
 * Étiquetage, Modèle) and « Étiquetage » carries its count in a pill.
 */
@Composable
private fun StudioTabs(selected: String, labelled: Int, onSelect: (String) -> Unit) {
    val colors = Sillon.colors
    Box(
        Modifier
            .fillMaxWidth()
            .padding(top = 12.dp, bottom = 14.dp),
    ) {
        Box(
            Modifier
                .align(Alignment.BottomStart)
                .padding(horizontal = NzSpacing.pageX)
                .fillMaxWidth()
                .height(1.dp)
                .background(colors.ln),
        )
        Row(
            modifier = Modifier
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = NzSpacing.pageX)
                .selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            GenresCopy.TABS.forEach { tab ->
                val on = tab == selected
                val bar = colors.ac
                Row(
                    modifier = Modifier
                        .heightIn(min = NzMinTouchTarget)
                        .selectable(selected = on, role = Role.Tab) { onSelect(tab) }
                        .drawBehind {
                            if (on) {
                                val h = 2.dp.toPx()
                                drawRect(bar, topLeft = Offset(0f, size.height - h), size = Size(size.width, h))
                            }
                        }
                        .padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    Text(
                        text = tab,
                        style = Sillon.type.body.copy(fontSize = 14.7.sp, fontWeight = FontWeight.W600),
                        color = if (on) colors.tx else colors.dim,
                        maxLines = 1,
                    )
                    if (tab == GenresCopy.TAB_TAG && labelled > 0) {
                        Text(
                            text = labelled.toString(),
                            style = Sillon.type.labelSmall.copy(fontSize = 11.8.sp, fontWeight = FontWeight.W700),
                            color = colors.tx,
                            modifier = Modifier
                                .background(colors.s2, RoundedCornerShape(NzRadius.pill))
                                .padding(horizontal = 7.dp, vertical = 1.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CandidateCard(candidate: GenreCandidate, state: GenresModel.State) {
    NzCard(modifier = Modifier.fillMaxWidth().testTag("genre-candidate")) {
        Column(
            modifier = Modifier.padding(NzSpacing.l),
            verticalArrangement = Arrangement.spacedBy(NzSpacing.xs),
        ) {
            Text(
                text = candidate.title,
                style = Sillon.type.titleSmall,
                color = Sillon.colors.tx,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = listOf(candidate.artist, candidate.album)
                    .filter { it.isNotBlank() }
                    .joinToString(" · "),
                style = Sillon.type.bodySmall,
                color = Sillon.colors.dim,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val facts = buildList {
                add(clock(candidate.durationS.toInt()))
                if (candidate.playCount > 0u) {
                    add(GenresCopy.countLabel(candidate.playCount.toInt(), "écoute", "écoutes"))
                }
                candidate.bpm?.let { add("${it.toInt()} BPM") }
                candidate.predicted?.let { add("le modèle dit $it") }
            }
            Text(
                text = facts.joinToString(" · "),
                style = Sillon.type.labelSmall,
                color = Sillon.colors.dim,
            )
            if (state.query.isNotEmpty()) {
                Text(
                    text = "« ${state.query} »",
                    style = Sillon.type.label,
                    color = Sillon.colors.acText,
                )
            }
        }
    }
}

@Composable
private fun PicksCard(model: GenresModel, state: GenresModel.State) {
    NzCard(modifier = Modifier.fillMaxWidth().testTag("genre-picks")) {
        Column(
            modifier = Modifier.padding(NzSpacing.m),
            verticalArrangement = Arrangement.spacedBy(NzSpacing.s),
        ) {
            val rows = if (state.query.isEmpty()) state.picks else state.ranked.take(24)
            rows.forEach { tag ->
                PickRow(tag = tag, enabled = !state.busy) { model.label(tag) }
            }
            GenreSearchField(
                query = state.query,
                onQuery = { model.setQuery(it) },
                hint = GenresCopy.SEARCH_HINT,
            )
        }
    }
}

@Composable
internal fun PickRow(tag: GenreRankedTag, enabled: Boolean, onClick: () -> Unit) {
    val colors = Sillon.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .sizeIn(minHeight = 48.dp)
            .clip(RoundedCornerShape(12.dp))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = NzSpacing.s, vertical = NzSpacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        // The genre's own colour, when it has one: a 6 dp dot, never a filled row.
        val dot = tag.color?.let { parseColor(it) } ?: colors.ln
        Box(Modifier.sizeIn(minWidth = 6.dp, minHeight = 6.dp).clip(RoundedCornerShape(3.dp)).background(dot))
        Column(modifier = Modifier.weight(1f)) {
            Text(tag.name, style = Sillon.type.body, color = colors.tx, maxLines = 1)
            val detail = buildList {
                if (tag.count > 0u) add(GenresCopy.countLabel(tag.count.toInt(), "titre", "titres"))
            }
            if (detail.isNotEmpty()) {
                Text(
                    text = detail.joinToString(" · "),
                    style = Sillon.type.labelSmall,
                    color = colors.dim,
                    maxLines = 1,
                )
            }
        }
        if (tag.score != null) {
            Text(text = percent(tag.score!!), style = Sillon.type.label, color = colors.acText)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GenreSearchField(query: String, onQuery: (String) -> Unit, hint: String) {
    val focus = LocalFocusManager.current
    OutlinedTextField(
        value = query,
        onValueChange = onQuery,
        singleLine = true,
        label = { Text(hint, style = Sillon.type.labelSmall) },
        // `type="search"` on the web: a « × » empties the field once it holds
        // something. It fades in and out (no pop), in a slot that is always
        // there, so the field's width never moves under the text.
        trailingIcon = {
            AnimatedVisibility(
                visible = query.isNotEmpty(),
                enter = fadeIn(Sillon.motion.fast()),
                exit = fadeOut(Sillon.motion.tween(NzDur.Fast, NzEase.Exit)),
            ) {
                fr.neezer.mobile.designsystem.NzIconButton(
                    glyph = NzGlyph.Close,
                    contentDescription = GenresCopy.CLEAR_SEARCH,
                    onClick = { onQuery("") },
                    size = 16.dp,
                )
            }
        },
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        // « Rechercher » on the keyboard: the list is already filtered as one
        // types, so the key only puts the keyboard away to show it.
        keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("genre-search"),
    )
}

@Composable
private fun StaleNote() {
    Text(
        text = GenresCopy.OFFLINE_COPY,
        style = Sillon.type.labelSmall,
        color = Sillon.colors.dim,
    )
}

// --- *Bibliothèque* --------------------------------------------------------------

@Composable
private fun LibraryTab(model: GenresModel, state: GenresModel.State, actions: GenreFileActions) {
    val studio = state.studio
    if (studio.failure != null && studio.data == null) {
        LoadFailed(
            cause = studio.failure,
            onRetry = { model.retryStudio() },
            modifier = Modifier.padding(NzSpacing.pageX),
        )
        return
    }
    var newName by remember { mutableStateOf("") }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = NzSpacing.pageX, vertical = NzSpacing.s),
        verticalArrangement = Arrangement.spacedBy(NzSpacing.m),
    ) {
        Text(GenresCopy.LIBRARY_TITLE, style = Sillon.type.titleSmall, color = Sillon.colors.tx)
        Row(
            horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // `GenreTree.svelte`'s create form: 48 characters, and Entrée submits
            // it like « Ajouter » (a `<form on:submit>`).
            OutlinedTextField(
                value = newName,
                onValueChange = { newName = GenresCopy.tagName(it) },
                singleLine = true,
                label = { Text("Nom du genre", style = Sillon.type.labelSmall) },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(
                    onDone = {
                        if (!state.busy && newName.isNotBlank()) {
                            model.createTag(newName)
                            newName = ""
                        }
                    },
                ),
                modifier = Modifier.weight(1f).testTag("genre-new-tag"),
            )
            NzButton(
                text = "Ajouter",
                onClick = {
                    model.createTag(newName)
                    newName = ""
                },
                kind = NzButtonKind.Secondary,
                glyph = NzGlyph.Plus,
                enabled = !state.busy && newName.isNotBlank(),
            )
        }
        NzButton(
            text = GenresCopy.DEFAULTS,
            onClick = { model.restoreDefaults() },
            kind = NzButtonKind.Ghost,
            glyph = NzGlyph.Refresh,
            enabled = !state.busy,
        )
        NzCard(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(NzSpacing.m), verticalArrangement = Arrangement.spacedBy(NzSpacing.xs)) {
                Text(GenresCopy.EMBED, style = Sillon.type.label, color = Sillon.colors.tx)
                val embed = state.embed ?: state.model.data?.embed
                if (embed != null) {
                    val label = buildString {
                        append(if (embed.running) GenresCopy.EMBED_RUNNING else GenresCopy.EMBED_DONE)
                        append(" · ")
                        append(
                            GenresCopy.measured(embed.done.toInt(), embed.total.toInt(), embed.failed.toInt()),
                        )
                    }
                    Text(label, style = Sillon.type.labelSmall, color = Sillon.colors.dim)
                    if (embed.causes.isNotEmpty()) {
                        Text(
                            text = GenresCopy.EMBED_FAILURES + " : " + embed.causes
                                .joinToString(" · ") { "${it.reason} (${it.count})" },
                            style = Sillon.type.labelSmall,
                            color = Sillon.colors.dim,
                        )
                    }
                }
                NzButton(
                    text = GenresCopy.EMBED,
                    onClick = { model.startEmbed(false) },
                    kind = NzButtonKind.Primary,
                    glyph = NzGlyph.Activity,
                    enabled = !state.busy && (state.embed ?: state.model.data?.embed)?.running != true,
                )
                NzButton(
                    text = GenresCopy.EMBED_FORCE,
                    onClick = { model.startEmbed(true) },
                    kind = NzButtonKind.Ghost,
                    enabled = !state.busy && (state.embed ?: state.model.data?.embed)?.running != true,
                )
            }
        }
        ExtractorCard(model, state, actions)
        ExplorerCard(model, state)
        Text(
            text = GenresCopy.countLabel(state.tags.size, "genre", "genres") + " · " +
                GenresCopy.labelledTracks(state.labelled),
            style = Sillon.type.labelSmall,
            color = Sillon.colors.dim,
        )
        state.tags.forEach { tag ->
            TagRow(tag = tag, enabled = !state.busy, model = model)
        }
    }
}

@Composable
private fun TagRow(tag: GenreTagRow, enabled: Boolean, model: GenresModel) {
    var renaming by remember { mutableStateOf(false) }
    var name by remember(tag.name) { mutableStateOf(tag.name) }
    val colors = Sillon.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(colors.s1)
            .padding(NzSpacing.m),
        verticalArrangement = Arrangement.spacedBy(NzSpacing.xs),
    ) {
        if (renaming) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // The web renames through `promptDialog` (« Renommer » /
                // « Annuler »): the field takes the focus, Entrée renames, and
                // « Annuler » puts the name back without a request.
                val focus = remember { FocusRequester() }
                LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
                val save = {
                    if (enabled && name.isNotBlank()) {
                        if (GenresCopy.renamed(tag.name, name)) model.editTag(tag.id, name = name.trim())
                        renaming = false
                    }
                }
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = GenresCopy.tagName(it) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { save() }),
                    modifier = Modifier.weight(1f).focusRequester(focus),
                )
                NzButton(
                    text = "Enregistrer",
                    onClick = save,
                    kind = NzButtonKind.Primary,
                    enabled = enabled && name.isNotBlank(),
                )
                NzButton(
                    text = "Annuler",
                    onClick = {
                        name = tag.name
                        renaming = false
                    },
                    kind = NzButtonKind.Ghost,
                )
            }
        } else {
            // The name on its own line: two labelled buttons squeezed it to
            // "Hardcor" (measured on the 360 dp render), and a truncated genre
            // name is the one thing this tab is about.
            Text(tag.name, style = Sillon.type.body, color = colors.tx, maxLines = 1)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = GenresCopy.countLabel(tag.count.toInt(), "titre", "titres") +
                        (tag.family?.let { " · famille $it" } ?: ""),
                    style = Sillon.type.labelSmall,
                    color = colors.dim,
                    modifier = Modifier.weight(1f),
                )
                fr.neezer.mobile.designsystem.NzIconButton(
                    glyph = NzGlyph.Edit,
                    contentDescription = GenresCopy.EDIT_TAG + " " + tag.name,
                    onClick = { renaming = true },
                    enabled = enabled,
                )
                fr.neezer.mobile.designsystem.NzIconButton(
                    glyph = NzGlyph.Trash,
                    contentDescription = GenresCopy.DELETE_TAG + " " + tag.name,
                    onClick = { model.deleteTag(tag.id) },
                    enabled = enabled,
                )
            }
        }
    }
}

// --- *Arbre* --------------------------------------------------------------------

@Composable
private fun TreeTab(model: GenresModel, state: GenresModel.State) {
    val tree = state.tree
    if (tree.failure != null && tree.data == null) {
        LoadFailed(
            cause = tree.failure,
            onRetry = { model.loadTree() },
            modifier = Modifier.padding(NzSpacing.pageX),
        )
        return
    }
    // « Arbre d'origine » drops every move the person made: the first tap arms it, a
    // second within four seconds confirms (the app's own two-tap rule).
    var resetArmed by remember { mutableStateOf(false) }
    LaunchedEffect(resetArmed) {
        if (resetArmed) {
            kotlinx.coroutines.delay(4_000)
            resetArmed = false
        }
    }
    Column(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.padding(horizontal = NzSpacing.pageX, vertical = NzSpacing.s),
            verticalArrangement = Arrangement.spacedBy(NzSpacing.s),
        ) {
            Text(GenresCopy.TREE_TITLE, style = Sillon.type.titleSmall, color = Sillon.colors.tx)
            GenreSearchField(
                query = state.treeQuery,
                onQuery = { model.setTreeQuery(it) },
                hint = GenresCopy.TREE_SEARCH,
            )
            // « Tout ouvrir » / « Tout fermer » (`GenreTree.svelte`): zero requests. A
            // search shows the tree open, so they step aside while one is typed — a
            // fade in a slot that stays, never a row that comes and goes.
            val folding = state.treeQuery.isEmpty() && tree.data != null
            val foldAlpha by animateFloatAsState(
                targetValue = if (folding) 1f else 0f,
                animationSpec = Sillon.motion.fast(),
                label = "tree-fold",
            )
            Row(
                modifier = Modifier.alpha(foldAlpha),
                horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
            ) {
                NzButton(
                    text = GenresCopy.TREE_EXPAND_ALL,
                    onClick = { model.expandAllRows() },
                    kind = NzButtonKind.Ghost,
                    glyph = NzGlyph.ChevronDown,
                    enabled = folding,
                )
                NzButton(
                    text = GenresCopy.TREE_COLLAPSE_ALL,
                    onClick = { model.collapseAllRows() },
                    kind = NzButtonKind.Ghost,
                    glyph = NzGlyph.ChevronUp,
                    enabled = folding,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
                NzButton(
                    text = GenresCopy.TREE_UNDO,
                    onClick = { model.treeUndo() },
                    kind = NzButtonKind.Secondary,
                    glyph = NzGlyph.Refresh,
                    enabled = tree.data?.canUndo == true && !state.busy,
                )
                NzButton(
                    text = if (resetArmed) GenresCopy.TREE_RESET_CONFIRM else GenresCopy.TREE_RESET,
                    onClick = {
                        if (resetArmed) {
                            resetArmed = false
                            model.treeReset()
                        } else {
                            resetArmed = true
                        }
                    },
                    kind = if (resetArmed) NzButtonKind.Danger else NzButtonKind.Ghost,
                    enabled = tree.data?.defaultTree == false && !state.busy,
                )
            }
            tree.data?.let { data ->
                Text(
                    text = "${data.nodes} ${GenresCopy.TREE_NODES} · ${data.edges} ${GenresCopy.TREE_EDGES}" +
                        if (data.defaultTree) " · " + GenresCopy.TREE_DEFAULT else "",
                    style = Sillon.type.labelSmall,
                    color = Sillon.colors.dim,
                )
            }
        }
        TreeList(model = model, state = state)
    }
}

/**
 * Les lignes de l'arbre, fenêtrées par le design system (`rememberListWindow` sur
 * le `ListHandle` du noyau, une source locale quand un test en fournit une).
 *
 * L'acceptation est mesurée ICI : un arbre de 1 000 nœuds se fait fenêtrer, donc
 * seules les lignes visibles existent.
 */
@Composable
internal fun TreeList(model: GenresModel, state: GenresModel.State) {
    val rows = state.treeRows
    if (rows == null || rows.len() == 0) {
        EmptyState(
            title = GenresCopy.TREE_TITLE,
            glyph = NzGlyph.Sort,
            modifier = Modifier.padding(NzSpacing.pageX),
        )
        return
    }
    val window = rememberTreeWindow(rows)
    val listState = rememberLazyListState()
    LaunchedEffect(window, listState) {
        snapshotFlow { listState.firstVisibleItemIndex to listState.isScrollInProgress }
            .collect { (first, scrolling) -> window.onVisible(first, first + VISIBLE_ROWS, scrolling) }
    }
    LazyColumn(state = listState, modifier = Modifier.fillMaxSize().testTag("genre-tree")) {
        items(count = window.len, key = { index -> "tree-row-$index" }) { index ->
            val row = window.rowAt(index)
            if (row == null) {
                TreeRowPlaceholder()
            } else {
                TreeRow(row = row, model = model, enabled = !state.busy)
            }
        }
    }
}

private const val VISIBLE_ROWS = 14

@Composable
private fun rememberTreeWindow(rows: TreeRows): ListWindow {
    val handle = rows.handle
    return if (handle != null) {
        rememberListWindow(handle)
    } else {
        val source = remember(rows) {
            object : fr.neezer.mobile.designsystem.NzRowSource {
                override fun len(): Int = rows.len()

                override fun window(start: Int, count: Int): List<TrackRow> = rows.window(start, count)
            }
        }
        remember(source) { ListWindow(source, 64) }
    }
}

@Composable
private fun TreeRowPlaceholder() {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(44.dp)
            .padding(horizontal = NzSpacing.pageX, vertical = NzSpacing.xs)
            .clip(RoundedCornerShape(8.dp))
            .background(Sillon.colors.s1),
    )
}

/**
 * The tree chevron's rotation: a DISPLACEMENT, `displace(NzDur.Base)` — 200 ms at
 * Full, and 0 at reduced motion and eco (M14: a turn is a displacement). Public
 * to the module's test so the spec the row passes is the spec the test reads;
 * the ANGLE is a `graphicsLayer` and belongs to the screenshot.
 */
internal fun chevronSpec(motion: NzMotion): FiniteAnimationSpec<Float> =
    motion.displace(NzDur.Base, NzEase.Standard)

@Composable
private fun TreeRow(row: TrackRow, model: GenresModel, enabled: Boolean) {
    val colors = Sillon.colors
    val branch = row.source == "branch" || row.source == "root"
    var menu by remember { mutableStateOf(false) }
    Column {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .sizeIn(minHeight = 48.dp)
                .background(fr.neezer.mobile.designsystem.nzPageGround())
                .clickable(enabled = branch, role = Role.Button) { model.toggleRow(row.key) }
                .padding(
                    start = NzSpacing.pageX + (row.position.toInt() * 14).dp,
                    end = NzSpacing.pageX,
                    top = NzSpacing.xs,
                    bottom = NzSpacing.xs,
                ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
        ) {
            if (branch) {
                // One glyph that TURNS, never two that swap: `ChevronRight` at 0°
                // closed, 90° open — the SPA's 200 ms standard (T6e). The angle is
                // a `graphicsLayer`, so a screenshot holds it, not a bound.
                val turn by animateFloatAsState(
                    targetValue = if (row.downloaded) 90f else 0f,
                    animationSpec = chevronSpec(Sillon.motion),
                    label = "genre-chevron",
                )
                Icon(
                    glyph = NzGlyph.ChevronRight,
                    size = 14.dp,
                    tint = colors.dim,
                    contentDescription = null,
                    modifier = Modifier.rotate(turn),
                )
            } else {
                Box(Modifier.sizeIn(minWidth = 14.dp, minHeight = 14.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(row.title, style = Sillon.type.body, color = colors.tx, maxLines = 1)
                val detail = buildList {
                    if (row.artists.isNotEmpty()) add("sous ${row.artists}")
                    if (row.durationS > 0u) {
                        add(GenresCopy.countLabel(row.durationS.toInt(), "sous-genre", "sous-genres"))
                    }
                }
                if (detail.isNotEmpty()) {
                    Text(
                        text = detail.joinToString(" · "),
                        style = Sillon.type.labelSmall,
                        color = colors.dim,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            fr.neezer.mobile.designsystem.NzIconButton(
                glyph = NzGlyph.More,
                contentDescription = "Actions sur " + row.title,
                onClick = { menu = !menu },
                enabled = enabled,
            )
        }
        if (menu) {
            Row(
                modifier = Modifier.padding(start = NzSpacing.pageX, bottom = NzSpacing.xs),
                horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs),
            ) {
                if (row.artists.isNotEmpty()) {
                    NzButton(
                        text = GenresCopy.TREE_CUT,
                        onClick = {
                            model.treeCut(row.id, row.artists)
                            menu = false
                        },
                        kind = NzButtonKind.Ghost,
                        enabled = enabled,
                    )
                }
                NzButton(
                    text = GenresCopy.TREE_CREATE,
                    onClick = {
                        model.createTag(row.id)
                        menu = false
                    },
                    kind = NzButtonKind.Ghost,
                    enabled = enabled,
                )
            }
        }
    }
}

// --- *Modèle* -------------------------------------------------------------------

@Composable
private fun ModelTab(model: GenresModel, state: GenresModel.State, actions: GenreFileActions) {
    val modelTab = state.model
    if (modelTab.failure != null && modelTab.data == null) {
        LoadFailed(
            cause = modelTab.failure,
            onRetry = { model.loadModel() },
            modifier = Modifier.padding(NzSpacing.pageX),
        )
        return
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = NzSpacing.pageX, vertical = NzSpacing.s),
        verticalArrangement = Arrangement.spacedBy(NzSpacing.m),
    ) {
        ModelStateCard(model, state)
        ReadinessCard(state)
        TrainingCard(model, state)
        state.training.head?.let { head ->
            HealthCard(head.healthLevel, head.healthRemarks)
            PerClassCard(head.perClass.map { Triple(it.label, it.recall, it.examples.toInt()) })
            if (head.confusions.isNotEmpty()) {
                ConfusionsCard(head.confusions.map { Triple(it.from, it.to, it.count.toInt()) })
            }
            if (head.cleanup.isNotEmpty()) {
                CleanupCard(head.cleanup)
            }
        }
        MeasureCard(model, state)
        ShareCard(model, state, actions)
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(text, style = Sillon.type.titleSmall, color = Sillon.colors.tx)
}

@Composable
private fun ModelStateCard(model: GenresModel, state: GenresModel.State) {
    val active = state.studio.data?.model
    NzCard(modifier = Modifier.fillMaxWidth().testTag("genre-model-state")) {
        Column(Modifier.padding(NzSpacing.m), verticalArrangement = Arrangement.spacedBy(NzSpacing.xs)) {
            SectionTitle(GenresCopy.MODEL_TITLE)
            if (active == null) {
                Text(GenresCopy.MODEL_NONE, style = Sillon.type.bodySmall, color = Sillon.colors.dim)
            } else {
                Text(
                    text = GenresCopy.classes(active.labels.size) + " · " + active.kind +
                        " · " + (active.balanced?.let { GenresCopy.balanced((it * 100).toInt()) } ?: ""),
                    style = Sillon.type.bodySmall,
                    color = Sillon.colors.tx,
                )
                Text(
                    text = if (active.usable) GenresCopy.MODEL_READY else GenresCopy.MODEL_UNUSABLE,
                    style = Sillon.type.labelSmall,
                    color = Sillon.colors.dim,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
                    NzButton(
                        text = GenresCopy.MODEL_DISABLE,
                        onClick = { model.disableHead() },
                        kind = NzButtonKind.Ghost,
                        enabled = !state.busy,
                    )
                    NzButton(
                        text = GenresCopy.MODEL_RELABEL,
                        onClick = { model.relabelNow() },
                        kind = NzButtonKind.Secondary,
                        glyph = NzGlyph.Refresh,
                        enabled = !state.busy && !state.relabelRunning,
                    )
                }
            }
            val relabel = state.model.data?.relabel
            if (relabel != null) {
                Text(
                    text = if (relabel.running) {
                        GenresCopy.MODEL_RELABEL_RUNNING + " · " +
                            GenresCopy.relabelRunning(relabel.scanned.toInt(), relabel.total.toInt())
                    } else {
                        GenresCopy.MODEL_RELABEL_DONE + " · " +
                            GenresCopy.relabelDone(relabel.scanned.toInt(), relabel.changed.toInt())
                    },
                    style = Sillon.type.labelSmall,
                    color = Sillon.colors.dim,
                )
            }
        }
    }
}

@Composable
private fun ReadinessCard(state: GenresModel.State) {
    NzCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(NzSpacing.m), verticalArrangement = Arrangement.spacedBy(NzSpacing.xs)) {
            SectionTitle(GenresCopy.READY_TITLE)
            val ready = state.readiness.take(12)
            ready.forEach { (name, count) ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = name,
                        style = Sillon.type.labelSmall,
                        color = Sillon.colors.tx,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                    )
                    // A bar, not a number: the five-title floor is visible.
                    Box(
                        modifier = Modifier
                            .height(6.dp)
                            .sizeIn(minWidth = (count * 6).coerceAtMost(120).dp)
                            .clip(RoundedCornerShape(3.dp))
                            .background(
                                if (count >= GenresModel.MIN_EXAMPLES) Sillon.colors.ac else Sillon.colors.s2,
                            ),
                    )
                    Text(
                        text = " $count",
                        style = Sillon.type.labelSmall,
                        color = Sillon.colors.dim,
                    )
                }
            }
        }
    }
}

@Composable
private fun TrainingCard(model: GenresModel, state: GenresModel.State) {
    NzCard(modifier = Modifier.fillMaxWidth().testTag("genre-training")) {
        Column(Modifier.padding(NzSpacing.m), verticalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
            SectionTitle(GenresCopy.TRAIN_MODES)
            listOf(
                listOf("auto" to GenresCopy.MODE_AUTO, "linear" to GenresCopy.MODE_LINEAR),
                listOf("deep" to GenresCopy.MODE_DEEP, "deep2" to GenresCopy.MODE_DEEP2),
            ).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs)) {
                    row.forEach { (key, label) ->
                        NzChip(
                            text = label,
                            onClick = { model.setMode(key) },
                            selected = state.mode == key,
                            enabled = !state.training.running,
                        )
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                NzSwitchCompat(
                    checked = state.selfTrain,
                    onChange = { model.setSelfTrain(it) },
                    label = GenresCopy.SELF_TRAIN,
                )
            }
            val training = state.training
            if (training.running) {
                Text(
                    text = training.stage + " · " + percent(training.fraction),
                    style = Sillon.type.label,
                    color = Sillon.colors.tx,
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(Sillon.colors.s2),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(training.fraction.coerceIn(0.0, 1.0).toFloat())
                            .height(4.dp)
                            .background(Sillon.colors.ac),
                    )
                }
                NzButton(
                    text = GenresCopy.TRAIN_STOP,
                    onClick = { model.stopTraining() },
                    kind = NzButtonKind.Ghost,
                )
            } else {
                NzButton(
                    text = if (training.head != null) GenresCopy.TRAIN_AGAIN else GenresCopy.TRAIN,
                    onClick = { model.train() },
                    kind = NzButtonKind.Primary,
                    glyph = NzGlyph.Activity,
                    enabled = state.trainable && !state.busy,
                )
                if (!state.trainable) {
                    Text(GenresCopy.TRAIN_NEED, style = Sillon.type.labelSmall, color = Sillon.colors.dim)
                }
                training.cause?.let {
                    Text(it, style = Sillon.type.bodySmall, color = Sillon.colors.dim)
                }
                val head = training.head
                if (head != null) {
                    Text(
                        text = GenresCopy.balanced((head.balanced * 100).toInt()) +
                            " · " + GenresCopy.examples(head.examples.toInt()) +
                            " · " + GenresCopy.classes(head.classes.toInt()),
                        style = Sillon.type.bodySmall,
                        color = Sillon.colors.tx,
                    )
                    NzButton(
                        text = GenresCopy.MODEL_SEND,
                        onClick = { model.sendHead() },
                        kind = NzButtonKind.Primary,
                        glyph = NzGlyph.Upload,
                        enabled = !state.busy,
                    )
                }
            }
        }
    }
}

@Composable
private fun NzSwitchCompat(checked: Boolean, onChange: (Boolean) -> Unit, label: String) {
    fr.neezer.mobile.designsystem.NzSwitch(
        checked = checked,
        onCheckedChange = onChange,
        label = label,
    )
}

@Composable
private fun HealthCard(level: String, remarks: List<String>) {
    val colors = Sillon.colors
    NzCard(modifier = Modifier.fillMaxWidth().testTag("genre-health")) {
        Column(Modifier.padding(NzSpacing.m), verticalArrangement = Arrangement.spacedBy(NzSpacing.xs)) {
            SectionTitle(GenresCopy.HEALTH)
            Text(
                text = when (level) {
                    "good" -> "Fiable"
                    "watch" -> "Utilisable, à surveiller"
                    else -> "Peu fiable : ne pas servir"
                },
                style = Sillon.type.label,
                color = if (level == "good") colors.acText else colors.tx,
            )
            remarks.forEach { remark ->
                Text(remark, style = Sillon.type.bodySmall, color = colors.dim)
            }
        }
    }
}

@Composable
private fun PerClassCard(rows: List<Triple<String, Double, Int>>) {
    NzCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(NzSpacing.m), verticalArrangement = Arrangement.spacedBy(NzSpacing.xs)) {
            SectionTitle(GenresCopy.PER_CLASS)
            rows.forEach { (label, recall, examples) ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(label, style = Sillon.type.labelSmall, color = Sillon.colors.tx, modifier = Modifier.weight(1f))
                    Text(
                        text = "${percent(recall)} · ${GenresCopy.examples(examples)}",
                        style = Sillon.type.labelSmall,
                        color = Sillon.colors.dim,
                    )
                }
            }
        }
    }
}

@Composable
private fun ConfusionsCard(rows: List<Triple<String, String, Int>>) {
    NzCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(NzSpacing.m), verticalArrangement = Arrangement.spacedBy(NzSpacing.xs)) {
            SectionTitle(GenresCopy.CONFUSIONS)
            rows.forEach { (from, to, count) ->
                Text(
                    text = "$from → $to · $count",
                    style = Sillon.type.labelSmall,
                    color = Sillon.colors.dim,
                )
            }
        }
    }
}

@Composable
private fun CleanupCard(sentences: List<String>) {
    NzCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(NzSpacing.m), verticalArrangement = Arrangement.spacedBy(NzSpacing.xs)) {
            SectionTitle(GenresCopy.CLEANUP)
            sentences.forEach { sentence ->
                Text(sentence, style = Sillon.type.labelSmall, color = Sillon.colors.dim)
            }
        }
    }
}

@Composable
private fun MeasureCard(model: GenresModel, state: GenresModel.State) {
    NzCard(modifier = Modifier.fillMaxWidth().testTag("genre-measure")) {
        Column(Modifier.padding(NzSpacing.m), verticalArrangement = Arrangement.spacedBy(NzSpacing.xs)) {
            SectionTitle(GenresCopy.MEASURE)
            val construction = state.model.data?.construction
            if (construction != null) {
                Text(
                    text = "${GenresCopy.CONSTRUCTION} : " +
                        "${construction.measured}/${construction.labelled} · " +
                        "${construction.missing} " + GenresCopy.BULK_NO_VECTOR,
                    style = Sillon.type.labelSmall,
                    color = Sillon.colors.dim,
                )
            }
            val measure = state.measure
            if (measure != null) {
                Text(
                    text = GenresCopy.measured(measure.done.toInt(), measure.total.toInt(), measure.failed.toInt()) +
                        if (measure.current.isNotEmpty()) " · " + measure.current else "",
                    style = Sillon.type.labelSmall,
                    color = Sillon.colors.dim,
                )
                if (measure.causes.isNotEmpty()) {
                    Text(
                        text = measure.causes.joinToString(" · ") { "${it.reason} (${it.count})" },
                        style = Sillon.type.labelSmall,
                        color = Sillon.colors.dim,
                    )
                }
                measure.stopped?.let {
                    Text(it, style = Sillon.type.labelSmall, color = Sillon.colors.dim)
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
                NzButton(
                    text = GenresCopy.MEASURE,
                    onClick = { model.startMeasure() },
                    kind = NzButtonKind.Secondary,
                    glyph = NzGlyph.Activity,
                    enabled = state.measure?.running != true,
                )
                if (state.measure?.running == true) {
                    NzButton(
                        text = GenresCopy.MEASURE_STOP,
                        onClick = { model.stopMeasure() },
                        kind = NzButtonKind.Ghost,
                    )
                }
            }
        }
    }
}

// --- the tag sheet of one track --------------------------------------------------

/**
 * `GenreTagSheet.svelte`: the cover, « Donner un genre » and the title in
 * quotes, then the vocabulary in THIS track's order (the core's `rankTags`), a
 * search, and « Retirer le genre » when one is worn. Shared by the studio and
 * by the track menu's « Étiqueter le genre… » ([GenreTagHost]).
 */
@Composable
internal fun GenreTagSheetPage(
    model: GenresModel,
    state: GenresModel.State,
    sheet: GenresModel.Sheet.Tag,
) {
    val colors = Sillon.colors
    fr.neezer.mobile.designsystem.NzSheet(
        visible = true,
        onDismiss = { model.closeSheet() },
        // The track menu's sleeve: the list behind ghosted through the chips
        // (« Chanson française 42 % » under the search, on the 360 dp golden).
        backdrop = {
            fr.neezer.mobile.designsystem.CoverImage(url = sheet.cover, sizeDp = 640.dp, seed = sheet.reference)
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(NzSpacing.l),
            verticalArrangement = Arrangement.spacedBy(NzSpacing.s),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(NzSpacing.m),
            ) {
                fr.neezer.mobile.designsystem.CoverImage(url = sheet.cover, sizeDp = 48.dp, seed = sheet.reference)
                Column(Modifier.weight(1f)) {
                    Text(GenresCopy.SHEET_TITLE, style = Sillon.type.titleSmall, color = colors.tx)
                    Text(
                        "« ${sheet.title} »",
                        style = Sillon.type.bodySmall,
                        color = colors.dim,
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    )
                }
                fr.neezer.mobile.designsystem.NzIconButton(
                    glyph = NzGlyph.Close,
                    contentDescription = "Fermer",
                    onClick = { model.closeSheet() },
                )
            }
            when {
                state.sheetReference == null ->
                    Text(GenresCopy.SHEET_LOADING, style = Sillon.type.bodySmall, color = colors.dim)
                state.sheetRanked.isEmpty() && state.sheetQuery.isBlank() ->
                    Text(GenresCopy.SHEET_EMPTY, style = Sillon.type.bodySmall, color = colors.dim)
                else -> {
                    GenreSearchField(
                        query = state.sheetQuery,
                        onQuery = { model.setSheetQuery(it) },
                        hint = GenresCopy.SHEET_SEARCH,
                    )
                    androidx.compose.foundation.layout.FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs),
                        verticalArrangement = Arrangement.spacedBy(NzSpacing.xs),
                    ) {
                        state.sheetRanked.take(40).forEach { tag ->
                            val selected = state.sheetTagId == tag.id
                            NzChip(
                                text = tag.name,
                                onClick = { model.sheetLabel(if (selected) null else tag.id) },
                                selected = selected,
                                glyph = if (selected) NzGlyph.Check else null,
                            )
                        }
                    }
                    if (state.sheetTagId != null) {
                        NzButton(
                            text = GenresCopy.SHEET_REMOVE,
                            onClick = { model.sheetLabel(null) },
                            kind = NzButtonKind.Ghost,
                            glyph = NzGlyph.Trash,
                        )
                    }
                }
            }
        }
    }
}

// --- the bulk sheet ---------------------------------------------------------------

/**
 * `GenreBulkSheet.svelte`: an album, a playlist or an artist tagged at once,
 * after a REVIEW. First the genre (the vocabulary, filtered), then every title
 * with what it wears and what the model thinks: a disagreement comes unticked,
 * a title already wearing the genre is ticked and not sent again, and only the
 * ticked titles are tagged. One lazy list: an artist's lot is up to the
 * server's cap, never drawn whole.
 */
@Composable
internal fun GenreBulkSheetPage(
    model: GenresModel,
    state: GenresModel.State,
    sheet: GenresModel.Sheet.Bulk,
) {
    val colors = Sillon.colors
    fr.neezer.mobile.designsystem.NzSheet(
        visible = true,
        onDismiss = { model.closeBulk() },
        backdrop = {
            fr.neezer.mobile.designsystem.CoverImage(url = sheet.cover, sizeDp = 640.dp, seed = sheet.title)
        },
    ) {
        androidx.compose.foundation.lazy.LazyColumn(
            modifier = Modifier.fillMaxWidth().heightIn(max = 640.dp),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(NzSpacing.l),
            verticalArrangement = Arrangement.spacedBy(NzSpacing.s),
        ) {
            item(key = "head") {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(NzSpacing.m),
                ) {
                    fr.neezer.mobile.designsystem.CoverImage(url = sheet.cover, sizeDp = 48.dp, seed = sheet.title)
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = sheet.tag?.let(GenresCopy::bulkReviewTitle) ?: GenresCopy.bulkPickTitle(sheet.scopeLabel),
                            style = Sillon.type.titleSmall,
                            color = colors.tx,
                        )
                        if (sheet.title.isNotBlank()) {
                            Text(
                                "« ${sheet.title} »",
                                style = Sillon.type.bodySmall,
                                color = colors.dim,
                                maxLines = 1,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            )
                        }
                    }
                    fr.neezer.mobile.designsystem.NzIconButton(
                        glyph = NzGlyph.Close,
                        contentDescription = "Fermer",
                        onClick = { model.closeBulk() },
                    )
                }
            }
            if (sheet.tag == null) bulkPick(model, state) else bulkReview(model, state)
        }
    }
}

/** `step = "pick"`: the vocabulary, filtered; a tap asks for the preview. */
private fun androidx.compose.foundation.lazy.LazyListScope.bulkPick(model: GenresModel, state: GenresModel.State) {
    val studio = state.studio
    item(key = "pick") {
        val colors = Sillon.colors
        Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
            when {
                studio.failure != null && studio.data == null ->
                    LoadFailed(cause = studio.failure, onRetry = { model.retryStudio() })
                studio.data == null ->
                    Text(GenresCopy.SHEET_LOADING, style = Sillon.type.bodySmall, color = colors.dim)
                state.tags.isEmpty() ->
                    Text(GenresCopy.SHEET_EMPTY, style = Sillon.type.bodySmall, color = colors.dim)
                else -> {
                    GenreSearchField(
                        query = state.bulkQuery,
                        onQuery = { model.setBulkQuery(it) },
                        hint = GenresCopy.BULK_FILTER,
                    )
                    val shown = model.bulkTags()
                    if (shown.isEmpty()) {
                        Text(GenresCopy.BULK_NO_MATCH, style = Sillon.type.bodySmall, color = colors.dim)
                    }
                    androidx.compose.foundation.layout.FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs),
                        verticalArrangement = Arrangement.spacedBy(NzSpacing.xs),
                    ) {
                        shown.forEach { tag ->
                            NzChip(text = tag.name, onClick = { model.chooseBulkTag(tag.name) })
                        }
                    }
                }
            }
        }
    }
}

/** `step = "review"`: the counts, then one row per title, then « Étiqueter ». */
private fun androidx.compose.foundation.lazy.LazyListScope.bulkReview(model: GenresModel, state: GenresModel.State) {
    val preview = state.bulk.data
    if (preview == null) {
        item(key = "reading") {
            Text(GenresCopy.BULK_READING, style = Sillon.type.bodySmall, color = Sillon.colors.dim)
        }
        return
    }
    if (preview.rows.isEmpty()) {
        item(key = "empty") {
            Text(GenresCopy.BULK_EMPTY, style = Sillon.type.bodySmall, color = Sillon.colors.dim)
        }
        return
    }
    item(key = "counts") {
        val counts = preview.counts
        Text(
            text = listOfNotNull(
                GenresCopy.countLabel(counts.tracks.toInt(), "titre", "titres"),
                if (counts.otherTag > 0u) "${counts.otherTag} ${GenresCopy.BULK_OTHER}" else null,
                if (counts.model > 0u) "${counts.model} ${GenresCopy.BULK_MODEL}" else null,
                if (counts.same > 0u) "${counts.same} ${GenresCopy.BULK_SAME}" else null,
                if (counts.noVector > 0u) "${counts.noVector} ${GenresCopy.BULK_NO_VECTOR}" else null,
                if (counts.unjudged > 0u) "${counts.unjudged} ${GenresCopy.BULK_UNJUDGED}" else null,
                if (counts.missing > 0u) "${counts.missing} ${GenresCopy.BULK_MISSING}" else null,
            ).joinToString(" · "),
            style = Sillon.type.labelSmall,
            color = Sillon.colors.dim,
        )
    }
    item(key = "tools") {
        // `GenreBulkSheet.svelte`'s `.tools`: tick or untick every title the sheet
        // may change (never one already wearing the genre), and show only the
        // disagreements — all three local, zero requests.
        val counts = preview.counts
        androidx.compose.foundation.layout.FlowRow(
            horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs),
            verticalArrangement = Arrangement.spacedBy(NzSpacing.xs),
        ) {
            NzButton(
                text = GenresCopy.BULK_TICK_ALL,
                onClick = { model.setAllBulk(true) },
                kind = NzButtonKind.Ghost,
                enabled = !state.bulkApplying,
            )
            NzButton(
                text = GenresCopy.BULK_UNTICK_ALL,
                onClick = { model.setAllBulk(false) },
                kind = NzButtonKind.Ghost,
                enabled = !state.bulkApplying,
            )
            if (counts.otherTag + counts.model > 0u) {
                NzChip(
                    text = GenresCopy.BULK_ONLY_DISAGREE,
                    onClick = { model.setBulkOnlyDisagree(!state.bulkOnlyDisagree) },
                    selected = state.bulkOnlyDisagree,
                )
            }
        }
    }
    val rows = if (state.bulkOnlyDisagree) preview.rows.filter { it.disagree.isNotEmpty() } else preview.rows
    items(rows, key = { it.reference }) { row ->
        val specs = Sillon.motion.itemSpecs()
        Box(Modifier.animateItem(specs.fadeIn, specs.placement, specs.fadeOut)) {
            BulkRow(row, ticked = row.same || row.reference in state.bulkTicked) { model.toggleBulk(row.reference) }
        }
    }
    item(key = "apply") {
        NzButton(
            text = GenresCopy.BULK_APPLY + " (${state.bulkTicked.size})",
            onClick = { model.applyBulk() },
            kind = NzButtonKind.Primary,
            enabled = state.bulkTicked.isNotEmpty() && !state.bulkApplying,
        )
    }
}

@Composable
private fun BulkRow(row: uniffi.nz_ffi.GenreBulkRow, ticked: Boolean, onToggle: () -> Unit) {
    val colors = Sillon.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .sizeIn(minHeight = 48.dp)
            // A title already wearing the genre is not a choice: ticked, still.
            .then(if (row.same) Modifier else Modifier.clickable(role = Role.Checkbox, onClick = onToggle))
            .padding(vertical = NzSpacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        // A box, ticked or empty: a "+" for "not chosen yet" said the opposite
        // of what the row means.
        Box(
            modifier = Modifier
                .sizeIn(minWidth = 20.dp, minHeight = 20.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(if (ticked) (if (row.same) colors.s2 else colors.ac) else Color.Transparent)
                // The hairline vanished on the sheet's fill (360 dp golden): an empty box
                // is drawn in the dim ink, as `.box`'s border is.
                .then(if (ticked) Modifier else Modifier.border(1.5.dp, colors.dim, RoundedCornerShape(4.dp))),
            contentAlignment = Alignment.Center,
        ) {
            if (ticked) {
                Icon(
                    glyph = NzGlyph.Check,
                    size = 14.dp,
                    tint = if (row.same) colors.dim else colors.onac,
                    contentDescription = "Coché",
                )
            }
        }
        Column(Modifier.weight(1f)) {
            Text(row.title, style = Sillon.type.body, color = if (row.same) colors.dim else colors.tx, maxLines = 1)
            Text(
                text = buildList {
                    add(row.artist)
                    row.current?.let { add("${GenresCopy.SHEET_WEARS} $it") }
                    row.opinion?.let { add("${GenresCopy.BULK_MODEL} : $it") }
                }.filter { it.isNotBlank() }.joinToString(" · "),
                style = Sillon.type.labelSmall,
                color = colors.dim,
                maxLines = 1,
            )
        }
    }
}

// --- small helpers ---------------------------------------------------------------

/** `0.5234` → `52 %` : the one place a score becomes a word. */
internal fun percent(value: Double): String = "${(value.coerceIn(0.0, 1.0) * 100).toInt()} %"

/** `212` → `3:32`. */
internal fun clock(seconds: Int): String {
    if (seconds <= 0) return "0:00"
    val minutes = seconds / 60
    return "$minutes:${(seconds % 60).toString().padStart(2, '0')}"
}

/** `#rrggbb` → a Color, or the hairline when the server sends something else. */
internal fun parseColor(text: String): Color? {
    if (text.length != 7 || !text.startsWith("#")) return null
    return text.drop(1).toLongOrNull(16)?.let { value ->
        Color(0xFF000000 or value)
    }
}
