// The root project declares the plugins ONCE, `apply false`: a module applies
// the ones it needs by alias (`alias(libs.plugins.android.library)`), so a
// version is never written twice (gradle/libs.versions.toml is the only place).
//
// MB0 created this file. A lot that needs another plugin declares it here and
// asks the orchestrator first: this file is shared by every module.

plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.android.test) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.baselineprofile) apply false
    alias(libs.plugins.paparazzi) apply false
    // T3: the golden plugin. `apply false` here and applied by :testkit and every
    // module that hosts a golden, because `-Proborazzi.test.verify=true` is read
    // by the plugin, module by module (without it the capture is a no-op).
    id("io.github.takahirom.roborazzi") version "1.43.1" apply false
}

// A `@Composable` COMPILED WITHOUT THE COMPOSE COMPILER IS A CRASH, NOT A BUILD ERROR.
//
// The Compose compiler plugin rewrites every `@Composable` function's JVM
// signature (it appends a `Composer` and a `$changed` int), and a caller compiled
// WITH the plugin calls that rewritten signature. A module that declares a
// `@Composable` but does not apply `kotlin.compose` keeps the plain signature:
// kotlinc and R8 accept both sides, and the app dies on the first frame that
// reaches the call with `NoSuchMethodError` — debug and release alike. Measured
// on v1.6.6 (2026-11-25): `:bridge`'s `CoilCovers.Image(String, int)` against
// `:app`'s call to `Image(String, int, Composer, int)`, six crashes in a row on
// the owner's phone as soon as the home screen drew its first cover, while every
// CI job was green (no test drew a real cover through `:bridge`).
//
// The check is per module and runs before `preBuild`, so `assemble*`, `test*`
// and `lint*` all stop on it: a module that annotates a function `@Composable`
// (an annotation at the start of a line, comments excluded) must apply
// `alias(libs.plugins.kotlin.compose)`.
subprojects {
    // A failed JVM test prints its WHOLE message (the measured numbers the
    // assertion names) in the build's own log: CI showed
    // only `AssertionError at PlayerBackdropTest.kt:150`, and the report that
    // holds the rest is an artifact a reader behind a proxy cannot download.
    tasks.withType<Test>().configureEach {
        // Test JVMs per module. 1 on a developer's machine (the default); CI asks
        // for 2 (`-Pnz.testForks=2`, `mobile/tools/ci-gradle.sh`): run 46411999134
        // spent its last ~4 min on ONE module's Robolectric classes in ONE JVM
        // while the other three cores had nothing left to do.
        maxParallelForks = (findProperty("nz.testForks") as String?)?.toIntOrNull()?.coerceAtLeast(1) ?: 1
        testLogging {
            events(org.gradle.api.tasks.testing.logging.TestLogEvent.FAILED)
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            showStandardStreams = false
            showCauses = true
            showStackTraces = true
        }
    }
    pluginManager.withPlugin("org.jetbrains.kotlin.android") {
        val composeApplied = provider { pluginManager.hasPlugin("org.jetbrains.kotlin.plugin.compose") }
        val sources = fileTree("src") { include("**/*.kt") }
        val marker = layout.buildDirectory.file("compose-compiler-check/ok")
        val modulePath = path
        val check = tasks.register("checkComposeCompiler") {
            group = "verification"
            description = "Fails when a @Composable is declared in a module without the Compose compiler plugin"
            inputs.files(sources).withPropertyName("sources")
            inputs.property("composeApplied", composeApplied)
            outputs.file(marker)
            doLast {
                if (!composeApplied.get()) {
                    val annotation = Regex("""^\s*@Composable\b""", RegexOption.MULTILINE)
                    val offenders = sources.files.filter { annotation.containsMatchIn(it.readText()) }
                    if (offenders.isNotEmpty()) {
                        throw GradleException(
                            "$modulePath declares @Composable functions without the Compose compiler " +
                                "plugin, so their callers will die with NoSuchMethodError at runtime. " +
                                "Add `alias(libs.plugins.kotlin.compose)` to its plugins block. Files: " +
                                offenders.joinToString { it.relativeTo(rootDir).path },
                        )
                    }
                }
                marker.get().asFile.apply {
                    parentFile.mkdirs()
                    writeText("ok\n")
                }
            }
        }
        // A list keyed by what its rows say of themselves dies on the first one it holds
        // twice (« Key … was already used »), which no picture of a demo list shows.
        // Accepted: a numbered key (ListKeys.kt), or a place.
        val keysMarker = layout.buildDirectory.file("list-keys-check/ok")
        val keys = tasks.register("checkListKeys") {
            group = "verification"
            description = "Fails when a lazy list is keyed by a row's own key instead of nzItems or ListWindow.itemKey"
            inputs.files(sources).withPropertyName("sources")
            outputs.file(keysMarker)
            doLast {
                val call = Regex("""(?<![\w.])items(?:Indexed)?\(""")
                val numbered = listOf(
                    "itemKey(", "keys[index]", "\$index\"", ".index}\"",
                    // Their own numbering: ShowModel's rows, a title with its place, a place.
                    "state.rowKey(index)", "sharedRowKey(", "blockKey(index)",
                )
                // What stands between the parenthesis at `open` and its own closing one.
                val arguments = { text: String, open: Int ->
                    var depth = 0
                    var at = open
                    do {
                        if (text[at] == '(') depth++ else if (text[at] == ')') depth--
                        at++
                    } while (depth > 0 && at < text.length)
                    text.substring(open + 1, at)
                }
                val offenders = sources.files.filter { "/src/main/" in it.invariantSeparatorsPath }.filter { file ->
                    val text = file.readText()
                    call.findAll(text).any { found ->
                        val given = arguments(text, found.range.last)
                        ('{' in given || "::" in given) && numbered.none { it in given }
                    }
                }
                if (offenders.isNotEmpty()) {
                    throw GradleException(
                        "$modulePath keys a lazy list by its rows' own key: a title listed twice crashes " +
                            "the screen. Use `nzItems` or `window.itemKey(index)`. Files: " +
                            offenders.joinToString { it.relativeTo(rootDir).path },
                    )
                }
                keysMarker.get().asFile.apply {
                    parentFile.mkdirs()
                    writeText("ok\n")
                }
            }
        }
        tasks.matching { it.name == "preBuild" }.configureEach { dependsOn(check, keys) }
    }
}
