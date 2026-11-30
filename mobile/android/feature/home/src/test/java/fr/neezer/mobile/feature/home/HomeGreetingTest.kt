package fr.neezer.mobile.feature.home

import org.junit.Assert.assertEquals
import org.junit.Test

/** The hero's words follow the hour: never « ce matin » at midnight. */
class HomeGreetingTest {
    @Test
    fun theQuestionNamesThePartOfTheDay() {
        assertEquals("Quelle humeur ce matin ?", HomeGreeting.question(8))
        assertEquals("Quelle humeur cet après-midi ?", HomeGreeting.question(15))
        assertEquals("Quelle humeur ce soir ?", HomeGreeting.question(20))
        assertEquals("Quelle humeur cette nuit ?", HomeGreeting.question(1))
    }

    @Test
    fun theGreetingTurnsToBonsoirInTheEvening() {
        assertEquals("Bonjour", HomeGreeting.hello(9))
        assertEquals("Bonsoir", HomeGreeting.hello(19))
        assertEquals("Bonsoir", HomeGreeting.hello(2))
    }
}
