package fr.neezer.mobile.feature.playlist

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import fr.neezer.mobile.designsystem.Avatar
import fr.neezer.mobile.designsystem.CoverImage
import fr.neezer.mobile.designsystem.Icon
import fr.neezer.mobile.designsystem.NzArt
import fr.neezer.mobile.designsystem.NzButton
import fr.neezer.mobile.designsystem.NzButtonKind
import fr.neezer.mobile.designsystem.NzCard
import fr.neezer.mobile.designsystem.NzChip
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzIconButton
import fr.neezer.mobile.designsystem.NzMinTouchTarget
import fr.neezer.mobile.designsystem.NzMoreRow
import fr.neezer.mobile.designsystem.NzNameField
import fr.neezer.mobile.designsystem.NzNameKeyboard
import fr.neezer.mobile.designsystem.NzRadius
import fr.neezer.mobile.designsystem.NzRowTitle
import fr.neezer.mobile.designsystem.NzSearchField
import fr.neezer.mobile.designsystem.NzSegmented
import fr.neezer.mobile.designsystem.NzSelect
import fr.neezer.mobile.designsystem.NzSheet
import fr.neezer.mobile.designsystem.NzSheetActions
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.NzSwitch
import fr.neezer.mobile.designsystem.NzTickBox
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.designsystem.nzDangerInk
import fr.neezer.mobile.designsystem.nzDuration
import fr.neezer.mobile.designsystem.nzItems
import fr.neezer.mobile.designsystem.nzKeyboardActions
import fr.neezer.mobile.designsystem.nzMix
import fr.neezer.mobile.designsystem.nzSearchActions
import java.util.Locale
import uniffi.nz_ffi.PlaylistMember
import uniffi.nz_ffi.PlaylistRole

/**
 * The playlist's sheets (lot MB9): the ⋯ menu, the collaborators
 * (`PlaylistMembersSheet.svelte`), the export panel (`ExportSheet.svelte`) with its
 * four tabs, and the one confirmation before a destructive act.
 *
 * Each one draws from the model's own state and reports presses through
 * [PlaylistSheetActions]; nothing here reaches for the core.
 */
data class PlaylistSheetActions(
    val close: () -> Unit = {},
    val openMembers: () -> Unit = {},
    val openExport: () -> Unit = {},
    val openRename: () -> Unit = {},
    val delete: () -> Unit = {},
    val leave: () -> Unit = {},
    val confirm: () -> Unit = {},
    val cancelConfirm: () -> Unit = {},
    val inviteName: (String) -> Unit = {},
    val inviteRole: (PlaylistRole) -> Unit = {},
    val invite: () -> Unit = {},
    val setRole: (PlaylistMember, PlaylistRole) -> Unit = { _, _ -> },
    val removeMember: (PlaylistMember) -> Unit = {},
    val chooseTab: (ExportTab) -> Unit = {},
    val chooseFormat: (String) -> Unit = {},
    val chooseListFormat: (String) -> Unit = {},
    val chooseService: (String) -> Unit = {},
    val exportName: (String) -> Unit = {},
    val togglePublic: () -> Unit = {},
    val sendExport: () -> Unit = {},
    val resetJob: () -> Unit = {},
    val toggleMissing: () -> Unit = {},
    val downloadList: () -> Unit = {},
    val copyMissing: () -> Unit = {},
    val createLink: () -> Unit = {},
    val shareLink: () -> Unit = {},
    val revokeLink: () -> Unit = {},
    val downloadArchive: () -> Unit = {},
    val cancelArchive: () -> Unit = {},
    /** « Donner un genre » — an administrator's only, on a list with titles. */
    val tagGenre: (() -> Unit)? = null,
    /** « Déplacer vers un dossier… » — only for a list of the person's library (`myEntry`). */
    val moveToFolder: (() -> Unit)? = null,
    /** « Retirer du dossier » — only while it is in one. */
    val removeFromFolder: (() -> Unit)? = null,
    /** « Épingler pour la voiture » / « Retirer de la voiture » (`carPin`). */
    val toggleCar: (() -> Unit)? = null,
    val carPinned: Boolean = false,
    /** « Lire ensuite » — the whole list right after what plays. */
    val queueNext: (() -> Unit)? = null,
    /** « Ajouter à la file » — the whole list at the end of the queue. */
    val queueLast: (() -> Unit)? = null,
    /** « Lancer en Flow » — a Flow that plays this list's titles first. */
    val flow: (() -> Unit)? = null,
    /** « Ajouter des titres » and « Modifier », on a list the person may edit. */
    val addTracks: () -> Unit = {},
    val toggleEdit: () -> Unit = {},
    /** « Archiver sur le serveur », on a list they only read (`TrackBrowser#downloadAll`). */
    val archiveAll: () -> Unit = {},
    /** « Mélanger l'ordre des titres »: the stored order, for good. */
    val shuffleOrder: () -> Unit = {},
)

/** The ⋯ menu: the acts a playlist is for, never a bare delete icon. */
@Composable
fun PlaylistMoreSheet(state: PlaylistModel.State, actions: PlaylistSheetActions) {
    NzSheet(visible = state.more, onDismiss = actions.close, scrolls = true) {
        if (state.editable) {
            NzMoreRow("Ajouter des titres", NzGlyph.Plus) {
                actions.close()
                actions.addTracks()
            }
            NzMoreRow("Modifier", NzGlyph.Edit) {
                actions.close()
                actions.toggleEdit()
            }
            SheetRule()
        }
        // The queue first, as in Spotify's and Apple Music's playlist menu; only
        // a list with titles has something to queue.
        if ((state.rows?.len() ?: 0) > 0) {
            actions.queueNext?.let { next ->
                NzMoreRow("Lire ensuite", NzGlyph.Next) {
                    actions.close()
                    next()
                }
            }
            actions.queueLast?.let { last ->
                NzMoreRow("Ajouter à la file", NzGlyph.Queue) {
                    actions.close()
                    last()
                }
            }
            actions.flow?.let { flow ->
                NzMoreRow("Lancer en Flow", NzGlyph.Radio) {
                    actions.close()
                    flow()
                }
            }
        }
        NzMoreRow("Exporter", NzGlyph.Archive) {
            actions.close()
            actions.openExport()
        }
        if (!state.editable) {
            NzMoreRow("Archiver sur le serveur", NzGlyph.Server, enabled = !state.archiving && state.trackCount > 0) {
                actions.close()
                actions.archiveAll()
            }
        }
        actions.moveToFolder?.let { move ->
            NzMoreRow("Déplacer vers un dossier…", NzGlyph.FolderMove) {
                actions.close()
                move()
            }
        }
        actions.removeFromFolder?.let { remove ->
            NzMoreRow("Retirer du dossier", NzGlyph.FolderMinus) {
                actions.close()
                remove()
            }
        }
        actions.toggleCar?.let { toggle ->
            val label = if (actions.carPinned) "Retirer de la voiture" else "Épingler pour la voiture"
            NzMoreRow(label, NzGlyph.Pin) {
                actions.close()
                toggle()
            }
        }
        actions.tagGenre?.let { tag ->
            if ((state.rows?.len() ?: 0) > 0) {
                NzMoreRow("Donner un genre", NzGlyph.Tag) {
                    actions.close()
                    tag()
                }
            }
        }
        if (state.editable && (state.page?.meta?.nbTracks?.toInt() ?: 0) > 1) {
            NzMoreRow("Mélanger l'ordre des titres", NzGlyph.Shuffle, enabled = !state.shuffling) {
                actions.close()
                actions.shuffleOrder()
            }
        }
        NzMoreRow("Collaborateurs", NzGlyph.Users) {
            actions.close()
            actions.openMembers()
        }
        if (state.canManage) {
            NzMoreRow("Renommer", NzGlyph.Edit) {
                actions.close()
                actions.openRename()
            }
            NzMoreRow("Supprimer la playlist", NzGlyph.Trash, danger = true) {
                actions.close()
                actions.delete()
            }
        }
        if (state.role == PlaylistRole.EDITOR || state.role == PlaylistRole.VIEWER) {
            NzMoreRow("Quitter la playlist", NzGlyph.LogOut) {
                actions.close()
                actions.leave()
            }
        }
    }
}

/** The hairline between the acts of the list being drawn and the rest. */
@Composable
private fun SheetRule() {
    Box(Modifier.fillMaxWidth().padding(vertical = NzSpacing.xs).height(1.dp).background(Sillon.colors.ln))
}

/** A sheet's head as the web draws it: the 24/700 title, its line, a badge, the cross. */
@Composable
private fun SheetHead(title: String, onClose: () -> Unit, sub: String? = null, badge: String? = null) {
    val colors = Sillon.colors
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(NzSpacing.xs)) {
            Text(
                text = title,
                style = Sillon.type.title.copy(
                    fontSize = 24.sp,
                    lineHeight = 26.4.sp,
                    fontWeight = FontWeight.W700,
                    letterSpacing = (-0.02).em,
                ),
                color = colors.tx,
            )
            if (!sub.isNullOrBlank()) {
                Text(
                    text = sub,
                    style = Sillon.type.bodySmall,
                    color = colors.dim,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (badge != null) SheetTag(badge)
        }
        NzIconButton(glyph = NzGlyph.Close, contentDescription = "Fermer", onClick = onClose)
    }
}

/** `.badge` / `.you`: 10 px mono capitals in a hairline pill. */
@Composable
private fun SheetTag(text: String, modifier: Modifier = Modifier) {
    val colors = Sillon.colors
    Text(
        text = text.uppercase(Locale.FRANCE),
        style = Sillon.type.labelMono.copy(fontSize = 10.sp, lineHeight = 12.sp),
        color = colors.dim,
        maxLines = 1,
        modifier = modifier
            .border(1.dp, colors.ln, RoundedCornerShape(NzRadius.chip))
            .padding(horizontal = 8.dp, vertical = 3.dp),
    )
}

/**
 * The collaborators (`PlaylistMembersSheet.svelte`): who is on it, the owner
 * first; for an owner or an admin a role and « Retirer » per person, then one
 * exact account name to invite. Everyone else sees the list and can leave.
 * [me] is the person's own account name, marked « Toi ».
 */
@Composable
fun PlaylistMembersSheet(state: PlaylistModel.State, actions: PlaylistSheetActions, me: String = "") {
    val sheet = state.members ?: return
    val colors = Sillon.colors
    val owner = sheet.members.firstOrNull { it.role == PlaylistRole.OWNER } ?: sheet.members.firstOrNull()
    val others = sheet.members.filter { it !== owner }
    val managed = sheet.canManage && !sheet.denied
    val idle = sheet.busy.isEmpty()
    NzSheet(visible = true, onDismiss = actions.close) {
        SheetHead(
            title = "Collaborateurs",
            onClose = actions.close,
            sub = state.displayTitle,
            badge = when {
                sheet.role == PlaylistRole.VIEWER && !sheet.canManage -> "Lecture seule"
                sheet.admin && sheet.role == PlaylistRole.ADMIN -> "Administrateur"
                else -> null
            },
        )
        LazyColumn(modifier = Modifier.weight(1f, fill = false)) {
            if (owner != null) {
                item(key = "owner") {
                    MemberRow(owner, me, trailing = { RoleWord("Propriétaire") })
                    SheetRule()
                }
            }
            nzItems(others, key = { it.id }) { member ->
                MemberRow(member, me) {
                    if (managed) {
                        NzSelect(
                            options = MEMBER_ROLES,
                            selected = member.role,
                            onSelect = { role -> actions.setRole(member, role) },
                            label = "Rôle de ${member.name}",
                            modifier = Modifier.width(140.dp),
                            enabled = idle,
                        )
                        NzIconButton(
                            glyph = NzGlyph.Trash,
                            contentDescription = "Retirer ${member.name}",
                            onClick = { actions.removeMember(member) },
                            size = 17.dp,
                            tint = colors.dim,
                            enabled = idle,
                        )
                    } else {
                        RoleWord(roleLabel(member.role))
                    }
                }
            }
            if (sheet.members.isEmpty()) {
                item(key = "nobody") {
                    Text(
                        "La liste des collaborateurs est vide.",
                        style = Sillon.type.bodySmall,
                        color = colors.dim,
                        modifier = Modifier.padding(top = NzSpacing.l),
                    )
                }
            }
            if (managed) item(key = "invite") { InviteForm(sheet, actions) }
            // The titles only this person can play (their uploads) stay theirs on a shared list.
            val private = state.page?.meta?.privateTracks?.toInt() ?: 0
            if (private > 0) {
                item(key = "private") {
                    Row(
                        modifier = Modifier.padding(top = NzSpacing.l),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
                    ) {
                        Icon(
                            glyph = NzGlyph.Eye,
                            size = 15.dp,
                            tint = colors.dim,
                            contentDescription = null,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                        Text(privateNote(private), style = Sillon.type.bodySmall, color = colors.dim)
                    }
                }
            }
            if (sheet.role == PlaylistRole.EDITOR || sheet.role == PlaylistRole.VIEWER) {
                item(key = "leave") {
                    NzButton(
                        text = if (sheet.busy == "leave") "Départ…" else "Quitter la playlist",
                        onClick = actions.leave,
                        kind = NzButtonKind.Secondary,
                        glyph = NzGlyph.LogOut,
                        enabled = idle,
                        modifier = Modifier.padding(top = 18.dp),
                    )
                }
            }
            if (sheet.error != null) {
                item(key = "error") { SheetError(sheet.error) }
            }
        }
    }
}

/** What a member can be given (`PlaylistMembersSheet.svelte`'s two options). */
private val MEMBER_ROLES = listOf(PlaylistRole.EDITOR, PlaylistRole.VIEWER).map { it to roleLabel(it) }

@Composable
private fun RoleWord(text: String) {
    Text(text, style = Sillon.type.mono.copy(fontSize = 11.sp, lineHeight = 14.sp), color = Sillon.colors.dim, maxLines = 1)
}

/** `.person`: a 40 dp face, the name, « Toi », then what may be done with them. */
@Composable
private fun MemberRow(member: PlaylistMember, me: String, trailing: @Composable RowScope.() -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.m),
    ) {
        Avatar(name = member.name, sizeDp = 40.dp)
        // « Toi » under the name: beside it, the role and « Retirer » left a
        // five-letter name two letters at 360 dp.
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                member.name,
                style = Sillon.type.rowTitle,
                color = Sillon.colors.tx,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (me.isNotEmpty() && member.name == me) SheetTag("Toi")
        }
        trailing()
    }
}

/** `.invite`: the exact account name, the right it gets, « Inviter ». */
@Composable
private fun InviteForm(sheet: PlaylistModel.MembersUi, actions: PlaylistSheetActions) {
    val ready = sheet.busy.isEmpty() && sheet.username.isNotBlank()
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 18.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(Sillon.colors.s2)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("INVITER UN COMPTE", style = Sillon.type.labelMono, color = Sillon.colors.dim)
        NzNameField(
            value = sheet.username,
            onValueChange = actions.inviteName,
            label = "Nom d'utilisateur",
            keyboardOptions = KeyboardOptions(
                imeAction = ImeAction.Done,
                capitalization = KeyboardCapitalization.None,
                autoCorrectEnabled = false,
            ),
            onDone = { if (ready) actions.invite() },
        )
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            MEMBER_ROLES.forEach { (role, word) ->
                NzChip(
                    text = word,
                    selected = sheet.newRole == role,
                    onClick = { actions.inviteRole(role) },
                    modifier = Modifier.weight(1f),
                    onSheet = true,
                )
            }
        }
        NzButton(
            text = if (sheet.busy == "invite") "Invitation…" else "Inviter",
            onClick = actions.invite,
            enabled = ready,
            modifier = Modifier.align(Alignment.End).widthIn(min = 120.dp),
        )
    }
}

/** `.err`: what went wrong, in a box of its own. */
@Composable
private fun SheetError(text: String) {
    val colors = Sillon.colors
    val shape = RoundedCornerShape(12.dp)
    val red = Color(0xFFFF6B6B)
    Text(
        text = text,
        style = Sillon.type.bodySmall,
        color = colors.tx,
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 14.dp)
            .background(nzMix(red, colors.s1, 0.10f), shape)
            .border(1.dp, nzMix(red, colors.ln, 0.45f), shape)
            .semantics { liveRegion = LiveRegionMode.Polite }
            .padding(horizontal = 12.dp, vertical = 10.dp),
    )
}

/**
 * A one-line field in Sillon's own shape: the design system draws buttons, chips
 * and switches, and a text field is Material3's themed here rather than copied
 * into `:designsystem` (that module is MB1's, one writer per file).
 */
@Composable
internal fun PlaylistField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    singleLine: Boolean = false,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    /** The keyboard's « Terminé »: the sheet's own button (Enter on the web). */
    onDone: (() -> Unit)? = null,
    /** The keyboard's magnifier, on a field that asks the server. */
    onSearch: (() -> Unit)? = null,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        placeholder = { Text(placeholder, style = Sillon.type.bodySmall) },
        singleLine = singleLine,
        keyboardOptions = keyboardOptions,
        keyboardActions = if (onSearch != null) nzSearchActions(onSearch) else nzKeyboardActions(onDone),
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(NzRadius.chip),
    )
}

/** The role in French (`actions.js#roleLabel`). */
internal fun roleLabel(role: PlaylistRole): String = when (role) {
    PlaylistRole.OWNER -> "Propriétaire"
    PlaylistRole.EDITOR -> "Peut modifier"
    PlaylistRole.VIEWER -> "Lecture seule"
    PlaylistRole.ADMIN -> "Administrateur"
    PlaylistRole.PUBLIC -> "Lien public"
}

/**
 * The presses the export sheet reports (`ExportSheet.svelte`), whatever it
 * exports: [ExportController.actions] wires them to the one flow.
 */
data class ExportActions(
    val close: () -> Unit = {},
    val chooseTab: (ExportTab) -> Unit = {},
    val chooseFormat: (String) -> Unit = {},
    val chooseListFormat: (String) -> Unit = {},
    val chooseService: (String) -> Unit = {},
    val exportName: (String) -> Unit = {},
    val togglePublic: () -> Unit = {},
    val sendExport: () -> Unit = {},
    val resetJob: () -> Unit = {},
    val toggleMissing: () -> Unit = {},
    val downloadList: () -> Unit = {},
    val copyMissing: () -> Unit = {},
    val createLink: () -> Unit = {},
    val shareLink: () -> Unit = {},
    val revokeLink: () -> Unit = {},
    val downloadArchive: () -> Unit = {},
    val cancelArchive: () -> Unit = {},
)

/** The playlist sheet's presses, narrowed to the export panel's. */
internal fun PlaylistSheetActions.export(): ExportActions = ExportActions(
    close = close,
    chooseTab = chooseTab,
    chooseFormat = chooseFormat,
    chooseListFormat = chooseListFormat,
    chooseService = chooseService,
    exportName = exportName,
    togglePublic = togglePublic,
    sendExport = sendExport,
    resetJob = resetJob,
    toggleMissing = toggleMissing,
    downloadList = downloadList,
    copyMissing = copyMissing,
    createLink = createLink,
    shareLink = shareLink,
    revokeLink = revokeLink,
    downloadArchive = downloadArchive,
    cancelArchive = cancelArchive,
)

/** The playlist's export panel: [ExportSheet] on the playlist's own state. */
@Composable
fun PlaylistExportSheet(state: PlaylistModel.State, actions: PlaylistSheetActions, archive: ArchiveJob? = null) {
    val export = state.export ?: return
    ExportSheet(export = export, actions = actions.export(), archive = archive)
}

/** The tab labels, in the SPA's order; « Lien » only for a [ExportUi.linkable] target. */
fun exportTabs(export: ExportUi): List<String> = when {
    !export.target.listable -> emptyList()
    export.linkable -> listOf("Service", "Audio", "Liste", "Lien")
    else -> listOf("Service", "Audio", "Liste")
}

/**
 * The export panel (`ExportSheet.svelte`): the audio ZIP, another service, a LIST
 * file, and the public read-only link — the last tab only for a playlist the
 * caller may manage (never the favourites).
 *
 * [archive] is the process's running audio export ([ArchiveExporter]), whatever
 * list it is for: the Audio tab follows it for this list, and waits while it
 * runs for another (one Bulk export at a time).
 */
@Composable
fun ExportSheet(export: ExportUi, actions: ExportActions, archive: ArchiveJob? = null) {
    val colors = Sillon.colors
    val canLink = export.linkable
    NzSheet(visible = true, onDismiss = actions.close) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Exporter", style = Sillon.type.titleSmall, color = colors.tx)
            Spacer(Modifier.weight(1f))
            NzIconButton(glyph = NzGlyph.Close, contentDescription = "Fermer", onClick = actions.close)
        }
        Text(
            // The SPA's « Cet album — « Titre » »: what is exported, then its name.
            if (export.title.isBlank()) export.target.subject else "${export.target.subject} — « ${export.title} »",
            style = Sillon.type.bodySmall,
            color = colors.dim,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        val tabs = exportTabs(export)
        if (tabs.isEmpty()) {
            // A podcast: the ZIP alone, no strip of one tab (the SPA's `!listable`).
            AudioTab(export, actions, archive)
            return@NzSheet
        }
        val index = when (export.tab) {
            ExportTab.Service -> 0
            ExportTab.Audio -> 1
            ExportTab.List -> 2
            ExportTab.Link -> if (canLink) 3 else 0
        }
        NzSegmented(
            options = tabs,
            selectedIndex = index,
            onSelect = { at ->
                actions.chooseTab(
                    when (tabs[at]) {
                        "Service" -> ExportTab.Service
                        "Audio" -> ExportTab.Audio
                        "Liste" -> ExportTab.List
                        else -> ExportTab.Link
                    },
                )
            },
        )
        when (export.tab) {
            ExportTab.Audio -> AudioTab(export, actions, archive)
            ExportTab.List -> ListTab(export, actions)
            ExportTab.Service -> ServiceTab(export, actions)
            ExportTab.Link -> if (canLink) LinkTab(export, actions) else ServiceTab(export, actions)
        }
    }
}

@Composable
private fun AudioTab(export: ExportUi, actions: ExportActions, archive: ArchiveJob?) {
    val colors = Sillon.colors
    when {
        export.formatsLoading -> Text("Chargement des formats…", style = Sillon.type.bodySmall, color = colors.dim)
        export.formatsFailure != null -> Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
            Text("Impossible de lire les formats : ${export.formatsFailure}", style = Sillon.type.bodySmall, color = colors.dim)
        }
        export.formats.isEmpty() -> Text(
            "Aucun format d'export disponible sur ce serveur.",
            style = Sillon.type.bodySmall,
            color = colors.dim,
        )
        else -> Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
            val running = archive?.takeIf { it.isFor(export.target) }
            export.formats.forEach { format ->
                ChoiceRow(
                    label = format.label,
                    detail = ".${format.ext}",
                    selected = (running?.fmt ?: export.fmt) == format.id,
                    enabled = running == null,
                    onClick = { actions.chooseFormat(format.id) },
                )
            }
            Spacer(Modifier.height(NzSpacing.xxs))
            if (running != null) {
                ArchiveProgress(running, actions.cancelArchive)
            } else {
                NzButton(
                    text = "Télécharger le ZIP",
                    onClick = actions.downloadArchive,
                    glyph = NzGlyph.Download,
                    enabled = archive == null && export.fmt != null,
                )
            }
        }
    }
}

/**
 * The running ZIP export: where it is, and « Annuler » — the Audio tab's, and
 * the show's transcript export's (one exporter, one line).
 */
@Composable
fun ArchiveProgress(job: ArchiveJob, onCancel: () -> Unit) {
    val colors = Sillon.colors
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = NzMinTouchTarget),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(18.dp),
            color = colors.acText,
            trackColor = colors.s2,
            strokeWidth = 2.dp,
        )
        Text(
            job.label,
            modifier = Modifier.weight(1f),
            style = Sillon.type.bodySmall,
            color = colors.tx,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        NzButton(text = "Annuler", onClick = onCancel, kind = NzButtonKind.Secondary)
    }
}

@Composable
private fun ListTab(export: ExportUi, actions: ExportActions) {
    Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
        export.listFormats.forEach { format ->
            ChoiceRow(
                label = format.label,
                detail = ".${format.ext}",
                selected = export.listFmt == format.id,
                onClick = { actions.chooseListFormat(format.id) },
            )
        }
        Spacer(Modifier.height(NzSpacing.xxs))
        NzButton(
            text = "Partager la liste",
            onClick = actions.downloadList,
            glyph = NzGlyph.Share,
            kind = NzButtonKind.Secondary,
        )
    }
}

@Composable
private fun ServiceTab(export: ExportUi, actions: ExportActions) {
    val colors = Sillon.colors
    val services = export.services
    val job = export.job
    when {
        export.servicesFailure != null -> Text(
            "Impossible de lire les comptes reliés : ${export.servicesFailure}",
            style = Sillon.type.bodySmall,
            color = colors.dim,
        )

        services == null -> Text("Chargement des services…", style = Sillon.type.bodySmall, color = colors.dim)

        job != null -> Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
            Text(
                text = jobLabel(job),
                style = Sillon.type.bodySmall,
                color = if (job.error != null) nzDangerInk() else colors.dim,
            )
            job.error?.let {
                Text(it, style = Sillon.type.bodySmall, color = nzDangerInk())
            }
            val url = job.url
            if (url != null) {
                Text(url, style = Sillon.type.mono, color = colors.acText, maxLines = 1)
            }
            if (job.missingCount > 0u) {
                NzButton(
                    text = if (export.missingShown) "Masquer les titres introuvables" else "Voir les titres introuvables",
                    onClick = actions.toggleMissing,
                    kind = NzButtonKind.Ghost,
                    glyph = if (export.missingShown) NzGlyph.ChevronUp else NzGlyph.ChevronDown,
                )
                if (export.missingShown) {
                    job.missing.forEach { missing ->
                        Text(
                            "${missing.artist} — ${missing.title}",
                            style = Sillon.type.bodySmall,
                            color = colors.dim,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (job.missingCount.toInt() > job.missing.size) {
                        Text(
                            "… et ${job.missingCount.toInt() - job.missing.size} autres",
                            style = Sillon.type.labelSmall,
                            color = colors.dim,
                        )
                    }
                    NzButton(
                        text = "Copier la liste",
                        onClick = actions.copyMissing,
                        kind = NzButtonKind.Ghost,
                        glyph = NzGlyph.Copy,
                    )
                }
            }
            if (!job.running) {
                NzButton(text = "Autre export", onClick = actions.resetJob, kind = NzButtonKind.Ghost)
            }
        }

        else -> Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
            services.forEach { service ->
                val usable = service.linked
                ChoiceRow(
                    label = service.name,
                    detail = when {
                        usable && service.account != null -> service.account.orEmpty()
                        usable -> "compte du serveur"
                        service.ready -> "Relier dans Réglages"
                        else -> "indisponible"
                    },
                    selected = export.service == service.id,
                    enabled = usable,
                    onClick = { if (usable) actions.chooseService(service.id) },
                )
            }
            if (services.any { it.linked }) {
                PlaylistField(
                    value = export.name,
                    onValueChange = actions.exportName,
                    placeholder = "Nom de la playlist",
                    singleLine = true,
                    keyboardOptions = NzNameKeyboard,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    NzSwitch(
                        checked = export.isPublic,
                        onCheckedChange = { actions.togglePublic() },
                        label = "Playlist publique",
                    )
                    Spacer(Modifier.weight(1f))
                }
                NzButton(
                    text = if (export.sending) "…" else "Exporter",
                    onClick = actions.sendExport,
                    glyph = NzGlyph.Upload,
                    enabled = !export.sending && export.service != null,
                )
            } else {
                Text(
                    "Aucun compte relié.",
                    style = Sillon.type.bodySmall,
                    color = colors.dim,
                )
            }
            if (export.linkable) {
                Spacer(Modifier.height(NzSpacing.xxs))
            }
        }
    }
}

/** The job's one line: what it is doing, or what it did (`jobSummary`). */
internal fun jobLabel(job: uniffi.nz_ffi.PlaylistExportJob): String = when {
    job.running && job.stage == "create" -> "Création de la playlist…"
    job.running -> "Recherche ${job.done} / ${job.total} · ${job.matched} trouvés"
    job.error != null -> "Échec : ${job.error}"
    else -> "${job.matched} titres trouvés sur ${job.total}"
}

@Composable
private fun LinkTab(export: ExportUi, actions: ExportActions) {
    val colors = Sillon.colors
    Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
        Text(
            "Lecture seule, sans compte.",
            style = Sillon.type.bodySmall,
            color = colors.dim,
        )
        when {
            export.linkLoading -> Text("Chargement…", style = Sillon.type.bodySmall, color = colors.dim)

            export.link != null -> {
                NzCard {
                    Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.xs)) {
                        Text("Lien public", style = Sillon.type.labelSmall, color = colors.dim)
                        Text(export.link.url, style = Sillon.type.mono, color = colors.tx, maxLines = 1)
                        Text(
                            expiryLabel(export.link.expires),
                            style = Sillon.type.labelSmall,
                            color = colors.dim,
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
                    NzButton(text = "Partager", onClick = actions.shareLink, glyph = NzGlyph.Share)
                    NzButton(
                        text = "Révoquer",
                        onClick = actions.revokeLink,
                        kind = NzButtonKind.Secondary,
                        glyph = NzGlyph.Trash,
                        enabled = !export.linkBusy,
                    )
                }
            }

            else -> NzButton(
                text = if (export.linkBusy) "…" else "Créer un lien public",
                onClick = actions.createLink,
                glyph = NzGlyph.Link,
                enabled = !export.linkBusy,
            )
        }
        export.linkFailure?.let {
            Text(it, style = Sillon.type.bodySmall, color = nzDangerInk())
        }
    }
}

/** « Sans expiration » / « Expire le 1 décembre 2026 ». */
internal fun expiryLabel(expires: String?): String {
    if (expires.isNullOrEmpty()) return "Sans expiration"
    val date = runCatching { java.time.LocalDate.parse(expires.take(10)) }.getOrNull()
        ?: return "Expire bientôt"
    val formatted = date.format(
        java.time.format.DateTimeFormatter.ofPattern("d MMMM yyyy", java.util.Locale.FRANCE),
    )
    return "Expire le $formatted"
}

/** One choice of an export sheet (a format, a season): the label, its detail, a tick. */
@Composable
fun ChoiceRow(
    label: String,
    detail: String,
    selected: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val colors = Sillon.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = NzMinTouchTarget)
            .clip(RoundedCornerShape(NzRadius.field))
            .background(if (selected) colors.s2 else colors.s1)
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = NzSpacing.m, vertical = NzSpacing.s),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                label,
                style = Sillon.type.body,
                color = if (enabled) colors.tx else colors.dim,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(detail, style = Sillon.type.labelSmall, color = colors.dim, maxLines = 1)
        }
        if (selected) {
            Icon(glyph = NzGlyph.Check, size = 18.dp, tint = colors.acText)
        }
    }
}

/** The one confirmation before a destructive act (delete, leave, revoke). */
@Composable
fun PlaylistConfirmSheet(state: PlaylistModel.State, actions: PlaylistSheetActions) {
    val confirm = state.confirmForDialog() ?: return
    NzSheet(visible = true, onDismiss = actions.cancelConfirm) {
        Text(confirm.title, style = Sillon.type.titleSmall, color = Sillon.colors.tx)
        if (confirm.body != null) Text(confirm.body, style = Sillon.type.bodySmall, color = Sillon.colors.dim)
        NzSheetActions(onCancel = actions.cancelConfirm) {
            NzButton(text = confirm.action, onClick = actions.confirm, kind = NzButtonKind.Danger)
        }
    }
}

/** A confirmation as the sheet draws it. */
internal data class Confirmation(val title: String, val body: String?, val action: String)

internal fun PlaylistModel.State.confirmForDialog(): Confirmation? {
    val title = displayTitle
    return when (confirm) {
        PlaylistModel.Confirm.Delete -> Confirmation(
            title = "Supprimer la playlist « $title » ?",
            body = null,
            action = "Supprimer",
        )
        PlaylistModel.Confirm.Leave -> Confirmation(
            title = "Quitter la playlist « $title » ?",
            body = null,
            action = "Quitter",
        )
        PlaylistModel.Confirm.RevokeLink -> Confirmation(
            title = "Révoquer le lien public ?",
            body = "Le lien est mort dès la prochaine ouverture : personne ne pourra plus lire la playlist par ce lien.",
            action = "Révoquer",
        )
        null -> null
    }
}

/**
 * « Ajouter des titres » (`AddTracksSheet.svelte`): the library searched, and a
 * tap on a row IS the add — one request per title, its box ticked at once, the
 * sheet left open for the next one. A title the playlist already holds has a
 * yellow box that still ticks: a list may hold a title twice.
 *
 * The sheet asks MB6's own search (`searchTracks`), never a copy of the library:
 * a 4 000-row playlist plus an 8 000-row library is not something a phone holds
 * twice, and the search's folding is `appcore`'s.
 */
@Composable
fun AddTracksSheet(
    state: PlaylistModel.State,
    onTerm: (String) -> Unit,
    onAdd: (uniffi.nz_ffi.TrackRow) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    onSearch: () -> Unit = {},
) {
    val add = state.add ?: return
    val colors = Sillon.colors
    NzSheet(visible = true, onDismiss = onDismiss, modifier = modifier) {
        SheetHead(title = "Ajouter des titres", onClose = onDismiss)
        NzSearchField(
            value = add.term,
            onValueChange = onTerm,
            placeholder = "Rechercher un titre…",
            label = "Rechercher un titre",
            modifier = Modifier.fillMaxWidth(),
            onSubmit = onSearch,
        )
        val said = when {
            add.failure != null -> null
            add.rows.isNotEmpty() || add.term.isBlank() -> null
            add.loading -> "Recherche…"
            else -> "Aucun résultat pour « ${add.term.trim()} »."
        }
        if (said != null) {
            Text(
                said,
                style = Sillon.type.body.copy(fontSize = 14.sp, lineHeight = 20.sp),
                color = colors.dim,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(vertical = 18.dp),
            )
        }
        if (add.failure != null) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(vertical = NzSpacing.s),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(NzSpacing.s),
            ) {
                Text(
                    "La recherche a échoué : ${add.failure}",
                    style = Sillon.type.bodySmall,
                    color = colors.dim,
                    textAlign = TextAlign.Center,
                )
                NzButton(
                    text = "Réessayer",
                    onClick = onSearch,
                    glyph = NzGlyph.Refresh,
                    kind = NzButtonKind.Secondary,
                )
            }
        }
        LazyColumn(modifier = Modifier.weight(1f, fill = false)) {
            nzItems(add.rows, key = { it.key }) { row ->
                val on = row.key in add.added
                AddRow(row = row, on = on, has = !on && row.key in add.existing, onAdd = { onAdd(row) })
            }
        }
    }
}

/** `.res`: the sleeve, the title over « artiste · album », the length, the box. */
@Composable
private fun AddRow(row: uniffi.nz_ffi.TrackRow, on: Boolean, has: Boolean, onAdd: () -> Unit) {
    val colors = Sillon.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clip(RoundedCornerShape(12.dp))
            .toggleable(value = on, enabled = !on, role = Role.Checkbox) { onAdd() }
            .semantics { if (has) stateDescription = "Déjà dans la playlist" }
            .padding(8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.m),
    ) {
        CoverImage(url = row.cover, sizeDp = 40.dp, seed = row.id, art = NzArt.Track)
        Column(modifier = Modifier.weight(1f)) {
            NzRowTitle(row = row, playing = false)
            Text(
                if (row.album.isBlank()) row.artists else "${row.artists} · ${row.album}",
                style = Sillon.type.rowSub,
                color = colors.dim,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(nzDuration(row.durationS.toInt()), style = Sillon.type.mono, color = colors.dim)
        NzTickBox(on = on, has = has, size = 30.dp)
    }
}

/** « 1 titre privé ne sera pas visible par les autres. » — the web's own agreement. */
internal fun privateNote(count: Int): String =
    if (count > 1) {
        "$count titres privés ne seront pas visibles par les autres."
    } else {
        "$count titre privé ne sera pas visible par les autres."
    }
