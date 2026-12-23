// :feature/setup — the Serveur et connexion module (docs/agents/mobile.md, lot MB4).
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
    namespace = "fr.neezer.mobile.feature.setup"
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

    // The coordinates only this module's tests need (the catalog is shared).
    lint {
        disable += "UseTomlInstead"
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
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
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.kotlinx.coroutines.android)
    // `rememberLauncherForActivityResult`: DeezerLoginActivity answers the very
    // screen that opened it (the Activity Result contract), which is what keeps
    // an ARL from travelling through the whole app.
    implementation(libs.androidx.activity.compose)
    // The FileProvider the manifest names is androidx.core's (androidx.core.content.FileProvider).
    implementation(libs.androidx.core.ktx)
    testImplementation(libs.junit)
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
    // `DeezerLoginActivity`'s renderer death: a real activity, a shadow WebView.
    // `SetupScreenTest` draws the two steps on Robolectric.
    testImplementation(project(":testkit"))
    testImplementation(libs.roborazzi)
    testImplementation("org.robolectric:robolectric:4.18")
    testImplementation("androidx.test:core:1.7.0")
    testImplementation("androidx.test.ext:junit:1.3.0")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}

// The one committed golden root (T3, see `:testkit`), by absolute path.
val goldenRoot = rootProject.layout.projectDirectory.dir("screenshots")
// The first word of this module's goldens (`ScreenGoldenRule` refuses another):
// a picture redrawn in one module does not rerun the tests of the seventeen others.
val goldens = listOf("setup")

tasks.withType<Test>().configureEach {
    systemProperty("nz.goldens", goldenRoot.asFile.absolutePath)
    systemProperty("nz.goldens.mine", goldens.joinToString(","))
    inputs.files(fileTree(goldenRoot) { include(goldens.map { "$it-*.png" }) })
}
