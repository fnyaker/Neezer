// :feature/trackactions — the Actions sur les titres module (docs/agents/mobile.md, lot MB10).
//
// One Gradle module per feature lot, disjoint files: a lot fills ITS module and
// edits no other. MB0 created the module, its stub entry composable and the
// signatures the shell and the other feature modules already call.

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    // T3: verifying goldens (see :testkit) — the share sheet's.
    id("io.github.takahirom.roborazzi")
}

android {
    namespace = "fr.neezer.mobile.feature.trackactions"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
        // The test APK is an APP on the device: below the device's own targetSdk
        // Android paints its "built for an older version" dialog over the very
        // screen a test waits for (MB7's measurement).
        targetSdk = libs.versions.targetSdk.get().toInt()
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = false
    }

    // `UseTomlInstead` is answered in the dependency block: the catalog is shared
    // and created once by MB0 (worker rule 3), so the three coordinates only this
    // module's JVM tests need are pinned here.
    lint {
        disable += "UseTomlInstead"
    }

    testOptions {
        unitTests {
            // Robolectric renders the screenshots: it needs the merged manifest
            // and the module's resources (the three fonts).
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
    // The credits sheet's door cannot be a module dependency: `:feature:entity`
    // already depends on THIS module (its rows open this menu), and a Gradle
    // project graph has no cycles. The shell installs it through
    // `TrackActions.creditsSheet` (see TrackActions.kt).
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.kotlinx.coroutines.android)
    // The share sheet: « Télécharger » asks the Storage Access Framework where
    // (`CreateDocument`), « Partager » hands a file through the app's FileProvider.
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.core.ktx)

    // --- JVM tests -----------------------------------------------------------
    // `TrackActionsModelTest` is plain Kotlin over the lot's ports: no JNA, no
    // `.so`, no device. The screenshot test needs real measure/layout and real
    // pixels, so it runs on Robolectric with its NATIVE graphics backend (Skia on
    // the host) — the recipe MB1 measured, MB5 used and MB7 holds.
    testImplementation(libs.junit)
    testImplementation(project(":testkit"))
    testImplementation(libs.roborazzi)
    testImplementation("org.robolectric:robolectric:4.18")
    testImplementation("androidx.test:core:1.7.0")
    testImplementation("androidx.test.ext:junit:1.3.0")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    // A server job's watch is proven on a VIRTUAL clock (`kotlinx-coroutines-test`):
    // its first read one beat after the write and its back-off are seconds long.
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:${libs.versions.coroutines.get()}")
    debugImplementation("androidx.compose.ui:ui-test-manifest")

    // --- the device test (the acceptance's own run) --------------------------
    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
}

// T3: the goldens live in `mobile/android/screenshots`; `nz.repoRoot` stays
// for the tests that read the SPA's own files.
// Absolute paths, handed to the test: no test carries `../../..` arithmetic.
val repoRoot = rootProject.layout.projectDirectory.dir("../..")

// T3: the ONE committed golden root (see :feature:library's note on why the
// plugin keeps its own output directory).
val goldenRoot = rootProject.layout.projectDirectory.dir("screenshots")
// The first word of this module's goldens (`ScreenGoldenRule` refuses another):
// a picture redrawn in one module does not rerun the tests of the seventeen others.
val goldens = listOf("trackactions", "partage")

tasks.withType<Test>().configureEach {
    systemProperty("nz.repoRoot", repoRoot.asFile.absolutePath)
    systemProperty("nz.goldens", goldenRoot.asFile.absolutePath)
    systemProperty("nz.goldens.mine", goldens.joinToString(","))
    inputs.files(fileTree(goldenRoot) { include(goldens.map { "$it-*.png" }) })
}
