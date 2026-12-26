package fr.neezer.mobile.feature.playlist

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import fr.neezer.mobile.designsystem.Avatar
import fr.neezer.mobile.designsystem.CoverImage
import fr.neezer.mobile.designsystem.EmptyState
import fr.neezer.mobile.designsystem.Icon
import fr.neezer.mobile.designsystem.ListWindow
import fr.neezer.mobile.designsystem.LoadFailed
import fr.neezer.mobile.designsystem.NzActionLine
import fr.neezer.mobile.designsystem.NzAppear
import fr.neezer.mobile.designsystem.NzArt
import fr.neezer.mobile.designsystem.NzButton
import fr.neezer.mobile.designsystem.NzButtonKind
import fr.neezer.mobile.designsystem.NzDragGrip
import fr.neezer.mobile.designsystem.NzDragLift
import fr.neezer.mobile.designsystem.NzFacts
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzIconButton
import fr.neezer.mobile.designsystem.NzListTools
import fr.neezer.mobile.designsystem.NzMinTouchTarget
import fr.neezer.mobile.designsystem.NzNameKeyboard
import fr.neezer.mobile.designsystem.NzRadius
import fr.neezer.mobile.designsystem.NzRowDrag
import fr.neezer.mobile.designsystem.NzRowSleeve
import fr.neezer.mobile.designsystem.NzRowTitle
import fr.neezer.mobile.designsystem.NzSecondAct
import fr.neezer.mobile.designsystem.NzSortSheet
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.NzSwap
import fr.neezer.mobile.designsystem.NzTrackNumber
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.designsystem.SwipeRow
import fr.neezer.mobile.designsystem.itemKey
import fr.neezer.mobile.designsystem.nzCount
import fr.neezer.mobile.designsystem.nzDragRowHeight
import fr.neezer.mobile.designsystem.nzDragSlot
import fr.neezer.mobile.designsystem.nzDuration
import fr.neezer.mobile.designsystem.nzHold
import fr.neezer.mobile.designsystem.nzIsPlaying
import fr.neezer.mobile.designsystem.nzKeyboardActions
import fr.neezer.mobile.designsystem.nzPaneEnter
import fr.neezer.mobile.designsystem.nzSpan
import fr.neezer.mobile.designsystem.rememberListWindow
import fr.neezer.mobile.designsystem.rememberNzRowDrag
import fr.neezer.mobile.designsystem.rememberPaneEnter
import fr.neezer.mobile.feature.offline.DownloadButton
import fr.neezer.mobile.feature.trackactions.ListContext
import fr.neezer.mobile.feature.trackactions.NzPlayAllButton
import uniffi.nz_ffi.TrackRow

/**
 * The screen's marker, present in EVERY state — the skeleton, the failure, the
 * page — and independent of the clock: what an instrumented test waits for
 * instead of a sentence that only exists once the data arrived (the pattern of
 * `ARTIST_MARKER`, `ALBUM_MARKER`, `HOME_MARKER`).
 *
 * It exists because L1 removed the shell's top bar, which is what named the
 * route: `AppLinkColdStartTest` used to wait for the bar's word « Playlist »,
 * and a deep link is exactly the case it must keep proving.
 */
const val PLAYLIST_MARKER = "Fiche playlist"

/** What a reader hears on the name of a list the person manages: a tap renames it. */
internal const val PLAYLIST_RENAME_LABEL = "Renommer"

/**
 * One playlist, drawn (lot MB9): the band, the actions, the windowed tracklist,
 * the suggestions at the bottom.
 *
 * A pure function of [PlaylistModel.State] and [PlaylistActions] — the entry
 * wires it, the Model drives it, and a screenshot or a JVM test can draw it over
 * a fake 4 000-row source (the standard's rule 5: what the captures show is what
 * a person sees).
 *
 * Layout, phone first: a 96 dp sleeve beside the facts (the SPA's mobile band),
 * the actions on ONE scrolling line rather than three stacked rows, then the
 * list. A wide screen (≥ 600 dp) reads as two columns: the band on the left, the
 * list on the right — the tablet shell's own shape.
 */
@Composable
fun PlaylistScreen(
    state: PlaylistModel.State,
    actions: PlaylistActions,
    modifier: Modifier = Modifier,
    wide: Boolean = false,
) {
    // No top bar here: the SHELL draws the phone's (`app/NavGraph.kt`'s
    // Scaffold) and a second one showed two bars on the device — measured on
    // the emulator capture (`mb9-emulateur-360dp.png` before the fix). Since
    // L1 the shell has no bar at all: the band below carries the playlist's
    // title, and [PLAYLIST_MARKER] is what names the route to a test. Back is
    // the system's (or the shell's `DetailBackRow`), as every other screen.
    //
    // The phase is ONE pane (X4's decision note, D2), not an `NzSwap`: the
    // phase's body is a `LazyColumn`, and an `AnimatedContent` around it faded
    // and lifted the BAND with the rows — the band is the list's first item, and
    // it is the screen's header. `rememberPaneEnter(phase)` holds one progress,
    // every item of the panel carries it, and the band's item does not, so the
    // header keeps its box (± 0 dp, `PlaylistScreenPaneTest`) while the panel
    // enters by itself. A re-emit of the same phase plays nothing.
    val phase = playlistPhase(state)
    val pane = rememberPaneEnter(phase)
    val enter = Modifier.nzPaneEnter(pane)
    Column(modifier = modifier.fillMaxSize().semantics { contentDescription = PLAYLIST_MARKER }) {
        when (phase) {
            Phase.Failed -> if (state.missing) {
                EmptyState(title = "Playlist introuvable", modifier = enter.padding(NzSpacing.l), glyph = NzGlyph.Search)
            } else LoadFailed(
                cause = state.failure ?: "cause inconnue",
                onRetry = actions.retry,
                modifier = enter.padding(NzSpacing.l),
            )

            Phase.Loading -> SkeletonBand(modifier = enter)

            Phase.Empty, Phase.Content -> if (wide) {
                Row(modifier = Modifier.fillMaxSize()) {
                    Column(
                        modifier = Modifier
                            .width(320.dp)
                            .fillMaxSize()
                            .padding(NzSpacing.l),
                        verticalArrangement = Arrangement.spacedBy(NzSpacing.m),
                    ) {
                        // The wide band is not a list item, so it never enters: the
                        // header of the screen does not move with the panel (D2).
                        Band(state, actions)
                        ActionLine(state, actions)
                        if (state.readOnlyNote) ReadOnlyNote(state)
                    }
                    Box(Modifier.weight(1f).fillMaxSize()) {
                        Tracks(state, actions, showBand = false, enter = enter)
                    }
                }
            } else {
                Tracks(state, actions, showBand = true, enter = enter)
            }
        }
    }
}

/**
 * What the panel is drawing: the page arrived and holds rows, the page arrived
 * and holds none, the read failed with nothing to draw, or nothing yet — the
 * pane's key (D2), from the same fields the branches below test.
 */
private enum class Phase { Loading, Failed, Empty, Content }

private fun playlistPhase(state: PlaylistModel.State): Phase = when {
    // A kept page outlives a failed refresh: the page wins, as it always did.
    state.page == null && state.failure != null -> Phase.Failed
    state.page == null -> Phase.Loading
    state.trackCount == 0 -> Phase.Empty
    else -> Phase.Content
}

/**
 * What a press on this screen does. An interface so the screen stays a pure
 * function: the entry binds it to the model, a test or a screenshot to nothing.
 */
data class PlaylistActions(
    val back: () -> Unit = {},
    val retry: () -> Unit = {},
    val refresh: () -> Unit = {},
    val play: () -> Unit = {},
    /** « Depuis le début », beside where « Reprendre » goes on. */
    val playFromTop: () -> Unit = {},
    val shuffle: () -> Unit = {},
    val toggleEdit: () -> Unit = {},
    val move: (Int, Int) -> Unit = { _, _ -> },
    val remove: (Int) -> Unit = {},
    val openRow: (TrackRow, Int) -> Unit = { _, _ -> },
    val more: (TrackRow, Int) -> Unit = { _, _ -> },
    /** A suggestion's own menu. */
    val moreRecommendation: (TrackRow) -> Unit = {},
    /** A row's « + »: the playlist picker at once. */
    val add: ((TrackRow) -> Unit)? = null,
    /** A row's heart: like / unlike in one tap. */
    val like: ((TrackRow) -> Unit)? = null,
    val queueNext: (TrackRow) -> Unit = {},
    val query: (String) -> Unit = {},
    val sort: (PlaylistSort) -> Unit = {},
    val direction: () -> Unit = {},
    val openMore: () -> Unit = {},
    /** The faces on the band: who is on the list. */
    val openMembers: () -> Unit = {},
    /** The name and the description, edited where they stand. */
    val openMeta: () -> Unit = {},
    val metaTitle: (String) -> Unit = {},
    val metaDescription: (String) -> Unit = {},
    val saveMeta: () -> Unit = {},
    val cancelMeta: () -> Unit = {},
    val addTracks: () -> Unit = {},
    val addRecommendation: (TrackRow) -> Unit = {},
    /** A suggestion's tap: THAT title, then its radio — never the playlist's row 0. */
    val playRecommendation: (TrackRow) -> Unit = {},
    val addAllRecommendations: () -> Unit = {},
    val retryRecommendations: () -> Unit = {},
    val toggleFavorite: (() -> Unit)? = null,
    val staleRefresh: () -> Unit = {},
    /** « Modifiée par … : actualiser » (the live probe's pill). */
    val refreshChanged: () -> Unit = {},
    /** The folder the person filed it in (`myFolder`), and its link to the library. */
    val folder: String? = null,
    val openFolder: () -> Unit = {},
)

@Composable
private fun SkeletonBand(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.fillMaxWidth().padding(NzSpacing.l),
        verticalArrangement = Arrangement.spacedBy(NzSpacing.m),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(NzSpacing.m)) {
            Box(
                Modifier
                    .size(96.dp)
                    .clip(RoundedCornerShape(NzRadius.cover))
                    .background(Sillon.colors.s2),
            )
            Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
                Box(Modifier.width(180.dp).height(14.dp).background(Sillon.colors.s2))
                Box(Modifier.width(120.dp).height(12.dp).background(Sillon.colors.s2))
            }
        }
        repeat(3) {
            Box(Modifier.fillMaxWidth().height(56.dp).background(Sillon.colors.s2))
        }
    }
}

/**
 * The phone's band (`Playlist.svelte`'s `.banner` under 640 px): a 96 dp sleeve,
 * and beside it everything there is to say about the list. Renamed, that column
 * holds the two fields and nothing else.
 */
@Composable
private fun Band(state: PlaylistModel.State, actions: PlaylistActions) {
    val colors = Sillon.colors
    Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CoverImage(
                url = state.page?.meta?.cover,
                sizeDp = 96.dp,
                seed = state.id,
                art = NzArt.Playlist,
                modifier = nzHold(actions.openMore)
                    .semantics { contentDescription = "Pochette de ${state.displayTitle}" },
            )
            NzSwap(
                targetState = state.editingMeta,
                label = "playlist-meta",
                modifier = Modifier.weight(1f),
            ) { renaming ->
                if (renaming == true) MetaFields(state, actions) else Meta(state, actions)
            }
        }
        if (state.stale) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs),
            ) {
                Text("Hors ligne · version mémorisée", style = Sillon.type.labelSmall, color = colors.dim)
                NzButton(
                    text = "Actualiser",
                    onClick = actions.staleRefresh,
                    kind = NzButtonKind.Ghost,
                    glyph = NzGlyph.Refresh,
                )
            }
        }
    }
}

/** The facts, the name, the description, the people, who edited it last, its folder. */
@Composable
private fun Meta(state: PlaylistModel.State, actions: PlaylistActions) {
    val colors = Sillon.colors
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        NzFacts(remember(state.page, state.rows, state.wake) { factsLine(state) })
        // The name of a list the person may manage is the way to rename it (Spotify's
        // « Modifier les infos » opens on the title too); anyone else reads plain text.
        Text(
            text = state.displayTitle,
            style = Sillon.type.displaySmall,
            color = colors.tx,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
            modifier = if (state.canManage) {
                Modifier.combinedClickable(
                    onClickLabel = PLAYLIST_RENAME_LABEL,
                    role = Role.Button,
                    onLongClickLabel = PLAYLIST_MENU_LABEL,
                    onLongClick = actions.openMore,
                    onClick = actions.openMeta,
                )
            } else {
                nzHold(actions.openMore)
            },
        )
        if (state.displayDescription.isNotEmpty()) {
            Text(
                text = state.displayDescription,
                style = Sillon.type.body.copy(fontSize = 14.sp, lineHeight = 20.sp),
                color = colors.dim,
            )
        }
        if (state.collaborative) MembersStack(state, actions)
        val small = Sillon.type.mono.copy(fontSize = 11.sp, lineHeight = 16.sp)
        val editedBy = state.lastEditedBy
        if (!editedBy.isNullOrEmpty()) {
            // The moment is the web's tooltip on a wide screen: the name is what
            // fits in this column.
            Text(
                text = "Modifié par $editedBy",
                style = small,
                color = colors.dim,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        actions.folder?.let { folder ->
            Box(
                modifier = Modifier
                    .heightIn(min = NzMinTouchTarget)
                    .clip(RoundedCornerShape(6.dp))
                    .clickable(role = Role.Button, onClick = actions.openFolder),
                contentAlignment = Alignment.CenterStart,
            ) {
                Text(
                    text = "Dossier · $folder",
                    style = small,
                    color = colors.acText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** `.title-input`, `.desc-input`, `.meta-actions`: the name renamed where it stands. */
@Composable
private fun MetaFields(state: PlaylistModel.State, actions: PlaylistActions) {
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        MetaField(
            value = state.draftTitle,
            onValueChange = actions.metaTitle,
            label = "Nom de la playlist",
            style = Sillon.type.displaySmall.copy(fontSize = 26.sp, lineHeight = 31.sp),
            singleLine = true,
            onDone = actions.saveMeta,
        )
        MetaField(
            value = state.draftDescription,
            onValueChange = actions.metaDescription,
            label = "Description (optionnel)",
            style = Sillon.type.body,
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
            NzButton(
                text = "Enregistrer",
                onClick = actions.saveMeta,
                glyph = NzGlyph.Check,
                enabled = state.draftTitle.isNotBlank(),
                pad = NzSpacing.m,
            )
            NzButton(
                text = "Annuler",
                onClick = actions.cancelMeta,
                kind = NzButtonKind.Secondary,
                pad = NzSpacing.m,
            )
        }
    }
}

@Composable
private fun MetaField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    style: TextStyle,
    singleLine: Boolean = false,
    onDone: () -> Unit = {},
) {
    val colors = Sillon.colors
    val shape = RoundedCornerShape(NzRadius.field)
    var focused by remember { mutableStateOf(false) }
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        singleLine = singleLine,
        minLines = if (singleLine) 1 else 2,
        maxLines = if (singleLine) 1 else 6,
        textStyle = style.copy(color = colors.tx),
        cursorBrush = SolidColor(colors.acText),
        keyboardOptions = if (singleLine) {
            NzNameKeyboard
        } else {
            KeyboardOptions(capitalization = KeyboardCapitalization.Sentences)
        },
        keyboardActions = if (singleLine) nzKeyboardActions(onDone) else KeyboardActions.Default,
        modifier = Modifier
            .fillMaxWidth()
            .onFocusChanged { focused = it.isFocused }
            .semantics { contentDescription = label },
        decorationBox = { inner ->
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = NzMinTouchTarget)
                    .clip(shape)
                    .background(colors.s1)
                    .border(1.dp, if (focused) colors.acText else colors.ln, shape)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                contentAlignment = if (singleLine) Alignment.CenterStart else Alignment.TopStart,
            ) {
                if (value.isEmpty()) {
                    Text(label, style = style, color = colors.dim, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                inner()
            }
        },
    )
}

/** What a reader hears on the title: held, it opens what « … » opens. */
internal const val PLAYLIST_MENU_LABEL = "Options de la playlist"

/** The facts line, assembled as ONE string (the SPA's own rule). */
internal fun factsLine(state: PlaylistModel.State): String {
    val parts = ArrayList<String>(5)
    parts += "Playlist"
    if (state.ownerName.isNotEmpty()) parts += state.ownerName
    parts += nzCount(state.totalCount, "titre")
    val members = state.page?.members?.size ?: 0
    if (members > 1) parts += "$members collaborateurs"
    if (state.totalSeconds > 0) parts += nzSpan(state.totalSeconds)
    if (state.readOnlyNote) parts += "Lecture seule"
    return parts.joinToString(" · ")
}

/**
 * Who is on the list (`.members-stack`): three faces, how many more, and the
 * whole row opens the people. The facts line already says the number in words.
 */
@Composable
private fun MembersStack(state: PlaylistModel.State, actions: PlaylistActions) {
    val colors = Sillon.colors
    val members = state.page?.members.orEmpty()
    val extra = (members.size - FACES).coerceAtLeast(0)
    Row(
        modifier = Modifier
            .heightIn(min = NzMinTouchTarget)
            .clip(RoundedCornerShape(NzRadius.pill))
            .clickable(role = Role.Button, onClick = actions.openMembers)
            .semantics(mergeDescendants = true) {
                contentDescription = "Voir les collaborateurs (${members.size})"
            }
            .padding(end = NzSpacing.m),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(
            modifier = Modifier.clearAndSetSemantics { },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            members.take(FACES).forEach { member -> Avatar(name = member.name, sizeDp = 22.dp) }
            if (extra > 0) {
                Box(
                    modifier = Modifier
                        .size(22.dp)
                        .background(colors.s1, CircleShape)
                        .border(1.dp, colors.ln, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        "+$extra",
                        style = Sillon.type.mono.copy(fontSize = 9.sp, lineHeight = 11.sp),
                        color = colors.dim,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
    }
}

/** How many faces the band shows before « +N ». */
private const val FACES = 3

/** Every member reaches it: « Exporter » and « Collaborateurs » are a viewer's too. */
internal const val PLAYLIST_MORE_LABEL = "Plus d'actions : exporter, collaborateurs, renommer, supprimer"

/**
 * One line (`CollectionActions.svelte`): « Lire », « Mélanger », the download, the
 * heart of a list one reads, « … ». The rest waits behind « … »: at 360 dp the
 * playlist had four rows of buttons and its first title under the mini player.
 * While the list is being edited the line holds the edit's two actions and
 * nothing else.
 */
@Composable
private fun ActionLine(state: PlaylistModel.State, actions: PlaylistActions) {
    Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
        NzSwap(targetState = state.editing, label = "playlist-actions") { editing ->
            if (editing == true) {
                // `mode`: « Ajouter des titres », then « Terminé » in the accent.
                FlowRow(horizontalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
                    NzButton(
                        text = "Ajouter des titres",
                        onClick = actions.addTracks,
                        glyph = NzGlyph.Plus,
                        kind = NzButtonKind.Secondary,
                    )
                    NzButton(text = "Terminé", onClick = actions.toggleEdit, glyph = NzGlyph.Check)
                }
            } else {
                NzActionLine(
                    // « Pause » while THIS playlist plays: `PlaylistModel.play`'s context.
                    play = {
                        NzPlayAllButton(
                            context = ListContext("playlist", state.id),
                            onPlay = actions.play,
                            label = if (state.resuming) "Reprendre" else "Lire",
                        )
                    },
                    second = NzSecondAct("Mélanger", NzGlyph.Shuffle, actions.shuffle, enabled = state.trackCount > 0),
                    icons = { ActionIcons(state, actions) },
                    more = {
                        NzIconButton(
                            glyph = NzGlyph.More,
                            contentDescription = PLAYLIST_MORE_LABEL,
                            onClick = actions.openMore,
                            outlined = true,
                        )
                    },
                )
            }
        }
        NzAppear(visible = state.offered && !state.editing) { LeftLine(state, actions) }
        // Someone else changed the list: the pill opens its own line and closes it.
        val by = state.changedBy
        var lastBy by remember { mutableStateOf("") }
        if (by != null) lastBy = by
        NzAppear(visible = by != null) {
            NzButton(
                text = if (lastBy.isNotEmpty()) "Modifiée par $lastBy : actualiser" else "La playlist a changé : actualiser",
                onClick = actions.refreshChanged,
                glyph = NzGlyph.Refresh,
                kind = NzButtonKind.Ghost,
            )
        }
    }
}

/** Where « Reprendre » goes on, and the first title one tap away. */
@Composable
private fun LeftLine(state: PlaylistModel.State, actions: PlaylistActions) {
    val left = state.left.takeUnless { state.here }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.m),
    ) {
        if (left != null) {
            Row(
                modifier = Modifier.weight(1f, fill = false),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
            ) {
                Text(
                    text = left.title,
                    style = Sillon.type.bodySmall,
                    color = Sillon.colors.dim,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (left.atS > 0u) {
                    Text(nzDuration(left.atS.toInt()), style = Sillon.type.mono, color = Sillon.colors.dim)
                }
            }
        }
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .heightIn(min = 48.dp)
                .clip(RoundedCornerShape(NzRadius.field))
                .clickable(role = Role.Button, onClick = actions.playFromTop),
        ) {
            Text("Depuis le début", style = Sillon.type.label, color = Sillon.colors.acText, maxLines = 1)
        }
    }
}

@Composable
private fun ActionIcons(state: PlaylistModel.State, actions: PlaylistActions) {
    // MB15's own control: its states are that lot's, the entry point is this one.
    DownloadButton(context = "playlist:${state.id}", label = "Télécharger la playlist", compact = true)
    if (!state.editable && actions.toggleFavorite != null) {
        val favorite = state.page?.meta?.isFavorite == true
        // `.btn-icon.on`: the filled heart in `--hrt`, its ring too.
        NzIconButton(
            glyph = if (favorite) NzGlyph.HeartFilled else NzGlyph.Heart,
            contentDescription = if (favorite) "Retirer des favoris" else "Ajouter aux favoris",
            selected = favorite,
            tint = if (favorite) Sillon.colors.hrt else null,
            outlined = true,
            onClick = actions.toggleFavorite,
        )
    }
}

@Composable
private fun ReadOnlyNote(state: PlaylistModel.State) {
    val colors = Sillon.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(NzRadius.card))
            .background(colors.s1)
            .padding(NzSpacing.m),
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
        verticalAlignment = Alignment.Top,
    ) {
        Icon(glyph = NzGlyph.Eye, size = 15.dp, tint = colors.dim, contentDescription = null)
        Text(
            text = "Lecture seule — demande à ${state.ownerName} de te donner l'accès en modification.",
            style = Sillon.type.bodySmall,
            color = colors.dim,
        )
    }
}

@Composable
private fun Tracks(
    state: PlaylistModel.State,
    actions: PlaylistActions,
    showBand: Boolean,
    enter: Modifier,
) {
    val rows = state.rows
    val page = state.page
    if (rows == null || page == null) return
    // The window is the design system's (`rememberListWindow` over the handle);
    // a fake source (a screenshot, a JVM test) gets the same `ListWindow`.
    val window = rememberPlaylistWindow(rows, state.wake)
    val listState = rememberLazyListState()
    // A row's insert / remove plays X0's `itemSpecs()`: no mount fade (M4), a
    // 200 ms placement, a 140 ms fade-out (the removal is the person's own act).
    val specs = Sillon.motion.itemSpecs()
    // A write brings a new, empty window: read before the first frame, or every
    // row blinks instead of the ones below moving.
    fr.neezer.mobile.designsystem.NzPrimeWindow(window, listState, PLAYLIST_HEAD_ITEMS, VISIBLE_ROWS)
    LaunchedEffect(window, state.wake) {
        snapshotFlow {
            Triple(
                listState.firstVisibleItemIndex,
                listState.layoutInfo.visibleItemsInfo.size,
                listState.isScrollInProgress,
            )
        }.collect { (first, shown, scrolling) ->
            val (from, to) = visibleRowRange(first, shown)
            window.onVisible(from, to, scrolling)
        }
    }
    val colors = Sillon.colors
    // The order being drawn: the list steps back until the new one is there.
    val held by animateFloatAsState(if (state.shuffling) 0.4f else 1f, Sillon.motion.fast(), label = "playlist-shuffling")
    val editHeight = nzDragRowHeight(min = 96.dp, padding = 24.dp)
    val drag = rememberNzRowDrag(
        list = listState,
        rowHeight = editHeight,
        version = state.wake,
        range = 0..<state.trackCount,
        window = window,
        head = PLAYLIST_HEAD_ITEMS,
        keyAt = { at -> window.rowAt(at)?.key },
        onMove = actions.move,
    )
    Box(Modifier.fillMaxSize()) {
        LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
            // The header: the band, the actions, the toolbar. It is NOT part of the
            // panel — a phase change leaves it exactly where it is (D2, measured ± 0 dp
            // in the change's first frame).
            item(key = "band") {
                Column(
                    modifier = Modifier.padding(horizontal = NzSpacing.l, vertical = NzSpacing.m),
                    verticalArrangement = Arrangement.spacedBy(NzSpacing.m),
                ) {
                    if (showBand) {
                        Band(state, actions)
                        ActionLine(state, actions)
                        if (state.readOnlyNote) ReadOnlyNote(state)
                    }
                    // The web draws a toolbar on EVERY playlist: its own on a list
                    // the person may edit, `TrackBrowser`'s on one they read (a
                    // public, shared or Deezer playlist) — search, sort, and
                    // « Télécharger la liste ». Read-only had none here.
                    Toolbar(state, actions)
                }
            }
            if (state.trackCount == 0) {
                // The panel's own answer to an empty list: an `EmptyState` (or the
                // search's no-hit line), never a bare `MutedNote`, so it enters with the
                // pane like every other item of the panel.
                item(key = "empty") {
                    if (state.query.isNotBlank()) {
                        Text(
                            text = "Aucun titre ne correspond à « ${state.query} ».",
                            style = Sillon.type.bodySmall,
                            color = colors.dim,
                            modifier = enter.padding(NzSpacing.l),
                        )
                    } else {
                        EmptyState(
                            title = "Cette playlist est vide",
                            modifier = enter,
                            actionLabel = if (state.editable) "Ajouter des titres" else null,
                            onAction = if (state.editable) actions.addTracks else null,
                            glyph = NzGlyph.Music,
                        )
                    }
                }
            }
            items(count = state.trackCount, key = { index -> window.itemKey(index) }) { index ->
                val row = window.rowAt(index)
                // `enter` FIRST in the item's chain (D2), then the list's placement.
                val motion = enter.animateItem(
                    specs.fadeIn,
                    // A drop's new order is already on screen: nothing to walk.
                    if (drag.lifted) null else specs.placement,
                    specs.fadeOut,
                )
                if (row == null) {
                    // A page that has not landed yet: a skeleton, never a blank row.
                    Box(
                        modifier = motion
                            .fillMaxWidth()
                            .height(if (state.editing) editHeight else 56.dp)
                            .padding(horizontal = NzSpacing.s, vertical = NzSpacing.xs),
                    ) {
                        Box(
                            Modifier
                                .fillMaxSize()
                                .clip(RoundedCornerShape(NzRadius.field))
                                .background(colors.s1),
                        )
                    }
                } else if (state.editing) {
                    EditRow(
                        row = row,
                        index = index,
                        drag = drag.takeIf { state.manualView },
                        height = editHeight,
                        last = state.trackCount - 1,
                        onMove = actions.move,
                        onRemove = { actions.remove(index) },
                        onMore = { actions.more(row, index) },
                        modifier = motion.nzDragSlot(drag, index),
                    )
                } else {
                    PlaylistRow(
                        row = row,
                        onClick = { actions.openRow(row, index) },
                        onMore = { actions.more(row, index) },
                        onSwipeQueue = { actions.queueNext(row) },
                        modifier = motion.graphicsLayer { alpha = held },
                        liked = fr.neezer.mobile.bridge.rememberLiked(row.key, state.likedOverride[row.key] ?: row.liked),
                        onLike = actions.like?.let { like -> { like(row) } },
                        onAdd = actions.add?.let { add -> { add(row) } },
                        number = index + 1,
                    )
                }
            }
            if (state.editable && !state.editing && state.query.isBlank()) {
                item(key = "recs") { Recommendations(state, actions, modifier = enter) }
            }
            item(key = "tail") { Spacer(enter.height(96.dp)) }
        }
        NzDragLift(drag, window::rowAt) { row, index ->
            EditRow(row = row, index = index, drag = drag, height = editHeight, onRemove = {})
        }
    }
}

@Composable
private fun rememberPlaylistWindow(rows: PlaylistRows, wake: Long): ListWindow {
    val handle = rows.handle
    return if (handle != null) {
        // The design system's own windowed handle (rule 4); `key(wake)` builds a
        // fresh window when a write replaced the order, because the handle a
        // deleted row was in is not the handle the next drag reads.
        androidx.compose.runtime.key(wake) { rememberListWindow(handle) }
    } else {
        remember(rows.source, wake) { ListWindow(rows.source) }
    }
}

/**
 * One row of the list: a 44 dp sleeve, the title and its artists, the duration in
 * mono figures, one ⋯ control, and swipe right = « Lire ensuite » through the
 * design system's [`SwipeRow`] (lot G1): 60 dp or 600 dp/s commits, the return is
 * a spring seeded with the release velocity, and a leftward drag goes to the tab
 * pager.
 *
 * It is this module's own row and not `TrackRowView` for ONE measured reason: the
 * design system's row is a fixed 56 dp, and at the 200 % font scale its artist
 * line is CUT IN HALF (`mb9-encre-360dp-font200.png` before the fix — MB6 hit the
 * same defect and drew its own row for it). Here the row grows: `heightIn(min =
 * 56.dp)` with no ceiling, which is what the design system's row owes too.
 */
@Composable
private fun PlaylistRow(
    row: TrackRow,
    onClick: () -> Unit,
    onMore: () -> Unit,
    onSwipeQueue: () -> Unit,
    modifier: Modifier = Modifier,
    liked: Boolean = false,
    onLike: (() -> Unit)? = null,
    onAdd: (() -> Unit)? = null,
    addLabel: String = "Ajouter ${row.title} à une playlist",
    canAdd: Boolean = true,
    number: Int? = null,
) {
    val colors = Sillon.colors
    // The web's phone row: with its own heart and « + », the menu is a long
    // press (TalkBack reads it as the row's action) and the grid gap is 8 dp,
    // so a 360 dp row keeps room for the names.
    val ownActions = onAdd != null && onLike != null
    SwipeRow(onQueue = onSwipeQueue, modifier = modifier) { rowModifier ->
        Row(
            modifier = rowModifier
                .heightIn(min = 56.dp)
                .combinedClickable(
                    role = Role.Button,
                    onClick = onClick,
                    onLongClick = onMore,
                    onLongClickLabel = "Plus d'actions pour ${row.title}",
                )
                .padding(horizontal = NzSpacing.s, vertical = NzSpacing.xs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (ownActions) 8.dp else NzSpacing.m),
        ) {
            val playing = nzIsPlaying(row.key)
            if (number != null) NzTrackNumber(number = number, playing = playing)
            // `.titles`: 12 dp between the sleeve and the names.
            NzRowSleeve(
                row = row,
                playing = playing && number == null,
                modifier = if (ownActions) Modifier.padding(end = 4.dp) else Modifier,
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(NzSpacing.xxs),
            ) {
                NzRowTitle(row = row, playing = playing, maxLines = 2)
                fr.neezer.mobile.designsystem.NzArtistLine(
                    row = row,
                    style = Sillon.type.rowSub,
                    color = colors.dim,
                )
            }
            // The web's row on a phone (`TrackRow.svelte`): the heart and the
            // « + » where the duration stood.
            if (onLike != null) {
                // `.fav`: dim at rest, the heart's own ink (`--hrt`) once liked.
                NzIconButton(
                    glyph = if (liked) NzGlyph.HeartFilled else NzGlyph.Heart,
                    contentDescription = if (liked) "Retirer ${row.title} des favoris" else "Ajouter ${row.title} aux favoris",
                    onClick = onLike,
                    tint = if (liked) colors.hrt else colors.dim,
                )
            }
            if (onAdd != null) {
                NzIconButton(
                    glyph = NzGlyph.Plus,
                    contentDescription = addLabel,
                    onClick = onAdd,
                    enabled = canAdd,
                    tint = colors.dim,
                )
            } else {
                Text(nzDuration(row.durationS.toInt()), style = Sillon.type.mono, color = colors.dim)
            }
            if (!ownActions) {
                NzIconButton(
                    glyph = NzGlyph.MoreVertical,
                    contentDescription = "Plus d'actions pour ${row.title}",
                    onClick = onMore,
                )
            }
        }
    }
}

/**
 * One edit-mode row (`PlaylistTracks.svelte`'s `.list.editing .row` on a phone):
 * the grip, « Monter » / « Descendre », the sleeve and the names, « Retirer ».
 * Every other row stands on `--s2`. Its height is the drag's ([NzRowDrag]); a
 * long press on the title opens its menu, as in the list.
 */
@Composable
private fun EditRow(
    row: TrackRow,
    index: Int,
    drag: NzRowDrag?,
    height: Dp,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
    last: Int = 0,
    onMove: (Int, Int) -> Unit = { _, _ -> },
    onMore: (() -> Unit)? = null,
) {
    val colors = Sillon.colors
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .padding(horizontal = NzSpacing.s)
            .clip(RoundedCornerShape(NzRadius.field))
            .background(if (index % 2 == 0) colors.s2 else Color.Transparent)
            .padding(horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (drag != null) {
            NzDragGrip(drag, index, row.title, glyphSize = 22.dp, steps = false)
            Column(modifier = Modifier.width(NzMinTouchTarget).fillMaxHeight()) {
                Step(NzGlyph.ChevronUp, "Monter le titre", index > 0, Alignment.BottomCenter) { onMove(index, index - 1) }
                Step(NzGlyph.ChevronDown, "Descendre le titre", index < last, Alignment.TopCenter) { onMove(index, index + 1) }
            }
        }
        val playing = nzIsPlaying(row.key)
        Row(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .then(nzHold(onMore, label = "Plus d'actions pour ${row.title}"))
                // Said even when the row is cut by the list's edge.
                .semantics { contentDescription = "${row.title}, ${row.artists}" }
                .padding(start = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(NzSpacing.m),
        ) {
            NzRowSleeve(row = row, playing = playing, size = 44.dp)
            Column(modifier = Modifier.weight(1f)) {
                NzRowTitle(row = row, playing = playing)
                Text(
                    text = row.artists,
                    style = Sillon.type.rowSub,
                    color = colors.dim,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        NzIconButton(
            glyph = NzGlyph.MinusCircle,
            contentDescription = "Retirer ${row.title} de la playlist",
            onClick = onRemove,
            size = 24.dp,
            tint = colors.dim,
        )
    }
}

/**
 * One place up or down. The glyphs sit 32 dp apart as on the web, and each owns
 * its whole half of the row: 48 dp under a finger, never the neighbour's.
 */
@Composable
private fun ColumnScope.Step(
    glyph: NzGlyph,
    label: String,
    enabled: Boolean,
    side: Alignment,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .weight(1f)
            .fillMaxWidth()
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label }
            .padding(vertical = 10.dp),
        contentAlignment = side,
    ) {
        Icon(
            glyph = glyph,
            size = 20.dp,
            tint = Sillon.colors.dim.copy(alpha = if (enabled) 1f else 0.3f),
            contentDescription = null,
        )
    }
}

/**
 * The list's toolbar: the search box on its own line, then the sort and the
 * order (`.selwrap .sortsel` under 640 px). On a list the person only reads it
 * is `TrackBrowser.svelte`'s — the same search and sort, plus « Télécharger la
 * liste » (the server archives every Deezer title, `POST /api/download` in lots),
 * dimmed while its lots are sent.
 */
@Composable
private fun Toolbar(state: PlaylistModel.State, actions: PlaylistActions) {
    var sorting by remember { mutableStateOf(false) }
    NzListTools(
        query = state.query,
        onQuery = actions.query,
        placeholder = if (state.editable) "Rechercher dans la playlist…" else "Rechercher dans cette liste…",
        label = "Rechercher dans la playlist",
        sortName = "Trier par : ${state.sort.label}, " + if (state.descending) "décroissant" else "croissant",
        sorted = state.sort != PlaylistSort.Position || state.descending,
        onSort = { sorting = true },
    )
    NzSortSheet(
        visible = sorting,
        title = "Trier la playlist",
        options = PlaylistSort.entries.map { it to it.label },
        selected = state.sort,
        onPick = actions.sort,
        onDismiss = { sorting = false },
        reversed = state.descending,
        onReverse = actions.direction,
    )
}

@Composable
private fun Recommendations(
    state: PlaylistModel.State,
    actions: PlaylistActions,
    modifier: Modifier = Modifier,
) {
    val colors = Sillon.colors
    val recs = state.recs
    Column(
        modifier = modifier.fillMaxWidth().padding(vertical = NzSpacing.l),
        verticalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        // The rows below bring the list's own margins.
        val aside = Modifier.padding(horizontal = NzSpacing.l)
        Box(aside.fillMaxWidth().height(1.dp).background(colors.ln))
        Row(
            modifier = aside.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
        ) {
            Text("Titres recommandés", style = Sillon.type.titleSmall, color = colors.tx)
            Spacer(Modifier.weight(1f))
            if (recs is RecsUi.Ready && recs.tracks.size > 1) {
                NzButton(
                    text = "Tout ajouter",
                    onClick = actions.addAllRecommendations,
                    glyph = NzGlyph.Plus,
                    kind = NzButtonKind.Ghost,
                    enabled = !state.recsBusy,
                )
            }
        }
        when (recs) {
            is RecsUi.Failed -> Row(
                modifier = aside,
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
            ) {
                Text(
                    "Impossible de charger les suggestions.",
                    style = Sillon.type.bodySmall,
                    color = colors.dim,
                )
                NzButton(
                    text = "Réessayer",
                    onClick = actions.retryRecommendations,
                    glyph = NzGlyph.Refresh,
                    kind = NzButtonKind.Ghost,
                )
            }

            is RecsUi.Loading -> Text(
                "Recherche de suggestions…",
                modifier = aside,
                style = Sillon.type.bodySmall,
                color = colors.dim,
            )

            is RecsUi.Ready -> if (recs.tracks.isEmpty()) {
                Text(
                    "Pas de suggestion pour l'instant",
                    modifier = aside,
                    style = Sillon.type.bodySmall,
                    color = colors.dim,
                )
            } else {
                // Titles like any other: a tap plays, a long press opens the whole
                // menu, a swipe queues, the heart is there. Their « + » adds to
                // THIS playlist. No number: the sleeve stands on the heading's margin.
                Column(Modifier.padding(start = NzSpacing.s)) {
                    recs.tracks.forEach { track ->
                        PlaylistRow(
                            row = track,
                            onClick = { actions.playRecommendation(track) },
                            onMore = { actions.moreRecommendation(track) },
                            onSwipeQueue = { actions.queueNext(track) },
                            liked = fr.neezer.mobile.bridge.rememberLiked(track.key, state.likedOverride[track.key] ?: track.liked),
                            onLike = actions.like?.let { like -> { like(track) } },
                            onAdd = { actions.addRecommendation(track) },
                            addLabel = "Ajouter ${track.title} à la playlist",
                            canAdd = !state.recsBusy && track.key !in state.pendingRecs,
                        )
                    }
                }
            }

            RecsUi.Idle -> Text(
                "Recherche de suggestions…",
                modifier = aside,
                style = Sillon.type.bodySmall,
                color = colors.dim,
            )
        }
    }
}

/** How many rows a 600 dp viewport shows: what the window asks for per report. */
private const val VISIBLE_ROWS = 12

/** The `LazyColumn` items above row 0: the band. */
internal const val PLAYLIST_HEAD_ITEMS = 1

/**
 * The ROW range the window is told about: the lazy indices minus the header items
 * (audit MOBILEKT07-02), as many rows as the list really shows on a tall screen,
 * never fewer than [VISIBLE_ROWS].
 */
internal fun visibleRowRange(firstLazy: Int, shownItems: Int): Pair<Int, Int> {
    val from = (firstLazy - PLAYLIST_HEAD_ITEMS).coerceAtLeast(0)
    return from to from + maxOf(shownItems, VISIBLE_ROWS)
}
