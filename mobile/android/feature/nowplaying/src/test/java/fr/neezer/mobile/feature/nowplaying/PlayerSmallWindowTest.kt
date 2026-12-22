package fr.neezer.mobile.feature.nowplaying

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.WindowInsets
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.then
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.WindowInsetsCompat
import fr.neezer.mobile.bridge.NzNavigator
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzIconButton
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.NzThemeKind
import fr.neezer.mobile.designsystem.Sillon
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * **A phone on its side, a small phone, a large font: every control keeps its
 * 48 dp and stays inside the system bars** (audit N1, N14).
 *
 * The insets are the real ones a phone reports — status bar, gesture bar, a
 * cutout on the side in landscape — because without them a layout that just fits
 * is a layout that does not. On the old column, on its side, the five transport
 * controls measured 0 dp.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w1280dp-h1280dp-mdpi")
class PlayerSmallWindowTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val navigator = object : NzNavigator {
        override fun go(link: uniffi.nz_ffi.AppLink) = Unit
        override fun back() = Unit
        override fun openPlayer() = Unit
        override fun openQueue() = Unit
    }

    private data class Window(val w: Int, val h: Int, val font: Float = 1f, val side: Int = 0, val flow: Boolean = false) {
        override fun toString() = "${w}x$h police $font" + if (flow) " flow" else ""
    }

    private var window by mutableStateOf(Window(360, 800))
    private var built = 0
    private var dropped = 0

    private fun insetsOf(w: Window) = WindowInsetsCompat.Builder()
        .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, 24, 0, 0))
        .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, 24))
        .setInsets(WindowInsetsCompat.Type.displayCutout(), Insets.of(w.side, if (w.side == 0) 24 else 0, 0, 0))
        .build()

    @Composable
    private fun At(w: Window, content: @Composable () -> Unit) {
        DeviceConfigurationOverride(
            DeviceConfigurationOverride.ForcedSize(DpSize(w.w.dp, w.h.dp)) then
                DeviceConfigurationOverride.FontScale(w.font) then
                DeviceConfigurationOverride.WindowInsets(insetsOf(w)),
        ) {
            Box(Modifier.fillMaxSize().testTag("window")) { content() }
        }
    }

    private fun model(port: FakePlayerPort) = NowPlayingModel(
        player = port,
        service = FakeService(cachedLyrics = FakeService.lyrics()),
        scope = CoroutineScope(Dispatchers.Unconfined),
        io = Dispatchers.Unconfined,
    ).also { it.refresh() }

    private fun words() = LyricsModel(
        service = FakeService(cachedLyrics = FakeService.lyrics()),
        scope = CoroutineScope(Dispatchers.Unconfined),
        io = Dispatchers.Unconfined,
    ).also {
        it.open("9001", "Fauve", "Le chant des sirènes")
        it.onPosition(25.0)
    }

    private val port = FakePlayerPort(
        snapshot = FakePlayerPort.snapshot(
            state = uniffi.nz_ffi.PlayState.PAUSED,
            current = FakePlayerPort.track(title = "Le chant des sirènes qui se brisent sur les rochers"),
            len = 40u,
        ),
        queueRows = FakePlayerPort.queueOf(40),
    )

    private fun show() {
        val model = model(port)
        val words = words()
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                At(window) {
                    val state by model.state.collectAsState()
                    Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                        PlayerSurface(
                            state = state,
                            model = model,
                            nav = navigator,
                            lyrics = words,
                            about = null,
                            onClose = {},
                            party = {
                                DisposableEffect(Unit) {
                                    built++
                                    onDispose { dropped++ }
                                }
                                NzIconButton(NzGlyph.Users, "Soirée", onClick = {})
                            },
                            remote = { NzIconButton(NzGlyph.Speaker, "Télécommande", onClick = {}) },
                            liveReads = false,
                        )
                    }
                }
            }
        }
        rule.waitForIdle()
    }

    /** What is SEEN of a control: its box clipped by every parent. */
    private fun seen(name: String): Rect? =
        rule.onAllNodesWithContentDescription(name, useUnmergedTree = false).fetchSemanticsNodes()
            .firstOrNull()?.boundsInRoot

    private val transport = listOf("Aléatoire", "Précédent", "Lecture", "Suivant", "Répéter : désactivé")
    private val doors = listOf(
        "Position dans le titre", "Ajouter à une playlist", "Soirée", "Télécommande", "Paroles",
        "File d'attente", "À propos du titre", "Réduire le lecteur", "Plus d'options",
        "Lancer la radio de ce titre", "Ajouter aux favoris",
    )

    private fun faults(w: Window): List<String> {
        window = w
        rule.waitForIdle()
        val root = rule.onNodeWithTag("window").fetchSemanticsNode().boundsInRoot
        val safe = Rect(root.left + w.side, root.top + 24, root.right, root.bottom - 24)
        val boxes = (transport + doors).associateWith { seen(it) }
        val faults = mutableListOf<String>()
        for ((name, box) in boxes) {
            if (box == null || box.width < 47.5f || box.height < 47.5f) {
                faults += "$name ${box?.width ?: 0f}x${box?.height ?: 0f}"
            } else if (box.left < safe.left - 0.5f || box.top < safe.top - 0.5f ||
                box.right > safe.right + 0.5f || box.bottom > safe.bottom + 0.5f
            ) {
                faults += "$name sous une barre du système ($box, place $safe)"
            }
        }
        val placed = boxes.entries.filter { it.value != null }
        for ((i, a) in placed.withIndex()) for (b in placed.drop(i + 1)) {
            val over = a.value!!.intersect(b.value!!)
            if (over.width > 0.5f && over.height > 0.5f) faults += "${a.key} sur ${b.key}"
        }
        val cover = rule.onAllNodesWithTagIn("player-cover-slot")
        println("MEASURE player $w: transport=${transport.map { boxes[it]?.height?.toInt() }} cover=$cover faults=$faults")
        return faults
    }

    private fun androidx.compose.ui.test.junit4.AndroidComposeTestRule<*, *>.onAllNodesWithTagIn(tag: String) =
        onAllNodes(androidx.compose.ui.test.hasTestTag(tag)).fetchSemanticsNodes().maxOfOrNull { it.boundsInRoot.height.toInt() }

    private fun check(windows: List<Window>) {
        show()
        val all = windows.associateWith { faults(it) }.filterValues { it.isNotEmpty() }
        assertTrue(all.entries.joinToString("\n") { "${it.key}: ${it.value}" }, all.isEmpty())
    }

    @Test
    fun onItsSideEveryControlIsThere() = check(
        listOf(640 to 360, 800 to 360, 915 to 412).flatMap { (w, h) ->
            listOf(1f, 1.3f, 2f).map { Window(w, h, it, side = 32) }
        },
    )

    @Test
    fun aSmallPhoneKeepsItsDoors() =
        check(listOf(1f, 1.3f, 2f).flatMap { listOf(Window(360, 640, it), Window(360, 800, it)) })

    @Test
    fun aTabletAndASplitScreenKeepTheirs() = check(
        listOf(
            Window(800, 1280), Window(1280, 800), Window(1280, 800, 2f), Window(960, 600), Window(600, 960),
            Window(360, 420),
        ),
    )

    /** The turn moves the controls; it rebuilds none and asks nothing of the player. */
    @Test
    fun aTurnRebuildsNothing() {
        show()
        window = Window(360, 640)
        rule.waitForIdle()
        window = Window(640, 360, side = 32)
        rule.waitForIdle()
        window = Window(1280, 800)
        rule.waitForIdle()
        window = Window(360, 640)
        rule.waitForIdle()
        println("MEASURE player turn: built=$built dropped=$dropped commands=${port.commands}")
        assertEquals("the doors were built once", 1 to 0, built to dropped)
        assertEquals("the player was asked nothing", emptyList<Any>(), port.commands)
    }
}
