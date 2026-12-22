package fr.neezer.mobile.designsystem

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The app knows how many there are: it never says « titre(s) » (`lib/format.js#counted`). */
class WordsTest {
    @Test
    fun a_count_agrees_with_its_noun() {
        assertEquals("0 titre", nzCount(0, "titre"))
        assertEquals("1 titre", nzCount(1u, "titre"))
        assertEquals("2 titres", nzCount(2uL, "titre"))
        assertEquals("3 autres échecs", nzCount(3L, "autre échec", "autres échecs"))
        assertEquals("8 000 titres", nzCount(8000, "titre").replace(Regex("[\\u202f\\u00a0]"), " "))
    }

    @Test
    fun a_lists_length_is_said_not_clocked() {
        val said = listOf(0, 45, 60, 636, 3599, 3600, 3942, 35990, 1028067).map { nzSpan(it).replace('\u00A0', ' ') }
        assertEquals(listOf("0 min", "45 s", "1 min", "11 min", "1 h", "1 h", "1 h 06", "10 h", "286 h"), said)
    }

    @Test
    fun no_screen_writes_a_lazy_plural() {
        val android = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "feature").isDirectory }
        val sources = android.walkTopDown()
            .onEnter { it.name !in setOf("build", "test", "androidTest", ".gradle") }
            .filter { it.extension == "kt" }
            .toList()
        assertTrue("sources read from $android", sources.size > 100)
        val lazy = sources.flatMap { file ->
            file.readLines()
                .filterNot { line -> line.trimStart().let { it.startsWith("*") || it.startsWith("/") } }
                .flatMap { Regex("\"[^\"]*[a-zéè]\\((?:s|x)\\)").findAll(it) }
                .map { "${file.name}: ${it.value}" }
        }.filterNot { "format(s)" in it }
        assertEquals(emptyList<String>(), lazy)
    }
}
