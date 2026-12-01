package fr.neezer.mobile.feature.home

/**
 * The hero's greeting and question, by the hour of the DEVICE's clock.
 *
 * The masthead used to say « Bonjour » and « Quelle énergie ce matin ? » at any
 * hour (reported: the message must adapt). The question asks for a mood — the
 * six notches are a mood more than a measure — and names the part of the day
 * the person is in. `Home.svelte`'s hero says the same words.
 */
object HomeGreeting {
    /**
     * The hour a golden is drawn at: a capture must not depend on when CI runs
     * (« BONSOIR » at 21 h broke the 9 h golden). `null` on a device: the clock.
     */
    @Volatile
    var fixedHour: Int? = null

    /** The hour the hero speaks for. */
    fun hourNow(): Int = fixedHour ?: java.time.LocalTime.now().hour

    /** « Bonjour » until 18 h, « Bonsoir » after. */
    fun hello(hour: Int): String = if (hour in 5..17) "Bonjour" else "Bonsoir"

    /** « Quelle humeur ce matin ? », « … cet après-midi ? », « … ce soir ? », « … cette nuit ? ». */
    fun question(hour: Int): String = when (hour) {
        in 5..11 -> "Quelle humeur ce matin ?"
        in 12..17 -> "Quelle humeur cet après-midi ?"
        in 18..22 -> "Quelle humeur ce soir ?"
        else -> "Quelle humeur cette nuit ?"
    }
}
