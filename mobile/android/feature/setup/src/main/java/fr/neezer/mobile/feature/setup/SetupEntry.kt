package fr.neezer.mobile.feature.setup

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import fr.neezer.mobile.designsystem.NzMinTouchTarget
import fr.neezer.mobile.designsystem.NzSwap
import fr.neezer.mobile.designsystem.NzAppearOnMount
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.clickable
import android.app.Activity
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.platform.LocalAutofillManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import fr.neezer.mobile.bridge.NzBridge
import fr.neezer.mobile.bridge.NzNavigator
import fr.neezer.mobile.designsystem.EmptyState
import fr.neezer.mobile.designsystem.Icon
import fr.neezer.mobile.designsystem.NzButton
import fr.neezer.mobile.designsystem.NzButtonKind
import fr.neezer.mobile.designsystem.NzCard
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzIconButton
import fr.neezer.mobile.designsystem.NzRadius
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.NzSwitch
import fr.neezer.mobile.designsystem.Sillon
import kotlinx.coroutines.launch
import uniffi.nz_ffi.ProbeResult
import uniffi.nz_ffi.Screens

/**
 * Serveur — lot MB4 (docs/agents/mobile.md, feature inventory).
 *
 * The app's first screen on a fresh install, in the order a person meets it:
 *
 * 1. **the server** — host, optional port, and "Vérifier le certificat" (off
 *    means trust on first use, never trust-all); the certificate the handshake
 *    presented is shown with its SHA-256 before it is trusted;
 * 2. **then the account**, on the same screen: one `POST /api/login`, the cause
 *    on failure, and the session kept by the jar so the person is asked once.
 *
 * It is one screen and not two because `NzNavigator` speaks `AppLink`s (the
 * routes a link can name) and the setup/login routes are not links. The old
 * `SetupActivity` then opened the app; here the second half appears where the
 * first one ended, which is also what a first launch deserves.
 *
 * Every action is ONE request (rule 1), every failure is a cause with
 * "Réessayer" (rule 3), and nothing is persisted until "Se connecter" — the
 * lesson the old setup screen learned when a bad host stayed saved after a probe
 * followed by a back press.
 */
@Composable
fun SetupEntry(nav: NzNavigator, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val core = NzBridge.core
    val screens: Screens? = remember(core) { core?.screens() }
    val service = remember(screens, core) {
        if (screens != null && core != null) NzScreens(screens, core) else null
    }
    val scope = rememberCoroutineScope()
    val setup = remember(service) { service?.let { SetupModel(it, scope) } }
    val login = remember(service) { service?.let { LoginModel(it, scope) } }
    val migration by MigrationRunner.state.collectAsState()

    // The migration runs at process start (a content provider); this is the
    // second door, for a launch where the core was not ready yet.
    LaunchedEffect(Unit) { MigrationRunner.startIfNeeded(context) }

    if (setup == null || login == null) {
        Column(modifier.fillMaxSize()) {
            EmptyState(
                title = "Le noyau de l'application n'est pas disponible",
                body = NzBridge.failure ?: "Redémarre l'application.",
            )
        }
        return
    }

    SetupScreen(setup, login, migration, nav, { runCatching { core?.server()?.origin }.getOrNull() }, modifier)
}

/** The setup screen on its two models, so a test draws it without a core. */
@Composable
internal fun SetupScreen(
    setup: SetupModel,
    login: LoginModel,
    migration: MigrationRunner.State,
    nav: NzNavigator,
    /** The server the core holds now (its origin), `null` on a fresh install. */
    origin: () -> String?,
    modifier: Modifier = Modifier,
) {
    val server by setup.state.collectAsState()
    // The address the app already has, in its field: a person who comes back from
    // the sign-in corrects it instead of typing it all again.
    LaunchedEffect(setup) { if (server.host.isBlank()) setup.seed(origin()?.removePrefix("https://"), null) }

    SetupPage(modifier) {
        MigrationNotice(migration)

        // One step replaces the other in place (140 ms), both ways.
        NzSwap(targetState = server.saved, label = "setup-step") { saved ->
            if (saved == true) {
                LoginForm(login, nav, remember { origin() }, onServer = setup::edit)
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.m)) {
                    ServerCard(setup, server)
                    server.probe?.let { probe ->
                        NzAppearOnMount { CertificateCard(probe, onAccept = { setup.acceptPin() }) }
                    }
                }
            }
        }
    }
}

/** The two steps' page: a readable column, centred in a window wider than it. */
@Composable
private fun SetupPage(modifier: Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = NzSpacing.l, vertical = NzSpacing.m),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(
            Modifier.widthIn(max = 480.dp).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(NzSpacing.m),
            content = content,
        )
    }
}

/** The address, and the one or two things to do with it. */
@Composable
private fun ServerCard(setup: SetupModel, server: SetupModel.State) {
    NzCard {
        Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.m)) {
            Text("Adresse du serveur", style = Sillon.type.titleSmall)
            NzField(
                value = server.host,
                onValueChange = setup::onHost,
                label = "Serveur",
                placeholder = "music.example.org",
                keyboard = KeyboardType.Uri,
            )
            NzField(
                value = server.port,
                onValueChange = setup::onPort,
                label = "Port (facultatif)",
                placeholder = "4533",
                keyboard = KeyboardType.Number,
                // The last field: the keyboard's « OK » is « Vérifier le
                // serveur » (a `<form>`'s Entrée on the web's login); the
                // model asks nothing for an empty address or a probe in flight.
                imeAction = ImeAction.Done,
                onImeAction = { setup.check() },
            )
            // The switch writes its own label, and the whole row turns it.
            NzSwitch(
                checked = server.verifySsl,
                onCheckedChange = setup::onVerifySsl,
                modifier = Modifier.fillMaxWidth(),
                label = "Vérifier le certificat",
            )
            server.cause?.let { cause ->
                NzAppearOnMount { Text(cause, style = Sillon.type.bodySmall, color = Sillon.colors.hrt) }
            }
            // One under the other: side by side, « Continuer quand même » was
            // « Continuer qu… » at 360 dp and « Cont… » at a 130 % font.
            Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
                NzButton(
                    text = if (server.checking) "Vérification…" else "Vérifier le serveur",
                    onClick = { setup.check() },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = server.canCheck,
                    glyph = NzGlyph.Check,
                )
                if (server.cause != null) {
                    NzAppearOnMount {
                        NzButton(
                            onClick = { setup.continueAnyway() },
                            modifier = Modifier.fillMaxWidth(),
                            kind = NzButtonKind.Secondary,
                        ) {
                            // Whole at a 200 % font too: it takes a second line.
                            Text("Continuer quand même", style = Sillon.type.label, textAlign = TextAlign.Center)
                        }
                    }
                }
            }
        }
    }
}

/**
 * Connexion — lot MB2/MB4.
 *
 * The route `NavGraph` declares, for a shell that opens the login screen
 * directly (a session that ended, a first launch after the server step). Same
 * form as the setup screen's second half, because it is the same component.
 */
@Composable
fun LoginEntry(nav: NzNavigator, modifier: Modifier = Modifier) {
    val core = NzBridge.core
    val screens: Screens? = remember(core) { core?.screens() }
    val service = remember(screens, core) {
        if (screens != null && core != null) NzScreens(screens, core) else null
    }
    val scope = rememberCoroutineScope()
    val login = remember(service) { service?.let { LoginModel(it, scope) } }

    if (login == null) {
        EmptyState(
            title = "Le noyau de l'application n'est pas disponible",
            body = NzBridge.failure ?: "Redémarre l'application.",
            modifier = modifier,
        )
        return
    }
    // A launch that already has a cookie restores silently: this screen is
    // shown only when nobody is signed in.
    LaunchedEffect(Unit) { login.restore { nav.openHomeAfterSignIn() } }
    LoginScreen(login, nav, { runCatching { core?.server()?.origin }.getOrNull() }, modifier)
}

/** The sign-in on its model, so a test draws it without a core. */
@Composable
internal fun LoginScreen(
    login: LoginModel,
    nav: NzNavigator,
    origin: () -> String?,
    modifier: Modifier = Modifier,
) {
    SetupPage(modifier) { LoginForm(login, nav, remember { origin() }, onServer = nav::openSetup) }
}

/**
 * The account form: two fields, one request, the cause under it.
 *
 * The two fields are declared to the platform's autofill service (the
 * `ContentType`s below), which is why a password manager offers the saved
 * Neezer login instead of guessing — and the password field's "Done" submits,
 * with `commit()` on success so the manager offers to save a new password.
 * Before this, both fields were plain text to autofill, and Proton Pass
 * mis-detected them (owner's report on v1.6.5).
 */
@Composable
private fun LoginForm(model: LoginModel, nav: NzNavigator, origin: String?, onServer: () -> Unit) {
    val state by model.state.collectAsState()
    val autofill = LocalAutofillManager.current
    // ONE submit path for the button and the keyboard's "Done": the same
    // request, the same commit of a successful save.
    val submit = {
        model.submit {
            autofill?.commit()
            nav.openHomeAfterSignIn()
        }
    }
    NzCard {
        Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.m)) {
            Text("Ton compte", style = Sillon.type.titleSmall)
            if (origin != null) ServerLine(origin, onServer)
            NzField(
                value = state.username,
                onValueChange = model::onUsername,
                label = "Nom d'utilisateur",
                placeholder = "",
                keyboard = KeyboardType.Text,
                contentType = ContentType.Username,
                imeAction = ImeAction.Next,
            )
            NzField(
                value = state.password,
                onValueChange = model::onPassword,
                label = "Mot de passe",
                placeholder = "",
                keyboard = KeyboardType.Password,
                secret = true,
                contentType = ContentType.Password,
                imeAction = ImeAction.Done,
                onImeAction = submit,
            )
            state.cause?.let { cause ->
                NzAppearOnMount { Text(cause, style = Sillon.type.bodySmall, color = Sillon.colors.hrt) }
            }
            // The one button, before and after a failure: it asks again as it is.
            NzButton(
                text = if (state.busy) "Connexion…" else "Se connecter",
                onClick = submit,
                modifier = Modifier.fillMaxWidth(),
                enabled = state.canSubmit,
                glyph = NzGlyph.User,
            )
        }
    }
}

/**
 * The server this account is on, and the way back to its address: a mistyped one
 * that was « continuée quand même » had no other door than Réglages (audit N7).
 */
@Composable
private fun ServerLine(origin: String, onServer: () -> Unit) {
    val colors = Sillon.colors
    val name = origin.removePrefix("https://")
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = NzMinTouchTarget)
            .clip(RoundedCornerShape(NzRadius.field))
            .clickable(role = Role.Button, onClickLabel = "Changer de serveur", onClick = onServer)
            .semantics(mergeDescendants = true) { contentDescription = "Serveur $name" },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        Icon(glyph = NzGlyph.Server, size = 18.dp, tint = colors.dim)
        Text(
            name,
            style = Sillon.type.body,
            color = colors.tx,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Icon(glyph = NzGlyph.Edit, size = 18.dp, tint = colors.dim)
    }
}

/**
 * The certificate the handshake presented, shown BEFORE it is trusted: the
 * fingerprint a person compares with
 * `openssl x509 -noout -fingerprint -sha256` on the server, and the one line
 * that matters when it is not the pinned leaf ("le certificat a changé").
 */
@Composable
private fun CertificateCard(probe: ProbeResult, onAccept: () -> Unit) {
    val cert = probe.cert ?: return
    NzCard {
        Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    glyph = if (probe.pinChanged) NzGlyph.Alert else NzGlyph.Check,
                    tint = if (probe.pinChanged) Sillon.colors.hrt else Sillon.colors.ac,
                    contentDescription = null,
                )
                Spacer(Modifier.width(NzSpacing.s))
                Text(
                    when {
                        probe.pinChanged -> "Le certificat a changé"
                        probe.systemTrusted -> "Certificat vérifié par Android"
                        else -> "Certificat auto-signé"
                    },
                    style = Sillon.type.titleSmall,
                )
            }
            Text(cert.sha256, style = Sillon.type.labelMono)
            Text("Émis par ${cert.issuer}", style = Sillon.type.bodySmall)
            Text("Valable jusqu'au ${cert.notAfter.take(10)}", style = Sillon.type.bodySmall)
            Text("Serveur ${probe.version} · ${if (probe.https) "https" else "http"}", style = Sillon.type.bodySmall)
            if (probe.pin != null && (!probe.systemTrusted || probe.pinChanged)) {
                Text(
                    "Android ne connaît pas ce certificat. Accepte-le pour que l'application " +
                        "ne fasse confiance qu'à celui-là, et à aucun autre.",
                    style = Sillon.type.bodySmall,
                )
                NzButton(
                    text = if (probe.pinChanged) {
                        "Accepter le nouveau certificat"
                    } else {
                        "Accepter ce certificat"
                    },
                    onClick = onAccept,
                    kind = NzButtonKind.Secondary,
                    glyph = NzGlyph.Check,
                )
            }
            if (probe.updateApk) {
                Text(
                    probe.androidVersion?.let {
                        "Le serveur publie la version $it : Réglages → Assistance pour l'installer."
                    } ?: "Le serveur publie une mise à jour : Réglages → Assistance pour l'installer.",
                    style = Sillon.type.bodySmall,
                )
            }
        }
    }
}

/**
 * What the one-shot check of the old app found, or the cause that stopped it
 * (rule 2: say it, and name each failure — never just a count). With the two
 * apps on separate ids this is where the "Android ne permet pas…" sentence is
 * read, so the title is about the OLD app, never "données reprises".
 */
@Composable
fun MigrationNotice(state: MigrationRunner.State, modifier: Modifier = Modifier) {
    if (state.running) {
        NzCard(modifier) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    color = Sillon.colors.ac,
                    strokeWidth = 2.dp,
                )
                Spacer(Modifier.width(NzSpacing.s))
                Text(
                    "Vérification de l'ancienne application…",
                    style = Sillon.type.bodySmall,
                )
            }
        }
        return
    }
    val notice = state.notice
    val cause = state.cause
    if (notice == null && cause == null) return
    NzCard(modifier) {
        Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.xs)) {
            Text(
                if (cause != null) "Ancienne application : vérification impossible" else "Ancienne application",
                style = Sillon.type.titleSmall,
            )
            Text(cause ?: notice.orEmpty(), style = Sillon.type.bodySmall)
        }
    }
}

/**
 * The input this design system has no component for yet: Material's text field
 * re-skinned with Sillon's colours and radii, one line, 48 dp tall.
 *
 * A grammar of its own would be worse than one honest re-skin; `NzSheet` does
 * the same for Material's sheet.
 *
 * [contentType] is only for the fields a password manager may fill: Compose
 * publishes it to the autofill framework through `Modifier.semantics`
 * (`androidx.compose.ui.autofill.ContentType`). The server-address fields pass
 * nothing — a host and a port are not credentials, and declaring them as any
 * would put the account login in front of somebody still naming their server.
 */
@Composable
private fun NzField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    placeholder: String,
    keyboard: KeyboardType,
    secret: Boolean = false,
    contentType: ContentType? = null,
    imeAction: ImeAction = ImeAction.Next,
    onImeAction: (() -> Unit)? = null,
) {
    val colors = OutlinedTextFieldDefaults.colors(
        focusedTextColor = Sillon.colors.tx,
        unfocusedTextColor = Sillon.colors.tx,
        focusedContainerColor = Sillon.colors.s1,
        unfocusedContainerColor = Sillon.colors.s1,
        focusedBorderColor = Sillon.colors.ac,
        unfocusedBorderColor = Sillon.colors.ln,
        focusedLabelColor = Sillon.colors.dim,
        unfocusedLabelColor = Sillon.colors.dim,
        cursorColor = Sillon.colors.ac,
    )
    var shown by remember { mutableStateOf(false) }
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (contentType == null) {
                    Modifier
                } else {
                    Modifier.semantics { this.contentType = contentType }
                },
            ),
        label = { Text(label, style = Sillon.type.labelSmall) },
        placeholder = { Text(placeholder, style = Sillon.type.bodySmall) },
        singleLine = true,
        textStyle = Sillon.type.body,
        visualTransformation = if (secret && !shown) {
            PasswordVisualTransformation()
        } else {
            VisualTransformation.None
        },
        // « Afficher le mot de passe », the invitation page's eye (`Invite.svelte`'s
        // `.reveal`, `InviteScreen`'s `NzGlyph.Eye`): a long password typed on a
        // phone keyboard is checked before « Se connecter ».
        trailingIcon = if (secret) {
            {
                NzIconButton(
                    glyph = NzGlyph.Eye,
                    contentDescription = revealLabel(shown),
                    onClick = { shown = !shown },
                    size = 17.dp,
                    selected = shown,
                )
            }
        } else {
            null
        },
        keyboardOptions = KeyboardOptions(keyboardType = keyboard, imeAction = imeAction),
        keyboardActions = if (onImeAction == null) {
            KeyboardActions.Default
        } else {
            KeyboardActions(
                onNext = { onImeAction() },
                onDone = { onImeAction() },
            )
        },
        colors = colors,
        shape = RoundedCornerShape(NzRadius.field),
    )
}

/** The eye's accessible name, as the web's `lib/reveal.js` writes it. */
internal fun revealLabel(shown: Boolean): String =
    if (shown) "Masquer le mot de passe" else "Afficher le mot de passe"

/**
 * The Deezer login as a door any screen opens (`lib/nativeDeezer.js` on the web):
 * [DeezerLoginActivity] answers through the Activity Result contract, not a
 * broadcast, so the ARL comes back to the very screen that asked, and a cancelled
 * login calls [onCancel] instead of leaving a button spinning (rule 3).
 *
 * WHERE the ARL goes is the caller's: « Mes comptes » links it to the person
 * (`POST /api/me/accounts/deezer`, mode `browser`), the administrator's ARL card
 * makes it the server's (`POST /api/settings`). This module used to post every
 * ARL to the server's own setting from a card shown to everyone in « Compte » —
 * an administrator's write a person could not make.
 */
@Composable
fun rememberDeezerLogin(onArl: (String) -> Unit, onCancel: () -> Unit = {}): () -> Unit {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val arl = result.data?.getStringExtra(DeezerLoginActivity.EXTRA_ARL)
        if (result.resultCode == Activity.RESULT_OK && !arl.isNullOrEmpty()) onArl(arl) else onCancel()
    }
    return remember(launcher, context) {
        { launcher.launch(Intent(context, DeezerLoginActivity::class.java)) }
    }
}
