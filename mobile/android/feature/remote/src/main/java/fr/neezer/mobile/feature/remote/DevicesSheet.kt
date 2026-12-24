package fr.neezer.mobile.feature.remote

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import fr.neezer.mobile.designsystem.Icon
import fr.neezer.mobile.designsystem.NzButton
import fr.neezer.mobile.designsystem.NzButtonKind
import fr.neezer.mobile.designsystem.NzDur
import fr.neezer.mobile.designsystem.NzEase
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzIconButton
import fr.neezer.mobile.designsystem.NzMinTouchTarget
import fr.neezer.mobile.designsystem.NzQr
import fr.neezer.mobile.designsystem.NzSegmented
import fr.neezer.mobile.designsystem.NzSheetWindow
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.NzSwap
import fr.neezer.mobile.designsystem.Sillon
import uniffi.nz_ffi.AppLink
import uniffi.nz_ffi.RemoteDevice
import uniffi.nz_ffi.RemoteScreen
import uniffi.nz_ffi.resolveLink

/**
 * « Appareils » — `DevicesSheet.svelte`, ported: the players open on this
 * account, one tap takes control of one and shows what IT plays, one tap comes
 * back to this phone. Its two doors are « Diffuser sur un écran »
 * (`ScreenSheet.svelte`, the sheet's other page) and lending this player by a
 * link ([RemoteSheet]).
 */
@Composable
fun DevicesSheet(
    visible: Boolean,
    model: DevicesModel,
    driving: String?,
    /** This phone's queue has something to send to an empty screen. */
    hasQueue: Boolean,
    onDismiss: () -> Unit,
    onDriving: () -> Unit,
    onLend: () -> Unit,
    onShare: (String) -> Unit,
    onCopy: (String) -> Unit,
) {
    NzSheetWindow(visible = visible, onDismiss = onDismiss) {
        DevicesPages(model, driving, hasQueue, onDismiss, onDriving, onLend, onShare, onCopy)
    }
}

/** What the sheet holds, without its window: what a golden draws. */
@Composable
internal fun DevicesPages(
    model: DevicesModel,
    driving: String?,
    hasQueue: Boolean,
    onDismiss: () -> Unit,
    onDriving: () -> Unit,
    onLend: () -> Unit,
    onShare: (String) -> Unit,
    onCopy: (String) -> Unit,
) {
    val state by model.state.collectAsState()
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
        NzSwap(
            targetState = state.casting,
            label = "devices-page",
            modifier = Modifier
                .widthIn(max = 600.dp)
                .fillMaxWidth()
                .heightIn(max = 620.dp)
                .verticalScroll(rememberScrollState()),
        ) { casting ->
            if (casting == true) {
                ScreenPage(
                    state = state,
                    model = model,
                    driving = driving,
                    hasQueue = hasQueue,
                    onDriving = onDriving,
                    onShare = onShare,
                    onCopy = onCopy,
                )
            } else {
                DevicesPage(
                    state = state,
                    model = model,
                    driving = driving,
                    onDismiss = onDismiss,
                    onDriving = onDriving,
                    onLend = onLend,
                )
            }
        }
    }
}

@Composable
private fun PageTitle(title: String, modifier: Modifier = Modifier) {
    Text(
        text = title,
        style = Sillon.type.title,
        color = Sillon.colors.tx,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier.semantics { heading() },
    )
}

@Composable
private fun DevicesPage(
    state: DevicesModel.State,
    model: DevicesModel,
    driving: String?,
    onDismiss: () -> Unit,
    onDriving: () -> Unit,
    onLend: () -> Unit,
) {
    var naming by remember { mutableStateOf(false) }
    var draft by remember { mutableStateOf("") }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(NzSpacing.xs)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            PageTitle("Appareils", Modifier.weight(1f))
            NzIconButton(glyph = NzGlyph.Close, contentDescription = "Fermer", onClick = onDismiss)
        }
        // This phone first, always in its place.
        if (naming) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val keep = {
                    naming = false
                    if (draft.trim() != state.name) model.rename(draft.trim())
                }
                Box(Modifier.weight(1f)) {
                    NzLabelField(
                        value = draft,
                        onValueChange = { draft = it },
                        placeholder = "Nom de cet appareil",
                        onDone = keep,
                        description = "Nom de cet appareil",
                    )
                }
                NzIconButton(glyph = NzGlyph.Check, contentDescription = "Enregistrer le nom", onClick = keep)
            }
        } else {
            DeviceRow(
                glyph = NzGlyph.Smartphone,
                name = state.name.ifBlank { "Cet appareil" },
                line = if (driving == null) "Cet appareil" else "Revenir sur cet appareil",
                on = driving == null,
                onClick = if (driving == null) null else {
                    {
                        model.comeBack()
                        onDismiss()
                    }
                },
            ) {
                NzIconButton(
                    glyph = NzGlyph.Edit,
                    contentDescription = "Renommer cet appareil",
                    onClick = {
                        draft = state.name
                        naming = true
                    },
                    size = 17.dp,
                    tint = Sillon.colors.dim,
                )
            }
        }
        state.rows.forEach { row ->
            androidx.compose.runtime.key(row.device) {
                val on = driving != null && row.name == driving
                DeviceRow(
                    glyph = glyphOf(row),
                    name = row.name,
                    line = lineOf(row),
                    on = on,
                    live = row.playing,
                    busy = state.going == row.device,
                    onClick = { if (on) onDriving() else model.drive(row, onDriving) },
                ) {
                    if (row.kind == "cast") {
                        NzIconButton(
                            glyph = NzGlyph.Settings,
                            contentDescription = "Lien, affichage et qualité de ${row.name}",
                            onClick = { model.cast(row.id) },
                            size = 17.dp,
                            tint = Sillon.colors.dim,
                        )
                    }
                }
            }
        }
        val failure = state.failure
        if (failure != null) {
            Text(failure, style = Sillon.type.bodySmall, color = Sillon.colors.dim)
        } else if (state.loaded && state.rows.isEmpty()) {
            Text(
                "Aucun autre appareil ouvert",
                style = Sillon.type.bodySmall,
                color = Sillon.colors.dim,
                modifier = Modifier.padding(NzSpacing.m),
            )
        }
        Door(NzGlyph.Cast, "Diffuser sur un écran") { model.cast() }
        Door(NzGlyph.Link, "Prêter ce lecteur par un lien", onLend)
    }
}

private fun glyphOf(row: RemoteDevice): NzGlyph = when {
    row.kind == "cast" -> NzGlyph.Cast
    row.kind == "app" || row.name.contains("Android") || row.name.contains("iOS") -> NzGlyph.Smartphone
    else -> NzGlyph.Monitor
}

/** The second line of a row, word for word the web's. */
internal fun lineOf(row: RemoteDevice): String = when {
    row.driver != null -> "Piloté par ${row.driver}"
    row.kind == "cast" && !row.online -> "En attente de l'écran"
    row.title.isNotBlank() -> if (row.artists.isBlank()) row.title else "${row.title} · ${row.artists}"
    row.kind == "cast" -> "Prêt"
    else -> "À l'arrêt"
}

@Composable
private fun DeviceRow(
    glyph: NzGlyph,
    name: String,
    line: String,
    on: Boolean,
    onClick: (() -> Unit)?,
    live: Boolean = false,
    busy: Boolean = false,
    end: @Composable () -> Unit,
) {
    val colors = Sillon.colors
    val shape = RoundedCornerShape(14.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (on) colors.s2 else colors.s1, shape)
            .then(if (onClick == null) Modifier else Modifier.clickable(role = Role.Button, enabled = !busy) { onClick() })
            .heightIn(min = 64.dp)
            .padding(start = NzSpacing.m)
            .semantics { contentDescription = "$name, $line" },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.m),
    ) {
        Icon(glyph, size = 22.dp, tint = if (on || live) colors.acText else colors.dim)
        Column(Modifier.weight(1f)) {
            Text(name, style = Sillon.type.label, color = colors.tx, maxLines = 1, overflow = TextOverflow.Ellipsis)
            NzSwap(targetState = if (busy) "Connexion…" else line, label = "device-line") { said ->
                Text(
                    "$said",
                    style = Sillon.type.bodySmall,
                    color = colors.dim,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        end()
    }
}

@Composable
private fun Door(glyph: NzGlyph, text: String, onClick: () -> Unit) {
    val colors = Sillon.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 52.dp)
            .padding(horizontal = NzSpacing.m),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.m),
    ) {
        Icon(glyph, size = 18.dp, tint = colors.dim)
        Text(text, style = Sillon.type.body, color = colors.tx, modifier = Modifier.weight(1f))
        Icon(NzGlyph.ChevronRight, size = 17.dp, tint = colors.dim)
    }
}

// -- « Diffuser » ---------------------------------------------------------------

private val VIEWS = listOf("title" to "Titre", "next" to "Suivants", "animation" to "Animation")
private val QUALITIES =
    listOf("FLAC" to "FLAC", "OPUS_320" to "Haute", "OPUS_192" to "Bonne", "OPUS_128" to "Éco")

@Composable
private fun ScreenPage(
    state: DevicesModel.State,
    model: DevicesModel,
    driving: String?,
    hasQueue: Boolean,
    onDriving: () -> Unit,
    onShare: (String) -> Unit,
    onCopy: (String) -> Unit,
) {
    val colors = Sillon.colors
    val screen = state.screen
    var code by remember { mutableStateOf("") }
    LaunchedEffect(screen?.id) { code = "" }
    var scanning by remember { mutableStateOf(false) }
    if (scanning) {
        QrScanner(
            title = "Scanner le code de l'écran",
            wrong = "Ce n'est pas le code d'un écran",
            read = { said ->
                val link = runCatching { resolveLink(said) }.getOrNull() as? AppLink.Screen
                link?.let { model.pair(it.code) }
                link != null
            },
            onClose = { scanning = false },
        )
    }
    Column(
        Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(NzSpacing.m),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            NzIconButton(glyph = NzGlyph.ChevronLeft, contentDescription = "Retour aux appareils", onClick = model::back)
            Column(Modifier.weight(1f)) {
                PageTitle(if (screen != null && (screen.online || screen.loaded)) screen.name else "Diffuser", Modifier.focusable())
                NzSwap(
                    targetState = when {
                        screen == null -> ""
                        screen.online -> "Écran connecté"
                        else -> "En attente de l'écran"
                    },
                    label = "screen-state",
                ) { said ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        if ("$said".isNotEmpty()) {
                            Box(
                                Modifier
                                    .size(8.dp)
                                    .background(if (screen?.online == true) colors.acMark else colors.dim, CircleShape),
                            )
                        }
                        Text("$said", style = Sillon.type.bodySmall, color = colors.dim)
                    }
                }
            }
        }
        val failure = state.failure
        if (failure != null) {
            Text(failure, style = Sillon.type.bodySmall, color = colors.dim)
            NzButton(text = "Réessayer", glyph = NzGlyph.Refresh, onClick = { model.cast() })
            return@Column
        }
        // Its place is kept while the link is made.
        Box(Modifier.size(172.dp).clip(RoundedCornerShape(14.dp)).background(androidx.compose.ui.graphics.Color.White)) {
            if (screen != null) {
                NzQr(
                    link = screen.url,
                    size = 150.dp,
                    description = "QR code du lien",
                    modifier = Modifier.align(Alignment.Center),
                )
            }
        }
        // The space above the code row folds with it: a gap of the column would go
        // in one frame at the end.
        Column(Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
                NzButton(
                    text = "Partager",
                    glyph = NzGlyph.Share,
                    kind = NzButtonKind.Secondary,
                    enabled = screen != null,
                    onClick = { screen?.let { onShare("Ouvre ce lien sur l'écran qui jouera la musique : ${it.url}") } },
                    modifier = Modifier.weight(1f),
                )
                NzButton(
                    text = "Copier",
                    glyph = NzGlyph.Copy,
                    kind = NzButtonKind.Secondary,
                    enabled = screen != null,
                    onClick = { screen?.let { onCopy(it.url) } },
                    modifier = Modifier.weight(1f),
                )
            }
            val motion = Sillon.motion
            val room = motion.tween<IntSize>(NzDur.Base, NzEase.Standard)
            AnimatedVisibility(
                visible = screen?.online != true,
                enter = if (motion.moves) fadeIn(motion.tween(NzDur.Base, NzEase.Enter)) + expandVertically(room) else EnterTransition.None,
                exit = if (motion.moves) fadeOut(motion.tween(NzDur.Fast, NzEase.Exit)) + shrinkVertically(room) else ExitTransition.None,
            ) {
                Column(
                    Modifier.fillMaxWidth().padding(top = NzSpacing.m),
                    verticalArrangement = Arrangement.spacedBy(NzSpacing.xs),
                ) {
                    Label("Sur une télé : ${televisionAddress(screen)}")
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) {
                            NzLabelField(
                                value = code,
                                onValueChange = { code = it.uppercase() },
                                placeholder = "Code affiché",
                                onDone = { model.pair(code) },
                                description = "Code affiché par la télé",
                            )
                        }
                        NzIconButton(
                            glyph = NzGlyph.Check,
                            contentDescription = "Relier cet écran",
                            onClick = { model.pair(code) },
                            enabled = !state.pairing && code.count { it.isLetterOrDigit() } == DevicesModel.CODE,
                        )
                    }
                    NzButton(
                        text = "Scanner le code",
                        glyph = NzGlyph.Scan,
                        kind = NzButtonKind.Secondary,
                        enabled = !state.pairing,
                        onClick = { scanning = true },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
        Choice("Affichage", VIEWS, screen?.view) { model.set(view = it) }
        Choice("Qualité", QUALITIES, screen?.quality) { model.set(quality = it) }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
            NzButton(
                text = "Arrêter",
                kind = NzButtonKind.Ghost,
                enabled = screen != null,
                onClick = model::cut,
            )
            val bring = screen != null && !screen.loaded && hasQueue && driving == null
            NzButton(
                text = if (bring) "Y lancer ma file" else "Piloter",
                glyph = if (bring) NzGlyph.Play else NzGlyph.Remote,
                enabled = screen != null && (screen.online || screen.loaded) && state.going == null,
                onClick = { model.driveScreen(bring, onDriving) },
                modifier = Modifier.weight(1f),
            )
        }
    }
}

/** What to type on a television: this server's address, then `/tv`. */
internal fun televisionAddress(screen: RemoteScreen?): String =
    screen?.url.orEmpty().substringAfter("://").substringBefore("/cast/") + "/tv"

@Composable
private fun Label(text: String) {
    Text(text, style = Sillon.type.bodySmall, color = Sillon.colors.dim, maxLines = 2, overflow = TextOverflow.Ellipsis)
}

@Composable
private fun Choice(label: String, options: List<Pair<String, String>>, held: String?, onPick: (String) -> Unit) {
    Column(Modifier.fillMaxWidth().heightIn(min = NzMinTouchTarget), verticalArrangement = Arrangement.spacedBy(NzSpacing.xs)) {
        Label(label)
        NzSegmented(
            options = options.map { it.second },
            selectedIndex = options.indexOfFirst { it.first == held },
            onSelect = { onPick(options[it].first) },
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
