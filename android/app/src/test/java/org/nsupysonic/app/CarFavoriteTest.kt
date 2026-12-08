package org.nsupysonic.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CarFavoriteTest {
    @Test
    fun theHookIsCalledOnceAndTheAnswerDoesNotDependOnItsReturnValue() {
        assertEquals(1, Regex("__nsCarFav\\(\\)").findAll(CAR_FAV_JS).count())
        assertTrue(CAR_FAV_JS.endsWith(", true) : false"))
    }

    @Test
    fun clearingTheNoAppSlotKeepsEveryOtherPreference() {
        val keys = listOf(
            "pins", "gpsTrigger", "overlayAlpha",
            CarPositions.key(null, CarSize.values().first()),
            CarPositions.key("com.nav", CarSize.values().first()),
        )
        assertEquals(
            listOf(CarPositions.key(null, CarSize.values().first())),
            CarPositions.keysFor(keys, null),
        )
        assertEquals(
            listOf(CarPositions.key("com.nav", CarSize.values().first())),
            CarPositions.keysFor(keys, "com.nav"),
        )
    }
}
