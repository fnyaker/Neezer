package fr.neezer.mobile.feature.settings

import kotlinx.coroutines.delay
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.password
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import fr.neezer.mobile.bridge.NzBridge
import fr.neezer.mobile.bridge.NzNavigator
import fr.neezer.mobile.designsystem.Icon
import fr.neezer.mobile.designsystem.LoadFailed
import fr.neezer.mobile.designsystem.NzButton
import fr.neezer.mobile.designsystem.NzButtonKind
import fr.neezer.mobile.designsystem.NzChip
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzCodeKeyboard
import fr.neezer.mobile.designsystem.nzDangerInk
import fr.neezer.mobile.designsystem.nzKeyboardActions
import fr.neezer.mobile.designsystem.NzNameKeyboard
import fr.neezer.mobile.designsystem.NzSecretKeyboard
import fr.neezer.mobile.designsystem.NzIconButton
import fr.neezer.mobile.designsystem.NzMinTouchTarget
import fr.neezer.mobile.designsystem.NzRadius
import fr.neezer.mobile.designsystem.NzAppear
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.NzSwap
import fr.neezer.mobile.designsystem.NzSwitch
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.feature.setup.rememberDeezerLogin
import kotlinx.coroutines.launch
import uniffi.nz_ffi.AppLink
import uniffi.nz_ffi.AccessAccountData
import uniffi.nz_ffi.AccountData
import uniffi.nz_ffi.LinkableSourceData
import uniffi.nz_ffi.ProviderData
import uniffi.nz_ffi.SourceData

/**
 * The sections the server feeds: *Sources* (the order, my accounts, who may use
 * what, and the administrator's Deezer card), *Compte* (the person, the export
 * services) — the SPA's `SourceOrder`, `MyAccounts`, `AccessSettings`,
 * `ServicesSettings` and its ARL card, ported.
 *
 * Every card states its own four states: the device's copy, the fresh answer,
 * « Hors ligne · version mémorisée », or the cause and « Réessayer » (rule 3).
 * Nothing here is a spinner: a card that has nothing to draw says why.
 */
@Composable
internal fun SourcesSection(model: SettingsModel, state: SettingsModel.State) {
    SourceOrderCard(model, state)
    AccountsCard(model, state)
    AccessCard(model, state)
    state.access.data?.takeIf { it.admin }?.let { GroupsCard(model, it) }
    if (state.server != null) DeezerArlCard(model, state)
}

// -- Ordre des sources ---------------------------------------------------------

@Composable
private fun SourceOrderCard(model: SettingsModel, state: SettingsModel.State) {
    val section = state.sources
    val colors = Sillon.colors
    SettingsCard(title = "Ordre des sources") {
        NzSwap(targetState = settingsPhase(section), label = "ordre-sources") { phase ->
        when (phase) {
            SETTINGS_PHASE_FAILED -> LoadFailed(cause = section.failure.orEmpty(), onRetry = { model.retry("sources") })
            SETTINGS_PHASE_LOADING -> Text("Chargement…", style = Sillon.type.bodySmall, color = colors.dim)
            else -> {
                if (section.stale) StaleNote()
                val data = section.data ?: return@NzSwap
                val sources = state.orderedSources
                val fallbacks = sources.filter { it.place == "fallback" }
                val admin = data.admin
                if (sources.isEmpty()) {
                    Text(text = "Aucune source installée.", style = Sillon.type.bodySmall, color = colors.dim)
                }
                // `SourceOrder.svelte#leaders`: the sources that can lead (a whole
                // catalogue) and are ready to — a choice only when there are two.
                val leaders = sources.filter { it.canLead && it.configured && it.enabled }
                if (admin && leaders.size > 1) {
                    LeadPicker(leaders = leaders, busy = state.busy, onLead = model::leadSource)
                }
                sources.forEachIndexed { index, source ->
                    SourceRow(
                        source = source,
                        first = index == 0,
                        fallbacks = fallbacks,
                        admin = admin,
                        enabledBusy = state.busy,
                        onMove = { delta ->
                            val ordered = fallbacks.sortedBy { it.rank ?: 0 }.toMutableList()
                            val index = ordered.indexOfFirst { it.id == source.id }
                            val target = index + delta
                            if (index < 0 || target < 0 || target >= ordered.size) return@SourceRow
                            ordered[index] = ordered[target].also { ordered[target] = ordered[index] }
                            val main = sources.firstOrNull { it.place == "main" }
                            val off = sources.filter { it.place == "off" }
                            model.saveSourceOrder((listOfNotNull(main) + ordered.sortedBy { ordered.indexOf(it) } + off).map { it.id })
                        },
                        onToggle = { on -> model.setSourceEnabled(source.id, on) },
                    )
                }
                if (admin && fallbacks.size > 1 && !fallbacksInQualityOrder(data)) {
                    NzButton(
                        text = "Classer les secours par qualité",
                        onClick = { model.sortFallbacksByQuality() },
                        kind = NzButtonKind.Ghost,
                        glyph = NzGlyph.Sort,
                        enabled = !state.busy,
                    )
                }
                if (!admin) {
                    Text(
                        text = "Réglé par l'administrateur.",
                        style = Sillon.type.bodySmall,
                        color = colors.dim,
                    )
                }
            }
        }
        }
    }
}

/**
 * « Source principale » (`SourceOrder.svelte`, `.seg`): one pill per source that
 * can lead, the main one filled. Choosing one makes the old main the first
 * fallback, in the same frame (the optimistic order), then the server's answer.
 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun LeadPicker(leaders: List<SourceData>, busy: Boolean, onLead: (String) -> Unit) {
    Column(
        modifier = Modifier.padding(bottom = NzSpacing.s),
        verticalArrangement = Arrangement.spacedBy(NzSpacing.xs),
    ) {
        Text(
            text = "SOURCE PRINCIPALE",
            style = Sillon.type.labelMono,
            color = Sillon.colors.dim,
            modifier = Modifier.semantics { heading() },
        )
        androidx.compose.foundation.layout.FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.selectableGroup(),
        ) {
            leaders.forEach { source ->
                val main = source.place == "main"
                NzChip(
                    text = source.name,
                    onClick = { onLead(source.id) },
                    selected = main,
                    glyph = sourceGlyph(source.id),
                    enabled = !busy,
                    modifier = Modifier.semantics {
                        role = Role.RadioButton
                        selected = main
                    },
                )
            }
        }
    }
}

/** `.st.warn` (`#ff8a65`), the web's and the car's warm line on a dark theme. */
private val SOURCE_WARN = androidx.compose.ui.graphics.Color(0xFFFF8A65)

/** The same warmth on Papier: `#ff8a65` reads 2.3:1 on white, this one 5.2:1. */
private val SOURCE_WARN_ON_LIGHT = androidx.compose.ui.graphics.Color(0xFFC2410C)

/**
 * One source: its place, its glyph, what it is and where it stands — the web's
 * phone layout (`SourceOrder.svelte`, `max-width: 560px`): the place and the
 * controls on the first line, the glyph and the names under them. Side by side
 * at 360 dp the quality was cut (« sans p… ») and the badges of different widths
 * set every glyph at its own column.
 */
@Composable
private fun SourceRow(
    source: SourceData,
    first: Boolean,
    fallbacks: List<SourceData>,
    admin: Boolean,
    enabledBusy: Boolean,
    onMove: (Int) -> Unit,
    onToggle: (Boolean) -> Unit,
) {
    val colors = Sillon.colors
    val fallbackIndex = fallbacks.indexOfFirst { it.id == source.id }
    val main = source.place == "main"
    val off = source.place == "off"
    if (!first) Box(Modifier.fillMaxWidth().height(1.dp).background(colors.ln))
    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = NzSpacing.s),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = NzMinTouchTarget),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // `.pos`: small capitals in a hairline box, the main one in accent.
            Text(
                text = placeLabel(source).uppercase(),
                style = Sillon.type.labelMono,
                color = if (main) colors.acText else colors.dim,
                maxLines = 1,
                modifier = Modifier
                    .background(if (main) colors.ac.copy(alpha = 0.1f) else Color.Transparent, RoundedCornerShape(6.dp))
                    .border(1.dp, if (main) colors.acText.copy(alpha = 0.45f) else colors.ln, RoundedCornerShape(6.dp))
                    .padding(horizontal = 6.dp, vertical = 3.dp),
            )
            Spacer(Modifier.weight(1f))
            if (admin && source.place == "fallback" && fallbacks.size > 1) {
                NzIconButton(
                    glyph = NzGlyph.ChevronUp,
                    contentDescription = "Monter ${source.name}",
                    onClick = { onMove(-1) },
                    enabled = fallbackIndex > 0 && !enabledBusy,
                    size = 18.dp,
                )
                NzIconButton(
                    glyph = NzGlyph.ChevronDown,
                    contentDescription = "Descendre ${source.name}",
                    onClick = { onMove(1) },
                    enabled = fallbackIndex in 0 until fallbacks.size - 1 && !enabledBusy,
                    size = 18.dp,
                )
            }
            if (admin && source.switchable) {
                // The label on the switch's OWN node: on a wrapping Box TalkBack
                // read the switch with no name.
                NzSwitch(
                    checked = source.enabled,
                    onCheckedChange = onToggle,
                    enabled = source.configured && !enabledBusy,
                    modifier = Modifier.semantics {
                        contentDescription = if (source.enabled) "Couper ${source.name}" else "Activer ${source.name}"
                    },
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .background(colors.s2, RoundedCornerShape(10.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(sourceGlyph(source.id), size = 18.dp, tint = if (off) colors.dim else colors.tx)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs)) {
                    Text(
                        text = source.name,
                        style = Sillon.type.label,
                        color = if (off) colors.dim else colors.tx,
                        maxLines = 1,
                    )
                    if (source.qualityLabel.isNotBlank()) {
                        Text(
                            text = source.qualityLabel + if (source.lossless) " · sans perte" else "",
                            style = Sillon.type.labelMono,
                            color = if (source.lossless) colors.acText else colors.dim,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            // `.q` / `.q.ll`: a tag, in accent when lossless.
                            modifier = Modifier
                                .background(
                                    if (source.lossless) colors.ac.copy(alpha = 0.12f) else colors.s2,
                                    RoundedCornerShape(5.dp),
                                )
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }
                val status = sourceStatus(source)
                if (status.isNotEmpty()) {
                    Text(
                        text = status,
                        style = Sillon.type.bodySmall,
                        // `.st.warn`: a source that needs the admin reads warm.
                        color = if (colors.isDark) SOURCE_WARN else SOURCE_WARN_ON_LIGHT,
                    )
                }
            }
        }
    }
}

// -- Mes comptes ---------------------------------------------------------------

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun AccountsCard(model: SettingsModel, state: SettingsModel.State) {
    val section = state.accounts
    val colors = Sillon.colors
    SettingsCard(
        title = "Mes comptes",
    ) {
        NzSwap(targetState = settingsPhase(section), label = "mes-comptes") { phase ->
        when (phase) {
            SETTINGS_PHASE_FAILED -> LoadFailed(cause = section.failure.orEmpty(), onRetry = { model.retry("sources") })
            SETTINGS_PHASE_LOADING -> Text("Chargement…", style = Sillon.type.bodySmall, color = colors.dim)
            else -> {
                if (section.stale) StaleNote()
                state.importsLag?.let { lag ->
                    // The import still runs on the server; its last numbers stay
                    // below, and this line says why they stopped moving.
                    Text(
                        text = lag,
                        style = Sillon.type.bodySmall,
                        color = if (colors.isDark) SOURCE_WARN else SOURCE_WARN_ON_LIGHT,
                    )
                }
                val data = section.data ?: return@NzSwap
                val accounts = data.accounts
                if (accounts.isNotEmpty()) {
                    Text("Plateforme par défaut", style = Sillon.type.label, color = colors.tx)
                    // The web's `.seg` wraps: three accounts and « Aucune » are
                    // wider than a 360 dp card.
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs),
                        verticalArrangement = Arrangement.spacedBy(NzSpacing.xs),
                    ) {
                        accounts.forEach { account ->
                            NzChip(
                                text = account.name,
                                onClick = { model.chooseDefault(account.id) },
                                selected = account.isDefault,
                                enabled = !state.busy && account.status !in setOf("auth", "broken"),
                            )
                        }
                        NzChip(
                            text = "Aucune",
                            onClick = { model.chooseDefault(null) },
                            selected = data.default == null,
                            enabled = !state.busy,
                        )
                    }
                }
                accounts.forEach { account -> AccountBlock(model, state, account) }
                if (data.canLink.isNotEmpty()) LinkAccountBlock(model, data.canLink)
                data.linkable.forEach { source -> key(source.id) { LinkSourceBlock(model, state.busy, source) } }
            }
        }
        }
    }
    state.picker?.let { picker -> AccountPickerSheet(picker, onDismiss = model::closePicker) }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun AccountBlock(model: SettingsModel, state: SettingsModel.State, account: AccountData) {
    val colors = Sillon.colors
    var confirmUnlink by remember(account.id) { mutableStateOf(false) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = NzSpacing.s),
        verticalArrangement = Arrangement.spacedBy(NzSpacing.xs),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
            Icon(if (account.provider == "youtube") NzGlyph.Youtube else NzGlyph.Music, size = 18.dp, tint = colors.tx)
            Text(
                text = if (account.server) "${account.name} · compte du serveur" else account.name,
                style = Sillon.type.label,
                color = colors.tx,
            )
            if (account.isDefault) {
                Text("Par défaut", style = Sillon.type.labelMono, color = colors.acText)
            }
        }
        val status = accountStatus(account, clockNow())
        if (status.isNotBlank()) {
            Text(status, style = Sillon.type.bodySmall, color = colors.dim)
        }
        val progress = importProgress(account)
        if (progress != null) {
            Text(progress.text, style = Sillon.type.bodySmall, color = colors.tx)
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .background(colors.s2, RoundedCornerShape(NzRadius.pill)),
            ) {
                Box(
                    Modifier
                        .fillMaxWidth((progress.share ?: 1.0).toFloat().coerceIn(0.02f, 1f))
                        .height(4.dp)
                        .background(colors.btn, RoundedCornerShape(NzRadius.pill)),
                )
            }
        }
        if (account.kinds.isNotEmpty()) {
            Text(
                text = if (account.isDefault) "Synchronisé chaque jour" else "Importé quand tu le demandes",
                style = Sillon.type.labelMono,
                color = colors.dim,
            )
            Column {
                account.kinds.forEach { kind ->
                    NzSwitch(
                        checked = kind in account.autoOn,
                        onCheckedChange = { model.toggleAccountAuto(account, kind) },
                        label = KIND_LABELS[kind] ?: kind,
                        enabled = !state.busy,
                    )
                }
            }
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
            verticalArrangement = Arrangement.spacedBy(NzSpacing.s),
        ) {
            NzButton(
                text = if (account.runningPhase != null) "Import en cours…" else "Importer maintenant",
                onClick = { model.importNow(account) },
                glyph = NzGlyph.Download,
                kind = NzButtonKind.Secondary,
                enabled = !state.busy && account.runningPhase == null && account.status !in setOf("auth", "broken"),
            )
            NzButton(
                text = "Choisir les artistes…",
                onClick = { model.openPicker(account) },
                glyph = NzGlyph.Users,
                kind = NzButtonKind.Secondary,
                enabled = account.status !in setOf("auth", "broken"),
            )
            if (!account.server) {
                NzButton(
                    text = if (confirmUnlink) "Délier ?" else "Délier",
                    onClick = {
                        if (confirmUnlink) {
                            confirmUnlink = false
                            model.unlinkAccount(account)
                        } else {
                            confirmUnlink = true
                        }
                    },
                    kind = if (confirmUnlink) NzButtonKind.Danger else NzButtonKind.Ghost,
                )
            }
        }
    }
}

/**
 * The link form (`MyAccounts.svelte#linkNative`, `#link`): the Deezer login
 * screen first — its ARL is linked to THIS person, mode `browser` — and a pasted
 * ARL below « ou coller un ARL », the administrator card's own layout.
 */
@Composable
private fun LinkAccountBlock(model: SettingsModel, canLink: List<String>) {
    val colors = Sillon.colors
    var open by remember { mutableStateOf(false) }
    var arl by remember { mutableStateOf("") }
    val link = {
        if (arl.isNotBlank()) {
            model.linkDeezer(arl)
            arl = ""
            open = false
        }
    }
    var signingIn by remember { mutableStateOf(false) }
    val login = rememberDeezerLogin(
        onArl = { got ->
            signingIn = false
            open = false
            model.linkDeezer(got, mode = "browser")
        },
        onCancel = { signingIn = false },
    )
    // The block's body appears IN FLOW on a tap (M7): the button gives way to the
    // form with 140 ms + 4 dp, and nothing at eco. No height walk (`collapse`):
    // the plan ships none, and the form is the only body here.
    Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
        NzAppear(visible = !open) {
            NzButton(
                text = "Relier un compte",
                onClick = { open = true },
                glyph = NzGlyph.Plus,
                kind = NzButtonKind.Secondary,
            )
        }
        NzAppear(visible = open) {
            Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
                if ("deezer" in canLink) {
                    NzButton(
                        text = if (signingIn) "Connexion en cours…" else "Se connecter avec Deezer",
                        onClick = {
                            signingIn = true
                            login()
                        },
                        enabled = !signingIn,
                        glyph = NzGlyph.Link,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OrDivider("ou coller un ARL")
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
                    SecretField(
                        value = arl,
                        onValueChange = { arl = it },
                        placeholder = "ARL de ta session Deezer",
                        description = "ARL de ta session Deezer",
                        onDone = link,
                        modifier = Modifier.weight(1f),
                    )
                    NzButton(
                        text = "Relier",
                        onClick = link,
                        enabled = arl.isNotBlank(),
                    )
                }
            }
        }
    }
}

/**
 * One's own account at any other source (`MyAccounts.svelte#linkOther`): one
 * credential, in the source's own words. It lives in this form and nowhere
 * else, `remember` and not `rememberSaveable`: the saved state is on the disk.
 */
@Composable
private fun LinkSourceBlock(model: SettingsModel, busy: Boolean, source: LinkableSourceData) {
    val colors = Sillon.colors
    var open by remember { mutableStateOf(false) }
    var secret by remember { mutableStateOf("") }
    var checking by remember { mutableStateOf(false) }
    LaunchedEffect(busy) { if (!busy) checking = false }
    val close = {
        open = false
        secret = ""
    }
    val link = {
        if (secret.isNotBlank() && !busy) {
            checking = true
            model.linkSource(source, secret, onLinked = close)
        }
    }
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(NzSpacing.xs),
    ) {
        Row(
            modifier = Modifier.heightIn(min = NzMinTouchTarget),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
        ) {
            Icon(NzGlyph.Music, size = 18.dp, tint = colors.tx)
            Text(source.name, style = Sillon.type.label, color = colors.tx, modifier = Modifier.weight(1f))
            NzAppear(visible = !open) {
                NzButton(
                    text = "Relier",
                    onClick = { open = true },
                    kind = NzButtonKind.Secondary,
                )
            }
        }
        NzAppear(visible = open) {
            Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
                SecretField(
                    value = secret,
                    onValueChange = { secret = it },
                    placeholder = source.label,
                    description = "${source.label} ${source.name}",
                    onDone = link,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (source.help.isNotBlank()) {
                    Text(source.help, style = Sillon.type.bodySmall, color = colors.dim)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
                    NzButton(
                        text = if (checking) "Vérification…" else "Relier",
                        onClick = link,
                        enabled = !busy && secret.isNotBlank(),
                    )
                    NzButton(text = "Annuler", onClick = close, kind = NzButtonKind.Ghost)
                }
            }
        }
    }
}

/** A credential, masked as the web's `type="password"`. */
@Composable
private fun SecretField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    description: String,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = Sillon.colors
    Box(
        modifier = modifier
            .height(NzMinTouchTarget)
            .background(colors.s2, RoundedCornerShape(NzRadius.field))
            .border(1.dp, colors.ln, RoundedCornerShape(NzRadius.field))
            .padding(horizontal = NzSpacing.m),
        contentAlignment = Alignment.CenterStart,
    ) {
        if (value.isEmpty()) {
            Text(placeholder, style = Sillon.type.body, color = colors.dim)
        }
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            textStyle = Sillon.type.body.copy(color = colors.tx),
            cursorBrush = SolidColor(colors.acText),
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = NzSecretKeyboard,
            keyboardActions = nzKeyboardActions(onDone),
            modifier = Modifier
                .fillMaxWidth()
                .semantics {
                    contentDescription = description
                    password()
                },
        )
    }
}

// -- Sources et accès ----------------------------------------------------------

@Composable
private fun AccessCard(model: SettingsModel, state: SettingsModel.State) {
    val section = state.access
    val colors = Sillon.colors
    var who by remember { mutableStateOf<GrantTarget?>(null) }
    SettingsCard(
        title = "Sources et accès",
    ) {
        NzSwap(targetState = settingsPhase(section), label = "sources-acces") { phase ->
        when (phase) {
            SETTINGS_PHASE_FAILED -> LoadFailed(cause = section.failure.orEmpty(), onRetry = { model.retry("sources") })
            SETTINGS_PHASE_LOADING -> Text("Chargement…", style = Sillon.type.bodySmall, color = colors.dim)
            else -> {
                if (section.stale) StaleNote()
                val access = section.data ?: return@NzSwap
                access.providers.filter { it.role != "info" }.forEach { provider ->
                    ProviderBlock(model, state, access, provider, onWho = { who = it })
                }
            }
        }
        }
    }
    who?.let { target ->
        WhoSheet(
            target = target,
            access = section.data,
            onDismiss = { who = null },
            onConfirm = { subjects ->
                model.setGrants(target.provider, target.account, target.feature, subjects)
                who = null
            },
        )
    }
}

@Composable
private fun ProviderBlock(
    model: SettingsModel,
    state: SettingsModel.State,
    access: uniffi.nz_ffi.AccessData,
    provider: ProviderData,
    onWho: (GrantTarget) -> Unit,
) {
    val colors = Sillon.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = NzSpacing.s),
        verticalArrangement = Arrangement.spacedBy(NzSpacing.xs),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
            Icon(sourceGlyph(provider.id), size = 18.dp, tint = colors.tx)
            Text(provider.name, style = Sillon.type.label, color = colors.tx)
            Text(
                text = when (provider.role) {
                    "main" -> "principale"
                    "fallback" -> "secours"
                    else -> ""
                },
                style = Sillon.type.labelMono,
                color = colors.dim,
            )
        }
        provider.accounts.forEach { account ->
            Text(holderLine(account), style = Sillon.type.bodySmall, color = colors.dim)
            // The web shows the pickers to who may edit the account, and nothing
            // to the others: a grant list the server kept back is not « Personne ».
            if (account.editable) {
                val holder = account.owner != null
                GrantRow(
                    label = "Compte entier",
                    tag = null,
                    subjects = subjectsOf(account.grants, "*") ?: emptyList(),
                    access = access,
                    holder = holder,
                    enabled = !state.busy,
                ) {
                    onWho(
                        GrantTarget(
                            provider = provider.id,
                            account = account.id,
                            feature = "*",
                            featureLabel = "Compte entier",
                            subjects = subjectsOf(account.grants, "*") ?: emptyList(),
                            holder = holder,
                        ),
                    )
                }
                // Only the SHARED features can be lent (`AccessSettings.svelte#shared`):
                // the server answers 400 to a personal one.
                provider.features.filter { it.scope == "shared" }.forEach { feature ->
                    val subjects = subjectsOf(account.grants, feature.id)
                    GrantRow(
                        label = featureName(feature),
                        // `.need` / `.need.acc`: whether it needs an account.
                        tag = feature.auth.takeIf { it.isNotBlank() },
                        subjects = subjects,
                        access = access,
                        holder = holder,
                        enabled = !state.busy,
                    ) {
                        onWho(
                            GrantTarget(
                                provider = provider.id,
                                account = account.id,
                                feature = feature.id,
                                featureLabel = featureName(feature),
                                subjects = subjects ?: emptyList(),
                                holder = holder,
                            ),
                        )
                    }
                }
            }
        }
        if (provider.anonymousEditable) {
            // « Sans compte » is the `*` row of the anonymous grants, and the web
            // edits it (`setWho(p, "", "*", …)`).
            val subjects = subjectsOf(provider.anonymousGrants, "*") ?: emptyList()
            GrantRow(
                label = "Sans compte",
                tag = null,
                subjects = subjects,
                access = access,
                holder = false,
                enabled = !state.busy,
            ) {
                onWho(
                    GrantTarget(
                        provider = provider.id,
                        account = "",
                        feature = "*",
                        featureLabel = "Sans compte",
                        subjects = subjects,
                    ),
                )
            }
        }
    }
    Spacer(Modifier.height(NzSpacing.s))
    Box(Modifier.fillMaxWidth().height(1.dp).background(colors.ln))
}

/** One line of *Sources et accès*: what is lent, to whom, a tap away from the picker. */
@Composable
private fun GrantRow(
    label: String,
    tag: String?,
    subjects: List<String>?,
    access: uniffi.nz_ffi.AccessData?,
    holder: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = Sillon.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(NzMinTouchTarget)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs),
        ) {
            Text(label, style = Sillon.type.body, color = colors.tx)
            if (tag != null) {
                Text(
                    text = if (tag == "account") "compte" else "sans compte",
                    style = Sillon.type.labelMono,
                    color = if (tag == "account") colors.acText else colors.dim,
                )
            }
        }
        Text(
            text = subjectsLabel(subjects, access, holder),
            style = Sillon.type.bodySmall,
            color = colors.acText,
        )
    }
}

/**
 * « Groupes » (`AccessSettings.svelte`), the administrator's own card: each group
 * with who is in it, « Membres » to change that with one chip per person, and a
 * bin that asks « Supprimer ? » once — the second tap within 4 s deletes, as on
 * the web. A new group opens on its members.
 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun GroupsCard(model: SettingsModel, access: uniffi.nz_ffi.AccessData) {
    val colors = Sillon.colors
    var name by rememberSaveable { mutableStateOf("") }
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    val create = {
        if (name.isNotBlank() && !model.state.busy) {
            model.createGroup(name) { id -> editing = id }
            name = ""
        }
    }
    var confirming by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(confirming) {
        if (confirming != null) {
            delay(GROUP_CONFIRM_MS)
            confirming = null
        }
    }
    fr.neezer.mobile.designsystem.NzBackHandler(enabled = editing != null) { editing = null }
    SettingsCard(title = "Groupes") {
        access.groups.forEachIndexed { index, group ->
            if (index > 0) Box(Modifier.fillMaxWidth().height(1.dp).background(colors.ln))
            Column(Modifier.fillMaxWidth().padding(vertical = NzSpacing.s)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
                ) {
                    Box(
                        modifier = Modifier.size(32.dp).background(colors.s2, RoundedCornerShape(NzRadius.field)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(NzGlyph.Users, size = 16.dp, tint = colors.tx)
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(group.name, style = Sillon.type.label, color = colors.tx, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            text = if (group.members.isEmpty()) "Personne pour l'instant" else group.members.joinToString(", ") { it.name },
                            style = Sillon.type.bodySmall,
                            color = colors.dim,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    // « Supprimer ? » takes the place of « Membres » for its 4 s:
                    // the two side by side squeezed the name to « Bure… » at 360 dp.
                    if (confirming != group.id) {
                        NzButton(
                            text = if (editing == group.id) "Fermer" else "Membres",
                            onClick = { editing = if (editing == group.id) null else group.id },
                            kind = NzButtonKind.Ghost,
                        )
                    }
                    if (confirming == group.id) {
                        NzButton(
                            text = "Supprimer ?",
                            kind = NzButtonKind.Danger,
                            enabled = !model.state.busy,
                            onClick = {
                                confirming = null
                                if (editing == group.id) editing = null
                                model.deleteGroup(group.id)
                            },
                        )
                    } else {
                        NzIconButton(
                            glyph = NzGlyph.Trash,
                            contentDescription = "Supprimer le groupe ${group.name}",
                            onClick = { confirming = group.id },
                            size = 16.dp,
                        )
                    }
                }
                if (editing == group.id) {
                    FlowRow(
                        modifier = Modifier.padding(top = NzSpacing.s),
                        horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs),
                        verticalArrangement = Arrangement.spacedBy(NzSpacing.xs),
                    ) {
                        access.users.forEach { person ->
                            val on = group.members.any { it.id == person.id }
                            NzChip(
                                text = person.name,
                                onClick = { model.toggleGroupMember(group.id, person) },
                                selected = on,
                                glyph = if (on) NzGlyph.Check else NzGlyph.User,
                                enabled = !model.state.busy,
                            )
                        }
                    }
                }
            }
        }
        Row(
            modifier = Modifier.padding(top = NzSpacing.s),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(NzMinTouchTarget)
                    .background(colors.s2, RoundedCornerShape(NzRadius.field))
                    .padding(horizontal = NzSpacing.m),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (name.isEmpty()) {
                    Text("Nouveau groupe", style = Sillon.type.body, color = colors.dim)
                }
                BasicTextField(
                    value = name,
                    onValueChange = { name = it.take(GROUP_NAME_MAX) },
                    singleLine = true,
                    textStyle = Sillon.type.body.copy(color = colors.tx),
                    cursorBrush = SolidColor(colors.acText),
                    keyboardOptions = NzNameKeyboard,
                    keyboardActions = nzKeyboardActions(create),
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { contentDescription = "Nom du nouveau groupe" },
                )
            }
            NzButton(
                text = "Créer",
                onClick = create,
                enabled = name.isNotBlank() && !model.state.busy,
                kind = NzButtonKind.Primary,
            )
        }
    }
}

/** `AccessSettings.svelte#removeGroup`: the « Supprimer ? » window. */
private const val GROUP_CONFIRM_MS = 4_000L

/** `maxlength="64"` on the web's field. */
private const val GROUP_NAME_MAX = 64

// -- Compte --------------------------------------------------------------------

/**
 * « Compte » (la personne, la déconnexion), le lien Deezer volontaire, puis
 * « Serveur » (changer d'adresse).
 *
 * Les deux portes sortent par [nav] : une déconnexion réussie ramène à la
 * connexion (le serveur enregistré est CONSERVÉ — décision 3), et « Changer de
 * serveur » ouvre l'écran serveur sans rien effacer avant que la nouvelle
 * adresse soit validée. [nav] est `null` dans le banc de captures, où il n'y a
 * pas de coquille à qui demander (même convention que `onOpenViz`).
 *
 * La carte Deezer est ICI et nulle part ailleurs : l'écran de connexion la
 * portait sur v1.6.5, si bien qu'atteindre son propre serveur demandait de
 * décider quelque chose à propos de Deezer. Relier un compte reste possible,
 * mais c'est un acte volontaire depuis les réglages.
 */
@Composable
internal fun AccountSection(
    model: SettingsModel,
    state: SettingsModel.State,
    nav: NzNavigator? = null,
) {
    val colors = Sillon.colors
    val scope = rememberCoroutineScope()
    val identity = remember { runCatching { AppSettings.api()?.identity() }.getOrNull() }
    var confirmLogout by remember { mutableStateOf(false) }
    SettingsCard(title = "Compte") {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(NzSpacing.m)) {
            Column(Modifier.weight(1f)) {
                Text(identity?.name ?: "Personne", style = Sillon.type.titleSmall, color = colors.tx)
                Text(
                    text = if (identity?.admin == true) "Administrateur" else "Utilisateur",
                    style = Sillon.type.bodySmall,
                    color = colors.dim,
                )
            }
            NzButton(
                text = if (confirmLogout) "Confirmer" else "Déconnexion",
                onClick = {
                    if (!confirmLogout) {
                        confirmLogout = true
                    } else {
                        confirmLogout = false
                        scope.launch {
                            runCatching { NzBridge.core?.logout() }
                                .onSuccess { nav?.openLogin() }
                                .onFailure {
                                    fr.neezer.mobile.designsystem.NzToasts.show(
                                        fr.neezer.mobile.bridge.NzErrors.text(it),
                                    )
                                }
                        }
                    }
                },
                kind = NzButtonKind.Ghost,
                glyph = NzGlyph.LogOut,
            )
        }
    }
    if (model.canListSharedLinks) SharedLinksCard(model, state, onAll = { nav?.go(AppLink.Settings(section = LINKS_PAGE)) })
    SettingsCard(
        title = "Serveur",
    ) {
        NzButton(
            text = "Changer de serveur",
            onClick = { nav?.openSetup() },
            glyph = NzGlyph.Server,
            kind = NzButtonKind.Secondary,
        )
    }
    ServicesCard(model, state)
}

/** `ServicesSettings.svelte`: the export targets. */
@Composable
private fun ServicesCard(model: SettingsModel, state: SettingsModel.State) {
    val section = state.services
    val colors = Sillon.colors
    val context = androidx.compose.ui.platform.LocalContext.current
    // Back from the consent page: one read of the services, only when one was
    // opened from here (`services.js`'s `visibilitychange`).
    androidx.lifecycle.compose.LifecycleResumeEffect(model) {
        model.onResumed()
        onPauseOrDispose {}
    }
    // A consent URL the model produced: the platform's browser opens it, and the
    // app never sees a password (`ServicesSettings.svelte#linkSpotify`).
    androidx.compose.runtime.LaunchedEffect(model.pendingLink.toList()) {
        val link = model.pendingLink.firstOrNull() ?: return@LaunchedEffect
        runCatching {
            context.startActivity(
                android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(link.url)),
            )
        }.onFailure { fr.neezer.mobile.designsystem.NzToasts.show("Aucun navigateur pour ouvrir cette page") }
        model.pendingLink.clear()
    }
    SettingsCard(
        title = "Services de streaming",
    ) {
        NzSwap(targetState = settingsPhase(section), label = "services") { phase ->
        when (phase) {
            SETTINGS_PHASE_FAILED -> LoadFailed(cause = section.failure.orEmpty(), onRetry = { model.retry("account") })
            SETTINGS_PHASE_LOADING -> Text("Chargement…", style = Sillon.type.bodySmall, color = colors.dim)
            else -> {
                if (section.stale) StaleNote()
                val data = section.data ?: return@NzSwap
                data.services.filter { it.id != "apple" }.forEach { service ->
                    Row(
                        modifier = Modifier.fillMaxWidth().height(NzMinTouchTarget),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
                    ) {
                        Icon(if (service.id == "youtube") NzGlyph.Youtube else NzGlyph.Music, size = 18.dp, tint = if (service.linked) colors.acText else colors.dim)
                        Column(Modifier.weight(1f)) {
                            Text(service.name, style = Sillon.type.label, color = colors.tx)
                            Text(
                                text = serviceStatus(service, state.access.data?.admin == true),
                                style = Sillon.type.bodySmall,
                                color = colors.dim,
                            )
                        }
                        when {
                            service.id == "deezer" || service.file -> Unit
                            service.linked -> NzButton(
                                text = "Délier",
                                onClick = { model.disconnectService(service.id, service.name) },
                                kind = NzButtonKind.Ghost,
                                enabled = !state.busy,
                            )
                            service.ready -> NzButton(
                                text = if (service.id == "youtube" && state.youtubeOpen) "Fermer" else "Relier",
                                onClick = { model.linkService(service.id) },
                                kind = NzButtonKind.Secondary,
                                enabled = !state.busy,
                            )
                        }
                    }
                    if (service.id == "youtube" && !service.linked) {
                        fr.neezer.mobile.designsystem.NzBackHandler(enabled = state.youtubeOpen, onBack = model::toggleYoutube)
                        NzAppear(visible = state.youtubeOpen) { YoutubeConnectForm(model, state) }
                    }
                }
            }
        }
        }
    }
}

/**
 * Réglages → Serveur → « Application Spotify du serveur » (`SpotifyApp.svelte`):
 * an administrator's card, which loads, fails and is tried again on its own.
 */
@Composable
internal fun SpotifyAppCard(model: SettingsModel, state: SettingsModel.State) {
    if (!state.admin) return
    val section = state.services
    SettingsCard(title = "Application Spotify du serveur") {
        NzSwap(targetState = settingsPhase(section), label = "spotify-app") { phase ->
            when (phase) {
                SETTINGS_PHASE_FAILED -> LoadFailed(cause = section.failure.orEmpty(), onRetry = { model.retry("server") })
                SETTINGS_PHASE_LOADING -> Text("Chargement…", style = Sillon.type.bodySmall, color = Sillon.colors.dim)
                else -> section.data?.services?.firstOrNull { it.id == "spotify" }?.let { spotify ->
                    Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
                        if (section.stale) StaleNote()
                        SpotifyAppBlock(model, state, spotify)
                    }
                }
            }
        }
    }
}

/**
 * The application every account links its Spotify through: the redirect
 * address to register, copied in one tap; « Adresse non enregistrée » when the
 * server now answers elsewhere than the saved address; « Spotify exige https. »
 * for a plain address that is not the loopback; the 32-character client id, saved
 * only when it changed or the address moved.
 */
@Composable
private fun SpotifyAppBlock(model: SettingsModel, state: SettingsModel.State, spotify: uniffi.nz_ffi.ServiceData) {
    val colors = Sillon.colors
    val context = androidx.compose.ui.platform.LocalContext.current
    val current = spotify.clientId.orEmpty()
    var clientId by remember(current) { mutableStateOf(current) }
    val uri = spotify.redirectUri.orEmpty()
    val moved = current.isNotEmpty() && !spotify.redirectHere.isNullOrEmpty() && spotify.redirectHere != uri
    val savable = !state.busy && (clientId.trim() != current || moved)
    val save = { if (savable) model.saveSpotifyApp(clientId) }
    val plain = uri.startsWith("http://") && !uri.startsWith("http://127.")
    Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
        if (uri.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(colors.s2, RoundedCornerShape(NzRadius.field))
                    .padding(start = NzSpacing.m),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = uri,
                    style = Sillon.type.mono,
                    color = colors.tx,
                    modifier = Modifier.weight(1f).padding(vertical = NzSpacing.s),
                )
                fr.neezer.mobile.designsystem.NzIconButton(
                    glyph = NzGlyph.Copy,
                    contentDescription = "Copier l'URI",
                    onClick = {
                        val manager = context.getSystemService(android.content.ClipboardManager::class.java)
                        if (manager == null) {
                            fr.neezer.mobile.designsystem.NzToasts.show("Copie impossible — sélectionne l'adresse")
                        } else {
                            manager.setPrimaryClip(android.content.ClipData.newPlainText("Spotify", uri))
                            fr.neezer.mobile.designsystem.NzToasts.show("Copié")
                        }
                    },
                    size = 16.dp,
                )
            }
        }
        if (moved) SpotifyWarning("Adresse non enregistrée : enregistre à nouveau.")
        if (plain) SpotifyWarning("Spotify exige https.")
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(NzMinTouchTarget)
                    .background(colors.s2, RoundedCornerShape(NzRadius.field))
                    .padding(horizontal = NzSpacing.m),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (clientId.isEmpty()) {
                    Text("Client ID (32 caractères)", style = Sillon.type.body, color = colors.dim, maxLines = 1)
                }
                BasicTextField(
                    value = clientId,
                    onValueChange = { clientId = it.take(SPOTIFY_CLIENT_ID_LENGTH) },
                    singleLine = true,
                    textStyle = Sillon.type.body.copy(color = colors.tx),
                    cursorBrush = SolidColor(colors.acText),
                    keyboardOptions = NzCodeKeyboard,
                    keyboardActions = nzKeyboardActions(save),
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { contentDescription = "Client ID Spotify" },
                )
            }
            NzButton(
                text = "Enregistrer",
                onClick = save,
                enabled = savable,
                kind = NzButtonKind.Secondary,
            )
        }
    }
}

/** `SpotifyApp.svelte .warn`: the amber line, glyph on the first line. */
@Composable
private fun SpotifyWarning(text: String) {
    Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs)) {
        Icon(NzGlyph.Alert, size = 14.dp, tint = WARN, modifier = Modifier.padding(top = 3.dp))
        Text(text, style = Sillon.type.bodySmall, color = WARN)
    }
}

/** The web's `.warn` amber (`#f0b44c`): a caution, not the accent nor a failure. */
private val WARN = androidx.compose.ui.graphics.Color(0xFFF0B44C)

/**
 * « Relier YouTube Music » (`YoutubeConnect.svelte`): YouTube Music has no
 * consent page an app can open, so the session is the request headers of a
 * browser signed in to it, copied on a computer and pasted here. The three
 * steps ARE the form (without them nobody finds what to paste), numbered like
 * the web's `<ol>`; the server's refusal stays under the field.
 */
@Composable
private fun YoutubeConnectForm(model: SettingsModel, state: SettingsModel.State) {
    val colors = Sillon.colors
    var headers by remember { mutableStateOf("") }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 26.dp, bottom = NzSpacing.s),
        verticalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        YOUTUBE_STEPS.forEachIndexed { index, step ->
            Row(horizontalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
                Text("${index + 1}.", style = Sillon.type.bodySmall, color = colors.dim, modifier = Modifier.width(18.dp))
                Text(step, style = Sillon.type.bodySmall, color = colors.tx)
            }
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 112.dp)
                .background(colors.s2, RoundedCornerShape(NzRadius.field))
                .border(1.dp, if (state.youtubeError != null) nzDangerInk() else colors.ln, RoundedCornerShape(NzRadius.field))
                .padding(NzSpacing.m),
        ) {
            if (headers.isEmpty()) {
                Text(
                    "accept: */*\nauthorization: SAPISIDHASH …\ncookie: …\nx-goog-authuser: 0",
                    style = Sillon.type.mono,
                    color = colors.dim,
                )
            }
            BasicTextField(
                value = headers,
                onValueChange = { headers = it },
                textStyle = Sillon.type.mono.copy(color = colors.tx),
                cursorBrush = SolidColor(colors.acText),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 88.dp)
                    .semantics { contentDescription = "En-têtes de la requête YouTube Music" },
            )
        }
        state.youtubeError?.let { Text(it, style = Sillon.type.bodySmall, color = nzDangerInk()) }
        NzButton(
            text = if (state.youtubeBusy) "Vérification…" else "Relier YouTube Music",
            onClick = { model.connectYoutube(headers) },
            enabled = headers.isNotBlank() && !state.youtubeBusy,
            glyph = NzGlyph.Youtube,
        )
    }
}

/** `YoutubeConnect.svelte`'s three steps, in its words. */
private val YOUTUBE_STEPS = listOf(
    "Sur un ordinateur, ouvre music.youtube.com, connecté à ton compte.",
    "Outils de développement (F12) → onglet Réseau, puis clique sur « Bibliothèque ».",
    "Choisis une requête browse (méthode POST) → En-têtes de la requête → copie-les tous.",
)

/** A Spotify client id is 32 hexadecimal characters (`services.py#spotify_app`). */
private const val SPOTIFY_CLIENT_ID_LENGTH = 32

/** « ou coller un ARL » (`Settings.svelte .or`): a hairline, the words, a hairline. */
@Composable
private fun OrDivider(text: String) {
    val colors = Sillon.colors
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = NzSpacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.m),
    ) {
        Box(Modifier.weight(1f).height(1.dp).background(colors.ln))
        Text(text, style = Sillon.type.bodySmall, color = colors.dim)
        Box(Modifier.weight(1f).height(1.dp).background(colors.ln))
    }
}

/** `ServicesSettings.svelte#status`. */
private fun serviceStatus(service: uniffi.nz_ffi.ServiceData, admin: Boolean): String {
    if (service.id == "deezer") return if (service.ready) "Le compte Deezer du serveur" else "Proxy Deezer désactivé"
    if (service.linked) return service.account?.let { "Relié : $it" } ?: "Relié"
    if (!service.ready) {
        return if (service.id == "spotify") "Pas encore configuré sur ce serveur" else "Indisponible sur ce serveur"
    }
    return "Non relié"
}

// -- the administrator's Deezer card -------------------------------------------

@Composable
private fun DeezerArlCard(model: SettingsModel, state: SettingsModel.State) {
    val colors = Sillon.colors
    val card = state.server ?: return
    var draft by remember { mutableStateOf("") }
    val save = {
        if (draft.isNotBlank() && !state.busy) {
            model.saveDeezerArl(draft)
            draft = ""
        }
    }
    var confirmClear by remember { mutableStateOf(false) }
    var signingIn by remember { mutableStateOf(false) }
    val login = rememberDeezerLogin(
        onArl = { got ->
            signingIn = false
            model.saveDeezerLogin(got)
        },
        onCancel = { signingIn = false },
    )
    SettingsCard(
        title = "Compte Deezer (ARL)",
    ) {
        if (state.serverStale) StaleNote()
        val deezer = card.deezer
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
            Text(
                text = when {
                    state.deezerChecking -> "Vérification…"
                    state.deezer?.ok == true -> state.deezer?.account?.let { "Connecté — $it" } ?: "Connecté"
                    state.deezer?.reason == "arl" -> "ARL invalide ou expiré"
                    state.deezer?.reason == "network" -> "Deezer injoignable"
                    state.deezer?.reason == "disabled" -> "Proxy Deezer désactivé"
                    else -> "État inconnu"
                },
                style = Sillon.type.label,
                color = if (state.deezer?.ok == true) colors.acText else colors.tx,
            )
            NzButton(
                text = "Tester",
                onClick = { model.testDeezer() },
                kind = NzButtonKind.Ghost,
                glyph = NzGlyph.Refresh,
                enabled = !state.deezerChecking,
            )
        }
        Text(
            text = if (deezer.arlSet) {
                "ARL actif ${deezer.arlHint ?: ""} · source : " +
                    if (deezer.arlSource == "database") "saisi ici" else "configuration serveur"
            } else {
                "Aucun ARL configuré"
            },
            style = Sillon.type.bodySmall,
            color = colors.dim,
        )
        NzButton(
            text = if (signingIn) "Connexion en cours…" else "Se connecter avec Deezer",
            onClick = {
                signingIn = true
                login()
            },
            enabled = !signingIn && !state.busy,
            glyph = NzGlyph.Link,
            modifier = Modifier.fillMaxWidth(),
        )
        OrDivider("ou coller un ARL")
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(NzMinTouchTarget)
                    .background(colors.s2, RoundedCornerShape(NzRadius.field))
                    .padding(horizontal = NzSpacing.m),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (draft.isEmpty()) {
                    Text("Coller le nouvel ARL…", style = Sillon.type.body, color = colors.dim)
                }
                BasicTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    singleLine = true,
                    textStyle = Sillon.type.body.copy(color = colors.tx),
                    cursorBrush = SolidColor(colors.acText),
                    keyboardOptions = NzSecretKeyboard,
                    keyboardActions = nzKeyboardActions(save),
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { contentDescription = "Coller le nouvel ARL" },
                )
            }
            NzButton(
                text = "Enregistrer",
                onClick = save,
                enabled = draft.isNotBlank() && !state.busy,
            )
        }
        if (deezer.arlSource == "database") {
            NzButton(
                text = if (confirmClear) "Revenir à l'ARL du serveur ?" else "Revenir à l'ARL du serveur",
                onClick = {
                    if (confirmClear) {
                        model.clearDeezerArl()
                        confirmClear = false
                    } else {
                        confirmClear = true
                    }
                },
                kind = NzButtonKind.Ghost,
                glyph = NzGlyph.Trash,
                enabled = !state.busy,
            )
        }
    }
}

// -- the grants' plumbing ------------------------------------------------------

/** One feature of one account whose audience is being chosen. */
/** The server's French name for a feature; an older server sends none, so the id. */
internal fun featureName(feature: uniffi.nz_ffi.FeatureData): String = feature.label.ifBlank { feature.id }

internal data class GrantTarget(
    val provider: String,
    val account: String,
    val feature: String,
    val featureLabel: String,
    /** What the server holds now; a feature with no row opens as « nobody ». */
    val subjects: List<String>,
    /** `true` when the holder is named in the account (« Seulement le titulaire »). */
    val holder: Boolean = false,
)

/**
 * The subjects a feature is lent to, as the server wrote them (`access.grants_of`):
 * `all`, `g:<group id>`, `u:<user id>`. `null` is « no row »: the feature follows
 * the account; an empty list is « the holder only ». `"*"` is the whole account.
 */
internal fun subjectsOf(grants: List<uniffi.nz_ffi.GrantData>, feature: String): List<String>? =
    grants.firstOrNull { it.feature == feature }?.subjects

/** `AccessSettings.svelte#holderLine`. */
private fun holderLine(account: AccessAccountData): String {
    if (account.server) return account.owner?.let { "Compte du serveur · tenu par $it" } ?: "Compte du serveur"
    return when {
        account.mine -> "Ton compte"
        account.owner != null -> "Compte de ${account.owner}"
        else -> "Compte"
    }
}

/**
 * Who a grant names, in words (`WhoPicker.svelte`'s four states). A subject is
 * `all`, `g:<id>` or `u:<id>`; an id the lists do not know stays as the server
 * wrote it rather than vanish.
 */
internal fun subjectsLabel(
    subjects: List<String>?,
    access: uniffi.nz_ffi.AccessData?,
    holder: Boolean = false,
): String {
    if (subjects == null) return "Comme le compte"
    if (subjects.contains("all")) return "Tout le monde"
    if (subjects.isEmpty()) return if (holder) "Seulement le titulaire" else "Personne"
    return subjects.joinToString(", ") { subject ->
        val kind = subject.substringBefore(':', "")
        val id = subject.substringAfter(':', "")
        when (kind) {
            "g" -> access?.groups?.firstOrNull { it.id == id }?.name
            "u" -> access?.users?.firstOrNull { it.id == id }?.name
            else -> null
        } ?: subject
    }
}

/** The clock, read once per composition of a card (never a ticking state). */
@Composable
private fun clockNow(): Long = remember { SettingsClock.now() }

/**
 * The wall clock the cards read, fixable by the goldens: « Dernier import il y a
 * 16 j » otherwise reads « 17 j » the next day (`HomeGreeting.fixedHour`'s rule).
 */
internal object SettingsClock {
    @Volatile
    var fixedMillis: Long? = null

    fun now(): Long = fixedMillis ?: System.currentTimeMillis()
}
