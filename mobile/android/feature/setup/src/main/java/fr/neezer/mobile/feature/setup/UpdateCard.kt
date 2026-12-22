package fr.neezer.mobile.feature.setup

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import fr.neezer.mobile.designsystem.NzButton
import fr.neezer.mobile.designsystem.NzButtonKind
import fr.neezer.mobile.designsystem.NzCard
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.Sillon

/**
 * « Mise à jour » in Réglages → Assistance (lot MB4's updater, wired for the
 * coexistence release).
 *
 * The app updates itself from ITS OWN channel — `/api/android/native-apk`, via
 * `Core::fetch_update` — and the server check happens before a byte moves. A
 * server that predates the native channel gets the sentence the release owes:
 * « Mise à jour indisponible », never the WebView app's `neezer.apk` (different
 * package, different key; the installer would refuse it after 10 MB).
 *
 * The update is the process's ([AppUpdate]): leaving this page and coming back
 * finds it where it is.
 *
 * One tap = one attempt (rule 3): there is no polling, no retry by itself, and
 * every outcome is a sentence. The installer's dialog belongs to Android; the
 * card says what happened before and after it.
 */
@Composable
fun UpdateCard(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val updater = remember(context) { AppUpdate.get(context) }
    val event by updater.event.collectAsState()
    DisposableEffect(Unit) {
        AppUpdate.watch()
        onDispose { AppUpdate.unwatch() }
    }

    NzCard(modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.xs)) {
            Text("Mise à jour", style = Sillon.type.titleSmall)
            NzButton(
                text = "Vérifier les mises à jour",
                onClick = updater::start,
                kind = NzButtonKind.Secondary,
                glyph = NzGlyph.Refresh,
                enabled = event !is UpdateEvent.Download,
            )
            when (val current = event) {
                is UpdateEvent.Download -> Text(
                    "Téléchargement… ${(current.progress * 100).toInt()} %",
                    style = Sillon.type.bodySmall,
                )
                is UpdateEvent.Install -> Text(
                    "L'installateur d'Android est ouvert.",
                    style = Sillon.type.bodySmall,
                )
                is UpdateEvent.Permission -> Text(
                    "Autorisez les applications inconnues pour Neezer (native), puis revenez ici.",
                    style = Sillon.type.bodySmall,
                )
                is UpdateEvent.UpToDate -> Text(
                    UP_TO_DATE,
                    style = Sillon.type.bodySmall,
                )
                is UpdateEvent.Error -> Text(
                    updateCauseText(current.reason),
                    style = Sillon.type.bodySmall,
                    color = Sillon.colors.hrt,
                )
                null -> Unit
            }
        }
    }
}
