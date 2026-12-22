package fr.neezer.mobile.feature.admin

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import fr.neezer.mobile.bridge.NzWrites
import fr.neezer.mobile.designsystem.Avatar
import fr.neezer.mobile.designsystem.EmptyState
import fr.neezer.mobile.designsystem.Icon
import fr.neezer.mobile.designsystem.LoadFailed
import fr.neezer.mobile.designsystem.NzBackHandler
import fr.neezer.mobile.designsystem.NzButton
import fr.neezer.mobile.designsystem.NzButtonKind
import fr.neezer.mobile.designsystem.NzCard
import fr.neezer.mobile.designsystem.NzDur
import fr.neezer.mobile.designsystem.NzEase
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzIconButton
import fr.neezer.mobile.designsystem.NzMinTouchTarget
import fr.neezer.mobile.designsystem.NzRadius
import fr.neezer.mobile.designsystem.NzSearchKeyboard
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.NzSwap
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.designsystem.nzCount
import fr.neezer.mobile.designsystem.nzSearchActions
import uniffi.nz_ffi.AdminCleanup
import uniffi.nz_ffi.AdminCredits
import uniffi.nz_ffi.AdminEnrich
import uniffi.nz_ffi.AdminInviteRow
import uniffi.nz_ffi.AdminMigrate
import uniffi.nz_ffi.AdminPlan
import uniffi.nz_ffi.AdminRules
import uniffi.nz_ffi.AdminSimilar
import uniffi.nz_ffi.AdminTranscribe
import uniffi.nz_ffi.AdminUserRow

/**
 * Réglages → *Utilisateurs* et *Serveur* (lot MB17).
 *
 * L'écran de MB16 est le point d'extension : son menu porte les deux catégories
 * et sa `when` appelle CETTE fonction. Rien d'autre de Réglages ne bouge.
 *
 * Ce que la SPA fait, dans le même ordre :
 *
 * - **Utilisateurs** (`AdminUsers.svelte`) : le compte et son rôle, l'état, la
 *   dernière connexion, la recherche par nom (sur le SERVEUR), les six pastilles,
 *   « Charger plus » jusqu'à 250 lignes, puis les invitations en attente avec
 *   « Inviter quelqu'un » et une feuille par ligne.
 * - **Serveur** (`Settings.svelte` *Serveur*) : l'archive et sa jauge, la mise à
 *   niveau des fichiers, les faits MusicBrainz, les crédits, les règles
 *   d'archivage, le nettoyage (aperçu AVANT de supprimer), le stockage et son
 *   bouton de cache, le quota d'upload, l'analyse et ses trois étapes, les
 *   voisins sonores, le remplacement automatique, la transcription, et l'état du
 *   compte Deezer.
 *
 * Aucune de ces cartes n'invente un réglage : chacune est un contrôle de la SPA.
 */
@Composable
fun AdminSections(
    section: String? = null,
    modifier: Modifier = Modifier,
    service: AdminService? = androidx.compose.runtime.remember { AppAdmin.service() },
) {
    val scope = rememberCoroutineScope()
    val model = remember(service) { service?.let { AdminModel(it, scope, writes = NzWrites.scope) } }
    LaunchedEffect(section, service) {
        model?.open(section)
    }
    if (model == null) {
        AdminCoreUnavailable(modifier)
        return
    }
    AdminPage(section = section, model = model, modifier = modifier)
}

/** The dispatch alone, over a model a test built — the real pages, no route. */
@Composable
internal fun AdminPage(section: String?, model: AdminModel, modifier: Modifier = Modifier) {
    val state = model.state
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(NzSpacing.m),
    ) {
        when {
            state.admin == false -> AdminMemberNotice()
            section == AdminModel.SECTION_USERS -> UsersPage(model, state)
            section == AdminModel.SECTION_SERVER -> ServerPage(model, state)
            else -> Unit
        }
    }
}

/** A member reached the page by a deep link: no request, and why. */
@Composable
private fun AdminMemberNotice() {
    AdminCard(
        title = "Administration du serveur",
        subtitle = "Ces pages sont réservées aux administrateurs de ce serveur. Votre compte n'a plus ce rôle : reconnectez-vous pour le vérifier.",
    ) {}
}

/** The native core could not be built: say so instead of drawing empty cards. */
@Composable
private fun AdminCoreUnavailable(modifier: Modifier) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
        AdminCard(
            title = "Administration du serveur",
            subtitle = "Le noyau de l'application n'a pas pu être chargé : ces pages sont indisponibles.",
        ) {
            Text(
                text = fr.neezer.mobile.bridge.NzBridge.failure ?: "cause inconnue",
                style = Sillon.type.bodySmall,
                color = Sillon.colors.dim,
            )
        }
    }
}

// --- *Utilisateurs* ----------------------------------------------------------

@Composable
private fun UsersPage(model: AdminModel, state: AdminModel.State) {
    Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.m)) {
        // A tap on a row opens a sheet, and the sheet IS the page until it is
        // closed: the SPA shows a modal, and a phone has no second column. The
        // list behind it is one back tap away (`closeSheet`). A pane is not a
        // phase: it keeps its own entrance (`NzSheet`).
        val sheet = state.sheet
        val openUser = state.openUser
        NzBackHandler(enabled = sheet != null || openUser != null, onBack = model::backFromSheet)
        if (sheet != null || openUser != null) {
            when (sheet) {
                is AdminModel.Sheet.Invite -> InviteSheet(model, state, sheet.source)
                is AdminModel.Sheet.InviteDetail -> InviteDetailSheet(model, state, sheet.invite)
                is AdminModel.Sheet.Confirm -> ConfirmSheet(model, state, sheet)
                null -> state.rows.users().firstOrNull { it.id == openUser }?.let { UserSheet(model, state, it) }
            }
            return@Column
        }
        // The section's phase replaces in place (M7): its cause, then the head
        // and the table. A re-emit of the same phase plays nothing (M6).
        NzSwap(targetState = adminUsersPhase(state), label = "comptes") { phase ->
            if (phase == ADMIN_USERS_FAILED) {
                LoadFailed(cause = state.usersFailure.orEmpty(), onRetry = model::retryUsers)
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.m)) {
                    UsersBody(model, state, phase as String)
                }
            }
        }
    }
}

/** The users page's phases, as the [NzSwap] target. */
internal const val ADMIN_USERS_FAILED = "echec"
internal const val ADMIN_USERS_LOADING = "chargement"
internal const val ADMIN_USERS_EMPTY = "vide"
internal const val ADMIN_USERS_LIST = "liste"

internal fun adminUsersPhase(state: AdminModel.State): String = when {
    state.usersFailure != null && state.rows.users().isEmpty() -> ADMIN_USERS_FAILED
    state.usersLoading && state.rows.isEmpty() -> ADMIN_USERS_LOADING
    state.visible.isEmpty() -> ADMIN_USERS_EMPTY
    else -> ADMIN_USERS_LIST
}

/** The head, the filters and the table — what a non-failed phase draws. */
@Composable
private fun UsersBody(model: AdminModel, state: AdminModel.State, phase: String) {
    val colors = Sillon.colors
    // `.admin-head` under 640 px: a column — the count line first (mono
    // capitals, « · Actualisé à … » in plain case after it), then the two
    // actions pushed to the end.
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (state.usersFailure == null) {
            val count = state.countLine().uppercase(java.util.Locale.FRENCH)
            val fresh = state.refreshedAt?.let { " · Actualisé à " + AdminCopy.clockTimeOf(it) }
            Text(
                text = buildAnnotatedString {
                    append(count)
                    if (fresh != null) {
                        withStyle(
                            SpanStyle(
                                fontFamily = Sillon.type.bodySmall.fontFamily,
                                letterSpacing = 0.sp,
                                color = colors.dim.copy(alpha = 0.8f),
                            ),
                        ) { append(fresh) }
                    }
                },
                style = Sillon.type.labelMono.copy(lineHeight = 16.5.sp),
                color = colors.dim,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            NzButton(
                text = "Inviter",
                onClick = { model.openInvite() },
                glyph = NzGlyph.PersonAdd,
            )
            NzIconButton(
                glyph = NzGlyph.Refresh,
                contentDescription = "Rafraîchir la liste",
                onClick = model::refresh,
                enabled = !state.usersLoading,
            )
        }
    }

    if (state.usersStale) AdminStaleNote()

    AdminSearchField(
        value = state.query,
        onValue = model::setQuery,
        onDone = model::submitQuery,
        onClear = model::clearQuery,
    )
    if (state.query.trim().length == 1) {
        AdminHint("2 caractères minimum.")
    }

    AccountFilters(state = state, onSelect = model::setFilter, onClear = model::clearFilters)

    state.actionError?.let { AdminError(it) }

    when (phase) {
        ADMIN_USERS_LOADING -> AdminHint("Chargement des comptes…")
        ADMIN_USERS_EMPTY -> EmptyAccounts(model, state)
        else -> AccountTable(model, state)
    }

    if (state.invitesLoading) AdminHint("Chargement des invitations…")
    state.invitesFailure?.let { cause ->
        AdminCardFailure(cause = cause, onRetry = model::retryInvites)
    }
    state.moreFailure?.let { cause ->
        AdminCardFailure(cause = cause, onRetry = model::loadMore)
    }

    if (state.showMore) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
        ) {
            Text(text = state.rangeLine().uppercase(java.util.Locale.FRENCH), style = Sillon.type.labelMono, color = colors.dim)
            Spacer(Modifier.weight(1f))
            NzButton(
                text = if (state.moreLoading) "Chargement…" else "Charger plus",
                onClick = model::loadMore,
                kind = NzButtonKind.Secondary,
                enabled = !state.moreLoading,
            )
        }
    } else if (state.visible.isNotEmpty()) {
        Text(text = state.rangeLine().uppercase(java.util.Locale.FRENCH), style = Sillon.type.labelMono, color = colors.dim)
    }
    if (state.capped) {
        AdminHint("${AdminCopy.MAX_ROWS} comptes chargés.")
    }
}

@Composable
private fun EmptyAccounts(model: AdminModel, state: AdminModel.State) {
    when {
        state.filter == AccountFilter.Invited && state.term.isNotEmpty() -> EmptyState(
            title = "Aucune invitation ne correspond.",
            actionLabel = "Effacer les filtres",
            onAction = model::clearFilters,
            glyph = NzGlyph.PersonAdd,
        )
        state.filter == AccountFilter.Invited -> EmptyState(
            title = "Aucune invitation en attente.",
            actionLabel = "Inviter quelqu'un",
            onAction = { model.openInvite() },
            glyph = NzGlyph.PersonAdd,
        )
        state.hasFilters -> EmptyState(
            title = "Aucun compte ne correspond.",
            actionLabel = "Effacer les filtres",
            onAction = model::clearFilters,
            glyph = NzGlyph.Users,
        )
        else -> EmptyState(
            title = "Aucun compte pour l'instant.",
            actionLabel = "Inviter quelqu'un",
            onAction = { model.openInvite() },
            glyph = NzGlyph.PersonAdd,
        )
    }
}

/**
 * `.filters`: one scrolling line of outlined pills (13/600, dim), the chosen one
 * on the accent, each with its count in mono at 72 % when it is KNOWN (`null`
 * until every account is loaded — a guess is not a count), and « Effacer les
 * filtres » as an underlined accent link at the end of the line.
 */
@Composable
private fun AccountFilters(
    state: AdminModel.State,
    onSelect: (AccountFilter) -> Unit,
    onClear: () -> Unit,
) {
    val colors = Sillon.colors
    val pill = RoundedCornerShape(NzRadius.pill)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 2.dp)
            .horizontalScroll(rememberScrollState())
            .selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AdminCopy.FILTERS.forEach { item ->
            val filter = item
            val on = state.filter == filter
            val count = state.chipCount(filter)
            Row(
                modifier = Modifier
                    .heightIn(min = NzMinTouchTarget)
                    .clip(pill)
                    .background(if (on) colors.ac else Color.Transparent, pill)
                    .border(1.dp, if (on) colors.ac else colors.ln, pill)
                    .selectable(selected = on, role = Role.RadioButton) { onSelect(filter) }
                    .padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                val ink = if (on) colors.onac else colors.dim
                Text(
                    item.label,
                    style = Sillon.type.label.copy(fontSize = 13.sp, fontWeight = if (on) FontWeight.W700 else FontWeight.W600),
                    color = ink,
                    maxLines = 1,
                )
                if (count != null) {
                    Text(
                        count.toString(),
                        style = Sillon.type.mono.copy(fontSize = 11.sp),
                        color = ink.copy(alpha = 0.72f),
                        maxLines = 1,
                    )
                }
            }
        }
        if (state.hasFilters && state.visible.isNotEmpty()) {
            Box(
                modifier = Modifier
                    .heightIn(min = NzMinTouchTarget)
                    .clickable(role = Role.Button, onClick = onClear)
                    .padding(horizontal = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    "Effacer les filtres",
                    style = Sillon.type.label.copy(
                        fontSize = 13.sp,
                        fontWeight = FontWeight.W600,
                        textDecoration = TextDecoration.Underline,
                    ),
                    color = colors.acText,
                    maxLines = 1,
                )
            }
        }
    }
}

/**
 * `.cards`: no box around the list — a hairline above it and one under each
 * card, the accounts first, then « INVITATIONS EN ATTENTE » on its own line.
 */
@Composable
private fun AccountTable(model: AdminModel, state: AdminModel.State) {
    val colors = Sillon.colors
    // A plain Column, not a LazyColumn, and deliberately: the parent (Réglages)
    // already scrolls, and this list is bounded by the SPA's own cap (250 rows,
    // 25 per page) with the search running on the SERVER. There is no 4 000-row
    // list here to window (docs/agents/mobile.md, MB17).
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 10.dp)
            .hairline(colors.ln, top = true),
    ) {
        state.visibleUsers.forEach { user ->
            AccountRowItem(
                name = user.name,
                role = AdminCopy.roleLabel(user),
                admin = user.admin,
                stateText = AdminCopy.stateLabel(user),
                stateGlyph = if (user.disabled) NzGlyph.MinusCircle else NzGlyph.Check,
                stateStrong = !user.disabled,
                detail = "Dernière connexion : " + AdminCopy.lastSeenLabel(user),
                isMe = user.name == state.adminName,
                isInvite = false,
                onClick = { model.openUser(user) },
            )
        }
        if (state.visibleInvites.isNotEmpty()) {
            if (state.filter == AccountFilter.All && state.visibleUsers.isNotEmpty()) {
                Text(
                    text = "INVITATIONS EN ATTENTE",
                    style = Sillon.type.labelMono,
                    color = colors.dim,
                    modifier = Modifier
                        .fillMaxWidth()
                        .hairline(colors.ln, top = false)
                        .padding(12.dp),
                )
            }
            state.visibleInvites.forEach { invite ->
                val key = AdminCopy.inviteKey(invite)
                AccountRowItem(
                    name = AdminCopy.inviteName(invite),
                    role = "Membre",
                    admin = false,
                    stateText = AdminCopy.inviteStateLabel(invite),
                    stateGlyph = when (key) {
                        "invite" -> NzGlyph.Link
                        "expired" -> NzGlyph.Timer
                        "revoked" -> NzGlyph.MinusCircle
                        else -> NzGlyph.Check
                    },
                    stateStrong = false,
                    detail = "Invitation créée " + AdminCopy.relativeTime(invite.created) +
                        " · " + AdminCopy.lastSeenLabel(invite),
                    isMe = false,
                    isInvite = true,
                    onClick = { model.openInviteDetail(invite) },
                )
            }
        }
    }
}

/** A 1 dp line along the top or the bottom edge, drawn behind the content. */
private fun Modifier.hairline(color: Color, top: Boolean): Modifier = drawBehind {
    val h = 1.dp.toPx()
    val y = if (top) 0f else size.height - h
    drawRect(color, topLeft = Offset(0f, y), size = Size(size.width, h))
}

/**
 * One `.row-card`: the groove avatar (40), the name in the display face with
 * « VOUS » in a bordered mono pill and the chevron at the end, the role (the
 * shield and the ink for an admin) beside the state with its glyph, then the
 * last connection — 88 dp tall, a hairline under it.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AccountRowItem(
    name: String,
    role: String,
    admin: Boolean,
    stateText: String,
    stateGlyph: NzGlyph,
    stateStrong: Boolean,
    detail: String,
    isMe: Boolean,
    isInvite: Boolean,
    onClick: () -> Unit,
) {
    val colors = Sillon.colors
    val small = Sillon.type.bodySmall.copy(fontSize = 13.sp, lineHeight = 17.sp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 88.dp)
            .hairline(colors.ln, top = false)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 14.dp)
            .semantics(mergeDescendants = true) {
                contentDescription = if (isInvite) "Ouvrir l'invitation $name" else "Ouvrir le compte de $name"
            },
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Avatar(name = name, sizeDp = 40.dp)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                Text(
                    text = name,
                    style = Sillon.type.title.copy(
                        fontSize = 16.sp,
                        lineHeight = 20.sp,
                        fontWeight = FontWeight.W600,
                        letterSpacing = (-0.01).em,
                    ),
                    color = colors.tx,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (isMe) {
                    Text(
                        text = "VOUS",
                        style = Sillon.type.mono.copy(fontSize = 10.sp, lineHeight = 12.sp, letterSpacing = 0.04.em),
                        color = colors.dim,
                        modifier = Modifier
                            .border(1.dp, colors.ln, RoundedCornerShape(NzRadius.pill))
                            .padding(horizontal = 6.dp, vertical = 3.dp),
                    )
                }
                }
                Icon(glyph = NzGlyph.ChevronRight, size = 17.dp, tint = colors.dim)
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    if (admin) Icon(glyph = NzGlyph.Shield, size = 13.dp, tint = colors.tx)
                    Text(
                        role,
                        style = if (admin) small.copy(fontWeight = FontWeight.W600) else small,
                        color = if (admin) colors.tx else colors.dim,
                        maxLines = 1,
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    val ink = if (stateStrong) colors.tx else colors.dim
                    Icon(glyph = stateGlyph, size = 14.dp, tint = ink)
                    Text(stateText, style = small, color = ink, maxLines = 1)
                }
            }
            Text(
                text = detail,
                style = Sillon.type.bodySmall.copy(fontSize = 12.5.sp, lineHeight = 17.5.sp),
                color = colors.dim,
            )
        }
    }
}

/** « Chercher un compte » — the pill field, 48 dp, with its clear button. */
@Composable
private fun AdminSearchField(
    value: String,
    onValue: (String) -> Unit,
    onDone: () -> Unit,
    onClear: () -> Unit,
) {
    val colors = Sillon.colors
    val shape = RoundedCornerShape(NzRadius.chip)
    BasicTextField(
        value = value,
        onValueChange = onValue,
        singleLine = true,
        textStyle = Sillon.type.body.copy(fontSize = 14.sp, color = colors.tx),
        cursorBrush = SolidColor(colors.acText),
        modifier = Modifier
            .fillMaxWidth()
            .height(NzMinTouchTarget)
            .semantics { contentDescription = "Rechercher un compte" },
        keyboardOptions = NzSearchKeyboard,
        keyboardActions = nzSearchActions(onDone),
        decorationBox = { inner ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = NzMinTouchTarget)
                    .clip(shape)
                    .background(colors.s1)
                    .border(1.dp, colors.ln, shape)
                    .padding(horizontal = NzSpacing.m),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
            ) {
                Icon(glyph = NzGlyph.Search, size = 16.dp, tint = colors.dim)
                Box(Modifier.weight(1f)) {
                    if (value.isEmpty()) {
                        Text(
                            text = "Rechercher un nom…",
                            style = Sillon.type.body.copy(fontSize = 14.sp),
                            color = colors.dim,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    inner()
                }
                if (value.isNotEmpty()) {
                    NzIconButton(
                        glyph = NzGlyph.Close,
                        contentDescription = "Effacer la recherche",
                        onClick = onClear,
                        size = 15.dp,
                    )
                }
            }
        },
    )
}

// --- the sheets ------------------------------------------------------------------

/** *Ouvrir le compte* — the account's facts, then its actions. */
@Composable
private fun UserSheet(model: AdminModel, state: AdminModel.State, user: AdminUserRow) {
    val colors = Sillon.colors
    val me = user.name == state.adminName
    AdminCard(
        title = user.name,
        subtitle = "${AdminCopy.roleLabel(user)} · ${AdminCopy.stateLabel(user)}" + if (me) " · vous" else "",
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = "Dernière connexion : " + AdminCopy.relativeTime(user.lastLogin),
                    style = Sillon.type.bodySmall,
                    color = colors.dim,
                )
                Text(
                    text = "Adresse e-mail : " + (user.mail ?: "—"),
                    style = Sillon.type.bodySmall,
                    color = colors.dim,
                )
                val detail = state.userDetail.data
                if (detail != null && detail.user.id == user.id) {
                    Text(
                        text = "${nzCount(detail.uploads, "fichier importé", "fichiers importés")} · ${nzCount(detail.playlists, "playlist")}",
                        style = Sillon.type.bodySmall,
                        color = colors.dim,
                    )
                } else if (state.userDetail.loading) {
                    Text(
                        text = "Chargement des fichiers et des playlists…",
                        style = Sillon.type.bodySmall,
                        color = colors.dim,
                    )
                }
            }
            NzIconButton(glyph = NzGlyph.Close, contentDescription = "Fermer", onClick = model::closeSheet)
        }

        if (me) {
            AdminHint("Compte personnel : non modifiable ici.")
        }
        state.userDetail.failure?.let { AdminHint(it, warn = true) }
        state.actionError?.let { AdminError(it) }

        AdminActionRow(
            title = if (user.admin) "Retirer les droits d'administrateur" else "Nommer administrateur",
            glyph = NzGlyph.Shield,
            enabled = !me && !state.busy,
            onClick = { model.setRole(user, !user.admin) },
        )
        AdminActionRow(
            title = if (user.disabled) "Réactiver le compte" else "Désactiver le compte",
            glyph = if (user.disabled) NzGlyph.Refresh else NzGlyph.MinusCircle,
            enabled = !me && !state.busy,
            onClick = { model.setDisabled(user, !user.disabled) },
        )
        AdminSubtitle("Zone dangereuse")
        AdminActionRow(
            title = "Supprimer le compte",
            description = "Suppression définitive.",
            glyph = NzGlyph.Trash,
            enabled = !me && !state.busy,
            danger = true,
            onClick = { model.askDelete(user) },
        )
    }
}

/** *Inviter quelqu'un* / *Renvoyer l'invitation* — and the link, shown ONCE. */
@Composable
private fun InviteSheet(model: AdminModel, state: AdminModel.State, source: AdminInviteRow?) {
    val colors = Sillon.colors
    val context = LocalContext.current
    var note by remember(source?.id) { mutableStateOf(source?.note.orEmpty()) }
    var ttl by remember(source?.id) { mutableStateOf(AdminCopy.INVITE_DEFAULT_TTL) }
    val issued = state.issuedUrl

    AdminCard(
        title = if (issued != null) "Lien d'invitation créé" else if (source != null) "Renvoyer l'invitation" else "Inviter quelqu'un",
        subtitle = when {
            issued != null -> "Lien affiché une seule fois."
            source != null -> "L'ancien lien sera révoqué."
            else -> "Usage unique, un seul compte."
        },
        onClose = if (issued != null) null else model::closeSheet,
    ) {
        if (issued != null) {
            androidx.compose.foundation.text.selection.SelectionContainer {
                Text(text = issued, style = Sillon.type.mono, color = colors.tx)
            }
            AdminHint("Copiez ce lien maintenant.", warn = true)
            AdminActions {
                NzButton(
                    text = "Copier le lien",
                    onClick = {
                        copyToClipboard(context, issued)
                        model.markIssuedDelivered()
                        model.notify("Lien copié")
                    },
                    glyph = NzGlyph.Copy,
                )
                // `InviteSheet.svelte#share`: the system share sheet (a message,
                // a mail…). A share that could not open says so, as the web's
                // « Le partage a échoué. »
                NzButton(
                    text = "Partager",
                    onClick = {
                        if (shareInvite(context, issued)) model.markIssuedDelivered() else model.notify("Le partage a échoué.")
                    },
                    glyph = NzGlyph.Share,
                    kind = NzButtonKind.Secondary,
                )
                NzButton(text = "Fermer", onClick = model::requestCloseIssued, kind = NzButtonKind.Ghost)
            }
            // The link exists in this answer only: closing before it left the
            // sheet asks first (the web's `confirmClose`).
            AnimatedVisibility(
                visible = state.confirmCloseIssued,
                enter = fadeIn(Sillon.motion.fast()),
                exit = fadeOut(Sillon.motion.tween(NzDur.Fast, NzEase.Exit)),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
                    AdminHint(AdminCopy.CLOSE_UNCOPIED, warn = true)
                    AdminActions {
                        NzButton(text = "Annuler", onClick = model::cancelCloseIssued, kind = NzButtonKind.Secondary)
                        NzButton(text = AdminCopy.CLOSE_ANYWAY, onClick = model::dismissIssued, kind = NzButtonKind.Ghost)
                    }
                }
            }
            return@AdminCard
        }

        if (source != null) {
            // The SPA's `dl.facts`: who it is for, and the validity the new link
            // KEEPS — nothing to choose, so no chips.
            InviteFact("Pour qui", source.note ?: "Sans note")
            InviteFact("Durée", AdminCopy.inviteDuration(source))
        } else {
            AdminField(
                label = "Pour qui ? (facultatif)",
                value = note,
                onValue = { if (it.length <= 64) note = it },
                numeric = false,
                hint = "${note.length}/64",
            )
            AdminSubtitle("Durée de validité")
            AdminChips(
                options = AdminCopy.INVITE_DURATIONS.map { it.first.toString() to it.second },
                selected = ttl.toString(),
                onSelect = { id -> ttl = id.toUInt() },
            )
        }
        state.actionError?.let { AdminError(it) }
        AdminActions {
            NzButton(
                text = if (state.busy) "En cours…" else if (source != null) "Créer un nouveau lien" else "Créer le lien",
                onClick = { model.createInvite(note, ttl, source) },
                glyph = NzGlyph.Link,
                enabled = !state.busy,
            )
            if (source != null) {
                NzButton(
                    text = "Révoquer",
                    // Asked first, as the SPA's inline « Révoquer l'invitation ? »:
                    // it used to revoke on the tap.
                    onClick = { model.askRevoke(source) },
                    kind = NzButtonKind.Secondary,
                    enabled = !state.busy,
                )
            }
        }
    }
}

/**
 * A pending invitation (`AdminUsers.svelte`'s detail, `kind === "invite"`): who
 * made it and when it lapses, then « Copier le lien » — or « Lien non
 * disponible » when it was not minted on this screen — « Renvoyer
 * l'invitation », and « Révoquer » under « Zone dangereuse », asked first.
 */
@Composable
private fun InviteDetailSheet(model: AdminModel, state: AdminModel.State, invite: AdminInviteRow) {
    val context = LocalContext.current
    val link = state.links[invite.id]
    AdminCard(
        title = AdminCopy.inviteName(invite),
        subtitle = "Membre · " + AdminCopy.inviteStateLabel(invite, model.now()),
        onClose = model::closeSheet,
    ) {
        InviteFact("Créée par", invite.createdBy ?: "—")
        InviteFact("Créée le", AdminCopy.absoluteTime(invite.created))
        InviteFact(
            "Expire le",
            AdminCopy.absoluteTime(invite.expires) + " (" + AdminCopy.expiryLabel(invite.expires, model.now()) + ")",
        )
        state.actionError?.let { AdminError(it) }
        if (link != null) {
            AdminActionRow(
                title = "Copier le lien",
                glyph = NzGlyph.Copy,
                onClick = {
                    copyToClipboard(context, link)
                    model.notify("Lien copié")
                },
            )
        } else {
            AdminActionRow(title = "Lien non disponible", glyph = NzGlyph.Link, onClick = {}, enabled = false)
        }
        AdminActionRow(
            title = "Renvoyer l'invitation",
            glyph = NzGlyph.Refresh,
            enabled = !state.busy,
            onClick = { model.openInvite(invite) },
        )
        AdminSubtitle("Zone dangereuse")
        AdminActionRow(
            title = "Révoquer l'invitation",
            description = "Lien révoqué immédiatement.",
            glyph = NzGlyph.MinusCircle,
            enabled = !state.busy,
            danger = true,
            onClick = { model.askRevoke(invite) },
        )
    }
}

/** One `dt`/`dd` pair of the SPA's `dl.facts`. */
@Composable
private fun InviteFact(label: String, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(text = label, style = Sillon.type.labelSmall, color = Sillon.colors.dim)
        Text(text = value, style = Sillon.type.body, color = Sillon.colors.tx)
    }
}

/** The destructive confirmation: the name is typed, the server checks it. */
@Composable
private fun ConfirmSheet(model: AdminModel, state: AdminModel.State, sheet: AdminModel.Sheet.Confirm) {
    var typed by remember(sheet.user.id) { mutableStateOf("") }
    AdminCard(
        title = when (sheet.action) {
            ConfirmAction.Delete -> "Supprimer ${sheet.user.name} ?"
            ConfirmAction.Revoke -> "Révoquer l'invitation ?"
        },
        subtitle = when (sheet.action) {
            ConfirmAction.Delete ->
                "Cette action est définitive. Ses playlists et son historique seront supprimés. L'audio déjà archivé reste sur le serveur."
            ConfirmAction.Revoke ->
                "Le lien cessera de fonctionner immédiatement. La personne n'aura plus de moyen de créer son compte avec ce lien."
        },
    ) {
        if (sheet.action == ConfirmAction.Delete) {
            state.userDetail.data?.takeIf { it.user.id == sheet.user.id }?.let { detail ->
                AdminHint(
                    "${nzCount(detail.uploads, "fichier importé", "fichiers importés")}, attribués à votre compte, aucun fichier supprimé · " +
                        "${nzCount(detail.playlists, "playlist")}.",
                )
            }
            AdminField(
                label = "Tapez ${sheet.user.name} pour confirmer",
                value = typed,
                onValue = { typed = it },
                numeric = false,
            )
        }
        state.actionError?.let { AdminError(it) }
        AdminActions {
            NzButton(
                text = when (sheet.action) {
                    ConfirmAction.Delete -> if (state.busy) "En cours…" else "Supprimer définitivement"
                    ConfirmAction.Revoke -> if (state.busy) "Révocation…" else "Révoquer l'invitation"
                },
                onClick = {
                    when (sheet.action) {
                        ConfirmAction.Delete -> model.confirmDelete(sheet.user, typed)
                        ConfirmAction.Revoke -> {
                            val invite = state.invites.firstOrNull { it.id == sheet.user.id }
                            if (invite != null) model.confirmRevoke(invite)
                        }
                    }
                },
                glyph = NzGlyph.Trash,
                enabled = !state.busy && (sheet.action == ConfirmAction.Revoke || typed.trim() == sheet.user.name.trim()),
            )
            NzButton(text = "Annuler", onClick = model::closeSheet, kind = NzButtonKind.Secondary)
        }
    }
}

/**
 * The system share sheet on a fresh invitation link (`navigator.share` in
 * `InviteSheet.svelte`, the same title and sentence). False when no app could
 * take it.
 */
internal fun shareInvite(context: Context, url: String): Boolean {
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_SUBJECT, AdminCopy.INVITE_SHARE_TITLE)
        putExtra(Intent.EXTRA_TEXT, AdminCopy.inviteShareBody(url))
    }
    return try {
        context.startActivity(
            Intent.createChooser(send, AdminCopy.INVITE_SHARE_TITLE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        true
    } catch (_: Exception) {
        false
    }
}

/** The platform clipboard: the SPA's `navigator.clipboard`, ported. */
internal fun copyToClipboard(context: Context, text: String) {
    val manager = context.getSystemService(ClipboardManager::class.java) ?: return
    manager.setPrimaryClip(ClipData.newPlainText("Neezer", text))
}

// --- *Serveur* -------------------------------------------------------------------

@Composable
private fun ServerPage(model: AdminModel, state: AdminModel.State) {
    Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.m)) {
        state.actionError?.let { AdminError(it) }
        ArchiveCard(model, state)
        MigrateCard(model, state)
        EnrichCard(model, state)
        CreditsCard(model, state)
        RulesCard(model, state)
        CleanupCard(model, state)
        StorageCard(model, state)
        QuotaSection(model, state)
        AnalysisCard(model, state)
        SimilarCard(model, state)
        AutomatchCard(model, state)
        TranscribeCard(model, state)
        // No Deezer card here: the web's Serveur page has none. The ARL card
        // (state, « Tester », the Deezer login, the pasted ARL) is Réglages →
        // Sources', and a second, read-only copy here only said so in a help line.
    }
}

@Composable
private fun ArchiveCard(model: AdminModel, state: AdminModel.State) {
    val section = state.archive
    AdminCard(
        title = "Archive du serveur",
    ) {
        section.data?.let { status ->
            if (status.running) {
                AdminGauge(
                    fraction = if (status.total == 0u) 0f else status.done.toFloat() / status.total.toFloat(),
                    label = "Archivage en cours… ${status.done} / ${status.total}",
                    detail = nzCount(status.archived, "archivé") +
                        (if (status.unavailable > 0u) " · ${nzCount(status.unavailable, "indisponible")}" else ""),
                )
                AdminHint("Le serveur continue.")
            } else {
                AdminActions {
                    AdminCopy.ARCHIVE_SCOPES.forEach { (scope, label) ->
                        NzButton(
                            text = label,
                            onClick = { model.startArchive(scope) },
                            kind = if (scope == "all") NzButtonKind.Primary else NzButtonKind.Secondary,
                            glyph = if (scope == "all") NzGlyph.Archive else null,
                        )
                    }
                }
                if (status.total > 0u) {
                    AdminHint(
                        "Dernier passage : ${nzCount(status.archived, "archivé")}" +
                            (if (status.unavailable > 0u) ", ${nzCount(status.unavailable, "indisponible")}" else "") +
                            (if (status.failed > 0u) ", ${nzCount(status.failed, "échec")}" else "") + ".",
                    )
                }
            }
            status.error?.let { AdminHint(it, warn = true) }
        }
        section.failure?.let { AdminCardFailure(it, { model.retryCard("archive") }) }
        if (section.data == null && section.failure == null) AdminHint("Chargement de l'archive…")
    }
}

@Composable
private fun MigrateCard(model: AdminModel, state: AdminModel.State) {
    val section = state.migrate
    AdminCard(
        title = "Mise à niveau des fichiers",
    ) {
        AdminLoadingHint(section)
        section.data?.let { migrate -> MigrateBody(model, migrate) }
        section.failure?.let { AdminCardFailure(it, { model.retryCard("migrate") }) }
    }
}

@Composable
private fun MigrateBody(model: AdminModel, migrate: AdminMigrate) {
    if (migrate.running) {
        AdminGauge(
            fraction = 0f,
            label = "Mise à niveau en cours… ${nzCount(migrate.done, "fichier")}",
            detail = nzCount(migrate.counts.firstOrNull { it.name == "tags" }?.count ?: 0u, "étiquette") + " · " +
                nzCount(migrate.counts.firstOrNull { it.name == "bpm" }?.count ?: 0u, "tempo appris", "tempos appris"),
            indeterminate = true,
        )
    } else {
        NzButton(
            text = "Mettre à niveau",
            onClick = model::startMigrate,
            glyph = NzGlyph.Refresh,
            kind = NzButtonKind.Secondary,
        )
        if (migrate.done > 0u || migrate.failed > 0u) {
            AdminHint(
                "Dernier passage : ${nzCount(migrate.done, "fichier")}" +
                    (if (migrate.failed > 0u) ", ${nzCount(migrate.failed, "échec")}" else "") + ".",
            )
        }
    }
    migrate.error?.let { AdminHint(it, warn = true) }
}

@Composable
private fun EnrichCard(model: AdminModel, state: AdminModel.State) {
    val section = state.enrich
    AdminCard(
        title = "Faits complétés par MusicBrainz",
    ) {
        AdminLoadingHint(section)
        section.data?.let { enrich -> EnrichBody(model, enrich) }
        section.failure?.let { AdminCardFailure(it, { model.retryCard("enrich") }) }
    }
}

@Composable
private fun EnrichBody(model: AdminModel, enrich: AdminEnrich) {
    if (enrich.running) {
        AdminGauge(
            fraction = if (enrich.tried + enrich.untried == 0u) 0f else
                enrich.tried.toFloat() / (enrich.tried + enrich.untried).toFloat(),
            label = nzCount(enrich.tried, "titre essayé", "titres essayés"),
            indeterminate = true,
        )
    } else {
        AdminActions {
            NzButton(
                text = "Compléter les faits",
                onClick = { model.startEnrich(false) },
                glyph = NzGlyph.Refresh,
                kind = NzButtonKind.Secondary,
                enabled = enrich.enabled,
            )
            NzButton(
                text = "Tout recommencer",
                onClick = { model.startEnrich(true) },
                kind = NzButtonKind.Secondary,
                enabled = enrich.enabled,
            )
        }
        val found = enrich.found.sumOf { it.count.toInt() }
        when {
            !enrich.enabled -> AdminHint("Désactivé dans la configuration ([enrich] enabled).")
            enrich.tried > 0u -> AdminHint(
                buildString {
                    append(nzCount(found, "titre complété", "titres complétés"))
                    if (enrich.found.isNotEmpty()) {
                        append(" (")
                        append(enrich.found.joinToString(", ") { "${it.count} par ${AdminCopy.ENRICH_METHODS[it.name] ?: it.name}" })
                        append(")")
                    }
                    append(", ${nzCount(enrich.untried, "pas encore essayé", "pas encore essayés")}.")
                },
            )
        }
    }
    enrich.error?.let { AdminHint(it, warn = true) }
}

@Composable
private fun CreditsCard(model: AdminModel, state: AdminModel.State) {
    val section = state.credits
    AdminCard(
        title = "Crédits des titres",
    ) {
        AdminLoadingHint(section)
        section.data?.let { credits -> CreditsBody(model, credits) }
        section.failure?.let { AdminCardFailure(it, { model.retryCard("credits") }) }
    }
}

@Composable
private fun CreditsBody(model: AdminModel, credits: AdminCredits) {
    if (credits.running) {
        AdminGauge(
            fraction = if (credits.total == 0u) 0f else
                (credits.done + credits.failed).toFloat() / credits.total.toFloat(),
            label = "${credits.done + credits.failed}/${credits.total} titres",
            detail = credits.sources.joinToString(" · ") { "${it.count} par ${it.name}" },
        )
    } else {
        AdminActions {
            NzButton(
                text = "Compléter les crédits",
                onClick = { model.startCredits(false) },
                glyph = NzGlyph.Users,
                kind = NzButtonKind.Secondary,
            )
            NzButton(
                text = "Tout recommencer",
                onClick = { model.startCredits(true) },
                kind = NzButtonKind.Secondary,
            )
        }
        if (credits.tracks > 0u) {
            AdminHint("${nzCount(credits.tracks, "titre")} avec crédits")
        }
    }
    credits.error?.let { AdminHint(it, warn = true) }
    JobFailuresBlock(credits.failures, "crédits")
}

@Composable
private fun RulesCard(model: AdminModel, state: AdminModel.State) {
    val section = state.rules
    AdminCard(
        title = "Règles d'archivage",
    ) {
        AdminLoadingHint(section)
        section.data?.let { rules -> RulesBody(model, rules) }
        section.failure?.let { AdminCardFailure(it, { model.retryCard("rules") }) }
    }
}

@Composable
private fun RulesBody(model: AdminModel, rules: AdminRules) {
    if (!rules.archiveLibrary) {
        AdminHint("Archivage désactivé côté serveur.", warn = true)
    }
    rules.events.forEach { event ->
        AdminSwitchRow(
            title = AdminCopy.EVENT_LABELS[event.id] ?: event.id,
            checked = event.on,
            onChange = { on -> model.saveRule(event.id, if (on) "true" else "false") },
        )
    }
    AdminSubtitle("Artiste mis en favori")
    AdminChips(
        options = rules.artistScopes.map { it to (AdminCopy.SCOPE_LABELS[it] ?: it) },
        selected = rules.rules.artistScope,
        onSelect = { scope -> model.saveRule("artist_scope", "\"$scope\"") },
        enabled = rules.events.firstOrNull { it.id == "on_fav_artist" }?.on == true,
    )
    if (rules.rules.artistScope != "all") {
        AdminSubtitle("Combien en prendre (N)")
        AdminChips(
            options = listOf("10", "25", "50", "100", "250").map { it to "N = $it" },
            selected = rules.rules.artistLimit.toString(),
            onSelect = { limit -> model.saveRule("artist_limit", limit) },
            enabled = rules.events.firstOrNull { it.id == "on_fav_artist" }?.on == true,
        )
    }
    AdminSubtitle("Chapitres des épisodes")
    AdminSwitchRow(
        title = "Lire les chapitres à l'archivage",
        checked = rules.rules.chapters,
        onChange = { on -> model.saveRule("chapters", if (on) "true" else "false") },
    )
    AdminSwitchRow(
        title = "Suivre aussi le lien de chapitres du fichier",
        checked = rules.rules.chapterUrls,
        onChange = { on -> model.saveRule("chapter_urls", if (on) "true" else "false") },
    )
}

@Composable
private fun CleanupCard(model: AdminModel, state: AdminModel.State) {
    val section = state.cleanup
    val rules = state.rules.data
    AdminCard(
        title = "Nettoyage automatique",
    ) {
        if (rules != null) {
            AdminSwitchRow(
                title = "Activer le nettoyage quand le disque se remplit",
                checked = rules.rules.cleanOn,
                onChange = { on -> model.saveRule("clean_on", if (on) "true" else "false") },
            )
            if (rules.rules.cleanOn) {
                CleanupPolicy(model, rules)
                CleanupPreview(model, section.data)
                // The preview's own state: it said nothing while it ran, and
                // nothing when it failed (the button seemed dead).
                if (section.loading) AdminHint("Calcul de l'aperçu…")
                section.failure?.let { AdminCardFailure(it, { model.retryCard("cleanup") }) }
            }
        } else {
            section.failure?.let { AdminCardFailure(it, { model.retryCard("cleanup") }) }
        }
    }
}

@Composable
private fun CleanupPolicy(model: AdminModel, rules: AdminRules) {
    AdminChips(
        options = listOf("5", "10", "20", "50", "100").map { it to "$it Go libres" },
        selected = rules.rules.cleanMinFreeGb.toInt().toString(),
        onSelect = { gb -> model.saveRule("clean_min_free_gb", gb) },
    )
    if (rules.rules.cleanMinFreeGb <= 0.0) {
        AdminHint("Seuil à 0 Go : rien ne sera jamais supprimé.", warn = true)
    }
    AdminChips(
        options = listOf("30", "90", "180", "365").map { it to "pas écouté depuis $it j" },
        selected = rules.rules.cleanStaleDays.toString(),
        onSelect = { days -> model.saveRule("clean_stale_days", days) },
    )
    AdminSubtitle("Ce qui est protégé")
    AdminSwitchRow(
        title = "Mes favoris",
        checked = rules.rules.cleanKeepFav,
        onChange = { on -> model.saveRule("clean_keep_fav", if (on) "true" else "false") },
    )
    AdminSwitchRow(
        title = "Les titres présents dans une playlist",
        checked = rules.rules.cleanKeepPlaylist,
        onChange = { on -> model.saveRule("clean_keep_playlist", if (on) "true" else "false") },
    )
    AdminSwitchRow(
        title = "Les épisodes de podcast",
        checked = rules.rules.cleanKeepPodcast,
        onChange = { on -> model.saveRule("clean_keep_podcast", if (on) "true" else "false") },
    )
    AdminSubtitle("Priorité de suppression")
    AdminChips(
        options = rules.cleanupOrders.map { it to (AdminCopy.ORDER_LABELS[it] ?: it) },
        selected = rules.rules.cleanOrder,
        onSelect = { order -> model.saveRule("clean_order", "\"$order\"") },
    )
}

@Composable
private fun CleanupPreview(model: AdminModel, cleanup: AdminCleanup?) {
    AdminActions {
        NzButton(
            text = "Prévisualiser",
            onClick = model::previewCleanup,
            glyph = NzGlyph.Refresh,
            kind = NzButtonKind.Secondary,
        )
        NzButton(
            text = "Libérer maintenant",
            onClick = model::runCleanup,
            glyph = NzGlyph.Trash,
            kind = NzButtonKind.Secondary,
            enabled = cleanup != null && cleanup.neededBytes > 0uL,
        )
    }
    if (cleanup == null) return
    AdminHint(
        if (cleanup.neededBytes > 0uL) {
            "Il manque ${AdminCopy.bytes(cleanup.neededBytes)} pour revenir au seuil ; ${nzCount(cleanup.tracks.size, "titre partirait", "titres partiraient")}, soit ${AdminCopy.bytes(cleanup.wouldFree)}."
        } else {
            "Le disque est au-dessus du seuil : rien ne sera supprimé. ${nzCount(cleanup.eligible, "titre serait éligible", "titres seraient éligibles")} si nécessaire."
        },
    )
    cleanup.tracks.take(12).forEach { track ->
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
            Text(
                text = track.title,
                style = Sillon.type.bodySmall,
                color = Sillon.colors.tx,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(text = track.artist, style = Sillon.type.bodySmall, color = Sillon.colors.dim)
            Text(text = AdminCopy.bytes(track.bytes), style = Sillon.type.bodySmall, color = Sillon.colors.dim)
        }
    }
}

@Composable
private fun StorageCard(model: AdminModel, state: AdminModel.State) {
    val section = state.storage
    AdminCard(
        title = "Stockage serveur",
    ) {
        section.data?.let { store ->
            AdminGauge(
                fraction = state.diskUsedShare,
                label = "${AdminCopy.bytes(store.diskFree)} libres sur le disque d'archives",
                detail = "${AdminCopy.bytes(store.diskTotal)} au total",
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(NzSpacing.l),
            ) {
                AdminStat(AdminCopy.bytes(store.archiveBytes), "Archive")
                AdminStat("${store.tracksArchived} / ${store.tracksTotal}", "Titres archivés")
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(NzSpacing.l),
            ) {
                AdminStat(AdminCopy.bytes(store.transcodeBytes), "Cache transcodage")
                AdminStat(AdminCopy.bytes(store.cacheBytes), "Cache images")
            }
            if (store.archiveDir.isNotBlank()) {
                Text(text = store.archiveDir, style = Sillon.type.mono, color = Sillon.colors.dim)
            }
            NzButton(
                text = "Vider le cache",
                onClick = model::flushCache,
                glyph = NzGlyph.Trash,
                kind = NzButtonKind.Secondary,
                enabled = !state.busy,
            )
        }
        section.failure?.let { AdminCardFailure(it, { model.retryCard("storage") }) }
    }
}

@Composable
private fun AnalysisCard(model: AdminModel, state: AdminModel.State) {
    val plan = state.plan
    val analysis = state.analysis
    AdminCard(
        title = "Analyse de la bibliothèque",
    ) {
        if (plan.data == null && plan.failure == null && analysis.data == null && analysis.failure == null) {
            AdminHint("Chargement…")
        }
        plan.data?.let { view -> PlanBody(model, view) }
        plan.failure?.let { AdminCardFailure(it, { model.retryCard("plan") }) }
        analysis.data?.let { job -> AnalysisBody(model, job) }
        analysis.failure?.let { AdminCardFailure(it, { model.retryCard("analysis") }) }
    }
}

@Composable
private fun PlanBody(model: AdminModel, plan: AdminPlan) {
    AdminGauge(
        fraction = if (plan.total == 0u) 0f else plan.current.toFloat() / plan.total.toFloat(),
        label = "${plan.current} à jour sur ${plan.total}",
        detail = buildString {
            append("${plan.never} jamais analysés")
            val stale = (plan.total - plan.current - plan.never).coerceAtLeast(0u)
            if (stale > 0u) append(" · $stale à remettre à jour")
        },
    )
    plan.stages.forEach { stage ->
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
        ) {
            Text(
                text = AdminCopy.STAGES[stage.id] ?: stage.id,
                style = Sillon.type.bodySmall,
                color = Sillon.colors.tx,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = when {
                    stage.off -> "—"
                    stage.late == 0u -> "à jour"
                    else -> "${stage.late} à faire"
                },
                style = Sillon.type.bodySmall,
                color = Sillon.colors.dim,
            )
        }
    }
    AdminSubtitle("Qui mesure")
    AdminChips(
        options = listOf("server" to "Serveur", "client" to "Cet ordinateur"),
        selected = plan.place,
        onSelect = model::saveAnalysisPlace,
    )
    AdminSubtitle("Analyse automatique")
    AdminSwitchRow(
        title = "Chaque nuit",
        checked = plan.schedule.enabled,
        onChange = { on -> model.saveSchedule(on, plan.schedule.at, plan.schedule.hours) },
    )
    if (plan.schedule.enabled) {
        AdminChips(
            options = listOf("01:00", "02:00", "03:00", "04:00").map { it to "à $it" },
            selected = plan.schedule.at,
            onSelect = { at -> model.saveSchedule(true, at, plan.schedule.hours) },
        )
        AdminChips(
            options = AdminCopy.SCHEDULE_HOURS.map { it.toString() to "pendant $it h" },
            selected = plan.schedule.hours.toString(),
            onSelect = { hours -> model.saveSchedule(true, plan.schedule.at, hours.toUInt()) },
        )
    }
    AdminActions {
        NzButton(
            text = "Mesurer maintenant",
            onClick = { model.startAnalysis(false, 0u) },
            glyph = NzGlyph.Activity,
            kind = NzButtonKind.Secondary,
        )
        NzButton(
            text = "Tout remesurer",
            onClick = { model.startAnalysis(true, 0u) },
            kind = NzButtonKind.Secondary,
        )
    }
}

@Composable
private fun AnalysisBody(model: AdminModel, job: uniffi.nz_ffi.AdminAnalysisJob) {
    if (job.running) {
        AdminGauge(
            fraction = if (job.total == 0u) 0f else job.scanned.toFloat() / job.total.toFloat(),
            label = (AdminCopy.STAGES[job.stage ?: ""] ?: "Analyse") + " · ${job.done} analysés",
            detail = "${job.scanned} / ${job.total} parcourus",
            indeterminate = job.total == 0u,
        )
        job.paused?.let { why ->
            AdminHint("En pause : ${AdminCopy.PAUSE_WHY[why] ?: why}. Reprend toute seule.")
        }
        NzButton(
            text = "Arrêter",
            onClick = model::stopAnalysis,
            kind = NzButtonKind.Secondary,
        )
    } else {
        job.error?.let { AdminHint(it, warn = true) }
        AdminHint("${nzCount(job.workersSetting, "titre")} en parallèle (0 = auto · ${job.workersAuto} sur cette machine).")
    }
    JobFailuresBlock(job.failures, "analyse")
}

@Composable
private fun SimilarCard(model: AdminModel, state: AdminModel.State) {
    val section = state.similar
    AdminCard(
        title = "Voisins sonores",
    ) {
        AdminLoadingHint(section)
        section.data?.let { similar -> SimilarBody(model, similar) }
        section.failure?.let { AdminCardFailure(it, { model.retryCard("similar") }) }
    }
}

@Composable
private fun SimilarBody(model: AdminModel, similar: AdminSimilar) {
    if (similar.running) {
        AdminGauge(fraction = 0f, label = "Calcul des voisins…", indeterminate = true)
    } else {
        AdminActions {
            NzButton(
                text = "Recalculer les voisins",
                onClick = { model.startSimilar(false) },
                glyph = NzGlyph.Activity,
                kind = NzButtonKind.Secondary,
            )
            NzButton(
                text = "Tout recommencer",
                onClick = { model.startSimilar(true) },
                kind = NzButtonKind.Secondary,
            )
        }
        if (similar.tracks > 0u) AdminHint("${nzCount(similar.tracks, "titre a ses voisins", "titres ont leurs voisins")}.")
    }
}

@Composable
private fun AutomatchCard(model: AdminModel, state: AdminModel.State) {
    val section = state.automatch
    AdminCard(
        title = "Remplacement automatique",
    ) {
        AdminLoadingHint(section)
        section.data?.let { status -> AutomatchBody(model, status) }
        section.failure?.let { AdminCardFailure(it, { model.retryCard("automatch") }) }
    }
}

@Composable
private fun AutomatchBody(model: AdminModel, status: uniffi.nz_ffi.AdminAutomatch) {
    if (!status.available) {
        AdminHint(
            "Comparaison audio indisponible sur ce serveur (numpy et ffmpeg sont nécessaires, tous deux dans l'image Docker).",
            warn = true,
        )
        return
    }
    AdminSwitchRow(
        title = "Remplacement automatique",
        hint = if (status.youtube) "Le repli YouTube peut servir de stand-in." else null,
        checked = status.enabled,
        onChange = model::setAutomatch,
    )
    if (status.running) {
        AdminGauge(
            fraction = if ((status.total ?: 0u) == 0u) 0f else status.done.toFloat() / (status.total ?: 1u).toFloat(),
            label = if (status.total == null) "Préparation…" else "Écoute… ${status.done} / ${status.total}",
            detail = if (status.matched > 0u) nzCount(status.matched, "remplacé") else null,
            indeterminate = status.total == null,
        )
        NzButton(
            text = if (status.cancel) "Arrêt…" else "Arrêter",
            onClick = model::cancelAutomatch,
            kind = NzButtonKind.Secondary,
            enabled = !status.cancel,
        )
    } else {
        NzButton(
            text = "Analyser maintenant",
            onClick = model::runAutomatch,
            glyph = NzGlyph.Zap,
            kind = NzButtonKind.Secondary,
        )
        if (status.lastCounts.isNotEmpty()) {
            AdminHint(
                "Dernier passage : " + status.lastCounts.joinToString(" · ") { count ->
                    "${count.count} " + (AdminCopy.AUTOMATCH_STATUS[count.name] ?: count.name)
                },
            )
        }
        status.lastStopped?.let { AdminHint("Interrompu : Deezer injoignable.", warn = true) }
    }
    status.recent.take(10).forEach { row ->
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs)) {
            Text(
                text = row.fromTitle + " → " + row.toTitle,
                style = Sillon.type.bodySmall,
                color = Sillon.colors.tx,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(text = AdminCopy.percent(row.score), style = Sillon.type.bodySmall, color = Sillon.colors.acText)
        }
    }
    status.misses.take(10).forEach { miss ->
        AdminHint(
            "${miss.title} — " + (AdminCopy.automatchReason(miss.reason)
                .ifBlank { AdminCopy.AUTOMATCH_STATUS[miss.status] ?: miss.status }),
        )
    }
}

@Composable
private fun TranscribeCard(model: AdminModel, state: AdminModel.State) {
    val section = state.transcribe
    val settings = section.data
    AdminCard(
        title = "Transcription des podcasts",
    ) {
        AdminLoadingHint(section)
        settings?.let { TranscribeBody(model, it, section.loading) }
        section.failure?.let { AdminCardFailure(it, { model.retryCard("transcribe") }) }
    }
}

@Composable
private fun TranscribeBody(model: AdminModel, settings: AdminTranscribe, probing: Boolean) {
    if (!settings.available) {
        AdminHint("La transcription n'est pas disponible sur ce serveur.", warn = true)
    }
    AdminCopy.transcribeDestination(
        settings.destination,
        settings.workersEnrolled.toInt(),
        settings.workersOnline.toInt(),
    )
        .takeIf { it.isNotEmpty() }
        ?.let { AdminHint("Exécution : $it.") }
    AdminSwitchRow(
        title = "Transcrire les podcasts",
        checked = settings.enabled,
        onChange = { on -> model.saveTranscribe("enabled", if (on) "true" else "false") },
    )
    AdminCopy.transcribeReason(settings.reason).takeIf { it.isNotEmpty() }?.let { AdminHint(it, warn = true) }

    AdminSubtitle("Langue des prochaines transcriptions")
    AdminChips(
        options = settings.languages.map { it to AdminCopy.languageLabel(it) },
        selected = settings.language,
        onSelect = { code -> model.saveTranscribe("language", "\"$code\"") },
    )
    AdminSubtitle("Durée maximale d'un épisode")
    AdminChips(
        options = AdminCopy.MINUTE_SHORTCUTS.map { it.toString() to "$it min" },
        selected = settings.maxMinutes.toString(),
        onSelect = { minutes -> model.saveTranscribe("max_minutes", minutes) },
    )
    var minutesDraft by remember(settings.maxMinutes) { mutableStateOf(settings.maxMinutes.toString()) }
    AdminField(
        label = "Durée maximale d'un épisode (minutes)",
        value = minutesDraft,
        onValue = { minutesDraft = it.filter(Char::isDigit).take(4) },
        suffix = "min",
        hint = "Entre 5 et ${AdminCopy.MAX_MINUTES_MAX}.",
        onDone = {
            AdminCopy.maxMinutes(minutesDraft)?.let { minutes ->
                minutesDraft = minutes.toString()
                if (minutes != settings.maxMinutes.toInt()) model.saveTranscribe("max_minutes", minutes.toString())
            }
        },
    )
    AdminSubtitle("Budget automatique par jour")
    AdminChips(
        options = listOf("0", "30", "60", "120", "240").map { it to "$it min" },
        selected = settings.dailyMinutes.toString(),
        onSelect = { minutes -> model.saveTranscribe("daily_minutes", minutes) },
    )
    AdminHint("0 = illimité.")
    AdminSubtitle("Recherche dans les transcriptions")
    AdminHint(
        if (settings.searchSegments > 0uL) {
            "${settings.searchSegments} segments au plus."
        } else {
            "Toute la bibliothèque."
        },
    )
    settings.engineName?.let { name ->
        AdminHint(
            (if (settings.destination == "server") "Moteur : " else "Moteur local : ") + name +
                (settings.engineVersion?.let { " $it" } ?: "") +
                " — " + (if (settings.engineOk) "trouvé" else "absent"),
        )
    }
    settings.modelName?.let { name ->
        AdminHint(
            "Modèle : $name" +
                (if (settings.modelSizeMb > 0u) " · ${settings.modelSizeMb} Mo" else "") +
                " — " + (if (settings.modelOk) "valide" else "invalide"),
        )
    }
    if (settings.threads > 0u && settings.destination == "server") {
        AdminHint("${settings.threads} fils de calcul sur ce serveur.")
    }
    if (settings.workersEnrolled > 0u && settings.workersOnline == 0u) {
        AdminHint("Appareil enrôlé hors ligne.", warn = true)
    }
    if (settings.runningNow > 0u || settings.queued > 0u) {
        AdminHint("File : ${settings.runningNow} en cours, ${settings.queued} en attente.")
    }
    NzButton(
        text = if (probing) "Vérification…" else "Tester le moteur",
        onClick = model::probeTranscribe,
        glyph = NzGlyph.Refresh,
        kind = NzButtonKind.Secondary,
        enabled = !probing,
    )
}

@Composable
private fun QuotaSection(model: AdminModel, state: AdminModel.State) {
    val section = state.server
    AdminCard(
        title = "Quota d'upload (utilisateurs non-admin)",
    ) {
        AdminField(
            label = "Go par utilisateur",
            value = state.quotaValue,
            onValue = model::setQuotaDraft,
            suffix = "Go",
            onDone = model::saveQuota,
        )
        section.failure?.let { AdminCardFailure(it, { model.retryCard("server") }) }
    }
}
