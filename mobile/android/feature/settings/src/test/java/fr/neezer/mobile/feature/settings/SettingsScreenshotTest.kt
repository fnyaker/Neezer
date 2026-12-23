package fr.neezer.mobile.feature.settings

import android.os.Looper
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.onNodeWithText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performScrollTo
import fr.neezer.mobile.bridge.NzNavigator
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.NzThemeKind
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.testkit.ScreenGoldenRule
import org.junit.Rule
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Réglages, rendered and VERIFIED: the eight categories with the last row after
 * one scroll, and « Lecture & son » with its normalisation and car-mode cards —
 * at 360 and 412 dp and at the 1.0 and 1.3 font scales (plan T3's matrix).
 *
 * T3 replaced MB16's write-only captures with goldens: the menu's tail is where
 * a category row clips, and the playback page is where a control squeezed by a
 * label shows. Robolectric's NATIVE graphics backend draws the real section
 * dispatch over [FakeSettingsService] on the JVM (worker rule 7).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h900dp-xhdpi")
class SettingsGoldenTest {

    @org.junit.Before
    fun fixTheClock() {
        // The day these goldens were drawn: « Dernier import il y a 16 j ».
        SettingsClock.fixedMillis = java.time.Instant.parse("2026-12-03T12:00:00Z").toEpochMilli()
    }

    @org.junit.After
    fun freeTheClock() {
        SettingsClock.fixedMillis = null
    }

    @get:Rule
    val rule = ScreenGoldenRule()

    private val nav = object : NzNavigator {
        override fun go(link: uniffi.nz_ffi.AppLink) = Unit
        override fun back() = Unit
        override fun openPlayer() = Unit
        override fun openQueue() = Unit
    }

    @Test
    fun menuAt360() = shotMenu(360, 1.0f)

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h900dp-xhdpi", fontScale = 1.3f)
    fun menuAt360At130Percent() = shotMenu(360, 1.3f)

    @Test
    @Config(sdk = [35], qualifiers = "w412dp-h900dp-xhdpi")
    fun menuAt412() = shotMenu(412, 1.0f)

    @Test
    @Config(sdk = [35], qualifiers = "w412dp-h900dp-xhdpi", fontScale = 1.3f)
    fun menuAt412At130Percent() = shotMenu(412, 1.3f)

    @Test
    fun playbackAt360() = shotPlayback(360, 1.0f)

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h900dp-xhdpi", fontScale = 1.3f)
    fun playbackAt360At130Percent() = shotPlayback(360, 1.3f)

    @Test
    @Config(sdk = [35], qualifiers = "w412dp-h900dp-xhdpi")
    fun playbackAt412() = shotPlayback(412, 1.0f)

    @Test
    @Config(sdk = [35], qualifiers = "w412dp-h900dp-xhdpi", fontScale = 1.3f)
    fun playbackAt412At130Percent() = shotPlayback(412, 1.3f)

    @Test
    fun appearanceAt360() = shotAppearance(360, 1.0f)

    @Test
    @Config(sdk = [35], qualifiers = "w412dp-h900dp-xhdpi")
    fun appearanceAt412() = shotAppearance(412, 1.0f)

    @Test
    fun sourcesAt360() {
        // Two sources that can lead: « Source principale » shows, as on the web.
        val service = FakeSettingsService().apply {
            sources = sources.copy(
                sources = listOf(
                    SettingsFixtures.source("deezer", "Deezer", "main", quality = "FLAC", qualityClass = 40, kbps = 1411, lossless = true, canLead = true),
                    SettingsFixtures.source("qobuz", "Qobuz", "fallback", rank = 1, quality = "FLAC 24", qualityClass = 40, kbps = 4608, lossless = true, canLead = true),
                    SettingsFixtures.source("youtube", "YouTube", "fallback", rank = 2, quality = "Opus 160", qualityClass = 10, kbps = 160, resting = 600),
                    SettingsFixtures.source("soundcloud", "SoundCloud", "off", enabled = false, configured = false, setup = "Ajoutez une clé SoundCloud."),
                ),
            )
        }
        render(section = "sources", service = service)
        awaitText("SOURCE PRINCIPALE")
        awaitText("Relier un compte")
        rule.composeRule.onNodeWithText("SOURCE PRINCIPALE").assertExists()
        rule.composeRule.onNodeWithText("En pause encore 10 min.").assertExists()
        // Already best first: « Classer » has nothing to do, so it is not drawn.
        rule.composeRule.onNodeWithText("Classer les secours par qualité").assertDoesNotExist()
        rule.capture("settings-sources-360dp-f1.0.png")
    }

    /** « Groupes »: who is in each one, « Membres » opened, « Supprimer ? » armed. */
    @Test
    fun groupsAt360() {
        val service = FakeSettingsService().apply {
            access = access.copy(
                users = listOf(
                    uniffi.nz_ffi.PersonData("u2", "Léo"),
                    uniffi.nz_ffi.PersonData("u3", "Camille"),
                    uniffi.nz_ffi.PersonData("u4", "Inès"),
                ),
                groups = listOf(
                    uniffi.nz_ffi.GroupData("g1", "Maison", listOf(uniffi.nz_ffi.PersonData("u2", "Léo"), uniffi.nz_ffi.PersonData("u3", "Camille"))),
                    uniffi.nz_ffi.GroupData("g2", "Bureau", emptyList()),
                ),
            )
        }
        render(section = "sources", service = service)
        // « Mes comptes » loads on its own flow: the capture waits for it (an
        // EVENT — its « Relier un compte » — never a duration). One run in a few
        // caught it on « Chargement… », which moved every card below.
        awaitText("Relier un compte")
        // « Groupes » is drawn once `/access` answered (CI's run on cf594b7a
        // reached this line before it did).
        awaitText("Groupes")
        rule.composeRule.onNodeWithText("Groupes", useUnmergedTree = true).performScrollTo()
        rule.composeRule.onAllNodesWithText("Membres")[0].performScrollTo().performClick()
        rule.composeRule.waitForIdle()
        rule.composeRule.onNodeWithContentDescription("Supprimer le groupe Bureau").performScrollTo().performClick()
        rule.composeRule.waitForIdle()
        rule.composeRule.onNodeWithText("Personne pour l'instant").assertExists()
        rule.composeRule.onNodeWithText("Fermer").assertExists()
        rule.composeRule.onNodeWithText("Supprimer ?").assertExists()
        rule.composeRule.onNodeWithText("Nouveau groupe").performScrollTo()
        rule.composeRule.waitForIdle()
        rule.capture("settings-groupes-360dp-f1.0.png")
        // The system's back folds the members, the page stays.
        rule.composeRule.runOnUiThread { rule.composeRule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.composeRule.waitForIdle()
        rule.composeRule.onNodeWithText("Fermer").assertDoesNotExist()
        rule.composeRule.onNodeWithText("Nouveau groupe").assertExists()
        assertFalse(rule.composeRule.activity.isFinishing)
        // The second tap deletes, the first only armed it.
        assertTrue("deleteGroup" !in service.calls)
        rule.composeRule.onNodeWithText("Supprimer ?").performScrollTo().performClick()
        rule.composeRule.waitForIdle()
        assertTrue("deleteGroup" in service.calls)
    }

    /**
     * Réglages → Serveur → « Application Spotify du serveur »: the redirect
     * address with its copy button, both warnings (the server moved since the app
     * was saved; a plain address that is not the loopback), the 32-character id.
     */
    @Test
    fun spotifyAppAt360() {
        val service = FakeSettingsService().apply {
            services = services.copy(
                services = services.services.map {
                    if (it.id != "spotify") it else it.copy(
                        clientId = "0123456789abcdef0123456789abcdef",
                        ready = true,
                        redirectUri = "http://192.168.1.20:5722/api/services/spotify/callback",
                        redirectHere = "http://neezer.local:5722/api/services/spotify/callback",
                    )
                },
            )
        }
        render(section = "server", service = service, isAdmin = true)
        awaitText("Spotify exige https.")
        val c = rule.composeRule
        c.onNodeWithText("Adresse non enregistrée : enregistre à nouveau.").assertExists()
        c.onNodeWithText("Spotify exige https.").assertExists()
        c.onNodeWithContentDescription("Copier l'URI").performScrollTo()
        c.waitForIdle()
        rule.capture("settings-spotify-app-360dp-f1.0.png")
        // The address moved: « Enregistrer » saves the same id again.
        c.onNodeWithText("Enregistrer").performClick()
        c.waitForIdle()
        assertTrue("setSpotifyApp" in service.calls)
        // The keyboard's « Terminé » is that same button.
        val saves = service.calls.count { it == "setSpotifyApp" }
        c.onNodeWithContentDescription("Client ID Spotify").performImeAction()
        c.waitForIdle()
        assertEquals(saves + 1, service.calls.count { it == "setSpotifyApp" })
    }

    /** « Compte » keeps the services, and no longer the server's application. */
    @Test
    fun theSpotifyAppIsNotOnTheAccountPage() {
        render(section = "account", isAdmin = true)
        awaitText("YouTube Music")
        val c = rule.composeRule
        c.onNodeWithText("Formats de liste", substring = true).assertDoesNotExist()
        c.onNodeWithText("Application Spotify du serveur").assertDoesNotExist()
    }

    /** « Relier » on YouTube Music opens the web's three steps and the headers field. */
    @Test
    fun youtubeConnectAt360() {
        val service = FakeSettingsService().apply {
            services = services.copy(
                services = services.services.map { if (it.id == "youtube") it.copy(linked = false, account = null) else it },
            )
        }
        render(section = "account", service = service)
        awaitText("YouTube Music")
        val c = rule.composeRule
        c.onAllNodesWithText("Relier")[0].performClick()
        awaitText("Relier YouTube Music")
        c.onNodeWithText("Fermer").assertExists()
        c.onNodeWithText("Relier YouTube Music").performScrollTo()
        c.waitForIdle()
        rule.capture("settings-youtube-relier-360dp-f1.0.png")
        // The system's back folds the form, the page stays.
        rule.composeRule.runOnUiThread { rule.composeRule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.composeRule.waitForIdle()
        c.onNodeWithText("Relier YouTube Music").assertDoesNotExist()
        c.onNodeWithText("YouTube Music").assertExists()
        assertFalse(c.activity.isFinishing)
    }

    /** « Choisir les artistes… » opens the account's listing: tabs, « Filtrer », the count, the boxes. */
    @Test
    fun accountPickerAt360() {
        val service = FakeSettingsService()
        render(section = "sources", service = service)
        awaitText("Choisir les artistes…")
        val c = rule.composeRule
        c.onNodeWithText("Choisir les artistes…").performScrollTo().performClick()
        awaitText("Choisir ce qui est importé")
        awaitText("Émilie Simon")
        c.onNodeWithText("2 / 3").assertExists()
        c.onNodeWithText("Dans ta bibliothèque", useUnmergedTree = true).assertExists()
        rule.captureScreen("settings-choisir-import-360dp-f1.0.png")
        // Closed again: one window left (the end-of-test accessibility check reads
        // ONE root), and the accounts are read back after the sheet.
        val before = service.calls.count { it == "accounts" }
        c.onNodeWithContentDescription("Fermer").performClick()
        awaitText("Choisir les artistes…")
        c.onNodeWithText("Choisir ce qui est importé").assertDoesNotExist()
        assertTrue(service.calls.count { it == "accounts" } > before)
    }

    /**
     * « Plateforme par défaut » wraps as the web's `.seg` does: three accounts and
     * « Aucune » are wider than a 360 dp card at 130 %. In a `Row` the last chip
     * was squeezed to what was left of the line.
     */
    @Test
    fun theDefaultPlatformChipsWrapAt360() {
        val service = FakeSettingsService().apply {
            accounts = SettingsFixtures.accounts(
                listOf(
                    SettingsFixtures.account(),
                    SettingsFixtures.account(id = "acc-2", provider = "spotify", name = "Spotify", isDefault = false),
                    SettingsFixtures.account(id = "acc-3", provider = "youtube", name = "YouTube Music", isDefault = false),
                ),
            )
        }
        render(section = "sources", fontScale = 1.3f, service = service)
        awaitText("Plateforme par défaut")
        val c = rule.composeRule
        val none = c.onNodeWithText("Aucune").performScrollTo().fetchSemanticsNode()
        val first = c.onAllNodesWithText("Deezer")[0].fetchSemanticsNode()
        val density = none.layoutInfo.density.density
        val width = none.boundsInRoot.width / density
        // « Aucune » at 130 % is ~64 dp of text in a chip: whole, on its own line.
        assertTrue("« Aucune » tient en entier ($width dp)", width >= 64f)
        assertTrue("« Aucune » passe à la ligne", none.boundsInRoot.top > first.boundsInRoot.bottom)
        rule.capture("settings-plateforme-defaut-360dp-f1.3.png")
    }

    /** The administrator's ARL card: « Connecté — Léa », the Deezer login, then the pasted ARL. */
    @Test
    fun deezerArlAt360() {
        val service = FakeSettingsService().apply { deezer = deezer?.copy(account = "Léa") }
        render(section = "sources", service = service)
        awaitText("Relier un compte")
        awaitText("Connecté — Léa")
        val c = rule.composeRule
        c.onNodeWithText("Compte Deezer (ARL)", useUnmergedTree = true).performScrollTo()
        c.onNodeWithText("Se connecter avec Deezer").assertExists()
        c.onNodeWithContentDescription("Coller le nouvel ARL").performScrollTo()
        c.waitForIdle()
        rule.capture("settings-deezer-arl-360dp-f1.0.png")
    }

    private fun shotAppearance(width: Int, scale: Float) {
        render(section = "appearance", fontScale = scale)
        // The web's card: no title above the themes, no sentence under the
        // colour (rule 5) — the badge and the preview say what is in force.
        for (line in APPEARANCE_HELP_LINES) {
            rule.composeRule.onNodeWithText(line, substring = true).assertDoesNotExist()
        }
        rule.composeRule.onNodeWithText("CHOISI").assertExists()
        rule.composeRule.onNodeWithText("THÈME").assertExists()
        rule.capture("settings-apparence-${width}dp-f$scale.png")
    }

    private fun shotMenu(width: Int, scale: Float) {
        render(section = null, fontScale = scale)
        // Une ligne d'aide sous un libellé est du « texte inutile » (C5, décision
        // du propriétaire 2026-11-27). La garde nomme celles que l'index portait.
        for (line in MENU_HELP_LINES) {
            rule.composeRule.onNodeWithText(line).assertDoesNotExist()
        }
        // « la dernière ligne visible après un défilement » (the matrix's state):
        // the menu is taller than a phone, and its tail is what a golden checks.
        rule.composeRule.onNodeWithText("Assistance").performScrollTo()
        rule.composeRule.waitForIdle()
        rule.capture("settings-menu-${width}dp-f$scale.png")
    }

    private fun shotPlayback(width: Int, scale: Float) {
        render(section = "playback", fontScale = scale)
        for (line in PLAYBACK_HELP_LINES) {
            rule.composeRule.onNodeWithText(line).assertDoesNotExist()
        }
        rule.capture("settings-lecture-${width}dp-f$scale.png")
    }

    /** Lets the model's flows land until [text] is drawn (bounded: 50 turns). */
    private fun awaitText(text: String) {
        repeat(50) {
            shadowOf(Looper.getMainLooper()).idle()
            rule.composeRule.waitForIdle()
            val drawn = rule.composeRule.onAllNodesWithText(text, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
            if (drawn) return
            rule.composeRule.mainClock.advanceTimeBy(100)
        }
        // The model reads its fakes on a real IO thread: under a loaded full run
        // 5 s of the virtual clock passed before it landed (deezerArlAt360 failed
        // twice that way). Wait for the EVENT in real time too, bounded.
        val landed = runCatching {
            rule.composeRule.waitUntil(timeoutMillis = 10_000) {
                // The continuation is posted to the main looper, and the state
                // it writes recomposes only on a FRAME: idle the one, advance
                // the other, or a load that landed late is never drawn.
                shadowOf(Looper.getMainLooper()).idle()
                rule.composeRule.mainClock.advanceTimeByFrame()
                rule.composeRule.onAllNodesWithText(text, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
        }.isSuccess
        if (!landed) {
            // Say what IS drawn: a card stuck on « Réessayer » is a different bug
            // from one that never left « Chargement… ».
            val drawn = rule.composeRule.onAllNodes(androidx.compose.ui.test.hasText("", substring = true), useUnmergedTree = true)
                .fetchSemanticsNodes()
                .flatMap { node -> node.config.getOrElseNullable(androidx.compose.ui.semantics.SemanticsProperties.Text) { null }.orEmpty().map { it.text } }
            throw AssertionError("« $text » never drawn; on screen: $drawn")
        }
    }

    private fun render(section: String?, fontScale: Float = 1f, service: FakeSettingsService = FakeSettingsService(), isAdmin: Boolean? = null) {
        rule.setContent(fontScale) {
            NzTheme(kind = NzThemeKind.Encre, accent = null, motion = NzMotionLevel.Full) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    SettingsEntry(section = section, nav = nav, service = service, isAdmin = isAdmin)
                }
            }
        }
        // The model's flows run on the main dispatcher Robolectric owns: let them
        // land (an EVENT, not a duration — `runToEndOfTasks` drains the queue).
        shadowOf(Looper.getMainLooper()).idle()
        rule.composeRule.waitForIdle()
    }

    private companion object {
        /** Les descriptions de l'index que la décision du 2026-11-27 a retirées. */
        val MENU_HELP_LINES = listOf(
            "Sortie audio, volume, égaliseur, transitions",
            "Thème Encre, Papier ou Pochette",
            "Ce qui s'anime pendant la lecture",
            "Qualité, hors-ligne, préchargement",
            "Flow, titres que tu n'aimes pas, nouveautés",
            "Échange entre vos appareils et vos amis sur ce Wi-Fi",
            "Ordre des sources, vos comptes, et qui peut s'en servir",
            "Votre compte, l'export vers d'autres services",
            "Recharger l'application, journal de diagnostic",
        )

        /** Ce que l'ancienne page Apparence ajoutait au web. */
        val APPEARANCE_HELP_LINES = listOf(
            "Ambiance",
            "Aucune couleur personnalisée",
            "Contraste vérifié",
            "Mémorisée pour Encre et Papier",
        )

        /** Celles de « Lecture & son », la page que le juge photographie. */
        val PLAYBACK_HELP_LINES = listOf(
            "S'applique au prochain titre ; le titre en cours continue.",
            "Le panneau par-dessus la navigation, les déclencheurs, le placement et les playlists épinglées.",
        )
    }
}
