package fr.neezer.mobile.feature.settings

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The menu is `Settings.svelte#SECTIONS`, in its order. The admin pages used to
 * be appended after « Assistance », and « Appareils et amis » sat before
 * « Sources » under another name — two screens that disagreed on where a thing is.
 */
class SettingsCategoriesTest {

    @Test
    fun theMenuFollowsTheWebOrder() {
        val admin = categoriesFor(isAdmin = true).flatMap { (_, items) -> items.map { it.label } }
        assertEquals(
            listOf(
                "Lecture & son", "Apparence", "Animations", "Mode voiture",
                "Téléchargements", "Découverte", "Genres",
                "Sources", "Appareils et amis", "Compte", "Utilisateurs", "Serveur", "Assistance",
            ),
            admin,
        )
        val person = categoriesFor(isAdmin = false).flatMap { (_, items) -> items.map { it.id } }
        assertEquals(
            listOf("playback", "appearance", "viz", "car", "downloads", "discovery", "sources", "lan", "account", "help"),
            person,
        )
    }
}
