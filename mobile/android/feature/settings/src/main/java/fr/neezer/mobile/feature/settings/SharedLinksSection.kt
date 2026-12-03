package fr.neezer.mobile.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import fr.neezer.mobile.designsystem.CoverImage
import fr.neezer.mobile.designsystem.Icon
import fr.neezer.mobile.designsystem.LoadFailed
import fr.neezer.mobile.designsystem.NzButton
import fr.neezer.mobile.designsystem.NzButtonKind
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzIconButton
import fr.neezer.mobile.designsystem.NzMinTouchTarget
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.NzSwap
import fr.neezer.mobile.designsystem.NzToasts
import fr.neezer.mobile.designsystem.Sillon
import uniffi.nz_ffi.SharedLinkData

/**
 * `SharedLinks.svelte`: every public link this account still holds, newest
 * first — the title, who sings it, when it expires and when it was last heard,
 * « Copier le lien » and « Révoquer » (asked twice, as the web asks).
 */
@Composable
internal fun SharedLinksCard(model: SettingsModel, state: SettingsModel.State) {
    val colors = Sillon.colors
    val section = state.links
    SettingsCard(title = "Liens partagés") {
        NzSwap(targetState = settingsPhase(section), label = "liens-partages") { phase ->
            when (phase) {
                SETTINGS_PHASE_FAILED -> LoadFailed(
                    cause = section.failure.orEmpty(),
                    onRetry = model::loadSharedLinks,
                )
                SETTINGS_PHASE_LOADING -> Text("Chargement…", style = Sillon.type.bodySmall, color = colors.dim)
                else -> {
                    val links = section.data.orEmpty()
                    if (links.isEmpty()) {
                        Row(
                            modifier = Modifier.heightIn(min = NzMinTouchTarget),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
                        ) {
                            Icon(NzGlyph.Link, size = 18.dp, tint = colors.dim)
                            Text("Aucun lien pour l'instant", style = Sillon.type.bodySmall, color = colors.dim)
                        }
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
                            links.forEach { link ->
                                key(link.id) {
                                    SharedLinkRow(link, busy = state.revoking == link.id, onRevoke = { model.revokeSharedLink(link.id) })
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SharedLinkRow(link: SharedLinkData, busy: Boolean, onRevoke: () -> Unit) {
    val colors = Sillon.colors
    val context = LocalContext.current
    var confirming by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.xs)) {
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = NzMinTouchTarget),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(NzSpacing.m),
        ) {
            CoverImage(url = link.cover, sizeDp = 42.dp, seed = link.trackId)
            Column(Modifier.weight(1f)) {
                Text(link.title, style = Sillon.type.label, color = colors.tx, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (link.artist.isNotBlank()) {
                    Text(link.artist, style = Sillon.type.bodySmall, color = colors.dim, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                // Two lines, each whole or ellipsised: one « · » line wrapped
                // beside the icons and lost « déc. » at 360 dp (measured).
                Text(link.expiry, style = Sillon.type.bodySmall, color = colors.dim, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(link.listened, style = Sillon.type.bodySmall, color = colors.dim, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (!confirming) {
                // Stacked: the row is three lines tall anyway, and two icons side
                // by side left « Expire le 3 janvier … » without its year at 360 dp.
                Column {
                    NzIconButton(
                        glyph = NzGlyph.Copy,
                        contentDescription = "Copier le lien",
                        onClick = {
                            val copied = runCatching {
                                val clipboard = context.getSystemService(android.content.ClipboardManager::class.java)
                                clipboard.setPrimaryClip(android.content.ClipData.newPlainText(link.title, link.url))
                            }.isSuccess
                            NzToasts.show(if (copied) "Lien copié" else "Copie impossible")
                        },
                    )
                    NzIconButton(
                        glyph = NzGlyph.Trash,
                        contentDescription = "Révoquer le lien",
                        onClick = { confirming = true },
                    )
                }
            }
        }
        if (confirming) {
            // `.confirm`: « Annuler » and « Révoquer » under the row, so the title
            // keeps its width at 360 dp.
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(NzSpacing.s, Alignment.End),
            ) {
                NzButton(text = "Annuler", onClick = { confirming = false }, kind = NzButtonKind.Ghost, enabled = !busy)
                NzButton(
                    text = if (busy) "Révocation…" else "Révoquer",
                    onClick = onRevoke,
                    kind = NzButtonKind.Danger,
                    enabled = !busy,
                )
            }
        }
    }
}
