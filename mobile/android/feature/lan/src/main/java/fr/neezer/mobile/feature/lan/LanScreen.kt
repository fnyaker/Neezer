package fr.neezer.mobile.feature.lan

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.LifecycleStartEffect
import fr.neezer.mobile.designsystem.NzEase
import fr.neezer.mobile.designsystem.NzDur
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.animation.fadeOut
import androidx.compose.animation.fadeIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.style.TextOverflow
import androidx.core.content.ContextCompat
import fr.neezer.mobile.bridge.NzNavigator
import fr.neezer.mobile.bridge.ScreenState
import fr.neezer.mobile.designsystem.Icon
import fr.neezer.mobile.designsystem.NzButton
import fr.neezer.mobile.designsystem.NzButtonKind
import fr.neezer.mobile.designsystem.NzCard
import fr.neezer.mobile.designsystem.NzChip
import fr.neezer.mobile.designsystem.NzAppear
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.NzSwap
import fr.neezer.mobile.designsystem.NzSwitch
import fr.neezer.mobile.designsystem.NzToasts
import fr.neezer.mobile.designsystem.Sillon
import kotlinx.coroutines.launch
import uniffi.nz_ffi.LanDeviceFfi
import uniffi.nz_ffi.LanFriendFfi
import uniffi.nz_ffi.LanPeerFfi
import uniffi.nz_ffi.LanPlaylistFfi
import uniffi.nz_ffi.LanSettingsFfi
import uniffi.nz_ffi.LanSnapshotFfi
import uniffi.nz_ffi.LanStateFfi

/**
 * « Appareils à proximité » (lot LN14): the two switches, the tolerated
 * qualities, the devices seen now, my enrolled devices, my trusted friends and
 * the advanced port/key line — the note's *Screens and Réglages*, on a phone.
 *
 * It is drawn in two places from ONE body: Réglages' own category (MB16's
 * extension point, [LanSettingsSection]) and the route `Routes.Lan`
 * ([LanEntry]), which is what a deep link or a future link opens. Nothing is
 * duplicated: a second copy would drift (MB16's rule for hosted sections).
 *
 * French copy, glyphs through the design system, no emoji, and every control
 * labelled for TalkBack. A switch's label sits on its own line and is repeated as
 * the control's `contentDescription` — inside a weighted Row an inline label
 * squeezes the row (MB16 measured it).
 */
@Composable
fun LanSettingsSection(
    modifier: Modifier = Modifier,
    model: LanModel? = null,
) {
    val host = rememberLanModel(model)
    val state by host.state.collectAsState()
    LaunchedEffect(host) { host.start() }

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(NzSpacing.m)) {
        val snapshot = state.snapshot
        if (snapshot != null && snapshot.state == LanStateFfi.Unsupported) {
            // Switched off by an administrator, or an older server: the node
            // stays off either way. An administrator keeps the switch that
            // turns it back on (`LanSettings.svelte` « Réactivable dans
            // « Serveur » »).
            val server = (state.server as? ScreenState.Ready)?.data
            LanCard(
                title = if (server?.enabled == false) "Échange entre appareils désactivé" else "Échange entre appareils",
                subtitle = if (server?.enabled == false) "" else stateText(LanStateFfi.Unsupported),
            ) {}
            if (state.server != null) ServerCard(host, state)
            return@Column
        }
        val settings = state.settings
        if (settings == null) {
            Text(
                text = "L'échange entre appareils n'est pas disponible : le noyau de l'application n'a pas démarré.",
                style = Sillon.type.bodySmall,
                color = Sillon.colors.dim,
            )
            return@Column
        }

        ExchangeCard(host, settings, snapshot)
        if (settings.enabled) {
            SeenCard(state)
            MyDevicesCard(host, state.devices)
            FriendsCard(host, state)
            AdvancedCard(host, state, settings, snapshot)
        }
        if (state.server != null) ServerCard(host, state)
        state.notice?.let { cause ->
            CauseLine(cause = cause, onDismiss = host::dismissNotice)
        }
        Spacer(Modifier.height(NzSpacing.s))
    }
}

/** The route's own screen: the section, under the shell's title bar. */
@Composable
fun LanEntry(nav: NzNavigator, modifier: Modifier = Modifier) {
    androidx.compose.foundation.layout.Box(
        modifier = modifier
            .fillMaxSize()
            .background(fr.neezer.mobile.designsystem.nzPageGround())
            .verticalScroll(rememberScrollState()),
    ) {
        LanSettingsScreenBody(nav)
    }
}

/**
 * The route's body: what the standalone screen draws. Kept apart so the
 * instrumented capture can render exactly it without a `NavHost`.
 */
@Composable
internal fun LanSettingsScreenBody(nav: NzNavigator) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = NzSpacing.pageX, vertical = NzSpacing.l),
        verticalArrangement = Arrangement.spacedBy(NzSpacing.m),
    ) {
        LanSettingsSection()
    }
}

// -- the cards ---------------------------------------------------------------

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun ExchangeCard(host: LanModel, settings: LanSettingsFfi, snapshot: LanSnapshotFfi?) {
    LanCard(
        title = "Échange entre appareils",
        subtitle = snapshot?.let { stateText(it.state) }.orEmpty(),
    ) {
        SwitchLine(
            label = "Échanger avec mes appareils à proximité",
            checked = settings.enabled,
            onChange = host::setEnabled,
            tag = "lan-enabled",
        )
        if (!settings.enabled) return@LanCard
        LocalNetworkPermissionLine(enabled = true)
        SwitchLine(
            label = "Partager mes sons",
            checked = settings.serve,
            onChange = host::setServe,
            tag = "lan-serve",
        )
        Text(text = "Qualités tolérées", style = Sillon.type.label, color = Sillon.colors.tx)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs)) {
            TOLERATED_CHOICES.forEach { (id, label) ->
                NzChip(
                    text = label,
                    selected = id in settings.tolerated,
                    onClick = { host.toggleTolerated(id) },
                    modifier = Modifier.semantics {
                        contentDescription = "Qualité tolérée $label, " +
                            if (id in settings.tolerated) "acceptée" else "refusée"
                    },
                )
            }
        }
    }
}

@Composable
private fun SeenCard(state: LanModel.State) {
    val snapshot = state.snapshot
    val peers = snapshot?.peers.orEmpty()
    val transfers = snapshot?.transfers.orEmpty()
    // S7's rule, on the phone: a peer that ARRIVES gets one 140 ms appearance
    // (M6 — a status); the peers the card opened with animate nothing (M4).
    val openingIds = remember { peers.map { it.devicePub }.toSet() }
    LanCard(
        title = "Appareils vus maintenant",
        subtitle = when {
            peers.isEmpty() -> "Aucun appareil connecté pour l'instant."
            peers.size == 1 -> "1 appareil authentifié sur ce Wi-Fi."
            else -> "${peers.size} appareils authentifiés sur ce Wi-Fi."
        },
    ) {
        if (peers.isEmpty()) {
            // The card's line says it already; the cause comes only once the search ran dry.
            if (state.showNoPeerHint) Text(
                text = NO_PEER_HINT,
                style = Sillon.type.bodySmall,
                color = Sillon.colors.dim,
                modifier = Modifier.testTag("lan-no-peer"),
            )
        }
        peers.forEach { peer ->
            var shown by remember(peer.devicePub) { mutableStateOf(peer.devicePub in openingIds) }
            LaunchedEffect(peer.devicePub) { shown = true }
            NzAppear(visible = shown) { PeerRow(peer) }
        }
        transfers.forEach { transfer ->
            Text(text = transferText(transfer), style = Sillon.type.bodySmall, color = Sillon.colors.dim)
        }
        snapshot?.failures?.take(3)?.forEach { failure ->
            Text(
                text = "${failure.what} : ${failure.cause}",
                style = Sillon.type.bodySmall,
                color = Sillon.colors.dim,
            )
        }
    }
}

/** Which of a card's three phases is drawn: the phase names the swap (M15). */
private enum class CardPhase { Loading, Failed, Ready }

private fun phaseOf(state: ScreenState<*>): CardPhase = when (state) {
    is ScreenState.Loading -> CardPhase.Loading
    is ScreenState.Failed -> CardPhase.Failed
    is ScreenState.Ready -> CardPhase.Ready
}

@Composable
private fun PeerRow(peer: LanPeerFfi) {
    Row(
        modifier = Modifier.fillMaxWidth().semantics {
            contentDescription = "${peer.name.ifBlank { platformText(peer.platform) }}, " +
                "${relationText(peer.own)}, ${signalText(peer)}"
        },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        Icon(glyph = relationGlyph(peer.own), size = 18.dp, tint = Sillon.colors.dim)
        Column(Modifier.weight(1f)) {
            Text(
                text = peer.name.ifBlank { platformText(peer.platform) },
                style = Sillon.type.body,
                color = Sillon.colors.tx,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "${relationText(peer.own)} · ${signalText(peer)} · ${peerDetailText(peer)}",
                style = Sillon.type.bodySmall,
                color = Sillon.colors.dim,
            )
        }
    }
}

@Composable
private fun MyDevicesCard(host: LanModel, devices: ScreenState<List<LanDeviceFfi>>) {
    LanCard(
        title = "Mes appareils",
        count = (devices as? ScreenState.Ready)?.data?.count { it.revoked == null },
    ) {
        // The three phases replace in place (M7): the list fades in over 140 ms
        // with 4 dp of rise, and a failure arrives the same way — no pop, no exit.
        // The swap's key is the PHASE, so a refresh of the same phase draws
        // without animating (M6).
        NzSwap(targetState = phaseOf(devices), label = "lan-devices") { _ ->
            when (devices) {
                is ScreenState.Loading -> Text("Chargement…", style = Sillon.type.bodySmall, color = Sillon.colors.dim)
                is ScreenState.Failed -> CauseLine(cause = devices.cause, onRetry = devices.retry)
                is ScreenState.Ready -> {
                    if (devices.data.isEmpty()) {
                        Text(
                            text = "Aucun appareil inscrit pour l'instant.",
                            style = Sillon.type.bodySmall,
                            color = Sillon.colors.dim,
                        )
                    }
                    // Bounded: a device replaced every year leaves its row for ever.
                    val (gone, live) = devices.data.partition { it.revoked != null }
                    Bounded(live, "appareils") { device -> DeviceRow(host, device) }
                    if (gone.isNotEmpty()) {
                        var open by rememberSaveable { mutableStateOf(false) }
                        NzButton(
                            text = if (gone.size > 1) "${gone.size} appareils révoqués ou expirés" else "1 appareil révoqué ou expiré",
                            onClick = { open = !open },
                            kind = NzButtonKind.Ghost,
                            glyph = if (open) NzGlyph.ChevronUp else NzGlyph.ChevronDown,
                        )
                        AnimatedVisibility(
                            visible = open,
                            enter = fadeIn(Sillon.motion.fast()),
                            exit = fadeOut(Sillon.motion.tween(NzDur.Fast, NzEase.Exit)),
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
                                gone.forEach { device -> DeviceRow(host, device) }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** The first rows, and the rest on demand. */
@Composable
private fun <T> Bounded(rows: List<T>, what: String, row: @Composable (T) -> Unit) {
    var every by rememberSaveable { mutableStateOf(false) }
    (if (every) rows else rows.take(FEW)).forEach { row(it) }
    if (rows.size > FEW && !every) {
        NzButton(
            text = "Voir les ${rows.size} $what",
            onClick = { every = true },
            kind = NzButtonKind.Ghost,
            glyph = NzGlyph.ChevronDown,
        )
    }
}

private const val FEW = 6

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun DeviceRow(host: LanModel, device: LanDeviceFfi) {
    var renaming by remember(device.id) { mutableStateOf(false) }
    var draft by remember(device.id, device.name) { mutableStateOf(device.name) }
    var confirming by remember(device.id) { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.xs)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
            Icon(glyph = NzGlyph.User, size = 18.dp, tint = Sillon.colors.dim)
            Column(Modifier.weight(1f)) {
                if (renaming) {
                    // The field takes the focus as it opens, and Entrée is
                    // « Enregistrer » (`LanSettings.svelte`'s rename form).
                    val focus = remember { FocusRequester() }
                    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
                    LanTextField(
                        value = draft,
                        onValue = { draft = deviceNameDraft(it) },
                        label = "Nom de l'appareil",
                        modifier = Modifier.focusRequester(focus),
                        onSubmit = {
                            if (draft.isNotBlank()) {
                                host.renameDevice(device.id, draft)
                                renaming = false
                            }
                        },
                    )
                } else {
                    Text(
                        text = device.name,
                        style = Sillon.type.body,
                        color = Sillon.colors.tx,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = buildString {
                        append(platformText(device.platform))
                        if (device.current) append(" · cet appareil")
                        if (device.expired) append(" · expiré")
                        val seen = if (revokedForGood(device)) "révoqué" else seenText(device.lastSeen)
                        if (seen.isNotEmpty()) append(" · $seen")
                    },
                    style = Sillon.type.bodySmall,
                    color = Sillon.colors.dim,
                )
            }
            if (!device.current && !renaming && device.revoked == null) {
                NzButton(
                    text = "Renommer",
                    onClick = {
                        draft = device.name
                        confirming = false
                        renaming = true
                    },
                    kind = NzButtonKind.Ghost,
                    glyph = NzGlyph.Edit,
                )
            }
        }
        // The web's pair under the field: « Enregistrer » (greyed while the
        // name is empty) and « Annuler », which puts the name back unsent.
        AnimatedVisibility(
            visible = renaming,
            enter = fadeIn(Sillon.motion.fast()),
            exit = fadeOut(Sillon.motion.tween(NzDur.Fast, NzEase.Exit)),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
                NzButton(
                    text = "Enregistrer",
                    onClick = {
                        host.renameDevice(device.id, draft)
                        renaming = false
                    },
                    kind = NzButtonKind.Primary,
                    enabled = draft.isNotBlank(),
                )
                NzButton(
                    text = "Annuler",
                    onClick = {
                        draft = device.name
                        renaming = false
                    },
                    kind = NzButtonKind.Ghost,
                )
            }
        }
        if (confirming) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
                NzButton(text = "Annuler", onClick = { confirming = false }, kind = NzButtonKind.Ghost)
                NzButton(
                    text = "Confirmer la révocation",
                    onClick = {
                        host.revokeDevice(device.id)
                        confirming = false
                    },
                    kind = NzButtonKind.Danger,
                )
            }
        } else if (!device.current && !renaming && !revokedForGood(device)) {
            // An expired device comes back when it enrols again, unless it is revoked.
            NzButton(text = "Révoquer", onClick = { confirming = true }, kind = NzButtonKind.Ghost, glyph = NzGlyph.Trash)
        }
    }
}

@Composable
private fun FriendsCard(host: LanModel, state: LanModel.State) {
    var name by remember { mutableStateOf("") }
    LanCard(
        title = "Amis de confiance",
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
            LanTextField(
                value = name,
                onValue = { name = it },
                label = "Nom du compte",
                modifier = Modifier.weight(1f),
                onSubmit = {
                    host.addFriend(name)
                    name = ""
                },
            )
            NzButton(
                text = "Ajouter",
                onClick = {
                    host.addFriend(name)
                    name = ""
                },
                kind = NzButtonKind.Secondary,
                glyph = NzGlyph.PersonAdd,
                enabled = name.isNotBlank() && state.busy == null,
            )
        }
        val friends = state.friends
        NzSwap(targetState = phaseOf(friends), label = "lan-friends") { _ ->
            when (friends) {
                is ScreenState.Loading -> Text("Chargement…", style = Sillon.type.bodySmall, color = Sillon.colors.dim)
                is ScreenState.Failed -> CauseLine(cause = friends.cause, onRetry = friends.retry)
                is ScreenState.Ready -> {
                    if (friends.data.sharesTo.isEmpty() && friends.data.trustedBy.isEmpty()) {
                        Text(
                            text = "Personne pour l'instant.",
                            style = Sillon.type.bodySmall,
                            color = Sillon.colors.dim,
                        )
                    }
                    Bounded(friends.data.sharesTo, "amis") { friend ->
                        FriendRow(host, friend, state, sharing = true)
                    }
                    if (friends.data.trustedBy.isNotEmpty()) {
                        Text(text = "Qui partage avec toi", style = Sillon.type.label, color = Sillon.colors.tx)
                        friends.data.trustedBy.forEach { friend ->
                            Text(
                                text = friend.name.ifBlank { "Un ami" },
                                style = Sillon.type.bodySmall,
                                color = Sillon.colors.dim,
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun FriendRow(host: LanModel, friend: LanFriendFfi, state: LanModel.State, sharing: Boolean) {
    var confirming by remember(friend.userId) { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.xs)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
            Icon(glyph = NzGlyph.User, size = 18.dp, tint = Sillon.colors.dim)
            Column(Modifier.weight(1f)) {
                Text(
                    text = friend.name.ifBlank { "Un ami" },
                    style = Sillon.type.body,
                    color = Sillon.colors.tx,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = when {
                        friend.all -> "Tout partagé"
                        friend.playlists.isEmpty() -> "Aucune liste partagée"
                        friend.playlists.size == 1 -> "1 liste · ${friend.playlists.first().title}"
                        else -> "${friend.playlists.size} listes partagées"
                    },
                    style = Sillon.type.bodySmall,
                    color = Sillon.colors.dim,
                )
            }
            NzSwitch(
                checked = friend.all,
                onCheckedChange = { host.setFriendAll(friend.userId, it) },
                modifier = Modifier.semantics { contentDescription = "Tout partager avec ${friend.name}" },
            )
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
            // Nothing to choose when everything is shared (`LanSettings.svelte`), and
            // the question needs the line: at 360 dp its red button read « C… ».
            if (!friend.all && !confirming) {
                NzButton(
                    text = if (state.pickerFor == friend.userId) "Fermer les listes" else "Choisir des listes",
                    onClick = {
                        if (state.pickerFor == friend.userId) host.closePicker() else host.openPicker(friend.userId)
                    },
                    kind = NzButtonKind.Ghost,
                )
            }
            if (confirming) {
                NzButton(text = "Annuler", onClick = { confirming = false }, kind = NzButtonKind.Ghost)
                NzButton(
                    text = "Confirmer le retrait",
                    onClick = {
                        host.removeFriend(friend.userId)
                        confirming = false
                    },
                    kind = NzButtonKind.Danger,
                )
            } else {
                NzButton(text = "Retirer", onClick = { confirming = true }, kind = NzButtonKind.Ghost)
            }
        }
        fr.neezer.mobile.designsystem.NzBackHandler(enabled = state.pickerFor == friend.userId && !friend.all, onBack = host::closePicker)
        if (state.pickerFor == friend.userId && !friend.all) {
            PlaylistPicker(host, friend, state.playlistChoices)
        }
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun PlaylistPicker(host: LanModel, friend: LanFriendFfi, choices: List<LanPlaylistFfi>) {
    if (choices.isEmpty()) {
        Text(
            text = "Tes playlists apparaîtront ici dès qu'elles seront chargées.",
            style = Sillon.type.bodySmall,
            color = Sillon.colors.dim,
        )
        return
    }
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs),
        verticalArrangement = Arrangement.spacedBy(NzSpacing.xs),
    ) {
        choices.forEach { playlist ->
            val picked = friend.playlists.any { it.id == playlist.id }
            NzChip(
                text = playlist.title.ifBlank { "Playlist" },
                selected = picked,
                onClick = { host.toggleFriendPlaylist(friend.userId, playlist.id) },
                modifier = Modifier.semantics {
                    contentDescription = "${playlist.title}, ${if (picked) "partagée" else "non partagée"}"
                },
            )
        }
    }
}

@Composable
private fun AdvancedCard(
    host: LanModel,
    state: LanModel.State,
    settings: LanSettingsFfi,
    snapshot: LanSnapshotFfi?,
) {
    LanCard(
        title = "Avancé",
    ) {
        // The field always holds a number (0 at least), so its placeholder never
        // shows: the label stands above it, as the key lifetime's does.
        Text("Port UDP", style = Sillon.type.label, color = Sillon.colors.tx)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
            LanTextField(
                value = state.portDraft,
                onValue = host::setPortDraft,
                label = "Port UDP (0 = automatique)",
                modifier = Modifier.weight(1f),
                numeric = true,
                onSubmit = host::commitPort,
            )
            if (state.portDraft != settings.port.toString()) {
                NzButton(text = "Appliquer", onClick = host::commitPort, kind = NzButtonKind.Ghost)
            }
        }
        Text(
            text = portText(snapshot?.port?.toInt() ?: 0, snapshot?.portFallback == true),
            style = Sillon.type.bodySmall,
            color = Sillon.colors.dim,
        )
        Text(
            text = keyText(snapshot?.keyUntil, snapshot?.keyError),
            style = Sillon.type.bodySmall,
            color = Sillon.colors.dim,
        )
    }
}

/**
 * The administrator's « Serveur » card (`LanSettings.svelte`): the server-wide
 * switch, the lifetime of a device credential (7–90 days, sent when the field
 * is left), the key in service, and its renewal behind a second tap.
 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun ServerCard(host: LanModel, state: LanModel.State) {
    val colors = Sillon.colors
    LanCard(title = "Serveur") {
        state.serverError?.let { cause -> CauseLine(cause = cause, onRetry = state.serverAgain) }
        when (val server = state.server) {
            is ScreenState.Loading, null -> Text("Chargement…", style = Sillon.type.bodySmall, color = colors.dim)
            is ScreenState.Failed -> CauseLine(cause = server.cause, onRetry = server.retry)
            is ScreenState.Ready -> {
                val data = server.data
                SwitchLine(
                    label = "Échanger entre les appareils de ce serveur",
                    checked = data.enabled,
                    onChange = { host.toggleServer() },
                    tag = "lan-server-enabled",
                )
                Text("Durée de validité d'une clé d'appareil", style = Sillon.type.label, color = colors.tx)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
                    LanTextField(
                        value = state.daysDraft,
                        onValue = host::setDaysDraft,
                        label = "Durée de validité en jours",
                        modifier = Modifier
                            .width(96.dp)
                            .onFocusChanged { if (!it.isFocused) host.saveDays() },
                        numeric = true,
                        onSubmit = host::saveDays,
                    )
                    Text("jours", style = Sillon.type.body, color = colors.dim)
                }
                state.daysError?.let { Text(it, style = Sillon.type.bodySmall, color = fr.neezer.mobile.designsystem.nzDangerInk()) }
                data.key?.let { key ->
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs)) {
                        Icon(glyph = NzGlyph.Shield, size = 14.dp, tint = colors.dim)
                        Text("Clé du serveur $key", style = Sillon.type.bodySmall, color = colors.dim)
                    }
                }
                data.rotated?.let { label ->
                    Text("Nouvelle clé du serveur $label, déjà en service.", style = Sillon.type.bodySmall, color = colors.tx)
                }
                if (state.confirmingRenew) {
                    Text("Ancienne clé valable 90 jours.", style = Sillon.type.bodySmall, color = colors.dim)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
                        verticalArrangement = Arrangement.spacedBy(NzSpacing.s),
                    ) {
                        NzButton(
                            text = if (state.rotating) "Renouvellement…" else "Confirmer le renouvellement",
                            onClick = host::renewKey,
                            kind = NzButtonKind.Danger,
                            enabled = !state.rotating,
                        )
                        NzButton(text = "Annuler", onClick = { host.askRenew(false) }, kind = NzButtonKind.Ghost)
                    }
                } else {
                    NzButton(
                        text = if (state.rotating) "Renouvellement…" else "Renouveler la clé",
                        onClick = { host.askRenew(true) },
                        kind = NzButtonKind.Secondary,
                        glyph = NzGlyph.Refresh,
                        enabled = !state.rotating,
                    )
                }
            }
        }
    }
}

// -- the small pieces --------------------------------------------------------

@Composable
private fun SwitchLine(
    label: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
    tag: String,
) {
    Row(
        modifier = Modifier.fillMaxWidth().testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        Text(text = label, style = Sillon.type.body, color = Sillon.colors.tx, modifier = Modifier.weight(1f))
        NzSwitch(
            checked = checked,
            onCheckedChange = onChange,
            modifier = Modifier.semantics { contentDescription = label },
        )
    }
}

/**
 * The local-network permission, asked when the person TURNS THE FEATURE ON and
 * never at start-up, with the reason in the same card.
 *
 * Android 13–16 gate Wi-Fi APIs behind `NEARBY_WIFI_DEVICES`; Android 17 (API 37)
 * replaces it with a runtime `ACCESS_LOCAL_NETWORK` for everything that reaches
 * the LAN, `NsdManager` included (Android Developers, *Local network permission*,
 * read 2026-11-03). This build targets 35, where access is implicitly granted,
 * so the line only appears the day a device actually asks.
 */
@Composable
private fun LocalNetworkPermissionLine(enabled: Boolean) {
    val permission = localNetworkPermission() ?: return
    val context = LocalContext.current
    var granted by remember { mutableStateOf(isGranted(context, permission)) }
    val refusals = remember(context) { context.getSharedPreferences("nz_lan", Context.MODE_PRIVATE) }
    val rationale = { context.findActivity()?.shouldShowRequestPermissionRationale(permission) == true }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { answered ->
        granted = answered
        // Only a real « Refuser » brings the rationale; a dialog swiped away does not.
        if (!answered && rationale()) refusals.edit().putBoolean(REFUSED, true).apply()
    }
    // Back from the system's settings, where it may just have been given.
    LifecycleStartEffect(permission) {
        granted = isGranted(context, permission)
        onStopOrDispose { }
    }
    if (granted) return
    Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.xs)) {
        NzButton(
            text = "Autoriser l'accès au réseau local",
            onClick = {
                if (enabled) {
                    if (dialogIsBlocked(refusals.getBoolean(REFUSED, false), rationale())) {
                        openAppSettings(context)
                    } else {
                        launcher.launch(permission)
                    }
                }
            },
            kind = NzButtonKind.Secondary,
            glyph = NzGlyph.Shield,
            modifier = Modifier.semantics { contentDescription = "Autoriser l'accès au réseau local" },
        )
    }
}

private const val REFUSED = "local_network_refused"

/**
 * After a second « Refuser » Android answers no at once and shows nothing: the
 * button would do nothing. It is known by a refusal already given for which no
 * rationale is owed any more.
 */
internal fun dialogIsBlocked(refusedOnce: Boolean, rationale: Boolean): Boolean = refusedOnce && !rationale

/** This app's page in the system's settings: the one door left to its permissions. */
internal fun openAppSettings(context: Context) {
    val page = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { context.startActivity(page) }
        .onFailure { NzToasts.show("Impossible d'ouvrir les réglages d'Android.") }
}

private fun Context.findActivity(): Activity? {
    var cursor: Context = this
    while (cursor is ContextWrapper) {
        if (cursor is Activity) return cursor
        cursor = cursor.baseContext
    }
    return null
}

/** The permission a local-network feature must hold on this OS, or `null`. */
fun localNetworkPermission(): String? = when {
    Build.VERSION.SDK_INT >= 37 -> ACCESS_LOCAL_NETWORK
    Build.VERSION.SDK_INT >= 33 -> Manifest.permission.NEARBY_WIFI_DEVICES
    else -> null
}

/** Android 17's name; no `Manifest.permission` constant exists before API 37. */
const val ACCESS_LOCAL_NETWORK: String = "android.permission.ACCESS_LOCAL_NETWORK"

/** Whether the local-network permission is already granted on this device. */
fun isGranted(context: android.content.Context, permission: String): Boolean =
    ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

@Composable
private fun LanCard(
    title: String,
    subtitle: String = "",
    /** The muted count beside the title (`.head .count`), once there is one. */
    count: Int? = null,
    content: @Composable () -> Unit,
) {
    NzCard(Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
                Text(text = title, style = Sillon.type.label, color = Sillon.colors.tx)
                // The count arrives with the list: it fades in, the title never moves.
                AnimatedVisibility(
                    visible = count != null && count > 0,
                    enter = fadeIn(Sillon.motion.fast()),
                    exit = fadeOut(Sillon.motion.tween(NzDur.Fast, NzEase.Exit)),
                ) {
                    Text(text = (count ?: 0).toString(), style = Sillon.type.labelMono, color = Sillon.colors.dim)
                }
            }
            // A STATE line only (« Actif », the server's refusal) — never an
            // explanation of the card (rule 5).
            if (subtitle.isNotBlank()) {
                Text(text = subtitle, style = Sillon.type.bodySmall, color = Sillon.colors.dim)
            }
            content()
        }
    }
}

/** A cause, in the server's or the core's own French, with its retry (rule 3). */
@Composable
internal fun CauseLine(cause: String, onRetry: (() -> Unit)? = null, onDismiss: (() -> Unit)? = null) {
    Row(
        modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Échec : $cause" },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        Icon(glyph = NzGlyph.Alert, size = 16.dp, tint = Sillon.colors.dim)
        Text(text = cause, style = Sillon.type.bodySmall, color = Sillon.colors.dim, modifier = Modifier.weight(1f))
        if (onRetry != null) {
            NzButton(text = "Réessayer", onClick = onRetry, kind = NzButtonKind.Ghost, glyph = NzGlyph.Refresh)
        }
        if (onDismiss != null) {
            NzButton(text = "Fermer", onClick = onDismiss, kind = NzButtonKind.Ghost)
        }
    }
}

/** A one-line field: Sillon's colours, 48 dp, accent cursor (the SPA's `.field`). */
@Composable
internal fun LanTextField(
    value: String,
    onValue: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    numeric: Boolean = false,
    onSubmit: () -> Unit = {},
) {
    val colors = Sillon.colors
    val shape = RoundedCornerShape(fr.neezer.mobile.designsystem.NzRadius.field)
    BasicTextField(
        value = value,
        onValueChange = onValue,
        singleLine = true,
        textStyle = Sillon.type.body.copy(color = colors.tx),
        cursorBrush = SolidColor(colors.acText),
        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
            keyboardType = if (numeric) {
                androidx.compose.ui.text.input.KeyboardType.Number
            } else {
                androidx.compose.ui.text.input.KeyboardType.Text
            },
            imeAction = ImeAction.Done,
        ),
        keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = { onSubmit() }),
        modifier = modifier.semantics { contentDescription = label },
        decorationBox = { inner ->
            androidx.compose.foundation.layout.Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .background(colors.s1, shape)
                    .border(1.dp, colors.ln, shape)
                    .padding(horizontal = NzSpacing.m),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (value.isEmpty()) {
                    Text(
                        text = label,
                        style = Sillon.type.body,
                        color = colors.dim,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                inner()
            }
        },
    )
}

/** A device of mine is a person's device, a friend's is a group: no platform glyph. */
internal fun relationGlyph(own: Boolean): NzGlyph = if (own) NzGlyph.User else NzGlyph.People

/**
 * The section's model: the app's own (one per process, so the switches and the
 * route agree) unless a test passes one.
 */
@Composable
private fun rememberLanModel(model: LanModel?): LanModel {
    if (model != null) return model
    return remember { LanHost.model() }
}

/** The playlist picker's source: the library's own `/api/me/playlists` read. */
internal object BridgePlaylists : LanPlaylistSource {
    override fun cached(): List<LanPlaylistFfi> = runCatching {
        fr.neezer.mobile.bridge.NzBridge.core?.screens()?.cachedLibraryPlaylists()
    }.getOrNull()?.playlists.orEmpty().map { LanPlaylistFfi(id = it.id, title = it.title) }

    override suspend fun fresh(): List<LanPlaylistFfi> {
        val tree = fr.neezer.mobile.bridge.NzBridge.core?.screens()?.libraryPlaylists() ?: return emptyList()
        return tree.playlists.map { LanPlaylistFfi(id = it.id, title = it.title) }
    }
}
