// :feature/search — the Rechercher module (docs/agents/mobile.md, lot MB6).
//
// One Gradle module per feature lot, disjoint files: a lot fills ITS module and
// edits no other. MB0 created the module, its stub entry composable and the
// signatures the shell and the other feature modules already call.

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    // T3: verifying goldens (see :testkit).
    id("io.github.takahirom.roborazzi")
}

android {
    namespace = "fr.neezer.mobile.feature.search"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = false
    }

    // `UseTomlInstead` is answered in the dependency block below: the catalog is
    // created once by MB0 and shared by every lot (worker rule 3), so the
    // coordinates only this module's JVM tests need are pinned there.
    lint {
        disable += "UseTomlInstead"
    }

    testOptions {
        unitTests {
            // Robolectric renders this screen's screenshots: it needs the merged
            // manifest and the resources of the module (fonts, values).
            isIncludeAndroidResources = true
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

composeCompiler {
    stabilityConfigurationFiles.add(rootProject.layout.projectDirectory.file("compose-stability.conf"))
}

dependencies {
    implementation(project(":bridge"))
    implementation(project(":designsystem"))
    // The empty state's style tiles are MB14's block, placed here (the lot's
    // contract: "SearchEntry with ExplorerStylesSection() on the empty state").
    implementation(project(":feature:discovery"))
    // A row's ⋯ opens MB10's ONE context menu (`TrackActions.open`): this module
    // declares the stub's module and never copies the menu.
    implementation(project(":feature:trackactions"))
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.kotlinx.coroutines.android)

    // --- JVM tests -----------------------------------------------------------
    // `SearchModelTest` and `SearchBlocksTest` are plain Kotlin over the
    // screen's ports and its block list: no JNA, no `.so`, no device. The
    // debounce is proven on a VIRTUAL clock (`kotlinx-coroutines-test`), never
    // by sleeping. The screenshot test needs real measure/layout and real
    // pixels, so it runs on Robolectric with its NATIVE graphics backend (Skia
    // on the host) — no emulator, no window on the person's display (worker
    // rule 7), the recipe MB1 measured and `:designsystem`'s build file records.
    testImplementation(libs.junit)
    testImplementation(project(":testkit"))
    testImplementation(libs.roborazzi)
    testImplementation("org.robolectric:robolectric:4.18")
    testImplementation("androidx.test:core:1.7.0")
    testImplementation("androidx.test.ext:junit:1.3.0")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
    // `createComposeRule()` hosts its content in an activity the test manifest
    // declares; without it Robolectric finds no window to render.
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}

// T3: the goldens live in `mobile/android/screenshots`; `nz.repoRoot` stays
// for the tests that read the SPA's own files.
// Absolute paths, handed to the test: no test carries `../../..` arithmetic.
val repoRoot = rootProject.layout.projectDirectory.dir("../..")

// T3: the ONE committed golden root. The rule compares against it by absolute
// path, and `inputs` makes a golden change rerun this module's tests. The
// plugin keeps its OWN output directory (`build/outputs/roborazzi`): its finalize
// task copies the verify input back, and a shared directory raced between the
// modules Gradle runs in parallel (measured: a truncated PNG and an IIOException
// in `:feature:entity`).
val goldenRoot = rootProject.layout.projectDirectory.dir("screenshots")
// The first word of this module's goldens (`ScreenGoldenRule` refuses another):
// a picture redrawn in one module does not rerun the tests of the seventeen others.
val goldens = listOf("search", "carte")

tasks.withType<Test>().configureEach {
    systemProperty("nz.repoRoot", repoRoot.asFile.absolutePath)
    systemProperty("nz.goldens", goldenRoot.asFile.absolutePath)
    systemProperty("nz.goldens.mine", goldens.joinToString(","))
    inputs.files(fileTree(goldenRoot) { include(goldens.map { "$it-*.png" }) })
}
