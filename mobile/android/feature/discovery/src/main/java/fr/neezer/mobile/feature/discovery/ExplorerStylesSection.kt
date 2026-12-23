package fr.neezer.mobile.feature.discovery

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import fr.neezer.mobile.bridge.NzBridge
import fr.neezer.mobile.bridge.ScreenState
import fr.neezer.mobile.bridge.keptAfterFailure
import fr.neezer.mobile.bridge.pollBeat
import fr.neezer.mobile.designsystem.CoverImage
import fr.neezer.mobile.designsystem.Icon
import fr.neezer.mobile.designsystem.LoadFailed
import fr.neezer.mobile.designsystem.NzButton
import fr.neezer.mobile.designsystem.NzButtonKind
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzIconButton
import fr.neezer.mobile.designsystem.NzMinTouchTarget
import fr.neezer.mobile.designsystem.NzSheet
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.NzSwap
import fr.neezer.mobile.designsystem.NzAppear
import fr.neezer.mobile.designsystem.NzArt
import fr.neezer.mobile.designsystem.NzAppearOnMount
import fr.neezer.mobile.designsystem.NzDur
import fr.neezer.mobile.designsystem.NzEase
import fr.neezer.mobile.designsystem.NzSkeletonKind
import fr.neezer.mobile.designsystem.Skeleton
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.designsystem.nzBleed
import fr.neezer.mobile.designsystem.nzCount
import fr.neezer.mobile.designsystem.nzGroove
import fr.neezer.mobile.designsystem.nzItems
import uniffi.nz_ffi.Screens
import uniffi.nz_ffi.StationRowData

/**
 * Explorer's ten parent styles, as a block the Search screen places (lot MB14):
 * a style tile opens its genre station, its sheet runs one style's discovery.
 *
 * This is `components/ExplorerStyles.svelte` ported: the tiles are the styles
 * the person LISTENS to (never a leaf with no way in), the disc plays the
 * server's own genre radio, the sheet is one POST then a poll every two seconds,
 * and "Toutes les stations" is one `/flow/styles` for the whole tree. The
 * screen paints the kept styles first, so a warm open costs nothing.
 *
 * The [model] belongs to whoever HOLDS the section: Recherche passes the one it
 * keeps above its list ([rememberExplorerModel] in `SearchEntry`), because this
 * section is a `LazyColumn` item — disposed when the landing gives way to an
 * answer or scrolls out — and a model built here was rebuilt each time it came
 * back (one `/explorer/styles` more, the sheet's answers lost).
 */
@Composable
fun ExplorerStylesSection(
    modifier: Modifier = Modifier,
    model: ExplorerModel? = rememberExplorerModel(),
) {
    if (model == null) {
        Column(modifier.fillMaxWidth()) {
            Text(
                "La découverte par style n'est pas disponible : le noyau de l'application manque.",
                style = Sillon.type.bodySmall,
                color = Sillon.colors.dim,
                modifier = Modifier.padding(NzSpacing.m),
            )
        }
        return
    }

    LaunchedEffect(model) { model.show() }
    val state by model.state.collectAsState()

    // The poll and the busy countdown are the SCREEN's timers, never a core's
    // (docs/agents/mobile.md, "Hot reads"): a panel nobody looks at asks nothing.
    // The beat starts when the last request has ANSWERED (`asking` false): on a
    // slow link a GET is never sent behind one still in flight.
    LaunchedEffect(state.phase, state.asking, state.polls, state.picked?.name, state.level) {
        if (state.phase == ExplorerModel.Phase.Pending && !state.asking) {
            pollBeat(state.pollMs)
            model.poll()
        }
    }
    LaunchedEffect(state.phase, state.retryLeft) {
        if (state.phase == ExplorerModel.Phase.Busy && state.retryLeft > 0) {
            pollBeat(1_000)
            model.tick()
        }
    }

    ExplorerPreview(
        state = state,
        onOpen = model::chooseStyle,
        onStation = { name -> model.startStation(name) },
        onAllStations = model::openStations,
        onRetry = model::retry,
        modifier = modifier,
    )

    // The two sheets are WINDOWS of their own (`Dialog`, like the remote's and
    // the party's): this section is a row of Recherche's list, and a sheet
    // composed in place was drawn INSIDE that row — the veil over one row, the
    // list growing under it — instead of over the screen.
    if (state.picked != null) {
        Dialog(
            onDismissRequest = model::close,
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Box(Modifier.fillMaxSize()) { DiscoverSheet(model = model, state = state) }
        }
    }
    if (state.allOpen) {
        Dialog(
            onDismissRequest = model::closeStations,
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Box(Modifier.fillMaxSize()) { StationsSheet(model = model, state = state) }
        }
    }
}

/**
 * The Explorer model, built once for the composition that calls this — the
 * screen that OWNS the section, not the list row that draws it. `null` when the
 * app has no core.
 */
@Composable
fun rememberExplorerModel(): ExplorerModel? {
    val core = NzBridge.core
    val screens: Screens? = remember(core) { core?.screens() }
    val service = remember(screens) { screens?.let(::NzDiscoveryService) }
    val player = remember { DiscoveryPlayer.port() }
    val scope = rememberCoroutineScope()
    return remember(service, player, scope) {
        service?.let { ExplorerModel(it, player, scope) }
    }
}

/**
 * The section as a pure function of [state]: what a screenshot renders and what
 * [ExplorerStylesSection] shows, so the pictures prove the REAL layout with no
 * core behind it.
 */
@Composable
fun ExplorerPreview(
    state: ExplorerModel.State,
    onOpen: (uniffi.nz_ffi.StyleTileData) -> Unit,
    onStation: (String) -> Unit,
    onAllStations: () -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(NzSpacing.m)) {
        CompositionLocalProvider(LocalContentColor provides Sillon.colors.tx) {
        ExplorerHead(onAllStations = onAllStations)
        // The tile phase replaces in place (M7): the skeleton, the cause, the
        // empty note and the grid. The head stays outside (it is the section's
        // title, always painted).
        NzSwap(targetState = explorerPhase(state), label = "styles") { phase ->
            Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.m)) {
                when (phase) {
                    DISCOVERY_LOADING -> TilesSkeleton()
                    DISCOVERY_FAILED -> {
                        val failed = state.screen as? ScreenState.Failed
                        LoadFailed(
                            cause = failed?.cause.orEmpty(),
                            onRetry = onRetry,
                            title = "Impossible de charger tes styles",
                        )
                    }
                    DISCOVERY_EMPTY -> NzAppear(visible = true) {
                        Text(
                            if (state.data?.source == "none") {
                                "Ton historique d'écoute est encore vide."
                            } else {
                                "Aucun style analysé pour l'instant."
                            },
                            style = Sillon.type.bodySmall,
                            color = Sillon.colors.dim,
                        )
                    }
                    else -> {
                        TileGrid(
                            state = state,
                            onOpen = onOpen,
                            onStation = onStation,
                        )
                        if (state.stale) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
                                Text(
                                    "Liste enregistrée sur cet appareil — l'actualisation a échoué.",
                                    style = Sillon.type.bodySmall,
                                    color = Sillon.colors.dim,
                                )
                                NzButton(text = "Réessayer", kind = NzButtonKind.Ghost, onClick = onRetry)
                            }
                        }
                    }
                }
            }
        }
        }
    }
}

/** The tiles' four phases, as the [NzSwap] target. */
internal fun explorerPhase(state: ExplorerModel.State): String = when (val screen = state.screen) {
    is ScreenState.Loading -> DISCOVERY_LOADING
    is ScreenState.Failed -> DISCOVERY_FAILED
    is ScreenState.Ready -> if (state.tiles.isEmpty()) DISCOVERY_EMPTY else DISCOVERY_READY
}

/** The stations sheet's four phases (its own `allRows` read). */
private fun stationsPhase(state: ExplorerModel.State): String = when (val rows = state.allRows) {
    is ScreenState.Loading -> DISCOVERY_LOADING
    is ScreenState.Failed -> DISCOVERY_FAILED
    is ScreenState.Ready -> if (state.shownStations.isEmpty()) DISCOVERY_EMPTY else DISCOVERY_READY
}

/** The tiles' loading skeleton, for the phase test. */
internal const val EXPLORER_LOADING_TAG = "styles-chargement"

@Composable
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
private fun ExplorerHead(onAllStations: () -> Unit) {
    // The page's `.head`: ONE wrapping row, the section title then the bordered
    // door (`btn-ghost btn-sm`), space between, the door dropping under the title
    // when there is no room (« Parcourir par style » at 24 sp + the door is wider
    // than 360 dp). No lead line under the title: the screen is clear without it
    // (rule 5), and the web has none.
    androidx.compose.foundation.layout.FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        Text(
            DiscoveryCopy.EXPLORER_TITLE,
            style = Sillon.type.title,
            color = Sillon.colors.tx,
            modifier = Modifier
                .align(Alignment.CenterVertically)
                .padding(end = NzSpacing.m)
                .semantics { heading() },
        )
        NzButton(
            text = DiscoveryCopy.ALL_STATIONS,
            glyph = NzGlyph.Radio,
            kind = NzButtonKind.Secondary,
            onClick = onAllStations,
        )
    }
}

/**
 * A tile is a CARD with two actions, the page's own layout: the whole surface
 * opens the sheet, the 44 dp disc above it starts the station (`a button may not
 * hold another button`, hence the flat layers).
 */
@Composable
private fun TileGrid(
    state: ExplorerModel.State,
    onOpen: (uniffi.nz_ffi.StyleTileData) -> Unit,
    onStation: (String) -> Unit,
) {
    val colors = Sillon.colors
    val type = Sillon.type
    Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
        state.tiles.chunked(2).forEach { pair ->
            Row(horizontalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
                pair.forEach { tile ->
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(132.dp)
                            .clip(RoundedCornerShape(18.dp))
                            .background(colors.s1),
                    ) {
                        // `.art`: the sleeve that stands for the style, on its groove
                        // (`grooveBackground(name)`), the caption's band below. The
                        // sleeve is square and wider than the band: its middle shows.
                        BoxWithConstraints(
                            Modifier
                                .fillMaxSize()
                                .padding(bottom = 54.dp)
                                .clipToBounds()
                                .nzGroove(tile.name),
                            contentAlignment = Alignment.Center,
                        ) {
                            tile.picture?.let { url ->
                                CoverImage(
                                    url = url,
                                    sizeDp = maxWidth,
                                    modifier = Modifier.wrapContentSize(unbounded = true),
                                    shape = RectangleShape,
                                    seed = tile.name,
                                    art = null,
                                )
                            }
                        }
                        Column(
                            modifier = Modifier.align(Alignment.BottomStart).padding(NzSpacing.s),
                        ) {
                            Text(tile.name, style = type.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(tile.countLabel, style = type.mono, color = colors.dim)
                            Box(
                                Modifier
                                    .fillMaxWidth(tile.barPct.coerceIn(0u, 100u).toFloat() / 100f)
                                    .height(2.dp)
                                    .background(colors.acText),
                            )
                        }
                        Box(
                            Modifier
                                .matchParentSize()
                                .clip(RoundedCornerShape(18.dp))
                                .semantics {
                                    contentDescription = "Découvrir ${tile.name} — ${tile.countLabel}"
                                }
                                .clickable(
                                    role = androidx.compose.ui.semantics.Role.Button,
                                    onClick = { onOpen(tile) },
                                ),
                        )
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(end = 6.dp, bottom = 58.dp)
                                .size(44.dp)
                                .clip(CircleShape)
                                .background(colors.btn)
                                .clickable(
                                    role = androidx.compose.ui.semantics.Role.Button,
                                    onClick = { onStation(tile.name) },
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (state.stationBusy == tile.name) {
                                Text("…", style = type.label, color = colors.onbtn)
                            } else {
                                Icon(NzGlyph.Play, size = 18.dp, tint = colors.onbtn, contentDescription = "Lancer la station ${tile.name}")
                            }
                        }
                    }
                }
                if (pair.size == 1) {
                    Box(Modifier.weight(1f))
                }
            }
        }
    }
}

/** The discovery sheet: the breadth slider, « Découvrir », and the five answers. */
@Composable
internal fun DiscoverSheet(model: ExplorerModel, state: ExplorerModel.State) {
    val colors = Sillon.colors
    val type = Sillon.type
    val tile = state.picked ?: return
    NzSheet(visible = true, onDismiss = model::close) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(NzSpacing.l),
            verticalArrangement = Arrangement.spacedBy(NzSpacing.s),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("DÉCOUVERTE PAR STYLE", style = type.labelMono, color = colors.dim)
                    Text(tile.name, style = type.titleSmall, modifier = Modifier.semantics { heading() })
                    Text(
                        "${tile.countLabel} dans ton historique",
                        style = type.bodySmall,
                        color = colors.dim,
                    )
                }
                NzIconButton(glyph = NzGlyph.Close, contentDescription = "Fermer", onClick = model::close)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Niveau de découverte", style = type.label)
                Text(" · ", style = type.label, color = colors.dim)
                Text(state.aim?.name ?: "Équilibré", style = type.label)
            }
            LazyRow(
                modifier = Modifier.nzBleed(NzSpacing.pageX).fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = NzSpacing.pageX),
                horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs),
            ) {
                // An Int key, never the record's `UInt`: a lazy key must fit a
                // Bundle, and a boxed `UInt` crashed the app the moment a
                // style's panel opened (« Type of the key 1 is not supported »,
                // the device hunt on « Découvrir Ambient », run 46704195373).
                nzItems(state.levels, key = { it.level.toInt() }) { notch ->
                    NzButton(
                        text = notch.name,
                        kind = if (notch.level == state.level.toUInt()) NzButtonKind.Primary else NzButtonKind.Ghost,
                        onClick = { model.setLevel(notch.level.toInt()) },
                    )
                }
            }
            Text(state.aim?.hint.orEmpty(), style = type.bodySmall, color = colors.dim)
            DiscoverAction(model, state, tile.name)
            // One place for the answer: the rows found so far stay while the rest
            // is listened to, a cause replaces them in place (M7).
            NzSwap(targetState = discoverPhase(state), label = "decouverte") { phase ->
                Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
                    when (phase) {
                        DISCOVER_BUSY -> {
                            Text(state.cause.ifEmpty { "Le serveur est occupé." }, style = type.body)
                            Text(state.busyWait, style = type.label, color = colors.dim)
                            NzButton(text = "Réessayer", kind = NzButtonKind.Ghost, onClick = model::retryDiscover)
                        }

                        DISCOVER_ERROR -> {
                            Text(state.cause, style = type.body)
                            NzButton(text = "Réessayer", kind = NzButtonKind.Ghost, onClick = model::retryDiscover)
                        }

                        DISCOVER_EMPTY -> {
                            Text("Aucune playlist ne correspond à ${tile.name} à ce niveau.", style = type.body)
                            if (state.level < 5) {
                                NzButton(
                                    text = "Essayer un niveau plus large",
                                    kind = NzButtonKind.Ghost,
                                    onClick = model::widen,
                                )
                            }
                        }

                        DISCOVER_WAITING -> Skeleton(kind = NzSkeletonKind.List, count = 3)

                        DISCOVER_ROWS -> LazyColumn(
                            modifier = Modifier.heightIn(max = 320.dp),
                            contentPadding = PaddingValues(vertical = NzSpacing.xs),
                            verticalArrangement = Arrangement.spacedBy(NzSpacing.s),
                        ) {
                            nzItems(state.playlists, key = { it.id }) { playlist ->
                                NzAppearOnMount {
                                    PlaylistRow(playlist, onPlay = { model.playPlaylist(playlist) })
                                }
                            }
                        }

                        else -> Unit
                    }
                }
            }
        }
    }
}

private const val DISCOVER_IDLE = "idle"
private const val DISCOVER_WAITING = "waiting"
private const val DISCOVER_ROWS = "rows"
private const val DISCOVER_EMPTY = "empty"
private const val DISCOVER_BUSY = "busy"
private const val DISCOVER_ERROR = "error"

private fun discoverPhase(state: ExplorerModel.State): String = when (state.phase) {
    ExplorerModel.Phase.Busy -> DISCOVER_BUSY
    ExplorerModel.Phase.Error -> DISCOVER_ERROR
    ExplorerModel.Phase.Empty -> DISCOVER_EMPTY
    ExplorerModel.Phase.Pending -> if (state.playlists.isEmpty()) DISCOVER_WAITING else DISCOVER_ROWS
    ExplorerModel.Phase.Ready -> DISCOVER_ROWS
    ExplorerModel.Phase.Idle -> DISCOVER_IDLE
}

/**
 * « Découvrir », and the progress it becomes, in ONE box of the same height: the
 * sheet does not move when one takes the other's place.
 */
@Composable
private fun DiscoverAction(model: ExplorerModel, state: ExplorerModel.State, style: String) {
    val colors = Sillon.colors
    val type = Sillon.type
    NzSwap(
        targetState = state.phase == ExplorerModel.Phase.Pending,
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
        label = "decouvrir",
    ) { running ->
        if (running == true) {
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
            ) {
                Text(
                    state.progressLabel,
                    style = type.label,
                    color = colors.dim,
                    modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                )
                NzButton(text = "Annuler", kind = NzButtonKind.Ghost, onClick = model::cancel)
            }
            val at by animateFloatAsState(state.progress, Sillon.motion.displace(NzDur.Sheet, NzEase.Enter), label = "avance")
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(3.dp)
                    .clip(CircleShape)
                    .background(colors.ln)
                    .semantics {
                        contentDescription = "Découverte de $style"
                        progressBarRangeInfo = ProgressBarRangeInfo(state.progress, 0f..1f)
                    }
                    // Drawn, never measured: a step of the bar costs no layout.
                    .drawBehind { drawRect(colors.ac, size = size.copy(width = size.width * at)) },
            )
        } else {
            NzButton(
                text = "Découvrir",
                glyph = NzGlyph.Search,
                onClick = model::discover,
                enabled = state.phase != ExplorerModel.Phase.Busy,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun PlaylistRow(playlist: PlaylistTracks, onPlay: () -> Unit) {
    val colors = Sillon.colors
    val type = Sillon.type
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        CoverImage(url = playlist.cover, sizeDp = 52.dp, seed = playlist.id, art = NzArt.Playlist)
        Column(Modifier.weight(1f)) {
            Text(playlist.title, style = type.body, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(playlist.countLabel, style = type.label, color = colors.dim, maxLines = 1)
        }
        NzButton(
            text = "Lire",
            glyph = NzGlyph.Play,
            onClick = onPlay,
            enabled = playlist.trackCount > 0,
        )
    }
}

/** "Toutes les stations": the kept list first, one `/flow/styles`, then a search. */
@Composable
private fun StationsSheet(model: ExplorerModel, state: ExplorerModel.State) {
    val colors = Sillon.colors
    val type = Sillon.type
    NzSheet(visible = true, onDismiss = model::closeStations) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(NzSpacing.l),
            verticalArrangement = Arrangement.spacedBy(NzSpacing.s),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("STATIONS", style = type.labelMono, color = colors.dim)
                    Text(
                        DiscoveryCopy.ALL_STATIONS,
                        style = type.titleSmall,
                        modifier = Modifier.semantics { heading() },
                    )
                    if (state.allRows is ScreenState.Ready) {
                        val count = state.allRows.data.size
                        Text(
                            nzCount(count, "style"),
                            style = type.bodySmall,
                            color = colors.dim,
                        )
                    }
                }
                NzIconButton(glyph = NzGlyph.Close, contentDescription = "Fermer", onClick = model::closeStations)
            }
            SearchField(
                query = state.allQuery,
                onQuery = model::searchStations,
                placeholder = "Chercher un style",
            )
            // The station list's phase replaces in place (M7), like the tiles.
            NzSwap(targetState = stationsPhase(state), label = "stations") { phase ->
                Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
                    when (phase) {
                        DISCOVERY_LOADING -> Text("Chargement des stations…", style = type.bodySmall, color = colors.dim)
                        DISCOVERY_FAILED -> {
                            val failed = state.allRows as? ScreenState.Failed
                            Text("Impossible de charger les stations (${failed?.cause.orEmpty()}).", style = type.body)
                            NzButton(text = "Réessayer", kind = NzButtonKind.Ghost, onClick = model::loadStations)
                        }

                        DISCOVERY_EMPTY -> NzAppear(visible = true) {
                            Text(
                                if (state.allQuery.isBlank()) {
                                    "Aucun style analysé ne correspond à ta bibliothèque."
                                } else {
                                    "Aucun style analysé ne correspond à cette recherche."
                                },
                                style = type.body,
                            )
                        }

                        else -> {
                            val shown: List<StationRowData> = state.shownStations
                            LazyColumn(
                                modifier = Modifier.heightIn(max = 360.dp),
                                verticalArrangement = Arrangement.spacedBy(NzSpacing.xs),
                            ) {
                                nzItems(shown, key = { it.name }) { row ->
                                    StationRowView(
                                        row = row,
                                        busy = state.stationBusy == row.name,
                                        onPlay = { model.startStation(row.name, fromSheet = true) },
                                    )
                                }
                            }
                            if (state.allRows.keptAfterFailure) {
                                Text(
                                    "Liste gardée sur cet appareil — l'actualisation a échoué.",
                                    style = type.bodySmall,
                                    color = colors.dim,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StationRowView(row: StationRowData, busy: Boolean, onPlay: () -> Unit) {
    val colors = Sillon.colors
    val type = Sillon.type
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = NzMinTouchTarget),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        Column(Modifier.weight(1f)) {
            Text(row.name, style = type.body, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                (row.parent?.let { "$it · " } ?: "") + row.countLabel,
                style = type.label,
                color = colors.dim,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        NzButton(
            text = if (busy) "…" else "Station",
            glyph = NzGlyph.Play,
            onClick = onPlay,
            enabled = !busy,
        )
    }
}

@Composable
private fun TilesSkeleton() {
    val colors = Sillon.colors
    Column(
        modifier = Modifier.testTag(EXPLORER_LOADING_TAG),
        verticalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        repeat(3) {
            Row(horizontalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
                repeat(2) {
                    Box(
                        Modifier
                            .weight(1f)
                            .height(112.dp)
                            .clip(RoundedCornerShape(18.dp))
                            .background(colors.s1),
                    )
                }
            }
        }
    }
}
