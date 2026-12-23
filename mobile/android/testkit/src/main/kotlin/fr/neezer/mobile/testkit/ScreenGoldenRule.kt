package fr.neezer.mobile.testkit

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onRoot
import com.github.takahirom.roborazzi.AccessibilityCheckAfterTestStrategy
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.RoborazziATFAccessibilityCheckOptions
import com.github.takahirom.roborazzi.RoborazziATFAccessibilityChecker
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.RoborazziOptions.CompareOptions
import com.github.takahirom.roborazzi.RoborazziRule
import com.github.takahirom.roborazzi.captureRoboImage
import com.google.android.apps.common.testing.accessibility.framework.AccessibilityCheckPreset
import com.google.android.apps.common.testing.accessibility.framework.AccessibilityViewCheckResult
import org.hamcrest.Matcher
import org.hamcrest.Matchers
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement

/**
 * The ONE rule a verifying golden wraps (plan T3).
 *
 * It hosts the screen, captures the composition's root and compares it to the
 * committed golden, with the plan's exact options:
 *
 *  * [GoldenComparator]: a word that changes fails, the tint of another machine's
 *    renderer does not;
 *  * the Android Accessibility Test Framework at `LATEST`, failing on `Error`
 *    (a touch target under 48 dp, an unlabelled clickable, a contrast failure) —
 *    `checkRoboAccessibility` runs after every test that uses this rule;
 *  * every image under `mobile/android/screenshots`, the single committed root.
 *
 * Usage:
 *
 * ```kotlin
 * @get:Rule val rule = ScreenGoldenRule()
 *
 * @Test fun home() {
 *     rule.composeRule.setContent { HomeScreen(…) }
 *     rule.capture("home-accueil-heros-360dp-f1.0.png")
 *     rule.composeRule.onNodeWithTag(HOME_HERO_TAG).assertExists()
 * }
 * ```
 *
 * The rule is a JUnit [`TestRule`], not a `RoborazziRule` subclass: it chains the
 * Compose rule (outer) around Roborazzi's (inner), so the activity exists when the
 * capture and the accessibility pass run, and is torn down after both.
 */
@OptIn(ExperimentalRoborazziApi::class)
class ScreenGoldenRule(
    /** Absolute golden root; defaults to the `nz.goldens` property the build hands the test. */
    private val outputDirectoryPath: String = goldenRoot(),
    /**
     * A suppression for ONE screen's rule, never a default: Roborazzi's default
     * suppresses nothing. A screen that must suppress a real ATF finding names
     * the check and the exact node shape here, with the reason in its own test —
     * see `GenresChipsGoldenTest`.
     */
    private val accessibilitySuppressions: Matcher<in AccessibilityViewCheckResult> =
        Matchers.not(Matchers.anything()),
) : TestRule {

    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val roborazziRule = RoborazziRule(
        composeRule = composeRule,
        captureRoot = composeRule.onRoot(),
        options = RoborazziRule.Options(
            outputDirectoryPath = outputDirectoryPath,
            roborazziOptions = RoborazziOptions(
                compareOptions = CompareOptions(
                    imageComparator = GoldenComparator,
                    resultValidator = { it.pixelDifferences <= GoldenComparator.MAX_CHANGED_PIXELS },
                ),
            ),
            roborazziAccessibilityOptions = RoborazziATFAccessibilityCheckOptions(
                checker = RoborazziATFAccessibilityChecker(
                    preset = AccessibilityCheckPreset.LATEST,
                    suppressions = accessibilitySuppressions,
                ),
                failureLevel = RoborazziATFAccessibilityChecker.CheckLevel.Error,
            ),
            // After EVERY test, not only after a capture: the bounds tests of the
            // same class render the same screens and get the same check.
            accessibilityCheckStrategy = AccessibilityCheckAfterTestStrategy(),
        ),
    )

    /**
     * Compose the screen at [fontScale], which is what the golden's `-f<scale>`
     * suffix claims.
     *
     * Robolectric's `@Config(fontScale = …)` sets the resource configuration, but
     * the Compose test rule builds its `LocalDensity` before that value reaches
     * the view (MEASURED: the same text measured 77 px at 1.0 and at 1.3 while the
     * image differed, i.e. the value was not the one Compose reads). The plan's
     * option is applied here instead, on the exact local the components read
     * (`Sillon`'s `sp` values resolve through `LocalDensity.fontScale`).
     */
    fun setContent(fontScale: Float = 1f, content: @androidx.compose.runtime.Composable () -> Unit) {
        composeRule.setContent {
            val density = androidx.compose.ui.platform.LocalDensity.current
            androidx.compose.runtime.CompositionLocalProvider(
                androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(
                    density = density.density,
                    fontScale = fontScale,
                ),
            ) {
                content()
            }
        }
    }

    override fun apply(base: Statement, description: Description): Statement =
        RuleChain.outerRule(composeRule).around(roborazziRule).apply(base, description)

    /**
     * Capture the composition's root as [name], under the committed golden root.
     *
     * The caller names it `<module>-<screen>-<state>-<width>dp-f<scale>.png` (the
     * plan's matrix); the name is the comparison key, so renaming a golden is a
     * deliberate edit.
     */
    fun capture(name: String) {
        composeRule.waitForIdle()
        // An ABSOLUTE file: Roborazzi's default path strategy is
        // "relativePathFromCurrentDirectory", which would write beside the module
        // (and leave the committed root untouched). The rule already knows the one
        // golden root, so it names the file itself.
        composeRule.onRoot().captureRoboImage(golden(name))
    }

    /**
     * Capture the whole SCREEN as [name]: every window, a dialog's included. A
     * sheet opened from a scrolled page lives in a window of its own
     * (`NzSheetWindow`), and [capture] — the composition's root — would find two
     * roots and draw neither the page nor the sheet over it.
     */
    fun captureScreen(name: String) {
        composeRule.waitForIdle()
        com.github.takahirom.roborazzi.captureScreenRoboImage(golden(name).path)
    }

    /**
     * The file of [name]. The build watches the goldens that start with this
     * module's own words (`nz.goldens.mine`), and those only: a name outside them
     * could change without its test running again, so it is refused here.
     */
    private fun golden(name: String): java.io.File {
        val mine = System.getProperty("nz.goldens.mine")?.split(",").orEmpty()
        check(mine.isEmpty() || mine.any { name.startsWith("$it-") }) {
            "« $name » is not one of this module's goldens ($mine): add its first word to `goldens` in build.gradle.kts"
        }
        return java.io.File(outputDirectoryPath, name)
    }

    private companion object {
        fun goldenRoot(): String =
            System.getProperty("nz.goldens")
                ?: error(
                    "nz.goldens is not set: a golden test needs the committed " +
                        "mobile/android/screenshots root (see :testkit's build.gradle.kts)",
                )
    }
}
